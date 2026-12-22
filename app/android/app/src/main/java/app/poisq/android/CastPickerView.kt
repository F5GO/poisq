package app.poisq.android

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.media.MediaRouter2
import android.os.Build
import android.provider.Settings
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
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.platform.LocalContext

/** Системный выбор устройства вывода (Bluetooth, Cast); без него — настройки Bluetooth. */
fun showOutputSwitcher(context: Context) {
    if (Build.VERSION.SDK_INT >= 34 && runCatching { MediaRouter2.getInstance(context).showSystemOutputSwitcher() }.getOrDefault(false)) return
    try {
        context.startActivity(Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (_: ActivityNotFoundException) {
        // Оболочка без настроек Bluetooth: открывать нечего.
    }
}

/**
 * Где играть: этот телефон или колонка Music Assistant (трансляция через прокси poisq).
 * Список устройств с галочкой, у выбранной колонки — громкость.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun CastPickerView(onDismiss: () -> Unit) {
    val model = AppModel.shared
    val context = LocalContext.current
    var loading by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) { model.loadCastZones(); loading = false }

    @Composable
    fun Device(title: String, icon: Int, selected: Boolean, action: () -> Unit) = ListItem(
        headlineContent = { Text(title) }, leadingContent = { Icon(painterResource(icon), contentDescription = null) },
        trailingContent = { if (selected) Icon(painterResource(R.drawable.ic_check), contentDescription = null, tint = MaterialTheme.colorScheme.primary) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        modifier = Modifier.selectableRow(selected, action),
    )

    ModalBottomSheet(onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(bottom = 24.dp)) {
            Text(stringResource(R.string.play_on), Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
            Device(stringResource(R.string.this_phone), R.drawable.ic_smartphone, model.castZone == null) { model.cast(null) }
            SectionHeader(stringResource(R.string.speakers))
            for (zone in model.castZones) {
                val selected = model.castZone?.id == zone.id
                Device(zone.name, R.drawable.ic_speaker, selected) { model.cast(zone) }
                val volume = model.castZone?.volume ?: -1
                if (selected && volume >= 0) {
                    var value by remember(volume) { mutableFloatStateOf(volume.toFloat()) }
                    Row(Modifier.padding(horizontal = 16.dp), verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        Icon(painterResource(R.drawable.ic_volume_up), contentDescription = null)
                        Slider(value, { value = it }, Modifier.weight(1f).semanticsSlider(stringResource(R.string.volume)), valueRange = 0f..100f, onValueChangeFinished = { model.setCastVolume(value.toInt()) })
                    }
                }
            }
            if (loading && model.castZones.isEmpty()) LoadingView(Modifier.fillMaxWidth().height(64.dp))
            if (!loading && model.castZones.isEmpty()) SectionFooter(stringResource(R.string.no_speakers_available_speakers_are_set_up))
            HorizontalDivider(Modifier.padding(vertical = 8.dp))
            // Звук по Bluetooth и Cast идёт с телефона, поэтому трансляцию на колонку сначала выключаем.
            SettingRow(stringResource(R.string.bluetooth_cast), icon = R.drawable.ic_cast) { model.cast(null); onDismiss(); showOutputSwitcher(context) }
        }
    }
}

private fun Modifier.selectableRow(selected: Boolean, action: () -> Unit) = selectable(selected, onClick = action)
