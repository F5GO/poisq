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
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import app.poisq.android.*
import app.poisq.android.R
import app.poisq.core.PodcastChannel
import app.poisq.core.PodcastEpisode
import kotlinx.coroutines.launch
import java.text.DateFormat
import java.time.Instant
import java.util.Date

/** Переход на выпуск: нужен и канал, чтобы подписать трек в плеере. */
data class EpisodeRoute(val episode: PodcastEpisode, val channelTitle: String?, val channelId: String?)

enum class PodcastSection { Newest }

private class PodcastsModel {
    var channels by mutableStateOf<List<PodcastChannel>>(emptyList())
    var loaded by mutableStateOf(false)
    var loadFailed by mutableStateOf(false)

    suspend fun load() {
        val fresh = quietly { AppModel.shared.client?.podcasts() }
        if (fresh != null) channels = fresh
        loadFailed = fresh == null && channels.isEmpty()
        loaded = true
    }
}

/** Каналы подкастов сервера. Раздел виден, только если сервер поддерживает подкасты (`Capabilities.hasPodcasts`). */
@Composable
fun PodcastsView() {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val state = screenState { PodcastsModel() }
    var adding by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    var pendingDelete by remember { mutableStateOf<PodcastChannel?>(null) }
    LoadOnce(model.contentKey) { state.channels = emptyList(); state.loaded = false; state.load() }

    TitledScreen(stringResource(R.string.podcasts), actions = {
        var open by remember { mutableStateOf(false) }
        Box {
            IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more)) }
            DropdownMenu(open, { open = false }) {
                MenuItem(stringResource(R.string.add_podcast), R.drawable.ic_add) { open = false; adding = true }
                MenuItem(stringResource(R.string.check_for_new_episodes), R.drawable.ic_refresh) { open = false; scope.launch { quietly { model.client?.refreshPodcasts() }; state.load() } }
            }
        }
    }) { padding ->
        when {
            !state.loaded -> LoadingView(Modifier.padding(padding))
            state.loadFailed -> LoadFailedView(Modifier.padding(padding)) { state.loaded = false; scope.launch { state.load() } }
            state.channels.isEmpty() -> ContentUnavailableView(stringResource(R.string.no_podcasts), R.drawable.ic_mic, Modifier.padding(padding).fillMaxSize(), stringResource(R.string.add_a_podcast_feed_address_to_follow)) {
                Button({ adding = true }) { Text(stringResource(R.string.add_podcast)) }
            }
            else -> RefreshBox({ state.load() }, padding) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                    item(key = "newest") { SettingRow(stringResource(R.string.new_episodes), icon = R.drawable.ic_auto_awesome) { navigator.push(PodcastSection.Newest) } }
                    items(state.channels, key = { "c:" + it.id }) { channel ->
                        SwipeToDelete({ pendingDelete = channel }, Modifier.animateItem()) {
                            val count = channel.episodes.size
                            MediaRow(channel.coverArt, channel.displayTitle, if (count == 0) channel.description else stringResource(R.string.x_episodes, count)) { navigator.push(channel) }
                        }
                    }
                }
            }
        }
    }

    if (adding) TextFieldDialog(
        stringResource(R.string.add_podcast), stringResource(R.string.feed_address), stringResource(R.string.add), message = stringResource(R.string.the_server_downloads_episodes_itself),
        keyboard = KeyboardType.Uri, onDismiss = { adding = false },
    ) { url -> model.scope.launch { if (quietly { model.client?.createPodcastChannel(url) } != null) state.load() else failed = true } }
    pendingDelete?.let { c ->
        ConfirmDialog(stringResource(R.string.delete_this_podcast_from_the_server), stringResource(R.string.delete), c.displayTitle, onDismiss = { pendingDelete = null }) {
            model.scope.launch { if (quietly { model.client?.deletePodcastChannel(c.id) } != null) state.channels = state.channels.filter { it.id != c.id } else failed = true }
        }
    }
    if (failed) MessageDialog(stringResource(R.string.couldnt_complete_the_action)) { failed = false }
}

fun formatDate(date: Instant): String = DateFormat.getDateInstance(DateFormat.MEDIUM).format(Date.from(date))

/** Строка выпуска: точка «не прослушано», дата, длительность, остаток. */
@Composable
fun EpisodeRow(episode: PodcastEpisode, onClick: () -> Unit) {
    val store = AppModel.shared.podcasts
    val listened = store.isListened(episode)
    val position = store.position(episode)
    ListItem(
        modifier = Modifier.clickable(onClick = onClick),
        leadingContent = { Box(Modifier.size(8.dp).clip(CircleShape).background(if (listened || !episode.isDownloaded) Color.Transparent else MaterialTheme.colorScheme.primary)) },
        overlineContent = episode.published?.let { { Text(formatDate(it)) } },
        headlineContent = { Text(episode.title, maxLines = 2, overflow = TextOverflow.Ellipsis, color = if (listened) MaterialTheme.colorScheme.onSurfaceVariant else Color.Unspecified) },
        supportingContent = {
            val duration = episode.duration
            when {
                episode.isDownloading -> Text(stringResource(R.string.downloading_on_server))
                !episode.isDownloaded -> Text(stringResource(R.string.not_downloaded))
                duration != null && position > 5 && !listened -> Text(stringResource(R.string.x_left, formatEpisodeDuration(maxOf(duration - position.toInt(), 0))))
                duration != null -> Text(formatEpisodeDuration(duration))
            }
        },
    )
}

private class NewestModel {
    var episodes by mutableStateOf<List<PodcastEpisode>?>(null)
    var failed by mutableStateOf(false)

    suspend fun load() {
        failed = false
        val fresh = quietly { AppModel.shared.client?.newestPodcasts() }
        if (fresh == null) failed = true else episodes = fresh
    }
}

/** Последние выпуски всех каналов. */
@Composable
fun NewestEpisodesView() {
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val state = screenState { NewestModel() }
    LoadOnce(Unit) { state.load() }
    TitledScreen(stringResource(R.string.new_episodes)) { padding ->
        val episodes = state.episodes
        when {
            state.failed -> LoadFailedView(Modifier.padding(padding)) { scope.launch { state.load() } }
            episodes == null -> LoadingView(Modifier.padding(padding))
            episodes.isEmpty() -> ContentUnavailableView(stringResource(R.string.no_new_episodes), R.drawable.ic_auto_awesome, Modifier.padding(padding).fillMaxSize())
            else -> LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                items(episodes) { e -> EpisodeRow(e) { navigator.push(EpisodeRoute(e, null, e.channelId)) } }
            }
        }
    }
}
