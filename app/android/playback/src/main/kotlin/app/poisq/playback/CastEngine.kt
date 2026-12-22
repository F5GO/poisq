package app.poisq.playback

import app.poisq.core.SubsonicClient
import app.poisq.core.SubsonicException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.yield
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import kotlin.time.Duration
import kotlin.time.Duration.Companion.seconds

sealed class CastException(message: String) : Exception(message) {
    class Skipping : CastException("speaker is skipping through the queue")
}

/**
 * Движок-пульт: звук играет на колонке Music Assistant через прокси poisq (`poisqCast*`), телефон только управляет.
 * Очередью по-прежнему ведает Player: движок получает текущую и следующую песню, как обычный движок для gapless.
 * Песню узнаём по `id` в ссылке на стрим, поэтому Player в этом режиме всегда отдаёт ссылки сервера, а не файлы с устройства.
 * Только с главного потока: [scope] должна работать на нём.
 */
class CastEngine(
    private val client: SubsonicClient,
    val zone: String,
    private val scope: CoroutineScope,
    private val pollInterval: Duration = 1.seconds,
    private val startGrace: Duration = 8.seconds,
    /** Текущее время в миллисекундах (в тестах — виртуальное). */
    private val now: () -> Long = System::currentTimeMillis,
) : PlaybackEngine {
    override var state = EngineState.Idle
        private set
    override var currentUrl: String? = null
        private set

    override var onTrackStarted: ((String) -> Unit)? = null
    override var onStateChanged: ((EngineState) -> Unit)? = null
    override var onError: ((Throwable) -> Unit)? = null

    /** Громкость колонки 0…100 из опроса: сообщаем только изменения, в том числе сделанные не из приложения. */
    var onVolumeChanged: ((Int) -> Unit)? = null
    private var reportedVolume: Int? = null

    /** Зеркало очереди колонки: индексы совпадают с индексами очереди MA. */
    private var items = mutableListOf<String>()
    private var index = -1
    private var basePosition = 0.0
    private var baseTime = now()
    private var chain: Job? = null                      // команды идут строго по очереди: запуск → add → seek
    private var pending = 0                             // пока команды в пути, ответы опроса устарели
    private var poll: Job? = null

    /** Команда запуска вернула ошибку, но MA мог её выполнить (ответ не дождались): до этого момента ждём, что колонка заиграет. */
    private var failedStart: FailedStart? = null
    private class FailedStart(val error: Throwable, val until: Long)

    /** Колонка сама перешла к следующей песне: когда и сколько раз подряд — слишком быстро. */
    private var lastChange: Long? = null
    private var quickChanges = 0

    override val progress: Double
        get() = if (state == EngineState.Playing) basePosition + (now() - baseTime) / 1000.0 else basePosition
    override val duration: Double get() = 0.0          // длину Player берёт из метаданных песни

    // shortcut: громкость колонки — ползунком в окне колонок и плашкой на обложке (AppModel.setCastVolume); эквалайзер, ReplayGain, повтор трека и затухание таймера сна на колонке не работают.
    override var volume = 1f
    override var requestHeaders: Map<String, String> = emptyMap()
    override fun setEqualizer(config: EQConfig) {}
    override fun setReplayGain(db: Float) {}
    override fun setRepeatOne(on: Boolean) {}

    /** Запуск, ещё не отправленный на колонку. Пока он ждёт своей очереди, новые play/enqueue правят его, а не копят команды:
     * Player на каждое «вперёд» запускает песню и заново ставит весь хвост очереди — это одна команда, а не по запросу на песню. */
    private class Start(val urls: MutableList<String>, var seek: Int? = null)
    private var start: Start? = null
    private var adds: MutableList<String>? = null       // так же склеиваем добавления в конец
    private var seekTarget: SeekTarget? = null          // MA сообщает новую позицию только после перезапуска: до тех пор счётчик держим сами
    private class SeekTarget(val position: Double, var until: Long)
    private var expected: Int? = null                   // после запуска MA не сразу сообщает новый индекс: до тех пор опрос устарел

    override fun play(url: String) {
        if (songId(url) == null) {
            onError?.invoke(SubsonicException.InvalidUrl())
            return
        }
        basePosition = 0.0
        baseTime = now()
        seekTarget = null
        failedStart = null
        quickChanges = 0
        lastChange = null
        update(EngineState.Loading)
        adds = null                                     // очередь всё равно заменится
        val queued = start != null
        start = Start(mutableListOf(url))
        if (!queued) send(onFailure = ::startFailed) { sendStart() }
        startPolling()
    }

    override fun enqueue(url: String) {
        if (songId(url) == null) return
        start?.let {
            it.urls.add(url)
            return
        }
        val batch = adds
        if (batch != null) {
            batch.add(url)
            return
        }
        adds = mutableListOf(url)
        send { sendAdds() }
    }

    override fun dequeue(url: String) {
        start?.let {
            val i = it.urls.lastIndexOf(url)
            if (i > 0) it.urls.removeAt(i)
            return                                      // песня из старой очереди, её и так заменит запуск
        }
        adds?.let {
            val i = it.lastIndexOf(url)
            if (i >= 0) {
                it.removeAt(i)
                return
            }
        }
        val i = items.lastIndexOf(url)
        if (i < 0 || i <= index) return
        items.removeAt(i)
        send { client.castControl(zone, "remove", position = i) }
    }

    /** Если новая очередь — хвост той, что уже на колонке (вперёд, назад, переход по очереди), просто переходим к песне:
     * MA не пересобирает очередь и не перечитывает файлы. Иначе заменяем очередь целиком. */
    private suspend fun sendStart() {
        val s = start ?: return
        start = null
        val ids = s.urls.mapNotNull(::songId)
        val k = items.size - ids.size
        index = -1                                      // опрос сообщит о запуске, как о смене трека
        currentUrl = null
        // С места посреди песни — только заменой очереди: переход по индексу сначала заиграл бы с нуля.
        if ((s.seek ?: 0) == 0 && k >= 0 && items.subList(k, items.size).map(::songId) == ids) {
            items = (items.take(k) + s.urls).toMutableList()   // ссылки новые (свежая подпись), песни те же
            expected = k
            client.castControl(zone, "index", position = k)
        } else {
            items = s.urls.toMutableList()
            expected = 0
            client.castPlay(zone, ids, offset = s.seek ?: 0)
        }
    }

    /** Ошибка запуска не значит, что песня плохая: чаще колонка отвечает дольше, чем мы ждём. Сначала смотрим на саму колонку. */
    private fun startFailed(error: Throwable) {
        if (poll == null || start != null) return       // остановили или уже запускают другое
        failedStart = FailedStart(error, now() + startGrace.inWholeMilliseconds)
    }

    /** Колонка не играет: останавливаемся на месте. Зеркалу очереди больше не верим — следующий запуск отправит её целиком. */
    private fun fail(error: Throwable) {
        poll?.cancel()
        poll = null
        basePosition = progress
        baseTime = now()
        forget()
        update(EngineState.Idle)
        onError?.invoke(error)
    }

    private fun forget() {
        items = mutableListOf()
        index = -1
        currentUrl = null
        start = null
        adds = null
        expected = null
        seekTarget = null
        failedStart = null
        quickChanges = 0
    }

    private suspend fun sendAdds() {
        val urls = adds
        adds = null
        if (urls.isNullOrEmpty()) return
        items.addAll(urls)
        client.castControl(zone, "add", ids = urls.mapNotNull(::songId))
    }

    override fun skipToNext() {
        if (index + 1 !in items.indices) return
        send { client.castControl(zone, "next") }
    }

    override fun seek(seconds: Double) {
        basePosition = seconds
        baseTime = now()
        seekTarget = SeekTarget(seconds, now() + SEEK_HOLD_MILLIS)
        quickChanges = 0
        start?.let {
            it.seek = seconds.toInt()
            return
        }
        send(onFailure = { seekTarget = null }) {
            client.castControl(zone, "seek", position = seconds.toInt())
            holdSeek()
        }
    }

    /** Команда может идти дольше, чем держим счётчик: отсчёт — с момента, когда колонка её приняла. */
    private fun holdSeek() {
        seekTarget?.until = now() + SEEK_HOLD_MILLIS
    }

    override fun pause() {
        basePosition = progress
        baseTime = now()
        update(EngineState.Paused)
        send { client.castControl(zone, "pause") }
    }

    override fun resume() {
        baseTime = now()
        update(EngineState.Playing)
        send { client.castControl(zone, "play") }
    }

    override fun stop() {
        poll?.cancel()
        poll = null
        basePosition = 0.0
        forget()
        update(EngineState.Idle)
        send {
            client.castControl(zone, "stop")
            client.castControl(zone, "clear")
        }
    }

    /** Команды выполняются по одной. Ошибка одной не ломает очередь команд. */
    private fun send(onFailure: ((Throwable) -> Unit)? = null, body: suspend () -> Unit) {
        pending++
        val previous = chain
        chain = scope.launch {
            previous?.join()
            // Команда не уходит прямо из вызова (и на Dispatchers.Main.immediate): сначала Player доставит весь хвост очереди.
            yield()
            try {
                body()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onFailure?.invoke(e)
            }
            pending--
            if (pending == 0) refresh()                 // команды отработали — сразу узнаём состояние, не ждём такта опроса
        }
    }

    private fun startPolling() {
        if (poll != null) return
        poll = scope.launch {
            while (isActive) {
                yield()
                refresh()
                delay(pollInterval)
            }
        }
    }

    private suspend fun refresh() {
        if (pending != 0) return
        val status = try {
            client.castStatus(zone)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (pending != 0 || poll == null || !currentCoroutineContext().isActive) return
        status?.let(::apply)
        failedStart?.let { if (now() >= it.until) fail(it.error) }
    }

    /** Состояние колонки → зеркало и события для Player. */
    internal fun apply(s: SubsonicClient.CastStatus) {
        if (s.volume >= 0 && s.volume != reportedVolume) {     // -1 — колонка громкость не сообщает
            reportedVolume = s.volume
            onVolumeChanged?.invoke(s.volume)
        }
        if (failedStart != null) {
            if (s.index != expected || s.state != "playing") return
            failedStart = null                          // команда всё-таки выполнилась
        }
        expected?.let {
            if (s.index != it) return
            expected = null
        }
        val idle = s.state != "playing" && s.state != "paused"
        val target = seekTarget
        val restarting = target != null && now() < target.until &&
            (idle || s.position < target.position - 2 || s.position > progress + 2)
        // Старая позиция до перезапуска — счётчик не откатываем. Молчащая колонка сообщает 0 — место тоже не теряем.
        if (!restarting && !idle) {
            seekTarget = null
            basePosition = s.position
            baseTime = now()
        }
        if (s.index != index && s.index in items.indices) {
            // Песни сменяются сами каждые несколько секунд — колонка не может играть и листает очередь. Не даём листать бесконечно.
            val time = now()
            val last = lastChange
            quickChanges = if (index >= 0 && last != null && time - last < QUICK_CHANGE_MILLIS) quickChanges + 1 else 0
            lastChange = time
            if (quickChanges >= MAX_QUICK_CHANGES) {
                send { client.castControl(zone, "stop") }
                fail(CastException.Skipping())
                return
            }
            basePosition = if (idle) 0.0 else s.position
            baseTime = time
            index = s.index
            val url = items[s.index]
            currentUrl = url
            onTrackStarted?.invoke(url)
        }
        when (s.state) {
            "playing" -> update(EngineState.Playing)
            "paused" -> update(EngineState.Paused)
            else -> if (index >= 0 && !restarting) update(EngineState.Idle)   // очередь доиграла; при перемотке колонка молчит, пока перезапускается
        }
    }

    private fun update(new: EngineState) {
        if (new == state) return
        state = new
        onStateChanged?.invoke(new)
    }

    companion object {
        const val MAX_QUICK_CHANGES = 3
        private const val QUICK_CHANGE_MILLIS = 5_000L
        private const val SEEK_HOLD_MILLIS = 10_000L

        fun songId(url: String): String? {
            // Ссылка защищённого профиля имеет свою схему `poisq-secure://`: разбираем её как обычную.
            val parsed = url.toHttpUrlOrNull() ?: ("https:" + url.substringAfter(':')).toHttpUrlOrNull()
            return parsed?.queryParameter("id")
        }
    }
}
