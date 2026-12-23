package app.poisq.android

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Log
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.media3.common.util.NotificationUtil
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.exoplayer.offline.DefaultDownloadIndex
import androidx.media3.exoplayer.offline.Download
import androidx.media3.exoplayer.offline.DownloadNotificationHelper
import androidx.media3.exoplayer.offline.DownloadRequest
import androidx.media3.exoplayer.offline.DownloadService
import androidx.media3.exoplayer.offline.Downloader
import androidx.media3.exoplayer.scheduler.Requirements
import androidx.media3.exoplayer.scheduler.Scheduler
import app.poisq.core.PoisqHttp
import app.poisq.core.SecureBlob
import app.poisq.core.SecureBlobException
import app.poisq.core.SecureChannelException
import app.poisq.core.Song
import app.poisq.core.StreamQuality
import app.poisq.core.SubsonicClient
import app.poisq.core.SubsonicException
import app.poisq.core.downloadTicket
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import okhttp3.Call
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.Request
import java.io.File
import java.io.IOException
import java.time.Duration
import java.util.UUID
import java.util.concurrent.CancellationException
import androidx.media3.exoplayer.offline.DownloadManager as MediaDownloadManager

@Serializable
data class DownloadedTrack(
    val song: Song,
    @Serializable(UuidSerializer::class) val serverId: UUID,
    /** Путь относительно папки загрузок. */
    val relativePath: String,
    val bytes: Long,
    /** Качество, в котором трек скачан (кбит/с; 0 — оригинал). */
    val qualityKbps: Int = 0,
) {
    val id: String get() = key(serverId, song.id)

    companion object {
        fun key(server: UUID, songId: String) = "$server|$songId"
    }
}

/**
 * Загрузки на устройство. Скачиванием управляет система загрузок Media3 ([TrackDownloadService]): очередь, повтор,
 * условия сети и работа при свёрнутом приложении; сам файл пишет [TrackDownloader]. Только с главного потока.
 */
@OptIn(UnstableApi::class)
class DownloadManager(
    private val context: Context,
    private val scope: CoroutineScope,
    /** Клиент профиля: подпись и ключи в очереди загрузок не хранятся, ссылка строится перед скачиванием. */
    private val clientFor: suspend (UUID) -> SubsonicClient?,
) {
    var tracks by mutableStateOf<Map<String, DownloadedTrack>>(emptyMap())
        private set

    /** Прогресс активных загрузок 0…1 по ключу трека. */
    var active by mutableStateOf<Map<String, Double>>(emptyMap())
        private set

    /** Ключи загрузок, которые закончились ошибкой: показываем «повторить». */
    var failedKeys by mutableStateOf<Set<String>>(emptySet())
        private set

    /** Разрешить скачивание по мобильной сети. Иначе загрузка ждёт Wi-Fi. */
    var allowsCellular = false
        set(value) {
            field = value
            media.requirements = Requirements(if (value) Requirements.NETWORK else Requirements.NETWORK_UNMETERED)
        }

    /** Предел занятого места под загрузки, в байтах; null — без ограничений. */
    var limitBytes: Long? = null

    private val root = File(AppFiles.dir, "Downloads").apply { mkdirs() }
    private val indexFile = File(AppFiles.dir, "downloads-index.json")

    /** Метаданные загружаемых треков; те же данные лежат в очереди системы загрузок и переживают перезапуск. */
    private val pending = HashMap<String, Pending>()

    /** Скачанное с начала текущей пачки: о ней одно уведомление, когда всё закончится. */
    private var completed: List<Song> = emptyList()

    @Serializable
    internal data class Pending(val song: Song, val qualityKbps: Int, @Serializable(UuidSerializer::class) val serverId: UUID) {
        val quality: StreamQuality get() = StreamQuality.fromRaw(qualityKbps) ?: StreamQuality.Original
        val key: String get() = DownloadedTrack.key(serverId, song.id)
    }

    internal val media = MediaDownloadManager(context, DefaultDownloadIndex(StandaloneDatabaseProvider(context))) { request ->
        TrackDownloader(request)
    }.apply { requirements = Requirements(Requirements.NETWORK_UNMETERED) }

    init {
        tracks = AppFiles.read<List<DownloadedTrack>>(indexFile).orEmpty().associateBy { it.id }
        media.addListener(object : MediaDownloadManager.Listener {
            override fun onInitialized(manager: MediaDownloadManager) {
                // Загрузки, пережившие перезапуск приложения, снова показываем как активные.
                for (d in manager.currentDownloads) {
                    val item = pending(d.request) ?: continue
                    pending[item.key] = item
                    if (item.key !in active) active = active + (item.key to 0.0)
                }
                resume()
            }

            override fun onDownloadChanged(manager: MediaDownloadManager, download: Download, finalException: Exception?) {
                val key = download.request.id
                when (download.state) {
                    Download.STATE_COMPLETED -> {
                        val item = pending[key] ?: pending(download.request)
                        // Загрузку могли отменить, пока она заканчивалась.
                        if (item != null && key in active) finished(item)
                        manager.removeDownload(key)                  // файл уже наш: из очереди запись не нужна
                    }
                    Download.STATE_FAILED -> {
                        Log.w("poisq", "download failed: ${finalException?.javaClass?.simpleName}")
                        if (key in active) failed(key)
                        manager.removeDownload(key)
                    }
                    else -> {}
                }
            }
        })
        media.resumeDownloads()
    }

    /** Продолжает оставшееся в очереди. Из фона система сервис запустить не даст — тогда продолжим, когда приложение откроют. */
    fun resume() {
        if (media.isInitialized && media.currentDownloads.isNotEmpty()) {
            runCatching { DownloadService.start(context, TrackDownloadService::class.java) }
        }
    }

    // Запросы состояния

    fun localUrl(song: Song, serverId: UUID): String? {
        val t = tracks[DownloadedTrack.key(serverId, song.id)] ?: return null
        return File(root, t.relativePath).takeIf { it.exists() }?.let { Uri.fromFile(it).toString() }
    }

    fun hasFailed(song: Song, serverId: UUID): Boolean = DownloadedTrack.key(serverId, song.id) in failedKeys

    /** Идущие сейчас загрузки с прогрессом (для списка в «Загружено»). */
    fun activeDownloads(serverId: UUID): List<Pair<Song, Double>> = active.mapNotNull { (key, p) ->
        pending[key]?.takeIf { it.serverId == serverId }?.let { it.song to p }
    }.sortedBy { it.first.title }

    /** В каком качестве скачан трек. */
    fun quality(song: Song, serverId: UUID): StreamQuality =
        tracks[DownloadedTrack.key(serverId, song.id)]?.let { StreamQuality.fromRaw(it.qualityKbps) } ?: StreamQuality.Original

    fun isDownloaded(song: Song, serverId: UUID): Boolean = DownloadedTrack.key(serverId, song.id) in tracks
    fun progress(song: Song, serverId: UUID): Double? = active[DownloadedTrack.key(serverId, song.id)]

    fun songs(serverId: UUID): List<Song> =
        tracks.values.filter { it.serverId == serverId }.map { it.song }.sortedWith(compareBy({ it.album.orEmpty() }, { it.track ?: 0 }))

    fun totalBytes(serverId: UUID? = null): Long = tracks.values.filter { serverId == null || it.serverId == serverId }.sumOf { it.bytes }

    // Действия

    /**
     * Ставит треки в очередь. Возвращает, сколько треков не поместилось в лимит и осталось нескачанными.
     * [cached] — готовый файл кеша прослушивания в этом качестве: такой трек не качается заново.
     */
    fun download(songs: List<Song>, client: SubsonicClient, serverId: UUID, quality: StreamQuality, cached: (Song, StreamQuality) -> File?): Int {
        // Защищённый профиль отдаёт только исходный файл (по билету; CDN видит шифротекст).
        val quality = if (client.channel != null) StreamQuality.Original else quality
        // Занято = уже скачанное + то, что скачивается сейчас (по размеру из метаданных сервера).
        var used = totalBytes() + active.keys.sumOf { key -> pending[key]?.let { estimatedSize(it.song, it.quality) } ?: 0L }
        var skipped = 0
        if (active.isEmpty()) completed = emptyList()
        for (song in songs) {
            val item = Pending(song, quality.raw, serverId)
            if (item.key in tracks || item.key in active) continue
            val size = estimatedSize(song, quality)
            val limit = limitBytes
            if (limit != null && used + size > limit) { skipped += 1; continue }
            used += size
            failedKeys = failedKeys - item.key
            pending[item.key] = item
            active = active + (item.key to 0.0)
            val file = cached(song, quality)
            if (file != null) scope.launch { if (!copyFromCache(item, file)) enqueue(item) } else enqueue(item)
        }
        return skipped
    }

    private fun enqueue(item: Pending) {
        if (item.key !in active) return                           // загрузку успели отменить
        val request = DownloadRequest.Builder(item.key, Uri.parse("poisq-download:"))
            .setData(AppFiles.json.encodeToString(item).toByteArray()).build()
        try {
            DownloadService.sendAddDownload(context, TrackDownloadService::class.java, request, false)
        } catch (_: IllegalStateException) {
            media.addDownload(request)                             // приложение не на экране: качаем, пока жив процесс
        }
    }

    fun remove(songs: List<Song>, serverId: UUID) = remove(songs.map { DownloadedTrack.key(serverId, it.id) })

    /** Удаляет все загрузки (всего приложения или одного сервера) и отменяет активные. */
    fun removeAll(serverId: UUID? = null) {
        val prefix = serverId?.let { "$it|" }.orEmpty()
        remove((tracks.keys + active.keys).filter { it.startsWith(prefix) })
        failedKeys = failedKeys.filterNot { it.startsWith(prefix) }.toSet()
        val folder = serverId?.let { File(root, it.toString()) } ?: return
        scope.launch(Dispatchers.IO) { folder.deleteRecursively() }
    }

    private fun remove(keys: Collection<String>) {
        val files = keys.mapNotNull { tracks[it] }.map { File(root, it.relativePath) }
        for (key in keys) if (key in active) {
            media.removeDownload(key)
            pending.remove(key)
        }
        tracks = tracks - keys.toSet()
        active = active - keys.toSet()
        scope.launch(Dispatchers.IO) { files.forEach { it.delete() } }
        saveIndex()
    }

    // Хранение

    private fun saveIndex() = AppFiles.write(indexFile, tracks.values.toList())

    private fun finished(item: Pending) {
        val (path, file) = destination(item)
        tracks = tracks + (item.key to DownloadedTrack(item.song, item.serverId, path, file.length(), item.quality.raw))
        active = active - item.key
        pending.remove(item.key)
        saveIndex()
        completed = completed + item.song
        notifyCompleted()
    }

    /**
     * «Загрузка завершена» — когда вся пачка скачана. Трек из кеша готов мгновенно и мимо сервиса, поэтому ход загрузки
     * в шторке увидеть не успеть. Без разрешения система уведомление не покажет: после ответа пользователя зовём ещё раз.
     */
    fun notifyCompleted() {
        if (active.isEmpty() && completed.isNotEmpty()) TrackDownloadService.showCompleted(context, completed)
    }

    private fun failed(key: String) {
        active = active - key
        pending.remove(key)
        failedKeys = failedKeys + key
        notifyCompleted()
    }

    /** Куда кладётся загруженный трек: путь относительно папки загрузок и полный адрес. */
    private fun destination(item: Pending): Pair<String, File> {
        val ext = CacheManager.safeExtension(item.quality.fileExtension ?: item.song.suffix)
        val path = "${item.serverId}/${CacheManager.safeId(item.song.id)}.$ext"
        return path to File(root, path)
    }

    /** Трек уже целиком в кеше прослушивания в нужном качестве — копируем его вместо повторной загрузки из сети. */
    private suspend fun copyFromCache(item: Pending, cached: File): Boolean {
        val dest = destination(item).second
        val ok = withContext(Dispatchers.IO) {
            val partial = File(dest.path + ".partial")
            runCatching {
                dest.parentFile?.mkdirs()
                cached.copyTo(partial, overwrite = true)
                check(partial.renameTo(dest))
            }.onFailure { partial.delete() }.isSuccess
        }
        if (!ok) return false
        if (item.key in active) finished(item) else withContext(Dispatchers.IO) { dest.delete() }
        return true
    }

    private fun pending(request: DownloadRequest): Pending? =
        runCatching { AppFiles.json.decodeFromString<Pending>(String(request.data)) }.getOrNull()

    /** Скачивает один трек. Методы вызывает система загрузок в своём потоке; [cancel] — из другого. */
    private inner class TrackDownloader(private val request: DownloadRequest) : Downloader {
        @Volatile private var canceled = false
        @Volatile private var call: Call? = null
        private val job = Job()

        override fun download(progressListener: Downloader.ProgressListener?) {
            val item = pending(request) ?: throw IOException("bad request")
            val dest = destination(item).second
            val partial = File(dest.path + ".partial")
            val cipher = File(dest.path + ".cipher")
            dest.parentFile?.mkdirs()
            val report = { done: Long, total: Long ->
                progressListener?.onProgress(total, done, if (total > 0) done * 100f / total else 0f)
                if (total > 0) scope.launch { if (item.key in active) active = active + (item.key to (done.toDouble() / total).coerceIn(0.0, 1.0)) }
            }
            try {
                runBlocking(job + Dispatchers.IO) {
                    val client = clientFor(item.serverId) ?: throw IOException("no server")
                    val channel = client.channel
                    if (channel != null) {
                        val ticket = channel.downloadTicket(item.song.id)
                        val size = SecureBlob.cipherSize(ticket.size, ticket.chunkSize)
                        fetch(direct.newCall(Request.Builder().url(ticket.url).build()), cipher, size, report)
                        // Расшифровываем один раз здесь; дальше трек хранится под шифрованием файлов Android.
                        SecureBlob.decrypt(cipher, partial, ticket.key, ticket.size, ticket.chunkSize)
                    } else {
                        fetch(following.newCall(client.request(client.fileUrl(item.song, item.quality).toHttpUrl())), partial, null, report)
                    }
                }
                if (canceled || !partial.renameTo(dest)) throw IOException("not saved")
            } catch (e: CancellationException) {
                if (!canceled) throw IOException(e)
            } catch (e: IOException) {
                if (!canceled) throw e                             // система загрузок повторит с паузой
            } catch (e: Exception) {
                if (canceled) return
                // Временные отказы повторяются, остальные заканчивают загрузку сразу.
                val retry = e is SecureChannelException.ServerUnavailable || e is SecureChannelException.RateLimited ||
                    e is SecureChannelException.Http || e is SecureBlobException.Io || e is SubsonicException.Http && e.status >= 500
                throw if (retry) IOException(e) else RuntimeException(e)
            } finally {
                partial.delete()
                cipher.delete()
            }
        }

        /** [expected] — точный размер ответа (у зашифрованного файла известен заранее): лишнее не пишем. */
        private fun fetch(call: Call, to: File, expected: Long?, report: (Long, Long) -> Unit) {
            this.call = call
            if (canceled) return
            call.execute().use { response ->
                val type = response.header("Content-Type").orEmpty().lowercase()
                // Ошибка Subsonic приходит телом JSON/XML с кодом 200 — это не звук.
                if (response.code != 200) throw SubsonicException.Http(response.code)
                if (listOf("json", "xml", "html").any { it in type }) throw SubsonicException.Decoding()
                val total = expected ?: response.body.contentLength()
                val buffer = ByteArray(64 shl 10)
                var done = 0L
                var reported = 0L
                to.outputStream().use { out ->
                    val input = response.body.byteStream()
                    while (true) {
                        val n = input.read(buffer)
                        if (n < 0) break
                        done += n
                        if (expected != null && done > expected) throw SubsonicException.Decoding()
                        out.write(buffer, 0, n)
                        if (done - reported >= maxOf(total / 50, 256L shl 10)) { reported = done; report(done, total) }
                    }
                }
                if (done == 0L) throw SubsonicException.Decoding()
            }
        }

        override fun cancel() {
            canceled = true
            job.cancel()
            call?.cancel()
        }

        /** Файлами управляет [DownloadManager]: система удаляет запись и после успешной загрузки. */
        override fun remove() {}
    }

    companion object {
        /** Размер будущего файла: для оригинала — из метаданных, для перекодированного — по битрейту и длительности. */
        fun estimatedSize(song: Song, quality: StreamQuality): Long {
            val rate = quality.maxBitRate
            val duration = song.duration
            return if (rate == null || duration == null) song.size ?: 0 else duration.toLong() * rate * 125       // кбит/с → байт/с = ×125
        }

        private val following = PoisqHttp.client.newBuilder().callTimeout(Duration.ZERO).readTimeout(Duration.ofSeconds(60)).build()

        /** Перенаправления у загрузок защищённого профиля не выполняются: билет действует только на адресе Studio. */
        private val direct = following.newBuilder().followRedirects(false).followSslRedirects(false).build()
    }
}

/** Держит загрузки, когда приложение свёрнуто, и показывает их ход в шторке (на iOS — фоновая URLSession). */
@OptIn(UnstableApi::class)
class TrackDownloadService : DownloadService(NOTIFICATION_ID, DEFAULT_FOREGROUND_NOTIFICATION_UPDATE_INTERVAL, CHANNEL, R.string.downloads, 0) {
    override fun getDownloadManager(): MediaDownloadManager = AppModel.shared.downloads.media

    /** Без планировщика: из фона Android 12+ такой сервис не запускает, остаток качается при следующем открытии. */
    override fun getScheduler(): Scheduler? = null

    override fun getForegroundNotification(downloads: MutableList<Download>, notMetRequirements: Int): Notification {
        val progress = DownloadNotificationHelper(this, CHANNEL).buildProgressNotification(this, R.drawable.ic_download, open(this), null, downloads, notMetRequirements)
        // Иначе система придерживает уведомление сервиса до 10 секунд, а песня скачивается быстрее.
        return Notification.Builder.recoverBuilder(this, progress).setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE).build()
    }

    companion object {
        private const val NOTIFICATION_ID = 2
        private const val COMPLETED_ID = 3
        private const val CHANNEL = "downloads"

        private fun open(context: Context) = PendingIntent.getActivity(context, 0, Intent(context, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE)

        internal fun showCompleted(context: Context, songs: List<Song>) {
            // Сервис мог ещё ни разу не запускаться, а канал создаёт он.
            NotificationUtil.createNotificationChannel(context, CHANNEL, R.string.downloads, 0, NotificationUtil.IMPORTANCE_LOW)
            val text = songs.singleOrNull()?.title ?: context.resources.getQuantityString(R.plurals.x_songs, songs.size, songs.size)
            context.getSystemService(NotificationManager::class.java).notify(
                COMPLETED_ID,
                Notification.Builder(context, CHANNEL).setSmallIcon(R.drawable.ic_download).setContentTitle(context.getString(R.string.download_complete))
                    .setContentText(text).setContentIntent(open(context)).setAutoCancel(true).build(),
            )
        }
    }
}
