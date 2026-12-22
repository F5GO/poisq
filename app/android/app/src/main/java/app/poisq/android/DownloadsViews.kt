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
import android.text.format.Formatter
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import app.poisq.core.Song

private sealed interface DownloadState {
    data object None : DownloadState
    data object Done : DownloadState
    data object Failed : DownloadState
    data class Running(val progress: Double) : DownloadState
}

/** Кнопка загрузки для набора треков (альбом, плейлист): скачать, показать прогресс, удалить. */
@Composable
fun DownloadButton(songs: List<Song>) {
    val model = AppModel.shared
    val haptic = rememberHaptic()
    var confirmRemove by remember { mutableStateOf(false) }
    val state = remember(songs) {
        derivedStateOf {
            val server = model.activeId
            if (songs.isEmpty() || server == null) return@derivedStateOf DownloadState.None
            val done = songs.count { model.downloads.isDownloaded(it, server) }
            if (done == songs.size) return@derivedStateOf DownloadState.Done
            val running = songs.mapNotNull { model.downloads.progress(it, server) }
            if (running.isNotEmpty()) DownloadState.Running((done + running.sum()) / songs.size)
            else if (songs.any { model.downloads.hasFailed(it, server) }) DownloadState.Failed
            else DownloadState.None
        }
    }.value
    var wasRunning by remember { mutableStateOf(false) }
    LaunchedEffect(state) {
        if (state is DownloadState.Done && wasRunning) haptic(Haptic.Confirm)
        wasRunning = state is DownloadState.Running
    }

    FilledTonalIconButton({
        when (state) {
            DownloadState.None, DownloadState.Failed -> model.download(songs)          // при ошибке нажатие повторяет загрузку
            is DownloadState.Running -> model.removeDownloads(songs)                    // нажатие во время загрузки отменяет её
            DownloadState.Done -> confirmRemove = true
        }
    }, Modifier.size(56.dp), enabled = songs.isNotEmpty()) {
        when (state) {
            DownloadState.None -> Icon(painterResource(R.drawable.ic_download_for_offline), stringResource(R.string.download))
            DownloadState.Done -> Icon(painterResource(R.drawable.ic_download_for_offline_filled), stringResource(R.string.remove_download), tint = MaterialTheme.colorScheme.primary)
            DownloadState.Failed -> Icon(painterResource(R.drawable.ic_error), stringResource(R.string.download), tint = MaterialTheme.colorScheme.error)
            is DownloadState.Running -> Box(contentAlignment = Alignment.Center) {
                CircularProgressIndicator({ state.progress.toFloat().coerceAtLeast(0.05f) }, Modifier.size(32.dp), strokeWidth = 3.dp)
                Icon(painterResource(R.drawable.ic_stop_filled), stringResource(R.string.cancel), Modifier.size(16.dp))
            }
        }
    }
    if (confirmRemove) ConfirmDialog(stringResource(R.string.remove_this_download), stringResource(R.string.remove_download), onDismiss = { confirmRemove = false }) { model.removeDownloads(songs) }
}

/** Загруженное на устройство: по альбомам; нажатие запускает, свайп удаляет. */
@Composable
fun DownloadedView() {
    val model = AppModel.shared
    val context = LocalContext.current
    val songs = model.downloadedSongs
    val groups = remember(songs) {
        songs.groupBy { it.album.orEmpty() }.map { (album, list) -> album to list.sortedBy { it.track ?: 0 } }.sortedBy { it.first.lowercase() }
    }
    val running = model.activeId?.let { model.downloads.activeDownloads(it) }.orEmpty()

    TitledScreen(stringResource(R.string.downloaded)) { padding ->
        if (songs.isEmpty() && running.isEmpty()) {
            ContentUnavailableView(stringResource(R.string.no_downloads), R.drawable.ic_download_for_offline, Modifier.padding(padding).fillMaxSize(), stringResource(R.string.songs_you_download_will_appear_here))
            return@TitledScreen
        }
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            if (running.isNotEmpty()) {
                item(key = "running") { SectionHeader(stringResource(R.string.downloading)) }
                items(running, key = { "r:" + it.first.id }) { (song, progress) ->
                    ListItem(
                        headlineContent = { Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                        supportingContent = { LinearProgressIndicator({ progress.toFloat() }, Modifier.fillMaxWidth().padding(top = 4.dp)) },
                        leadingContent = { CoverArtView(song.coverArt, 48.dp, radius = 8.dp) },
                        trailingContent = { IconButton({ model.removeDownloads(listOf(song)) }) { Icon(painterResource(R.drawable.ic_close), stringResource(R.string.cancel)) } },
                        modifier = Modifier.animateItem(),
                    )
                }
            }
            for ((album, list) in groups) {
                item(key = "a:$album") { SectionHeader(album) }
                itemsIndexed(list, key = { _, s -> "s:" + s.id }) { i, song ->
                    SwipeToDelete({ model.removeDownloads(listOf(song)) }, Modifier.animateItem()) {
                        PlayableSongRow(song) { model.player?.play(list, startAt = i) }
                    }
                }
            }
            item(key = "size") { SectionFooter(stringResource(R.string.storage_x, Formatter.formatShortFileSize(context, model.downloads.totalBytes(model.activeId)))) }
        }
    }
}
