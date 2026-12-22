package app.poisq.android

import android.content.SharedPreferences
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import app.poisq.core.PoisqHttp
import app.poisq.core.Song
import app.poisq.core.StreamQuality
import app.poisq.core.SubsonicClient
import app.poisq.playback.CacheSlot
import app.poisq.playback.TrackFetches
import app.poisq.playback.TrackOrigin
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.File
import java.security.MessageDigest
import java.time.Duration
import java.util.UUID
import kotlin.coroutines.cancellation.CancellationException

/**
 * Кеш прослушивания: текущий и ближайшие треки докачиваются в файлы, чтобы повтор, перемотка и обрыв сети не мешали.
 * Хранится в кеше приложения (система может очистить сама), общий размер ограничен: старейшие файлы удаляются первыми.
 * Только с главного потока.
 */
class CacheManager(private val defaults: SharedPreferences, private val scope: CoroutineScope) {
    var sizeBytes by mutableLongStateOf(0)
        private set
    private val inflight = mutableSetOf<String>()

    /** Доля скачанного у файлов, которые качаются сейчас (ключ — путь файла кеша); для полосы загрузки в плеере. */
    var progress by mutableStateOf<Map<String, Double>>(emptyMap())
        private set

    /**
     * Ответы «файл готов / файла нет» по пути: полоса плеера спрашивает каждую секунду, диск трогаем один раз.
     * Сбрасывается при записи и очистке кеша.
     */
    private var presence: Map<String, Boolean> = emptyMap()
    private val root = File(AppFiles.cacheDir, "StreamCache").apply { mkdirs() }
    private val http = PoisqHttp.client.newBuilder().callTimeout(Duration.ZERO).readTimeout(Duration.ofSeconds(30)).build()

    private var limitState by mutableStateOf(defaults.getInt(LIMIT_KEY, 1024))

    /** Предел размера в мегабайтах (по умолчанию 1 ГБ). */
    var limitMB: Int
        get() = limitState
        set(value) { limitState = value; defaults.edit { putInt(LIMIT_KEY, value) }; trim() }

    init {
        // Недокачанное, оставшееся после остановки процесса: сейчас его никто не пишет.
        scope.launch(Dispatchers.IO) {
            val old = System.currentTimeMillis() - 3_600_000
            root.walkTopDown().filter { it.isFile && it.extension in PARTIAL && it.lastModified() < old }.toList().forEach { it.delete() }
        }
        refreshSize()
    }

    /** Файлы разного качества лежат отдельно: смена качества не подсовывает старые версии. */
    private fun file(songId: String, suffix: String?, serverId: UUID, quality: StreamQuality): File =
        File(File(root, serverId.toString()), "${safeId(songId)}-${quality.tag}.${safeExtension(quality.fileExtension ?: suffix)}")

    private fun file(song: Song, serverId: UUID, quality: StreamQuality) = file(song.id, song.suffix, serverId, quality)

    /** Файл из кеша, если он целиком скачан. Обращение освежает «возраст» файла, чтобы он не уходил в очистку первым. */
    fun file(song: Song, serverId: UUID, quality: StreamQuality, touch: Boolean = true): File? {
        val file = file(song, serverId, quality)
        if (!file.exists()) return null
        if (touch) file.setLastModified(System.currentTimeMillis())
        return file
    }

    fun url(song: Song, serverId: UUID, quality: StreamQuality): String? =
        file(song, serverId, quality, touch = true)?.let { Uri.fromFile(it).toString() }

    /** Файл кеша исходного качества для трека, который плеер качает сам общей загрузкой. */
    fun slot(songId: String, suffix: String?, serverId: UUID, store: Boolean) =
        CacheSlot(file(songId, suffix, serverId, StreamQuality.Original), store)

    /** Плеер сохранил трек в кеш сам. */
    fun didStore() {
        presence = emptyMap()
        trim()
    }

    /** Сколько трека уже лежит в кеше: 1 — файл готов, null — не качается и не скачан. Не трогает «возраст» файла. */
    fun fraction(song: Song, serverId: UUID, quality: StreamQuality): Double? {
        val file = file(song, serverId, quality)
        val path = file.path
        progress[path]?.let { return it }
        val exists = presence[path] ?: file.exists().also { presence = presence + (path to it) }
        return if (exists) 1.0 else null
    }

    /** Обновляет долю скачанного не чаще, чем на 2 %: плееру хватает, а лишних перерисовок нет. */
    private fun report(key: String, value: Double) {
        if (key !in inflight) return
        val old = progress[key]
        if (old != null && value < 1 && value - old < 0.02) return
        progress = progress + (key to value.coerceIn(0.0, 1.0))
    }

    /** Отчёт о доле из потока загрузки. */
    private fun reporter(key: String): (Double) -> Unit = { value -> scope.launch { report(key, value) } }

    /**
     * Очередь подкачки: качается один файл за раз, чтобы не отнимать канал у играющего потока
     * и не держать радио под несколькими загрузками сразу. Новый список заменяет ещё не начатые файлы.
     */
    private class PrefetchJob(val key: String, val run: suspend () -> Unit)
    private var queued: List<PrefetchJob> = emptyList()
    private var runningKey: String? = null
    private var runningTask: Job? = null

    /**
     * Подкачивает треки в кеш по порядку (уже скачанные пропускаются).
     * Исходное качество (и всегда у защищённого профиля) качается общей загрузкой `TrackFetches`: если пользователь
     * перейдёт к треку, пока он подкачивается, плеер продолжит ту же загрузку, а не начнёт вторую.
     * Ставший ненужным трек перестаёт качаться (если его не играет плеер), недокачанное удаляется.
     */
    fun prefetch(songs: List<Song>, client: SubsonicClient, serverId: UUID, quality: StreamQuality, isDownloaded: (Song) -> Boolean) {
        queued = songs.mapNotNull { song ->
            if (isDownloaded(song)) return@mapNotNull null
            val dest = file(song, serverId, quality)
            val key = dest.path
            if (key in inflight || dest.exists()) return@mapNotNull null
            val origin = runCatching {
                when {
                    client.channel != null -> TrackOrigin.Secure(client.streamUrl(song), client)
                    quality == StreamQuality.Original -> TrackOrigin.Http(client.streamUrl(song), client.headers)
                    else -> null
                }
            }.getOrElse { return@mapNotNull null }
            if (origin == null) return@mapNotNull downloadJob(song, client, quality, dest)
            PrefetchJob(key) {
                val fetch = TrackFetches.shared.acquire(origin, CacheSlot(dest, store = true))
                try {
                    if (fetch.prefetch(reporter(key))) trim()
                } finally {
                    TrackFetches.shared.release(fetch)
                }
            }
        }
        // Идущая подкачка трека, которого больше нет в списке, останавливается.
        val current = runningKey
        if (current != null && songs.none { file(it, serverId, quality).path == current }) runningTask?.cancel()
        pump()
    }

    /** Останавливает подкачку. Трек, который уже играет плеер, продолжает качаться: загрузка у них общая. */
    fun stopPrefetch() {
        queued = emptyList()
        runningTask?.cancel()
    }

    /** Перекодированный трек: размер заранее неизвестен, поэтому качается целиком отдельной загрузкой. */
    private fun downloadJob(song: Song, client: SubsonicClient, quality: StreamQuality, dest: File): PrefetchJob? {
        val remote = runCatching { client.request(client.fileUrl(song, quality).toHttpUrl()) }.getOrNull() ?: return null
        val report = reporter(dest.path)
        return PrefetchJob(dest.path) {
            val partial = File(dest.path + ".partial")
            val saved = withContext(Dispatchers.IO) {
                val call = http.newCall(remote)
                try {
                    partial.parentFile?.mkdirs()
                    call.execute().use { response ->
                        val type = response.header("Content-Type").orEmpty().lowercase()
                        if (response.code != 200 || listOf("json", "xml", "html").any { it in type }) return@withContext false
                        val total = response.body.contentLength()
                        partial.outputStream().use { out ->
                            val buffer = ByteArray(64 shl 10)
                            val input = response.body.byteStream()
                            var done = 0L
                            while (true) {
                                ensureActive()
                                val n = input.read(buffer)
                                if (n < 0) break
                                out.write(buffer, 0, n)
                                done += n
                                if (total > 0) report(done.toDouble() / total)
                            }
                        }
                    }
                    ensureActive()
                    partial.renameTo(dest)                       // наполовину записанный файл никогда не выглядит готовым
                } finally {
                    partial.delete()
                }
            }
            if (saved) trim()
        }
    }

    private fun pump() {
        if (runningKey != null) return
        val job = queued.firstOrNull() ?: return
        queued = queued.drop(1)
        runningKey = job.key
        inflight += job.key
        progress = progress + (job.key to 0.0)
        runningTask = scope.launch {
            try {
                job.run()
            } catch (e: CancellationException) {
                // Трек больше не нужен.
            } catch (_: Exception) {
                // Подкачка — необязательная помощь: не вышло, плеер прочитает трек сам.
            } finally {
                inflight -= job.key
                presence = presence - job.key                    // файл мог появиться — следующий запрос проверит диск
                progress = progress - job.key
                runningKey = null
                runningTask = null
            }
        }.also { it.invokeOnCompletion { scope.launch { pump() } } }
    }

    fun clear(serverId: UUID? = null) {
        presence = emptyMap()
        val target = serverId?.let { File(root, it.toString()) } ?: root
        scope.launch {
            withContext(Dispatchers.IO) {
                target.deleteRecursively()
                root.mkdirs()
            }
            presence = emptyMap()
            refreshSize()
        }
    }

    /** Удаляет самые давние файлы, пока кеш не уложится в предел. */
    fun trim() {
        val limit = limitMB * 1_048_576L
        scope.launch {
            sizeBytes = withContext(Dispatchers.IO) {
                val files = allFiles()
                var total = files.sumOf { it.length() }
                for (file in files.map { it to it.lastModified() }.sortedBy { it.second }.map { it.first }) {
                    if (total <= limit) break
                    val size = file.length()
                    if (file.delete()) total -= size
                }
                total
            }
            presence = emptyMap()
        }
    }

    fun refreshSize() {
        scope.launch { sizeBytes = withContext(Dispatchers.IO) { allFiles().sumOf { it.length() } } }
    }

    /** Без недокачанных: их пишут прямо сейчас. */
    private fun allFiles(): List<File> = root.walkTopDown().filter { it.isFile && it.extension !in PARTIAL }.toList()

    companion object {
        private const val LIMIT_KEY = "cacheLimitMB"
        private val PARTIAL = listOf("play", "partial")

        /** Имя файла из id сервера: только безопасные символы; у изменённых и длинных — с хешем, чтобы не совпали разные песни. */
        fun safeId(raw: String): String {
            val clean = raw.map { if (it.isAsciiAlphanumeric || it == '_' || it == '-') it else '_' }.joinToString("")
            if (clean == raw && clean.isNotEmpty() && clean.length <= 80) return clean
            val digest = MessageDigest.getInstance("SHA-256").digest(raw.toByteArray()).copyOf(8).toHexString()
            return "${clean.take(40)}_$digest"
        }

        fun safeExtension(raw: String?): String = raw.orEmpty().filter { it.isAsciiAlphanumeric }.take(8).ifEmpty { "audio" }

        private val Char.isAsciiAlphanumeric get() = this in 'a'..'z' || this in 'A'..'Z' || this in '0'..'9'
    }
}
