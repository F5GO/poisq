package app.poisq.android

import android.content.Context
import android.util.AtomicFile
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import app.poisq.core.Song
import app.poisq.core.SubsonicClient
import app.poisq.core.SubsonicException
import app.poisq.playback.PlayHistoryLog
import app.poisq.playback.PlayerSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.io.File
import java.io.IOException
import java.time.Instant
import java.util.UUID

/** Файлы приложения: сессия плеера и очередь неотправленных прослушиваний. */
object AppFiles {
    val json = Json { ignoreUnknownKeys = true; explicitNulls = false }
    lateinit var dir: File
        private set
    lateinit var cacheDir: File
        private set

    fun init(context: Context) {
        dir = context.filesDir
        cacheDir = context.cacheDir
    }

    fun session(serverId: UUID) = File(dir, "session-$serverId.json")
    val scrobbles get() = File(dir, "scrobbles.json")
    fun history(serverId: UUID) = File(dir, "history-$serverId.json")

    inline fun <reified T> read(file: File): T? = runCatching { json.decodeFromString<T>(file.readText()) }.getOrNull()

    /** Запись целиком или никак: прерванная не портит прежний файл. */
    inline fun <reified T> write(file: File, value: T) = writeText(file, json.encodeToString(value))

    fun writeText(file: File, text: String) {
        val atomic = AtomicFile(file)
        try {
            val out = atomic.startWrite()
            try {
                out.write(text.toByteArray())
                atomic.finishWrite(out)
            } catch (e: IOException) {
                atomic.failWrite(out)
            }
        } catch (_: IOException) {
            // Нет места: сохраним в следующий раз.
        }
    }
}

/** История прослушиваний текущего сервера на устройстве — для «Недавних треков» и «Давно не слушал». */
class PlayHistoryStore {
    var log by mutableStateOf(PlayHistoryLog())
        private set
    private var serverId: UUID? = null

    fun load(serverId: UUID) {
        this.serverId = serverId
        log = AppFiles.read<PlayHistoryLog>(AppFiles.history(serverId)) ?: PlayHistoryLog()
    }

    fun record(song: Song, at: Instant, serverId: UUID) {
        if (serverId != this.serverId) return                    // трек дослушан уже после смены сервера
        log = log.record(song, at)
        // Раз в трек и максимум 500 записей — пишем сразу, без фоновых задач, чтобы записи не обгоняли друг друга.
        AppFiles.write(AppFiles.history(serverId), log)
    }

    companion object {
        fun delete(serverId: UUID) { AppFiles.history(serverId).delete() }
    }
}

/** Сессия плеера на устройстве: что играло, на каком месте, режимы shuffle и повтора. */
object SessionStore {
    fun save(snapshot: PlayerSnapshot, serverId: UUID) = AppFiles.write(AppFiles.session(serverId), snapshot)
    fun load(serverId: UUID): PlayerSnapshot? = AppFiles.read(AppFiles.session(serverId))
    fun delete(serverId: UUID) { AppFiles.session(serverId).delete() }
}

/**
 * Очередь прослушиваний, которые ещё не дошли до сервера (например, песни, прослушанные офлайн).
 * Отправка идёт по порядку, с исходным временем начала трека.
 */
class ScrobbleQueue {
    @Serializable
    data class Item(@Serializable(UuidSerializer::class) val serverId: UUID, val songId: String, val time: Long)

    private var items: List<Item> = AppFiles.read<List<Item>>(AppFiles.scrobbles).orEmpty()
    private var flushing = false

    fun add(serverId: UUID, songId: String, time: Instant) {
        items = (items + Item(serverId, songId, time.toEpochMilli())).takeLast(LIMIT)
        save()
    }

    fun removeAll(serverId: UUID) {
        items = items.filter { it.serverId != serverId }
        save()
    }

    /** Отправляет накопленное. Обрыв связи — останавливаемся и пробуем позже; отказ сервера на конкретную песню — пропускаем её. */
    suspend fun flush(client: SubsonicClient, serverId: UUID) {
        if (flushing) return
        flushing = true
        try {
            while (true) {
                val item = items.firstOrNull { it.serverId == serverId } ?: return
                try {
                    client.scrobble(item.songId, Instant.ofEpochMilli(item.time), submission = true)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // Песни нет, сервер не умеет или не понял — повторять бессмысленно.
                    val pointless = e is SubsonicException.Server && e.code != 40 && e.code != 41 ||
                        e is SubsonicException.Http && (e.status == 400 || e.status == 404)
                    if (!pointless) return                       // сеть, защищённый канал, вход — попробуем позже, прослушивание не теряем
                }
                items = items - item
                save()
            }
        } finally {
            flushing = false
        }
    }

    private fun save() = AppFiles.write(AppFiles.scrobbles, items)

    private companion object {
        /** Сервер молчит месяцами — файл не растёт без конца. */
        const val LIMIT = 2000
    }
}
