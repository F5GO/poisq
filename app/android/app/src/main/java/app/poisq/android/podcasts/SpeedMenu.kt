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
import app.poisq.android.*
import app.poisq.android.R
import app.poisq.playback.Player

/** Выбор скорости речи 0.75–2×. Применяется ко всем подкастам; музыка не затрагивается. */
@Composable
fun SpeedMenu(player: Player) {
    var open by remember { mutableStateOf(false) }
    val label = stringResource(R.string.speed)
    Box {
        TextButton({ open = true }, contentPadding = PaddingValues(0.dp)) { Text(rateLabel(player.speechRate), Modifier.semanticsLabel("$label, ${rateLabel(player.speechRate)}"), style = MaterialTheme.typography.titleMedium) }
        DropdownMenu(open, { open = false }) { for (r in speechRates) MenuChoice(rateLabel(r), r == player.speechRate) { open = false; player.speechRate = r } }
    }
}

/** Управление в большом плеере для подкаста: скорость, назад 15 с, пауза, вперёд 30 с. */
@Composable
fun SpokenControls(player: Player) = Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween, verticalAlignment = Alignment.CenterVertically) {
    Box(Modifier.size(56.dp), contentAlignment = Alignment.Center) { SpeedMenu(player) }
    IconButton({ player.seek(maxOf(player.progress - 15, 0.0)) }, Modifier.size(56.dp)) {
        Box(contentAlignment = Alignment.Center) {
            Icon(painterResource(R.drawable.ic_replay), stringResource(R.string.back_15_seconds), Modifier.size(40.dp))
            Text("15", Modifier.padding(top = 4.dp), style = MaterialTheme.typography.labelSmall)
        }
    }
    PlayPauseButton(player, Modifier.size(88.dp), iconSize = 44.dp)
    IconButton({ player.seek(minOf(player.progress + 30, maxOf(player.duration - 1, 0.0))) }, Modifier.size(56.dp)) {
        Icon(painterResource(R.drawable.ic_forward_30), stringResource(R.string.forward_30_seconds), Modifier.size(40.dp))
    }
    Spacer(Modifier.size(56.dp))
}

/** Радио: один большой Play/Pause, без перемотки и очереди. */
@Composable
fun RadioControls(player: Player) = Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { PlayPauseButton(player, Modifier.size(88.dp), iconSize = 44.dp) }

/** Вместо полосы прогресса у радио — отметка прямого эфира. */
@Composable
fun LiveIndicator() = Row(Modifier.fillMaxWidth().height(48.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
    Icon(painterResource(R.drawable.ic_sensors), contentDescription = null, tint = MaterialTheme.colorScheme.primary)
    Text(stringResource(R.string.live), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.primary)
}
