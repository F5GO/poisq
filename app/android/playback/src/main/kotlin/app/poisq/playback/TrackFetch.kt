package app.poisq.playback

import app.poisq.core.SecureBlob
import app.poisq.core.SecureBlobException
import app.poisq.core.SecureChannelException
import app.poisq.core.SecureDownloadTicket
import app.poisq.core.SecureMediaChunk
import app.poisq.core.SecureMediaFetching
import app.poisq.core.SubsonicException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.util.UUID
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.seconds

/** Куда положить файл трека: готовый файл кеша и можно ли сохранить туда новый. */
data class CacheSlot(val url: File, val store: Boolean)

/** Откуда качать трек. */
sealed interface TrackOrigin {
    /** Защищённый профиль: зашифрованный файл по билету одной загрузкой, при неудаче — куски через канал. */
    data class Secure(val url: String, val fetcher: SecureMediaFetching) : TrackOrigin

    /** Обычный профиль: исходный файл по HTTP с диапазонами. */
    data class Http(val url: String, val headers: Map<String, String> = emptyMap()) : TrackOrigin
}

/**
 * Одна загрузка одного трека в файл. Её делят плеер и подкачка кеша ([TrackFetches]): трек качается ровно один раз,
 * плеер читает уже пришедшие байты, а готовый файл становится файлом кеша — как кеш-при-воспроизведении
 * у Subsonic-клиентов на ExoPlayer.
 *
 * Защищённый профиль: ключ файла приходит только по каналу, каждый кусок 64 КБ проверяется AES-GCM (номер и число
 * кусков в AAD). Билет не выдан, загрузка не удалась или кусок не прошёл проверку — остаток дочитывается через канал.
 * После перемотки за скачанное загрузка начинается с нового места, пропущенное докачивается в конце;
 * в кеш попадает только целый файл.
 */
class TrackFetch internal constructor(
    val origin: TrackOrigin,
    val slot: CacheSlot?,
    private val transport: RangeTransport,
    private val tempDir: File,
) {
    sealed interface Event {
        /** Доля файла на устройстве; не чаще, чем на каждый 1 %. */
        data class Progress(val fraction: Double) : Event

        /** Пришли новые байты (для отдачи плееру). */
        data object Data : Event

        data class Failed(val error: Throwable) : Event

        /** Файл целиком сохранён в кеш. */
        data object Stored : Event
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    // Состояние под блокировкой; она не держится во время приостановки и вызова наблюдателей.
    private val lock = Any()
    private var trackFile: TrackFile? = slot?.let { TrackFile.existing(it.url) }
    private var ticket: SecureDownloadTicket? = null
    private var ticketTried = false
    private var channelOnly = false
    private var noRanges = false
    private var task: Job? = null
    private var taskId = 0
    /** Докуда дошла идущая загрузка. */
    private var cursor: Long? = null
    private var reported = -1.0
    private val observers = LinkedHashMap<UUID, (Event) -> Unit>()
    private var stored = trackFile != null
    private var cancelled = false

    internal val file: TrackFile? get() = synchronized(lock) { trackFile }
    val isStored: Boolean get() = synchronized(lock) { stored }
    internal val isCancelled: Boolean get() = synchronized(lock) { cancelled }

    /** Обработчик вызывается из потока загрузки. */
    fun observe(handler: (Event) -> Unit): UUID {
        val id = UUID.randomUUID()
        synchronized(lock) { observers[id] = handler }
        return id
    }

    fun unobserve(id: UUID) {
        synchronized(lock) { observers.remove(id) }
    }

    /** Нужен звук с места [from]. Идущая загрузка не прерывается, если это место уже есть или оно у неё по пути. */
    fun need(from: Long) {
        synchronized(lock) {
            if (cancelled) return
            val file = trackFile
            val restart = if (file != null) {
                val at = cursor
                when {
                    file.isComplete -> false
                    task == null -> true
                    // Сервер без диапазонов всё равно отдаёт с начала: перезапуск только потерял бы скачанное.
                    noRanges -> false
                    file.available(from) > 0 -> false
                    else -> !(at != null && from >= at && from - at < AHEAD_WINDOW)
                }
            } else {
                task == null || cursor != from
            }
            if (restart) start(from)
        }
    }

    /** Останавливает загрузку и удаляет недокачанный файл. Готовый файл кеша остаётся. */
    fun cancel() {
        val (old, file) = synchronized(lock) {
            cancelled = true
            (task to trackFile).also { task = null }
        }
        old?.cancel()
        file?.discard()
    }

    /** Только под [lock]. */
    private fun start(from: Long) {
        val id = ++taskId
        cursor = from
        task?.cancel()
        val job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                fill(from, id)
            } finally {
                synchronized(lock) {
                    if (taskId == id) {
                        task = null
                        cursor = null
                    }
                }
            }
        }
        task = job
        job.start()
    }

    // Загрузка

    private suspend fun fill(start: Long, id: Int) {
        try {
            when (origin) {
                is TrackOrigin.Secure -> fillSecure(origin.url, origin.fetcher, start, id)
                is TrackOrigin.Http -> fillHttp(origin.url, origin.headers, start, id)
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            emit(Event.Failed(e))
        }
    }

    /** Заводит файл, если его ещё нет. Под блокировкой: второй создатель или отменённая загрузка не тронут чужой. */
    private fun adopt(size: Long): TrackFile = synchronized(lock) {
        if (cancelled) throw CancellationException("track fetch cancelled")
        trackFile ?: TrackFile.creating(partialFile(), size).also { trackFile = it }
    }

    private suspend fun fillSecure(url: String, fetcher: SecureMediaFetching, start: Long, id: Int) {
        if (!synchronized(lock) { ticketTried }) {
            val made = try {
                fetcher.mediaTicket(url)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                null
            }
            currentCoroutineContext().ensureActive()
            synchronized(lock) {
                ticketTried = true
                val fits = made != null && made.size > 0 && made.chunkSize > 0 &&
                    (trackFile != null || runCatching { adopt(made.size) }.isSuccess)
                // Файл уже заведён каналом другого размера — билет к нему не подходит.
                if (fits && trackFile?.size == made?.size) ticket = made else channelOnly = true
            }
        }
        var size = FIRST_CHUNK
        while (true) {
            currentCoroutineContext().ensureActive()
            val (file, ticket, channelOnly) = synchronized(lock) { Triple(trackFile, ticket, channelOnly) }
            if (file == null) {
                // Через канал размер файла узнаётся из первого куска.
                val chunk = channelChunk(fetcher, url, start, size) ?: return
                val total = chunk.total
                if (total == null || total <= 0 || total > TrackFile.MAX_SIZE) {
                    emit(Event.Failed(SubsonicException.Decoding()))
                    return
                }
                val made = adopt(total)
                if (start < made.size && chunk.data.isNotEmpty()) {
                    made.write(chunk.data, start, count = minOf(chunk.data.size.toLong(), made.size - start).toInt())
                }
                size = minOf(size * 2, CHUNK)
                written(start + chunk.data.size, id)
                continue
            }
            val gap = file.firstGap(start) ?: run {
                completed(file, id)
                return
            }
            if (!channelOnly && ticket != null) {
                try {
                    readBlob(ticket, gap, file, id)
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    synchronized(lock) { this.channelOnly = true }   // дальше — через канал, он проверяет всё сам
                }
                continue
            }
            val length = minOf(size.toLong(), gap.last - gap.first + 1).toInt()
            val chunk = channelChunk(fetcher, url, gap.first, length) ?: return
            if (chunk.data.isEmpty()) {
                emit(Event.Failed(SubsonicException.Decoding()))
                return
            }
            file.write(chunk.data, gap.first, count = minOf(chunk.data.size.toLong(), file.size - gap.first).toInt())
            size = minOf(size * 2, CHUNK)
            written(gap.first + chunk.data.size, id)
        }
    }

    /** Зашифрованные куски участка [gap] одной загрузкой; каждый кусок проверяется и сразу пишется в файл. */
    private suspend fun readBlob(ticket: SecureDownloadTicket, gap: LongRange, file: TrackFile, id: Int) {
        val cs = ticket.chunkSize
        val first = (gap.first / cs).toInt()
        val last = (gap.last / cs).toInt()
        val start = first.toLong() * (cs + SecureBlob.chunkOverhead)
        val end = last.toLong() * (cs + SecureBlob.chunkOverhead) + SecureBlob.cipherChunkSize(last, ticket.size, cs) - 1
        transport.open(ticket.url.toString(), emptyMap(), start, end, followRedirects = false).use { response ->
            // Ответ целиком (200) годится только для чтения с начала: иначе номера кусков не совпали бы с местом.
            if (response.status != 206 && !(response.status == 200 && start == 0L)) throw SubsonicException.Http(response.status)
            // Буфер ровно под один зашифрованный кусок.
            val buffer = ByteArray(cs + SecureBlob.chunkOverhead)
            var filled = 0
            var index = first
            while (true) {
                val data = response.body.read() ?: break
                var at = 0
                while (at < data.size) {
                    // Сервер прислал больше запрошенного — дальше не читаем: ни памяти, ни трафика на лишнее.
                    if (index > last) throw SecureBlobException.Size()
                    val need = SecureBlob.cipherChunkSize(index, ticket.size, cs)
                    val n = minOf(need - filled, data.size - at)
                    data.copyInto(buffer, filled, at, at + n)
                    filled += n
                    at += n
                    if (filled == need) {
                        val plain = SecureBlob.openChunk(buffer.copyOf(need), index, ticket.size, cs, ticket.key)
                        file.write(plain, index.toLong() * cs)
                        index++
                        filled = 0
                        written(index.toLong() * cs, id)
                    }
                }
                currentCoroutineContext().ensureActive()
            }
            if (index <= last || filled != 0) throw SecureBlobException.Size()
        }
    }

    private suspend fun channelChunk(fetcher: SecureMediaFetching, url: String, offset: Long, length: Int): SecureMediaChunk? {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            try {
                return fetcher.mediaChunk(url, offset, length)
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                // Отказ сервера в доступе или в чтении с места повтором не исправить.
                val fatal = e is SecureChannelException.Forbidden || e is SecureChannelException.RangeUnsupported ||
                    e is SecureChannelException.Revoked || e is SecureChannelException.NotSignedIn
                if (fatal || attempt >= retryDelays.size) {
                    emit(Event.Failed(e))
                    return null
                }
                delay(retryDelays[attempt])
                attempt++
            }
        }
    }

    /** Обычный профиль: участок за участком GET с диапазоном. Сервер без диапазонов отдаёт файл целиком с начала. */
    private suspend fun fillHttp(url: String, headers: Map<String, String>, start: Long, id: Int) {
        var attempt = 0
        while (true) {
            currentCoroutineContext().ensureActive()
            val (existing, noRanges) = synchronized(lock) { trackFile to noRanges }
            val gap = if (existing == null) {
                null
            } else {
                existing.firstGap(start) ?: run {
                    completed(existing, id)
                    return
                }
            }
            val from = if (noRanges) 0 else gap?.first ?: start
            try {
                transport.open(url, headers, from, gap?.last, followRedirects = true).use { response ->
                    val type = response.contentType.lowercase()
                    // Ошибка Subsonic приходит телом JSON/XML с кодом 200 — это не звук.
                    if ((response.status != 200 && response.status != 206) || "json" in type || "xml" in type || "html" in type) {
                        throw SubsonicException.Http(response.status)
                    }
                    var offset = if (response.status == 206) from else 0
                    if (response.status == 200 && from > 0) synchronized(lock) { this.noRanges = true }
                    val file = existing ?: run {
                        val total = response.total
                        if (total == null || total <= 0) throw SubsonicException.Decoding()
                        adopt(total)
                    }
                    val had = file.filledCount
                    var pending = ByteArray(WRITE_BATCH)
                    var count = 0
                    var batch = FIRST_WRITE
                    val filled = file.filledCount
                    fun flush() {
                        file.write(pending, offset, count = minOf(count.toLong(), maxOf(file.size - offset, 0)).toInt())
                        offset += count
                        count = 0
                        written(offset, id)
                    }
                    while (true) {
                        val data = response.body.read() ?: break
                        // Всё, что нужно файлу, уже пришло: лишнее (сервер не уважает диапазон или длину) не качаем.
                        if (offset + count >= file.size) break
                        if (count + data.size > pending.size) pending = pending.copyOf(count + data.size)
                        data.copyInto(pending, count)
                        count += data.size
                        if (count >= batch) {
                            flush()
                            batch = WRITE_BATCH
                            if (file.filledCount > had) attempt = 0
                        }
                        currentCoroutineContext().ensureActive()
                    }
                    if (count > 0 && offset < file.size) flush()
                    // Пустой или всякий раз одинаково обрезанный ответ без паузы превратился бы в бесконечные запросы.
                    if (file.filledCount == had) throw SubsonicException.Decoding()
                    // Пустой ответ с кодом 206: без этой проверки запросы шли бы подряд без паузы и без конца.
                    if (file.filledCount == filled) throw SubsonicException.Decoding()
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val fatal = e is SubsonicException.Http && e.status != 0 && e.status < 500
                if (fatal || attempt >= retryDelays.size) {
                    emit(Event.Failed(e))
                    return
                }
                delay(retryDelays[attempt])
                attempt++
            }
        }
    }

    private fun partialFile(): File =
        slot?.let { File(it.url.path + ".play") } ?: File(tempDir, "poisq-track-${UUID.randomUUID()}")

    private fun completed(file: TrackFile, id: Int) {
        // Готовый файл переносится в кеш; если трек успел сохраниться другим путём, он тоже уже в кеше.
        if (slot != null && slot.store) {
            if (file.keep(slot.url) || slot.url.exists()) {
                val first = synchronized(lock) { !stored.also { stored = true } }
                if (first) emit(Event.Stored)
            } else if (!isCancelled) {
                // Иначе подкачка ждала бы сохранения вечно. Плееру не мешает: все байты уже есть.
                emit(Event.Failed(IOException("cannot store the track in the cache")))
            }
        }
        written(null, id)
    }

    /** В файл пришли новые байты: отчёт о доле и сигнал для отдачи плееру. */
    private fun written(at: Long?, id: Int) {
        var fraction = 0.0
        var due = false
        synchronized(lock) {
            // Отменённая, но ещё не остановившаяся загрузка не сбивает место новой.
            if (at != null && taskId == id) cursor = at
            val file = trackFile
            if (file != null) {
                fraction = if (file.size > 0) file.filledCount.toDouble() / file.size else 1.0
                if (fraction >= 1 || fraction - reported >= 0.01) {
                    reported = fraction
                    due = true
                }
            }
        }
        if (due) emit(Event.Progress(fraction))
        emit(Event.Data)
    }

    private fun emit(event: Event) {
        val handlers = synchronized(lock) { observers.values.toList() }
        handlers.forEach { it(event) }
    }

    /**
     * Подкачка для кеша: качает с начала, сообщает о доле и окончании. Возвращает, когда трек сохранён или не вышло.
     * Отмена корутины — [CancellationException]; загрузку останавливает [TrackFetches.release].
     */
    suspend fun prefetch(progress: (Double) -> Unit): Boolean {
        if (isStored) return true
        val done = CompletableDeferred<Boolean>()
        val id = observe { event ->
            when (event) {
                is Event.Progress -> progress(event.fraction)
                Event.Stored -> done.complete(true)
                is Event.Failed -> done.complete(false)
                Event.Data -> {}
            }
        }
        try {
            if (isStored) done.complete(true) else need(0)
            return done.await()
        } finally {
            unobserve(id)
        }
    }

    companion object {
        const val FIRST_CHUNK = 256 shl 10
        const val CHUNK = 4 shl 20
        val retryDelays = listOf(500.milliseconds, 1.seconds, 2.seconds)
        /** Место чуть впереди уже записанного считается «по пути» у идущей загрузки — её не перезапускаем. */
        const val AHEAD_WINDOW = 1 shl 20
        /** Сколько байт копить перед записью: меньше системных вызовов, а звук всё равно начинается быстро. */
        const val WRITE_BATCH = 128 shl 10
        /** Первая запись после запроса — раньше: плееру для старта нужна примерно секунда звука. */
        const val FIRST_WRITE = 32 shl 10
    }
}

/**
 * Идущие загрузки треков по файлу кеша. Плеер и подкачка, запросившие один трек, получают одну загрузку;
 * когда она больше никому не нужна, недокачанное удаляется.
 */
class TrackFetches(
    /** Временные файлы загрузок без кеша; на Android `java.io.tmpdir` — кеш приложения. */
    private val tempDir: File = File(System.getProperty("java.io.tmpdir") ?: "."),
) {
    private class Entry(val fetch: TrackFetch, var users: Int)

    private val lock = Any()
    private val entries = HashMap<String, Entry>()

    /** Загрузка трека; каждый [acquire] закрывается своим [release]. */
    fun acquire(origin: TrackOrigin, slot: CacheSlot?, transport: RangeTransport = OkHttpRangeTransport.shared): TrackFetch =
        synchronized(lock) {
            // Без файла кеша делить нечего: у каждого своя загрузка во временный файл.
            val key = slot?.url?.path ?: UUID.randomUUID().toString()
            val entry = entries[key]
            if (entry != null) {
                entry.users++
                return entry.fetch
            }
            val fetch = TrackFetch(origin, slot, transport, tempDir)
            entries[key] = Entry(fetch, 1)
            fetch
        }

    fun release(fetch: TrackFetch) {
        synchronized(lock) {
            val (key, entry) = entries.entries.firstOrNull { it.value.fetch === fetch } ?: return
            if (--entry.users > 0) return
            entries.remove(key)
            // Под блокировкой реестра: новая загрузка того же трека не начнёт, пока старая не убрала свой файл.
            fetch.cancel()
        }
    }

    /** Сколько загрузок сейчас открыто (для тестов). */
    internal val count: Int get() = synchronized(lock) { entries.size }

    companion object {
        val shared = TrackFetches()
    }
}
