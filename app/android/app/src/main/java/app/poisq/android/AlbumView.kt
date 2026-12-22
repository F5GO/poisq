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
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.foundation.shape.RoundedCornerShape
import app.poisq.core.Album
import app.poisq.core.Artist
import app.poisq.core.Song
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

private class AlbumModel(val album: Album) {
    var songs by mutableStateOf<List<Song>>(emptyList())
    var detailed by mutableStateOf<Album?>(null)
    var loaded by mutableStateOf(false)
    var failed by mutableStateOf(false)

    suspend fun load() {
        val model = AppModel.shared
        val local = model.downloadedSongs.filter { it.albumId == album.id }.sortedBy { it.track ?: 0 }
        if (model.offline) {                                     // офлайн-режим: только то, что на устройстве
            songs = local
            failed = false
        } else try {
            val result = model.client?.album(album.id)
            detailed = result?.first
            songs = result?.second.orEmpty()
            failed = false
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {                                 // нет сети — показываем загруженное
            songs = local
            failed = local.isEmpty()
        }
        loaded = true
    }

    /**
     * Сначала используем исполнителей самого альбома. Если сервер их не прислал,
     * собираем уникальных исполнителей из треков, не сводя их к общему artistId.
     */
    val artists by derivedStateOf {
        val supplied = (detailed?.artists ?: album.artists).orEmpty()
        supplied.ifEmpty {
            songs.flatMap { it.linkedArtists }.distinctBy { it.id }.ifEmpty {
                val id = album.artistId
                val name = album.artist
                if (id != null && name != null) listOf(Artist(id, name)) else emptyList()
            }
        }
    }
}

@Composable
fun AlbumView(album: Album) {
    val model = AppModel.shared
    val scope = rememberCoroutineScope()
    val state = screenState { AlbumModel(album) }
    LoadOnce("${album.id}|${model.offline}") { state.load() }
    val songs = state.songs

    TitledScreen("", actions = {
        var open by remember { mutableStateOf(false) }
        Box {
            IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more)) }
            AlbumMenu(album, open) { open = false }
        }
    }) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            item { AlbumHeader(state) }
            itemsIndexed(songs) { i, song ->
                val showsArtist = song.artist != album.artist || (song.artists?.size ?: 0) > 1
                TrackRow(song, showsArtist) { model.player?.play(songs, startAt = i) }
            }
            if (!state.loaded) item { LoadingView(Modifier.fillMaxWidth().padding(32.dp)) }
            if (state.failed) item { LoadFailedView { scope.launch { state.load() } } }
        }
    }
}

@Composable
private fun TrackRow(song: Song, showsArtist: Boolean, play: () -> Unit) {
    val model = AppModel.shared
    val playing = model.player?.current?.id == song.id
    var open by remember { mutableStateOf(false) }
    Box {
        ListItem(
            headlineContent = { Text(song.title, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis, color = if (playing) MaterialTheme.colorScheme.primary else androidx.compose.ui.graphics.Color.Unspecified) },
            supportingContent = if (showsArtist) ({ SongArtistLinks(song) }) else null,
            leadingContent = {
                Text(song.track?.toString().orEmpty(), Modifier.width(28.dp), textAlign = TextAlign.End, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (model.isDownloaded(song)) Icon(painterResource(R.drawable.ic_download_for_offline_filled), stringResource(R.string.downloaded), Modifier.size(16.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(formatTime(song.duration), style = MaterialTheme.typography.bodyMedium)
                    SongMenuButton(song)
                }
            },
            modifier = Modifier.combinedClickable(onClick = play, onLongClick = { open = true }),
        )
        SongMenu(song, open) { open = false }
    }
}

@Composable
private fun AlbumHeader(state: AlbumModel) {
    val model = AppModel.shared
    val album = state.album
    val songs = state.songs
    Column(
        Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp),
    ) {
        CoverArtView(album.coverArt, 260.dp, Modifier.shadow(12.dp, RoundedCornerShape(20.dp)), radius = 20.dp)
        Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(album.name, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
            ArtistLinks(album.artist, state.artists)
            val count = if (songs.isEmpty()) album.songCount ?: 0 else songs.size
            val parts = listOfNotNull(album.year?.toString(), if (count > 0) model.songCount(count) else null)
            Text(parts.joinToString(" · "), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        PlayButtons(songs.isNotEmpty(), { model.player?.play(songs) }, { model.player?.play(songs, startAt = songs.indices.random(), shuffled = true) }) { DownloadButton(songs) }
    }
}

/** Исполнитель альбома: нажатие открывает его, а если их несколько — меню выбора. */
@Composable
private fun ArtistLinks(name: String?, artists: List<Artist>) {
    val model = AppModel.shared
    var open by remember { mutableStateOf(false) }
    val title = name ?: artists.joinToString(", ") { it.name }
    if (artists.isEmpty()) { Text(title, style = MaterialTheme.typography.titleMedium, color = MaterialTheme.colorScheme.onSurfaceVariant); return }
    Box {
        TextButton({ if (artists.size > 1) open = true else model.pendingArtist = artists[0] }) { Text(title, style = MaterialTheme.typography.titleMedium, textAlign = TextAlign.Center) }
        DropdownMenu(open, { open = false }) { for (a in artists) MenuItem(a.name) { open = false; model.pendingArtist = a } }
    }
}

/** «Слушать» и «Вперемешку» — кнопки шапки альбома, плейлиста и исполнителя; [extra] — третья кнопка. */
@Composable
fun PlayButtons(enabled: Boolean, onPlay: () -> Unit, onShuffle: () -> Unit, extra: (@Composable () -> Unit)? = null) = Row(
    Modifier.widthIn(max = 480.dp).fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically,
) {
    Button(onPlay, Modifier.weight(1f).heightIn(min = 56.dp), enabled = enabled) {
        Icon(painterResource(R.drawable.ic_play_arrow_filled), contentDescription = null)
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(stringResource(R.string.play), maxLines = 1)
    }
    FilledTonalButton(onShuffle, Modifier.weight(1f).heightIn(min = 56.dp), enabled = enabled, contentPadding = PaddingValues(horizontal = 12.dp)) {
        Icon(painterResource(R.drawable.ic_shuffle), contentDescription = null)
        Spacer(Modifier.width(ButtonDefaults.IconSpacing))
        Text(stringResource(R.string.shuffle), maxLines = 1)
    }
    extra?.invoke()
}

/** «3:07». */
fun formatTime(seconds: Int?): String = seconds?.let { "%d:%02d".format(it / 60, it % 60) }.orEmpty()
