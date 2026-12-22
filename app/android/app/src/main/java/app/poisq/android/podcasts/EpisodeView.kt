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
import androidx.core.text.HtmlCompat
import app.poisq.android.*
import app.poisq.android.R
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** В описаниях лент бывает HTML; ссылки и картинки из него не открываем и не загружаем. */
fun plainText(html: String): String = HtmlCompat.fromHtml(html.take(100_000), HtmlCompat.FROM_HTML_MODE_COMPACT).toString().replace("\uFFFC", "").trim()

private class EpisodeModel(val route: EpisodeRoute) {
    var episode by mutableStateOf(route.episode)

    suspend fun refresh() {
        val list = route.channelId?.let { id -> quietly { AppModel.shared.client?.podcastEpisodes(id) } } ?: return
        list.firstOrNull { it.id == episode.id }?.let { episode = it }
    }

    /** Сервер качает сам: ждём, пока выпуск появится. */
    suspend fun serverDownload(): Boolean {
        if (quietly { AppModel.shared.client?.downloadPodcastEpisode(episode.id) } == null) return false
        repeat(20) {
            delay(3000)
            refresh()
            if (episode.isDownloaded) return true
        }
        return true
    }
}

/** Страница выпуска: описание, воспроизведение с запомненного места, загрузка и удаление на сервере. */
@Composable
fun EpisodeView(route: EpisodeRoute) {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    val scope = rememberCoroutineScope()
    val store = model.podcasts
    val state = screenState { EpisodeModel(route) }
    var failed by remember { mutableStateOf(false) }
    var requested by remember { mutableStateOf(false) }
    LoadOnce(route.episode.id) { state.refresh() }
    val episode = state.episode
    val listened = store.isListened(episode)
    val position = store.position(episode)

    TitledScreen(stringResource(R.string.episode), actions = {
        if (episode.isDownloaded) {
            var open by remember { mutableStateOf(false) }
            Box {
                IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more)) }
                DropdownMenu(open, { open = false }) {
                    MenuItem(stringResource(if (listened) R.string.mark_as_unplayed else R.string.mark_as_played), R.drawable.ic_check_circle) { open = false; store.setListened(!listened, episode) }
                    MenuItem(stringResource(R.string.delete_from_server), R.drawable.ic_delete, destructive = true) {
                        open = false
                        model.scope.launch { if (quietly { model.client?.deletePodcastEpisode(episode.id) } != null) navigator.pop() else failed = true }
                    }
                }
            }
        }
    }) { padding ->
        Column(Modifier.verticalScroll(rememberScrollState()).padding(padding).padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                CoverArtView(episode.coverArt, 112.dp, radius = 16.dp)
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    route.channelTitle?.let { Text(it, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                    Text(episode.title, style = MaterialTheme.typography.titleLarge)
                    Text(
                        listOfNotNull(episode.published?.let(::formatDate), episode.duration?.let(::formatEpisodeDuration)).joinToString(" · "),
                        style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
            if (episode.isDownloaded) {
                Button({ model.player?.let { store.play(episode, route.channelTitle, it) } }, Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Icon(painterResource(R.drawable.ic_play_arrow_filled), contentDescription = null)
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(if (position > 5 && !listened) R.string.resume else R.string.play))
                }
                model.player?.let { player ->
                    Row(verticalAlignment = Alignment.CenterVertically) { Text(stringResource(R.string.speed), Modifier.weight(1f)); SpeedMenu(player) }
                }
            } else if (episode.isDownloading || requested) {
                Text(stringResource(R.string.downloading_on_server), color = MaterialTheme.colorScheme.onSurfaceVariant)
                LinearProgressIndicator(Modifier.fillMaxWidth())
            } else {
                Button({ requested = true; scope.launch { if (!state.serverDownload()) failed = true; requested = false } }, Modifier.fillMaxWidth().heightIn(min = 56.dp)) {
                    Icon(painterResource(R.drawable.ic_download), contentDescription = null)
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.download_to_server))
                }
                Text(stringResource(R.string.the_server_downloads_the_episode_first_then), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            val text = remember(episode.description) { episode.description?.let(::plainText).orEmpty() }
            if (text.isNotEmpty()) Text(text, style = MaterialTheme.typography.bodyLarge)
        }
    }
    if (failed) MessageDialog(stringResource(R.string.couldnt_complete_the_action)) { failed = false }
}
