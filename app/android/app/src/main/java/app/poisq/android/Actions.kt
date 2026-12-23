package app.poisq.android

import android.content.Context
import android.content.Intent
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.ListItem
import androidx.compose.material3.ListItemDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import app.poisq.core.Album
import app.poisq.core.Playlist
import app.poisq.core.Song
import kotlinx.coroutines.launch

/** Системное окно «Поделиться». */
fun shareSystem(context: Context, text: String) {
    val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
    context.startActivity(Intent.createChooser(send, null))
}

class PlaylistTarget(val songs: List<Song>)

private enum class SongMenuPage { Main, Artists, Rating }

/**
 * Пункты меню песни: очередь, избранное, плейлист, загрузка, переход к альбому. Общие для долгого нажатия и кнопки «⋮».
 * Выбор артиста и оценка открываются в том же меню.
 */
@Composable
fun SongMenu(song: Song, expanded: Boolean, onDismiss: () -> Unit) {
    val model = AppModel.shared
    val player = model.player
    var page by remember(expanded) { mutableStateOf(SongMenuPage.Main) }
    fun run(action: () -> Unit) { onDismiss(); action() }
    DropdownMenu(expanded, onDismiss) {
        when (page) {
            SongMenuPage.Artists -> {
                MenuTitle(stringResource(R.string.show_artist))
                for (a in song.artists.orEmpty()) MenuItem(a.name) { run { model.pendingArtist = a } }
            }
            SongMenuPage.Rating -> {
                RatingItems(song, onDismiss)
            }
            SongMenuPage.Main -> {
                MenuItem(stringResource(R.string.play_next), R.drawable.ic_queue_play_next) { run { player?.playNext(listOf(song)) } }
                MenuItem(stringResource(R.string.add_to_queue), R.drawable.ic_add_to_queue) { run { player?.addToQueue(listOf(song)) } }
                HorizontalDivider()
                MenuItem(stringResource(R.string.add_to_playlist_2), R.drawable.ic_playlist_add) { run { model.playlistTarget = PlaylistTarget(listOf(song)) } }
                val rating = player?.rating(song) ?: 0
                MenuItem(if (rating == 0) stringResource(R.string.rate) else "★".repeat(rating), if (rating == 0) R.drawable.ic_star else R.drawable.ic_star_filled) { page = SongMenuPage.Rating }
                ShareMenuItem(onDismiss) { SendTarget(song) }
                if (player != null) {
                    val favorite = player.isFavorite(song)
                    MenuItem(stringResource(if (favorite) R.string.remove_from_favorites else R.string.add_to_favorites), if (favorite) R.drawable.ic_heart_minus else R.drawable.ic_favorite) {
                        run { model.scope.launch { player.toggleFavorite(song) } }
                    }
                }
                if (model.isDownloaded(song)) {
                    MenuItem(stringResource(R.string.remove_download), R.drawable.ic_delete, destructive = true) { run { model.removeDownloads(listOf(song)) } }
                } else if (!model.offline) {
                    MenuItem(stringResource(R.string.download), R.drawable.ic_download) { run { model.download(listOf(song)) } }
                }
                if (!model.offline && (song.albumId != null || song.artistId != null)) {
                    HorizontalDivider()
                    if (song.albumId != null) MenuItem(stringResource(R.string.show_album), R.drawable.ic_album) { run { model.scope.launch { model.showAlbum(song) } } }
                    // У песни нескольких исполнителей — выбор, чтобы открыть именно нужного.
                    if (song.artistId != null) MenuItem(stringResource(R.string.show_artist), R.drawable.ic_artist) {
                        if ((song.artists?.size ?: 0) > 1) page = SongMenuPage.Artists else run { model.showArtist(song) }
                    }
                }
            }
        }
    }
}

/** Оценка песни: от одной до пяти звёзд или без оценки. */
@Composable
fun RatingItems(song: Song, onDismiss: () -> Unit) {
    val model = AppModel.shared
    val rating = model.player?.rating(song) ?: 0
    MenuTitle(stringResource(R.string.rating))
    for (n in 0..5) MenuChoice(if (n == 0) stringResource(R.string.no_rating) else "★".repeat(n), rating == n) {
        onDismiss()
        model.scope.launch { model.player?.setRating(n, song) }
    }
}

/** Кнопка «⋮» в конце строки песни. */
@Composable
fun SongMenuButton(song: Song) {
    var open by remember { mutableStateOf(false) }
    Box {
        IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more), tint = MaterialTheme.colorScheme.onSurfaceVariant) }
        SongMenu(song, open) { open = false }
    }
}

/** Нажатие и меню по долгому нажатию: содержимое рисует [content], меню — [menu]. */
@Composable
fun MenuOnLongPress(onClick: () -> Unit, modifier: Modifier = Modifier, menu: @Composable (expanded: Boolean, onDismiss: () -> Unit) -> Unit, content: @Composable () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box(modifier.combinedClickable(onClick = onClick, onLongClick = { open = true }, onLongClickLabel = stringResource(R.string.more))) {
        content()
        menu(open) { open = false }
    }
}

/** Контекстное меню альбома: песни подгружаются по требованию. */
@Composable
fun AlbumMenu(album: Album, expanded: Boolean, onDismiss: () -> Unit) {
    val model = AppModel.shared
    fun run(action: (List<Song>) -> Unit) {
        onDismiss()
        model.scope.launch {
            val songs = quietly { model.client?.album(album.id) }?.second.orEmpty()
            if (songs.isNotEmpty()) action(songs)
        }
    }
    DropdownMenu(expanded, onDismiss) {
        val pinned = model.pins.isPinned(album)
        MenuItem(stringResource(R.string.play), R.drawable.ic_play_arrow_filled) { run { model.player?.play(it) } }
        MenuItem(stringResource(if (pinned) R.string.unpin_from_home else R.string.pin_to_home), if (pinned) R.drawable.ic_keep_off else R.drawable.ic_keep) { onDismiss(); model.pins.toggle(album) }
        MenuItem(stringResource(R.string.shuffle), R.drawable.ic_shuffle) { run { model.player?.play(it, startAt = it.indices.random(), shuffled = true) } }
        HorizontalDivider()
        MenuItem(stringResource(R.string.play_next), R.drawable.ic_queue_play_next) { run { model.player?.playNext(it) } }
        MenuItem(stringResource(R.string.add_to_queue), R.drawable.ic_add_to_queue) { run { model.player?.addToQueue(it) } }
        MenuItem(stringResource(R.string.add_to_playlist_2), R.drawable.ic_playlist_add) { run { model.playlistTarget = PlaylistTarget(it) } }
        if (!model.offline) MenuItem(stringResource(R.string.download), R.drawable.ic_download) { run { model.download(it) } }
        ShareMenuItem(onDismiss) { SendTarget(album) }
    }
}

/** Закрепление плейлиста на главной; [onDelete] — ещё и удаление (список плейлистов). */
@Composable
fun PlaylistPinMenu(playlist: Playlist, expanded: Boolean, onDelete: (() -> Unit)? = null, onDismiss: () -> Unit) {
    val model = AppModel.shared
    DropdownMenu(expanded, onDismiss) {
        val pinned = model.pins.isPinned(playlist)
        MenuItem(stringResource(if (pinned) R.string.unpin_from_home else R.string.pin_to_home), if (pinned) R.drawable.ic_keep_off else R.drawable.ic_keep) { onDismiss(); model.pins.toggle(playlist) }
        ShareMenuItem(onDismiss) { SendTarget(playlist) }
        if (onDelete != null) MenuItem(stringResource(R.string.delete_playlist), R.drawable.ic_delete, destructive = true) { onDismiss(); onDelete() }
    }
}

/** Выбор плейлиста для добавления песен или создание нового. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun AddToPlaylistSheet(target: PlaylistTarget, onDismiss: () -> Unit) {
    val model = AppModel.shared
    val scope = rememberCoroutineScope()
    val sheet = rememberModalBottomSheetState()
    var playlists by remember { mutableStateOf<List<Playlist>?>(null) }
    var creating by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }

    /** Запрос живёт дольше листа: закрытие жестом его не обрывает. */
    fun save(action: suspend () -> Unit) {
        model.scope.launch {
            val saved = quietly { action(); true } == true
            if (saved) { model.playlistsVersion += 1; scope.launch { sheet.hide(); onDismiss() } } else failed = true
        }
    }

    LaunchedEffect(Unit) { playlists = quietly { model.client?.playlists() }.orEmpty() }
    ModalBottomSheet(onDismiss, sheetState = sheet) {
        Text(stringResource(R.string.add_to_playlist), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        LazyColumn(Modifier.fillMaxWidth()) {
            item {
                ListItem(
                    headlineContent = { Text(stringResource(R.string.new_playlist_2)) },
                    leadingContent = { Icon(painterResource(R.drawable.ic_add), contentDescription = null) },
                    modifier = Modifier.clickable { creating = true }, colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
            }
            val list = playlists
            if (list == null) item { LoadingView(Modifier.fillMaxSize().padding(32.dp)) }
            else items(list) { p ->
                MediaRow(p.coverArt, p.name, p.songCount?.let { pluralStringResource(R.plurals.x_songs, it, it) }) {
                    save { model.client?.addToPlaylist(p.id, target.songs.map { it.id }) }
                }
            }
        }
    }
    if (creating) TextFieldDialog(stringResource(R.string.new_playlist), stringResource(R.string.name), stringResource(R.string.create), onDismiss = { creating = false }) { name ->
        save { model.client?.createPlaylist(name, target.songs.map { it.id }) }
    }
    if (failed) MessageDialog(stringResource(R.string.couldnt_save_the_playlist)) { failed = false }
}
