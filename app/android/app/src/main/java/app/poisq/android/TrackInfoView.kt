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
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.ui.platform.LocalContext
import app.poisq.core.Song
import app.poisq.playback.TrackSource
import kotlinx.coroutines.launch

/** Техническая информация о треке. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun TrackInfoView(song: Song, source: TrackSource, onDismiss: () -> Unit) {
    val model = AppModel.shared
    val context = LocalContext.current
    val haptic = rememberHaptic()
    ModalBottomSheet(onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            InfoRow(stringResource(R.string.title), song.title)
            InfoRow(stringResource(R.string.artist), song.displayArtist)
            InfoRow(stringResource(R.string.album), song.album)
            InfoRow(stringResource(R.string.year), song.year?.toString())
            InfoRow(stringResource(R.string.genre), song.genre)
            InfoRow(stringResource(R.string.track), song.track?.toString())
            InfoRow(stringResource(R.string.duration), formatTime(song.duration))
            model.player?.let { player ->
                Row(Modifier.padding(start = 16.dp, end = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Text(stringResource(R.string.rating), Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge)
                    val rating = player.rating(song)
                    for (n in 1..5) IconButton({ haptic(Haptic.Selection); model.scope.launch { player.setRating(if (rating == n) 0 else n, song) } }) {
                        Icon(painterResource(if (n <= rating) R.drawable.ic_star_filled else R.drawable.ic_star), "$n", tint = if (n <= rating) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            SectionHeader(stringResource(R.string.quality))
            InfoRow(stringResource(R.string.format), TrackFormat.name(song))
            InfoRow(stringResource(R.string.bitrate), TrackFormat.bitrate(song))
            InfoRow(stringResource(R.string.resolution), TrackFormat.resolution(song))
            InfoRow(stringResource(R.string.channels), song.channelCount?.toString())
            InfoRow(stringResource(R.string.size), TrackFormat.size(context, song))
            InfoRow(stringResource(R.string.source), source.title)
            song.path?.let {
                SectionHeader(stringResource(R.string.file))
                SelectionContainer(Modifier.padding(horizontal = 16.dp)) { Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant) }
            }
        }
    }
}

/** Строка скрывается, если сервер не сообщил значение. */
@Composable
private fun InfoRow(title: String, value: String?) {
    if (value.isNullOrEmpty()) return
    Row(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 10.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Text(title, style = MaterialTheme.typography.bodyLarge)
        Text(value, Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
}

val TrackSource.title: String
    @Composable get() = stringResource(when (this) { TrackSource.Downloaded -> R.string.downloaded; TrackSource.Cached -> R.string.cached; TrackSource.Streaming -> R.string.online })
