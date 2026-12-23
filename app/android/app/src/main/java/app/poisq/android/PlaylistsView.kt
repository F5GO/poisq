package app.poisq.android

import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.style.TextAlign
import app.poisq.core.Playlist
import app.poisq.core.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

private class PlaylistsModel {
    var playlists by mutableStateOf<List<Playlist>>(emptyList())
    var loaded by mutableStateOf(false)
    var failed by mutableStateOf(false)

    suspend fun load() {
        try {
            playlists = AppModel.shared.client?.playlists().orEmpty()
            failed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            failed = playlists.isEmpty()
        }
        loaded = true
    }
}

@Composable
fun PlaylistsView() {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val state = screenState { PlaylistsModel() }
    var creating by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<Playlist?>(null) }
    var failedAction by remember { mutableStateOf(false) }
    LoadOnce(model.contentKey, "reset") { state.playlists = emptyList(); state.loaded = false }
    LoadOnce("${model.contentKey}|${model.playlistsVersion}") { state.load() }

    TitledScreen(stringResource(R.string.tab_playlists), large = true, floating = {
        if (!model.offline) FloatingActionButton({ creating = true }) { Icon(painterResource(R.drawable.ic_add), stringResource(R.string.new_playlist)) }
    }) { padding ->
        RefreshBox({ state.load() }, padding) {
            when {
                !state.loaded -> LoadingView(Modifier.padding(padding))
                state.failed -> LoadFailedView(Modifier.padding(padding)) { state.loaded = false; scope.launch { state.load() } }
                state.playlists.isEmpty() -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(padding)) {
                    ContentUnavailableView(stringResource(R.string.no_playlists), R.drawable.ic_queue_music, description = stringResource(R.string.playlists_from_your_server_will_appear_here))
                }
                else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = padding + PaddingValues(bottom = 88.dp)) {
                    items(state.playlists, key = { it.id }) { p ->
                        SwipeToDelete({ deleting = p }, Modifier.animateItem(), enabled = !model.offline) {
                            MediaRow(p.coverArt, p.name, p.songCount?.let(model::songCount), menu = { open, close -> PlaylistPinMenu(p, open, { deleting = p }, close) }) { navigator.push(p) }
                        }
                    }
                }
            }
        }
    }

    /** Запрос живёт дольше экрана: уход с вкладки его не обрывает. */
    fun run(action: suspend () -> Unit) {
        model.scope.launch {
            if (quietly { action(); true } != true) failedAction = true
            state.load()
        }
    }
    if (creating) TextFieldDialog(stringResource(R.string.new_playlist), stringResource(R.string.name), stringResource(R.string.create), onDismiss = { creating = false }) { name -> run { model.client?.createPlaylist(name) } }
    deleting?.let { p ->
        ConfirmDialog(stringResource(R.string.delete_this_playlist), stringResource(R.string.delete_playlist), p.name, onDismiss = { deleting = null }) {
            state.playlists = state.playlists.filter { it.id != p.id }
            run { model.client?.deletePlaylist(p.id) }
        }
    }
    if (failedAction) MessageDialog(stringResource(R.string.couldnt_complete_the_action)) { failedAction = false }
}

private class PlaylistModel(val playlist: Playlist) {
    /** Песня и ключ её строки: одна песня может стоять в плейлисте дважды. */
    var rows by mutableStateOf<List<Pair<String, Song>>>(emptyList())
    var loaded by mutableStateOf(false)
    var loadFailed by mutableStateOf(false)
    var name by mutableStateOf(playlist.name)
    var actionFailed by mutableStateOf(false)
    /** Правки идут по одной: сервер удаляет по номеру строки, и две одновременные удалили бы не те песни. */
    private val edits = Mutex()
    /** Меняется, когда список перечитан с сервера: ждущие правки относились к прежним номерам строк и отменяются. */
    private var generation = 0
    private var next = 0

    val songs: List<Song> get() = rows.map { it.second }

    suspend fun load() {
        val result = quietly { AppModel.shared.client?.playlist(playlist.id) }
        rows = result?.second.orEmpty().map { "row-${next++}" to it }
        loadFailed = result == null
        loaded = true
    }

    private fun edit(action: suspend () -> Unit) {
        val model = AppModel.shared
        val current = generation
        model.scope.launch {
            edits.withLock {
                if (current != generation) return@withLock
                if (quietly { action(); true } == true) model.playlistsVersion += 1
                else { generation += 1; actionFailed = true; load() }                 // сервер не принял правку — показываем то, что на нём
            }
        }
    }

    fun remove(key: String) {
        // Номер строки на сервере — её место в момент нажатия: предыдущие правки к моменту отправки уже выполнены.
        val index = rows.indexOfFirst { it.first == key }
        if (index < 0) return
        rows = rows.filter { it.first != key }
        edit { AppModel.shared.client?.removeFromPlaylist(playlist.id, listOf(index)) }
    }

    fun move(from: Any, to: Any): Boolean {
        val a = rows.indexOfFirst { it.first == from }
        val b = rows.indexOfFirst { it.first == to }
        if (a < 0 || b < 0) return false
        rows = rows.moved(a, b)
        return true
    }

    fun saveOrder() {
        val ids = songs.map { it.id }
        edit { AppModel.shared.client?.replacePlaylistSongs(playlist.id, ids) }
    }

    fun rename(new: String) = edit { AppModel.shared.client?.renamePlaylist(playlist.id, new); name = new }

    fun delete(done: () -> Unit) = edit { AppModel.shared.client?.deletePlaylist(playlist.id); done() }
}

@Composable
fun PlaylistView(playlist: Playlist) {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val state = screenState { PlaylistModel(playlist) }
    var editing by remember { mutableStateOf(false) }
    var renaming by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf(false) }
    LoadOnce(playlist.id) { state.load() }
    // Чужие плейлисты сервер не даёт менять.
    val canEdit = !model.offline && (playlist.owner == null || playlist.owner == model.activeServer?.username)
    val list = rememberLazyListState()
    val reorder = rememberReorderState(list, state::saveOrder, state::move)

    TitledScreen("", actions = {
        if (!canEdit && model.canSendMusic) IconButton({ model.sendTarget = SendTarget(playlist) }) { Icon(painterResource(R.drawable.ic_share), stringResource(R.string.share)) }
        if (canEdit) {
            IconButton({ editing = !editing }) { Icon(painterResource(if (editing) R.drawable.ic_check else R.drawable.ic_swap_vert), stringResource(if (editing) R.string.done else R.string.edit)) }
            var open by remember { mutableStateOf(false) }
            Box {
                IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more)) }
                DropdownMenu(open, { open = false }) {
                    ShareMenuItem({ open = false }) { SendTarget(playlist) }
                    MenuItem(stringResource(R.string.rename_2), R.drawable.ic_edit) { open = false; renaming = true }
                    MenuItem(stringResource(R.string.delete_playlist), R.drawable.ic_delete, destructive = true) { open = false; confirmDelete = true }
                }
            }
        }
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize(), list, padding) {
            item(key = "header") {
                val songs = state.songs
                Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    CoverArtView(playlist.coverArt ?: songs.firstOrNull()?.coverArt, 220.dp, Modifier.shadow(12.dp, RoundedCornerShape(20.dp)), radius = 20.dp)
                    Text(state.name, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                    if (!playlist.comment.isNullOrEmpty()) Text(playlist.comment.orEmpty(), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    PlayButtons(songs.isNotEmpty(), { model.player?.play(songs) }, { model.player?.play(songs, startAt = songs.indices.random(), shuffled = true) }) { DownloadButton(songs) }
                }
            }
            itemsIndexed(state.rows, key = { _, r -> r.first }) { i, (key, song) ->
                Box(reorderable(reorder, key)) {
                    SwipeToDelete({ state.remove(key) }, enabled = canEdit && reorder.draggedKey == null) {
                        PlayableSongRow(song, showsMenu = !editing, trailing = if (editing) ({
                            DragHandle(reorder, key) { step -> if (i + step in state.rows.indices) { state.move(key, state.rows[i + step].first); state.saveOrder() } }
                        }) else null) { model.player?.play(state.songs, startAt = i) }
                    }
                }
            }
            if (!state.loaded) item(key = "loading") { LoadingView(Modifier.fillMaxWidth().padding(32.dp)) }
            if (state.loadFailed) item(key = "failed") { LoadFailedView { state.loaded = false; scope.launch { state.load() } } }
        }
    }
    if (renaming) TextFieldDialog(stringResource(R.string.rename_playlist), stringResource(R.string.name), stringResource(R.string.save), state.name, onDismiss = { renaming = false }) { state.rename(it) }
    if (confirmDelete) ConfirmDialog(stringResource(R.string.delete_this_playlist), stringResource(R.string.delete_playlist), onDismiss = { confirmDelete = false }) { state.delete(navigator::pop) }
    if (state.actionFailed) MessageDialog(stringResource(R.string.couldnt_complete_the_action)) { state.actionFailed = false }
}
