package app.poisq.android

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import app.poisq.core.Album
import app.poisq.core.Playlist
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import java.util.UUID

/** Закреплённый на главной альбом или плейлист. */
@Serializable
data class Pin(val album: Album? = null, val playlist: Playlist? = null) {
    val id: String get() = album?.let { "a:" + it.id } ?: "p:" + playlist?.id
}

/** Закрепление альбомов и плейлистов на главной. Список свой у каждого сервера, хранится на устройстве. */
class PinStore(private val defaults: SharedPreferences) {
    var pins by mutableStateOf<List<Pin>>(emptyList())
        private set
    private var serverId: UUID? = null

    fun load(serverId: UUID?) {
        this.serverId = serverId
        pins = serverId?.let { defaults.getString(key(it), null) }
            ?.let { runCatching { AppFiles.json.decodeFromString<List<Pin>>(it) }.getOrNull() }.orEmpty()
    }

    fun isPinned(album: Album): Boolean = pins.any { it.album?.id == album.id }
    fun isPinned(playlist: Playlist): Boolean = pins.any { it.playlist?.id == playlist.id }

    fun toggle(album: Album) = save(if (isPinned(album)) pins.filter { it.album?.id != album.id } else pins + Pin(album = album))
    fun toggle(playlist: Playlist) =
        save(if (isPinned(playlist)) pins.filter { it.playlist?.id != playlist.id } else pins + Pin(playlist = playlist))

    fun move(from: Int, to: Int) = save(pins.moved(from, to))
    fun remove(at: Int) = save(pins.filterIndexed { i, _ -> i != at })

    private fun save(value: List<Pin>) {
        pins = value
        val id = serverId ?: return
        defaults.edit { putString(key(id), AppFiles.json.encodeToString(value)) }
    }

    companion object {
        fun key(id: UUID) = "pins.$id"
    }
}

/** Список, где элемент с места [from] стоит на месте [to]. */
fun <T> List<T>.moved(from: Int, to: Int): List<T> =
    if (from == to || from !in indices || to !in indices) this else toMutableList().apply { add(to, removeAt(from)) }
