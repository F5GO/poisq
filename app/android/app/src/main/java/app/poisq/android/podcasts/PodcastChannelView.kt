package app.poisq.android.podcasts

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
import app.poisq.android.*
import app.poisq.android.R
import app.poisq.core.PodcastChannel
import kotlinx.coroutines.launch
import java.time.Instant

private class ChannelModel(val channel: PodcastChannel) {
    var episodes by mutableStateOf(channel.episodes)
    var loaded by mutableStateOf(false)
    var failed by mutableStateOf(false)

    suspend fun load() {
        val fresh = quietly { AppModel.shared.client?.podcastEpisodes(channel.id) }
        if (fresh != null) episodes = fresh.sortedByDescending { it.published ?: Instant.MIN }
        failed = fresh == null && episodes.isEmpty()
        loaded = true
    }
}

/** Страница канала: обложка, описание и выпуски (новые сверху). */
@Composable
fun PodcastChannelView(channel: PodcastChannel) {
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val state = screenState { ChannelModel(channel) }
    var expanded by remember { mutableStateOf(false) }
    LoadOnce(channel.id) { state.load() }
    TitledScreen(channel.displayTitle) { padding ->
        RefreshBox({ state.load() }, padding) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                item {
                    Column(Modifier.fillMaxWidth().padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        CoverArtView(channel.coverArt, 200.dp, radius = 16.dp)
                        Text(channel.displayTitle, style = MaterialTheme.typography.headlineSmall, textAlign = TextAlign.Center)
                        val about = channel.description?.let(::plainText).orEmpty()
                        if (about.isNotEmpty()) Text(
                            about, Modifier.clickable { expanded = !expanded }.animateContentSize(MaterialTheme.motionScheme.defaultSpatialSpec()),
                            style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = if (expanded) Int.MAX_VALUE else 3, overflow = TextOverflow.Ellipsis,
                        )
                        val error = channel.errorMessage
                        if (error != null && channel.status == "error") Text(error, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
                    }
                }
                items(state.episodes) { e -> EpisodeRow(e) { navigator.push(EpisodeRoute(e, channel.displayTitle, channel.id)) } }
                if (!state.loaded && state.episodes.isEmpty()) item { LoadingView(Modifier.fillMaxWidth().padding(32.dp)) }
                if (state.failed) item { LoadFailedView { scope.launch { state.load() } } }
            }
        }
    }
}
