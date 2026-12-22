package app.poisq.android.widgets

import android.net.Uri
import app.poisq.android.AppFiles
import app.poisq.android.R
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.builtins.ListSerializer
import java.io.File

// Данные виджетов. Виджет рисуется в процессе приложения, но часто раньше, чем поднялись плеер и сеть,
// поэтому показывает только то, что приложение сохранило в прошлый раз.

object PoisqShared {
    const val SCHEME = "poisq"

    val coversDirectory: File get() = File(AppFiles.dir, "widget-covers").apply { mkdirs() }
    fun coverFile(file: String?): File? =
        if (file.isNullOrEmpty() || '/' in file || '\\' in file || file == "." || file == "..") null else File(coversDirectory, file)
}

/** Что сейчас играет (или играло последним). null в хранилище — ничего. */
@Serializable
data class SharedTrack(
    val title: String,
    val artist: String,
    val albumId: String? = null,
    val albumName: String? = null,
    val isPlaying: Boolean,
    val coverFile: String? = null,
)

@Serializable
data class SharedAlbum(val id: String, val name: String, val artist: String? = null, val coverFile: String? = null)

/** JSON-файлы в папке приложения. Уже показанный виджет следит за потоком, новый читает сохранённое. */
object SharedStore {
    private const val TRACK = "nowplaying.json"
    private const val ALBUMS = "recent-albums.json"
    private val albumsSerializer = ListSerializer(SharedAlbum.serializer())
    private val trackFlow by lazy { MutableStateFlow(read(SharedTrack.serializer(), TRACK)) }
    private val albumsFlow by lazy { MutableStateFlow(read(albumsSerializer, ALBUMS).orEmpty()) }

    val track: StateFlow<SharedTrack?> get() = trackFlow
    val recentAlbums: StateFlow<List<SharedAlbum>> get() = albumsFlow

    fun write(track: SharedTrack?) { trackFlow.value = track; write(SharedTrack.serializer(), track, TRACK) }
    fun write(albums: List<SharedAlbum>) { albumsFlow.value = albums; write(albumsSerializer, albums.ifEmpty { null }, ALBUMS) }

    private fun <T> read(serializer: KSerializer<T>, name: String): T? =
        runCatching { AppFiles.json.decodeFromString(serializer, File(AppFiles.dir, name).readText()) }.getOrNull()

    private fun <T> write(serializer: KSerializer<T>, value: T?, name: String) {
        val file = File(AppFiles.dir, name)
        if (value == null) { file.delete(); return }
        val partial = File(AppFiles.dir, "$name.part")
        if (runCatching { partial.writeText(AppFiles.json.encodeToString(serializer, value)) }.isFailure || !partial.renameTo(file)) partial.delete()
    }
}

/** Ссылки вида poisq://album/<id>?name=… */
object DeepLink {
    sealed interface Target {
        data class Album(val id: String, val name: String) : Target
        data class Artist(val id: String, val name: String) : Target
        data class Playlist(val id: String, val name: String) : Target
        /** Открыть полный экран плеера (нажатие на виджет «Сейчас играет»). */
        data object Player : Target
    }

    /** Ссылку может прислать любое приложение или сайт. */
    private const val MAX_LENGTH = 512

    fun url(kind: String, id: String, name: String): Uri =
        Uri.Builder().scheme(PoisqShared.SCHEME).authority(kind).appendPath(id).appendQueryParameter("name", name).build()
    fun album(id: String, name: String): Uri = url("album", id, name)
    val player: Uri get() = Uri.parse("${PoisqShared.SCHEME}://player")

    fun parse(url: Uri): Target? {
        if (url.scheme != PoisqShared.SCHEME) return null
        if (url.host == "player") return Target.Player
        val id = url.path?.drop(1).orEmpty()
        if (id.isEmpty() || id.length > MAX_LENGTH) return null
        val name = url.getQueryParameter("name").orEmpty().take(MAX_LENGTH)
        return when (url.host) {
            "album" -> Target.Album(id, name)
            "artist" -> Target.Artist(id, name)
            "playlist" -> Target.Playlist(id, name)
            else -> null
        }
    }
}

// Управление воспроизведением

enum class PlaybackCommand(val icon: Int, val title: Int) {
    Toggle(R.drawable.ic_play_arrow_filled, R.string.play),
    Next(R.drawable.ic_skip_next_filled, R.string.next_track),
    Previous(R.drawable.ic_skip_previous_filled, R.string.previous_track),
}
