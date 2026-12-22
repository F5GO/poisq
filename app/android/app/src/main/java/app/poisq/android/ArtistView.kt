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
import androidx.compose.animation.animateContentSize
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import app.poisq.core.Album
import app.poisq.core.Artist
import app.poisq.core.ArtistInfo
import app.poisq.core.Song
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch

private class ArtistModel(val artist: Artist) {
    var albums by mutableStateOf<List<Album>>(emptyList())
    var top by mutableStateOf<List<Song>>(emptyList())
    var info by mutableStateOf(ArtistInfo())
    var loaded by mutableStateOf(false)
    var failed by mutableStateOf(false)
    var showAllTop by mutableStateOf(false)
    var bioExpanded by mutableStateOf(false)
    var working by mutableStateOf(false)

    suspend fun load() = coroutineScope {
        val client = AppModel.shared.client
        if (client == null) { loaded = true; return@coroutineScope }
        val result = async { quietly { client.artist(artist.id) } }
        val topResult = async { quietly { client.topSongs(artist.name) } }
        val infoResult = async { quietly { client.artistInfo(artist.id) } }
        val found = result.await()
        albums = found?.second.orEmpty().sortedByDescending { it.year ?: 0 }
        failed = found == null
        loaded = true
        top = topResult.await().orEmpty()
        info = infoResult.await() ?: ArtistInfo()
    }

    /** Все песни артиста: альбомы подгружаются параллельно, порядок — как в списке альбомов. */
    suspend fun play(shuffled: Boolean) {
        val model = AppModel.shared
        val client = model.client ?: return
        working = true
        try {
            val songs = coroutineScope { albums.sortedBy { it.year ?: 0 }.map { a -> async { quietly { client.album(a.id) }?.second.orEmpty() } }.awaitAll() }.flatten()
            if (songs.isEmpty()) return
            if (shuffled) model.player?.play(songs, startAt = songs.indices.random(), shuffled = true) else model.player?.play(songs)
        } finally {
            working = false
        }
    }
}

/** Исполнитель: популярные песни, описание, альбомы и похожие артисты. */
@Composable
fun ArtistView(artist: Artist) {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val state = screenState { ArtistModel(artist) }
    LoadOnce(artist.id) { state.load() }

    TitledScreen("") { padding ->
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val columns = maxOf(2, ((maxWidth - 32.dp) / 164.dp).toInt())
            LazyColumn(Modifier.fillMaxSize(), contentPadding = padding + PaddingValues(bottom = 24.dp)) {
                item {
                    Column(Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 8.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                        CoverArtView(artist.coverArt ?: state.albums.firstOrNull()?.coverArt, 160.dp, radius = 80.dp)
                        Text(artist.name, style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
                        PlayButtons(!state.working && state.albums.isNotEmpty(), { model.scope.launch { state.play(false) } }, { model.scope.launch { state.play(true) } })
                    }
                }
                if (!state.loaded) item { LoadingView(Modifier.fillMaxWidth().padding(32.dp)) }
                if (state.failed) item { LoadFailedView { state.loaded = false; scope.launch { state.load() } } }
                if (state.top.isNotEmpty()) {
                    item {
                        HomeSectionHeader(stringResource(R.string.top_songs)) {
                            if (state.top.size > 5) TextButton({ state.showAllTop = !state.showAllTop }) { Text(stringResource(if (state.showAllTop) R.string.show_less else R.string.see_all)) }
                        }
                    }
                    itemsIndexed(if (state.showAllTop) state.top else state.top.take(5)) { i, song ->
                        MediaRow(song.coverArt, song.title, song.album, menu = { open, close -> SongMenu(song, open, close) }, trailing = { SongMenuButton(song) }) { model.player?.play(state.top, startAt = i) }
                    }
                }
                state.info.biography?.let { bio ->
                    item {
                        HomeSectionHeader(stringResource(R.string.about))
                        Column(Modifier.padding(horizontal = 16.dp).animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec())) {
                            Text(bio, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (state.bioExpanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis)
                            TextButton({ state.bioExpanded = !state.bioExpanded }) { Text(stringResource(if (state.bioExpanded) R.string.less else R.string.more)) }
                        }
                    }
                }
                if (state.albums.isNotEmpty()) {
                    item { HomeSectionHeader(stringResource(R.string.albums)) }
                    items(state.albums.chunked(columns)) { row ->
                        Row(Modifier.padding(horizontal = 16.dp, vertical = 6.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                            for (a in row) AlbumCard(a, Modifier.weight(1f)) { navigator.push(a) }
                            repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
                if (state.info.similar.isNotEmpty()) item {
                    HomeSectionHeader(stringResource(R.string.similar_artists))
                    LazyRow(contentPadding = PaddingValues(horizontal = 16.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(state.info.similar) { a -> ArtistCard(a) { navigator.push(a) } }
                    }
                }
            }
        }
    }
}

/** Круглая карточка исполнителя для горизонтальных полок. */
@Composable
fun ArtistCard(artist: Artist, onClick: () -> Unit) = Column(
    Modifier.width(112.dp).clickable(onClick = onClick).padding(vertical = 4.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(8.dp),
) {
    CoverArtView(artist.coverArt, 104.dp, radius = 52.dp)
    Text(artist.name, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis, textAlign = TextAlign.Center)
}
