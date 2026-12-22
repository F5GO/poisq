package app.poisq.android.auto

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Process
import androidx.annotation.OptIn
import androidx.annotation.StringRes
import androidx.compose.runtime.snapshotFlow
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.Player.COMMAND_SET_REPEAT_MODE
import androidx.media3.common.Player.COMMAND_SET_SHUFFLE_MODE
import androidx.media3.common.util.UnstableApi
import androidx.media3.session.CommandButton
import androidx.media3.session.LibraryResult
import androidx.media3.session.MediaLibraryService.LibraryParams
import androidx.media3.session.MediaLibraryService.MediaLibrarySession
import androidx.media3.session.MediaSession
import androidx.media3.session.MediaSession.MediaItemsWithStartPosition
import androidx.media3.session.SessionCommand
import androidx.media3.session.SessionError
import androidx.media3.session.SessionResult
import app.poisq.android.AppModel
import app.poisq.android.CoverProvider
import app.poisq.android.R
import app.poisq.android.displayArtist
import app.poisq.android.quietly
import app.poisq.core.Album
import app.poisq.core.Artist
import app.poisq.core.Playlist
import app.poisq.core.Song
import app.poisq.core.SubsonicClient
import app.poisq.playback.RepeatMode
import com.google.common.collect.ImmutableList
import com.google.common.util.concurrent.ListenableFuture
import com.google.common.util.concurrent.SettableFuture
import com.google.common.util.concurrent.Futures
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch

/**
 * Каталог для Android Auto (на iOS — шаблоны CarPlay): вкладки, списки альбомов и песен, голосовой поиск.
 * Очередь и воспроизведение — только через `Player`.
 *
 * Метка строки: `раздел`, `album/id`, `artist/id`, `playlist/id`, а у песни — `song|номер|метка списка`:
 * нажатие запускает список целиком, начиная с нажатой.
 */
@OptIn(UnstableApi::class)
class AutoLibrary(private val model: AppModel, private val packages: PackageManager) : MediaLibrarySession.Callback {
    private enum class Tab(val id: String, @StringRes val title: Int) {
        Recent("recent", R.string.recent), Playlists("playlists", R.string.tab_playlists), Artists("artists", R.string.artists),
        Albums("albums", R.string.albums), Favorites("favorites", R.string.favorites),
    }

    /** Последние открытые списки песен: по ним запускается нажатая песня. */
    private val songLists = object : LinkedHashMap<String, List<Song>>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, List<Song>>) = size > 20
    }
    private var searchResults: List<Song> = emptyList()

    /** Разделы, которые открывали: при смене сервера просим перечитать их. */
    private val openedParents = LinkedHashSet<String>()

    // Каталог

    override fun onGetLibraryRoot(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, params: LibraryParams?):
        ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(LibraryResult.ofItem(folder(ROOT, "poisq", null, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED), params))

    override fun onGetItem(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, mediaId: String):
        ListenableFuture<LibraryResult<MediaItem>> = Futures.immediateFuture(
        Tab.entries.firstOrNull { it.id == mediaId }?.let { LibraryResult.ofItem(tab(it), null) }
            ?: song(mediaId)?.let { (list, i) -> LibraryResult.ofItem(songItem(list[i], mediaId, null), null) }
            ?: LibraryResult.ofError(SessionError.ERROR_BAD_VALUE))

    override fun onGetChildren(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, parentId: String, page: Int, pageSize: Int, params: LibraryParams?):
        ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
        if (parentId == ROOT) return@future LibraryResult.ofItemList(Tab.entries.map(::tab), params)
        openedParents.remove(parentId)
        openedParents.add(parentId)
        if (openedParents.size > 50) openedParents.remove(openedParents.first())
        val client = model.client ?: return@future LibraryResult.ofError(SessionError(SessionError.ERROR_SESSION_AUTHENTICATION_EXPIRED, model.string(R.string.sign_in_on_this_phone)))
        // Списки ограничены: длинные Android Auto не показывает.
        if (page > 0) return@future LibraryResult.ofItemList(emptyList(), params)
        LibraryResult.ofItemList(children(parentId, client), params)
    }

    private suspend fun children(parentId: String, client: SubsonicClient): List<MediaItem> {
        val library = model.selectedLibraryId
        val id = parentId.substringAfter('/')
        return when (parentId.substringBefore('/')) {
            Tab.Recent.id -> withCovers(client.albumList("recent", LIMIT, musicFolderId = library), Album::coverArt, ::albumItem)
            Tab.Albums.id -> withCovers(client.albumList("alphabeticalByName", LIMIT, musicFolderId = library), Album::coverArt, ::albumItem)
            Tab.Playlists.id -> withCovers(client.playlists().take(LIMIT), Playlist::coverArt) { p, cover ->
                folder("playlist/${p.id}", p.name, p.songCount?.let { model.songCount(it) }, MediaMetadata.MEDIA_TYPE_PLAYLIST, cover)
            }
            Tab.Artists.id -> withCovers(client.artists(library).take(LIMIT), Artist::coverArt) { a, cover ->
                folder("artist/${a.id}", a.name, a.albumCount?.let { model.string(R.string.x_albums, it) }, MediaMetadata.MEDIA_TYPE_ARTIST, cover)
            }
            Tab.Favorites.id -> songs(parentId, client.starred(library).songs, client)
            "album" -> songs(parentId, client.album(id).second, client)
            "playlist" -> songs(parentId, client.playlist(id).second, client)
            "artist" -> withCovers(client.artist(id).second.take(LIMIT), Album::coverArt, ::albumItem)
            else -> emptyList()
        }
    }

    private fun songs(parentId: String, list: List<Song>, client: SubsonicClient): List<MediaItem> {
        // Пока список шёл, сервер сменили: чужие песни не запоминаем.
        if (model.client !== client) throw IOException("Server changed")
        songLists[parentId] = list
        var index = 0
        return withCovers(list.take(LIMIT), Song::coverArt) { s, cover -> songItem(s, "song|${index++}|$parentId", cover) }
    }

    private fun albumItem(a: Album, cover: Uri?) = folder("album/${a.id}", a.name, a.artist, MediaMetadata.MEDIA_TYPE_ALBUM, cover)

    private fun tab(t: Tab) = folder(t.id, model.string(t.title), null, MediaMetadata.MEDIA_TYPE_FOLDER_MIXED)

    private fun folder(id: String, title: String, subtitle: String?, type: Int, cover: Uri? = null): MediaItem =
        MediaItem.Builder().setMediaId(id).setMediaMetadata(MediaMetadata.Builder().setTitle(title).setSubtitle(subtitle).setArtist(subtitle)
            .setIsBrowsable(true).setIsPlayable(false).setMediaType(type).setArtworkUri(cover).build()).build()

    private fun songItem(s: Song, id: String, cover: Uri?): MediaItem =
        MediaItem.Builder().setMediaId(id).setMediaMetadata(MediaMetadata.Builder().setTitle(s.title).setArtist(s.displayArtist).setAlbumTitle(s.album)
            .setIsBrowsable(false).setIsPlayable(true).setMediaType(MediaMetadata.MEDIA_TYPE_MUSIC)
            .setArtworkUri(cover).build()).build()

    /** Обложки — ссылками: машина загрузит их сама, когда строка появится на экране. */
    private fun <T> withCovers(list: List<T>, cover: (T) -> String?, item: (T, Uri?) -> MediaItem): List<MediaItem> = list.map { t -> item(t, cover(t)?.let { model.coverUri(it, CoverProvider.ROW) }) }

    // Запуск

    /** Список и место нажатой песни. */
    private fun song(mediaId: String): Pair<List<Song>, Int>? {
        val parts = mediaId.split('|', limit = 3)
        if (parts.size != 3 || parts[0] != "song") return null
        val list = songLists[parts[2]] ?: return null
        val index = parts[1].toIntOrNull()?.takeIf { it in list.indices } ?: return null
        return list to index
    }

    /** Метки остаются как есть: что по ним включить, решает [play]. */
    override fun onSetMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>, startIndex: Int, startPositionMs: Long):
        ListenableFuture<MediaItemsWithStartPosition> = Futures.immediateFuture(MediaItemsWithStartPosition(mediaItems, startIndex, startPositionMs))

    override fun onAddMediaItems(mediaSession: MediaSession, controller: MediaSession.ControllerInfo, mediaItems: List<MediaItem>):
        ListenableFuture<List<MediaItem>> = Futures.immediateFuture(mediaItems)

    /** Нажатие в машине или голос: «включи … в poisq». Пустой запрос — перемешать медиатеку. */
    fun play(items: List<MediaItem>, startIndex: Int) {
        val item = items.getOrNull(startIndex) ?: items.firstOrNull() ?: return
        val query = item.requestMetadata.searchQuery
        val player = model.player ?: return
        model.scope.launch {
            if (query != null) {
                if (query.isBlank()) return@launch player.shuffleLibrary()
                val songs = search(query)
                if (songs.isNotEmpty()) player.play(songs)
                return@launch
            }
            song(item.mediaId)?.let { (list, i) -> return@launch player.play(list, startAt = i) }
            // Список успели забыть (процесс перезапускался): загружаем его снова.
            val parts = item.mediaId.split('|', limit = 3)
            val client = model.client ?: return@launch
            if (parts.size == 3) quietly { children(parts[2], client) }
            song(item.mediaId)?.let { (list, i) -> player.play(list, startAt = i) }
        }
    }

    // Поиск

    private suspend fun search(query: String): List<Song> =
        quietly { model.client?.search(query, musicFolderId = model.selectedLibraryId) }?.songs.orEmpty()

    override fun onSearch(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, params: LibraryParams?): ListenableFuture<LibraryResult<Void>> {
        model.scope.launch {
            searchResults = search(query)
            session.notifySearchResultChanged(browser, query, searchResults.size.coerceAtMost(LIMIT), params)
        }
        return Futures.immediateFuture(LibraryResult.ofVoid())
    }

    override fun onGetSearchResult(session: MediaLibrarySession, browser: MediaSession.ControllerInfo, query: String, page: Int, pageSize: Int, params: LibraryParams?):
        ListenableFuture<LibraryResult<ImmutableList<MediaItem>>> = future {
        val client = model.client
        LibraryResult.ofItemList(if (page > 0 || client == null) emptyList() else songs("search", searchResults, client), params)
    }

    // Кнопки «Сейчас играет»: перемешивание, повтор, избранное

    /**
     * Медиатека и управление — только самому приложению, системе и тем, кому человек дал доступ к уведомлениям:
     * шторка, Android Auto, ассистент, часы. Остальным приложениям на телефоне отказываем.
     */
    private fun isAllowed(controller: MediaSession.ControllerInfo): Boolean {
        if (controller.uid == Process.myUid() || controller.uid == Process.SYSTEM_UID) return true
        // Media3-контроллер называет свой пакет сам; у остальных имя уже проверила система.
        if (controller.controllerVersion != MediaSession.ControllerInfo.LEGACY_CONTROLLER_VERSION &&
            controller.packageName !in packages.getPackagesForUid(controller.uid).orEmpty()) return false
        return controller.isTrusted ||
            runCatching { packages.getApplicationInfo(controller.packageName, 0).flags and ApplicationInfo.FLAG_SYSTEM != 0 }.getOrDefault(false)
    }

    override fun onConnect(session: MediaSession, controller: MediaSession.ControllerInfo): MediaSession.ConnectionResult {
        if (!isAllowed(controller)) return MediaSession.ConnectionResult.reject()
        val commands = MediaSession.ConnectionResult.DEFAULT_SESSION_AND_LIBRARY_COMMANDS.buildUpon().add(FAVORITE).build()
        return MediaSession.ConnectionResult.AcceptedResultBuilder(session).setAvailableSessionCommands(commands).build()
    }

    override fun onCustomCommand(session: MediaSession, controller: MediaSession.ControllerInfo, customCommand: SessionCommand, args: Bundle): ListenableFuture<SessionResult> {
        if (customCommand.customAction != FAVORITE.customAction) return Futures.immediateFuture(SessionResult(SessionError.ERROR_NOT_SUPPORTED))
        val player = model.player
        val song = player?.current
        if (song != null) model.scope.launch { player.toggleFavorite(song) }
        return Futures.immediateFuture(SessionResult(SessionResult.RESULT_SUCCESS))
    }

    /** Следит за плеером и обновляет кнопки при смене трека, повтора, перемешивания и избранного. */
    suspend fun trackPlayer(session: MediaSession) = snapshotFlow {
        val player = model.player
        val song = player?.current
        Triple(player?.shuffleOn == true, player?.repeatMode ?: RepeatMode.Off, song != null && !player.isRadio && player.isFavorite(song))
    }.collectLatest { (shuffle, repeat, favorite) -> session.setMediaButtonPreferences(buttons(shuffle, repeat, favorite)) }

    /** Сменили сервер или медиатеку: забываем прежние списки и просим машину перечитать каталог. */
    suspend fun trackCatalog(session: MediaLibrarySession) = snapshotFlow { model.client to model.selectedLibraryId }.drop(1).collect {
        songLists.clear()
        searchResults = emptyList()
        val parents = listOf(ROOT) + openedParents
        openedParents.clear()
        parents.forEach { session.notifyChildrenChanged(it, Int.MAX_VALUE, null) }
    }

    private fun buttons(shuffle: Boolean, repeat: RepeatMode, favorite: Boolean) = listOf(
        CommandButton.Builder(if (favorite) CommandButton.ICON_HEART_FILLED else CommandButton.ICON_HEART_UNFILLED)
            .setSessionCommand(FAVORITE).setDisplayName(model.string(if (favorite) R.string.remove_from_favorites else R.string.add_to_favorites)).build(),
        CommandButton.Builder(if (shuffle) CommandButton.ICON_SHUFFLE_ON else CommandButton.ICON_SHUFFLE_OFF)
            .setPlayerCommand(COMMAND_SET_SHUFFLE_MODE, !shuffle).setDisplayName(model.string(R.string.shuffle)).build(),
        CommandButton.Builder(when (repeat) {
            RepeatMode.Off -> CommandButton.ICON_REPEAT_OFF
            RepeatMode.All -> CommandButton.ICON_REPEAT_ALL
            RepeatMode.One -> CommandButton.ICON_REPEAT_ONE
        }).setPlayerCommand(COMMAND_SET_REPEAT_MODE, when (repeat) {
            RepeatMode.Off -> androidx.media3.common.Player.REPEAT_MODE_ALL
            RepeatMode.All -> androidx.media3.common.Player.REPEAT_MODE_ONE
            RepeatMode.One -> androidx.media3.common.Player.REPEAT_MODE_OFF
        }).setDisplayName(model.string(R.string.repeat)).build(),
    )

    private fun <T : Any> future(block: suspend () -> LibraryResult<T>): ListenableFuture<LibraryResult<T>> {
        val result = SettableFuture.create<LibraryResult<T>>()
        model.scope.launch {
            result.set(try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                LibraryResult.ofError(SessionError(SessionError.ERROR_IO, model.string(R.string.couldnt_load)))
            })
        }
        return result
    }

    companion object {
        private const val ROOT = "root"
        private const val LIMIT = 100
        private val FAVORITE = SessionCommand("app.poisq.FAVORITE", Bundle.EMPTY)
    }
}
