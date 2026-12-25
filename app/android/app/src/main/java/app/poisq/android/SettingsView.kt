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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import app.poisq.core.MusicFolder
import app.poisq.core.StreamQuality
import app.poisq.playback.Player

enum class SettingsRoute { AddServer, ScanServer, Equalizer, Home, QuickActions, QuickAccess, Tabs, Sharing }

@Composable
fun SettingsView() {
    val model = AppModel.shared
    val navigator = LocalNavigator.current
    val context = LocalContext.current
    var renamingFolder by remember { mutableStateOf<MusicFolder?>(null) }
    var removingServer by remember { mutableStateOf<ServerProfile?>(null) }
    var confirmRemoveAll by remember { mutableStateOf(false) }
    fun bytes(value: Long) = Formatter.formatShortFileSize(context, value)

    TitledScreen(stringResource(R.string.tab_settings), large = true) { padding ->
        LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
            item { SectionHeader(stringResource(R.string.servers)) }
            items(model.servers, key = { it.id.toString() }) { server ->
                ServerRow(server, active = server.id == model.activeId, onSelect = { model.switchServer(server.id) },
                    onEdit = { navigator.push(ServerEditRoute(server.id)) }, onRemove = { removingServer = server })
            }
            item { SettingRow(stringResource(R.string.add_server), icon = R.drawable.ic_add) { navigator.push(SettingsRoute.AddServer) } }

            model.activeServer?.let { s ->
                item {
                    SectionHeader(stringResource(R.string.current_server))
                    SettingRow(stringResource(R.string.address), s.url.host)
                    SettingRow(stringResource(R.string.user), s.username)
                    SettingRow(stringResource(R.string.mode), if (model.capabilities.hasPoisq) "poisq" else "Subsonic")
                    s.secure?.pairing?.let { SecureKeyBadge(it, model.secureVerified, Modifier.padding(vertical = 4.dp)) }
                }
            }

            val sharing = model.sharing
            if (sharing != null && (sharing.send || sharing.receive || sharing.admin)) item {
                SettingRow(stringResource(R.string.music_sharing), icon = R.drawable.ic_send, trailing = if (sharing.imports > 0) ({ Badge { Text("${sharing.imports}") } }) else null) { navigator.push(SettingsRoute.Sharing) }
            }

            // Качество стрима и кеша: кеш подкачивает треки в том же качестве.
            item {
                SectionHeader(stringResource(R.string.playback))
                ChoiceRow(stringResource(R.string.quality), StreamQuality.entries, model.playbackQuality, label = { it.title }) { model.playbackQuality = it }
                val eq = model.equalizer
                SettingRow(stringResource(R.string.equalizer), if (eq.isEnabled) presetName(eq.activeName, eq.activeIsBuiltIn) else stringResource(R.string.off)) { navigator.push(SettingsRoute.Equalizer) }
                ChoiceRow(stringResource(R.string.sound_check), Player.ReplayGainMode.entries, model.replayGainMode, label = {
                    stringResource(when (it) { Player.ReplayGainMode.Off -> R.string.off; Player.ReplayGainMode.Track -> R.string.by_track; Player.ReplayGainMode.Album -> R.string.by_album })
                }) { model.replayGainMode = it }
                SwitchRow(stringResource(R.string.continuous_playback), model.player?.autoplay ?: false, enabled = model.player != null) { model.player?.autoplay = it }
                SwitchRow(stringResource(R.string.report_listening), model.scrobbleEnabled) { model.scrobbleEnabled = it }
                SwitchRow(stringResource(R.string.continue_on_other_devices), model.syncQueueEnabled) { model.syncQueueEnabled = it }
                SectionFooter(stringResource(R.string.when_continuous_playback_is_off_an_album))
            }
            item {
                SectionHeader(stringResource(R.string.offline))
                SwitchRow(stringResource(R.string.switch_to_downloads_automatically), model.autoOffline) { model.autoOffline = it }
                SectionFooter(stringResource(R.string.without_a_connection_to_the_server_the))
            }
            item {
                val used = model.downloads.totalBytes()
                SectionHeader(stringResource(R.string.downloads))
                SettingRow(stringResource(R.string.downloaded), "${model.downloadedSongs.size}") { navigator.push(LibraryRoute.Downloaded) }
                SettingRow(stringResource(R.string.storage), bytes(used))
                ChoiceRow(stringResource(R.string.limit), listOf(0, 1, 2, 5, 10, 20, 50), model.downloadLimitGB, label = { if (it == 0) stringResource(R.string.no_limit) else stringResource(R.string.x_gb, it) }) { model.downloadLimitGB = it }
                if (model.downloadLimitGB > 0) {
                    val limit = model.downloadLimitGB * 1_073_741_824L
                    LinearProgressIndicator({ (used.toDouble() / limit).coerceIn(0.0, 1.0).toFloat() }, Modifier.fillMaxWidth().padding(16.dp),
                        color = if (used >= limit) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary)
                }
                ChoiceRow(stringResource(R.string.quality), StreamQuality.entries, model.downloadQuality, label = { it.title }) { model.downloadQuality = it }
                SwitchRow(stringResource(R.string.download_on_cellular), model.downloadOnCellular) { model.downloadOnCellular = it }
                if (used > 0) SettingRow(stringResource(R.string.remove_all_downloads), destructive = true) { confirmRemoveAll = true }
                SectionFooter(stringResource(R.string.quality_applies_to_new_downloads_songs_already))
            }
            item {
                SectionHeader(stringResource(R.string.cache))
                SettingRow(stringResource(R.string.size), bytes(model.cache.sizeBytes))
                ChoiceRow(stringResource(R.string.limit), listOf(512, 1024, 2048, 5120), model.cache.limitMB, label = { if (it < 1024) stringResource(R.string.x_mb, it) else stringResource(R.string.x_gb, it / 1024) }) { model.cache.limitMB = it }
                SwitchRow(stringResource(R.string.cache_on_cellular), model.cacheOnCellular) { model.cacheOnCellular = it }
                if (model.cache.sizeBytes > 0) SettingRow(stringResource(R.string.clear_cache), destructive = true) { model.cache.clear() }
                SectionFooter(stringResource(R.string.the_current_and_next_songs_are_saved))
            }
            item {
                SectionHeader(stringResource(R.string.appearance))
                SettingRow(stringResource(R.string.customize_home), icon = R.drawable.ic_tune) { navigator.push(SettingsRoute.Home) }
                SettingRow(stringResource(R.string.customize_tab_bar), icon = R.drawable.ic_swap_vert) { navigator.push(SettingsRoute.Tabs) }
            }
            if (model.libraries.size > 1) item {
                SectionHeader(stringResource(R.string.libraries))
                LibraryPicker()
                for (folder in model.libraries) SettingRow(stringResource(R.string.rename_x, model.name(folder)), icon = R.drawable.ic_edit) { renamingFolder = folder }
                SectionFooter(stringResource(R.string.names_changed_here_apply_only_in_this))
            }
        }
    }

    renamingFolder?.let { f ->
        TextFieldDialog(stringResource(R.string.rename_library), stringResource(R.string.name), stringResource(R.string.save), model.name(f), allowsEmpty = true, onDismiss = { renamingFolder = null }) { model.rename(f, it) }
    }
    removingServer?.let { s ->
        ConfirmDialog(stringResource(R.string.remove_this_server), stringResource(R.string.remove_x, s.name), stringResource(R.string.the_saved_password_will_be_deleted_from), onDismiss = { removingServer = null }) { model.removeServer(s.id) }
    }
    if (confirmRemoveAll) ConfirmDialog(stringResource(R.string.remove_all_downloads_2), stringResource(R.string.remove_all_downloads), stringResource(R.string.downloaded_songs_will_be_deleted_from_this), onDismiss = { confirmRemoveAll = false }) { model.downloads.removeAll() }
}

@Composable
private fun ServerRow(server: ServerProfile, active: Boolean, onSelect: () -> Unit, onEdit: () -> Unit, onRemove: () -> Unit) {
    var open by remember { mutableStateOf(false) }
    Box {
        ListItem(
            headlineContent = { Text(server.name) },
            supportingContent = { Text(server.url.host) },
            leadingContent = {
                if (server.isSecure) Icon(painterResource(R.drawable.ic_lock), stringResource(R.string.encryption_is_on), tint = MaterialTheme.colorScheme.primary)
                else Icon(painterResource(R.drawable.ic_dns), contentDescription = null)
            },
            trailingContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (active) Icon(painterResource(R.drawable.ic_check), stringResource(R.string.current_server), tint = MaterialTheme.colorScheme.primary)
                    IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more)) }
                }
            },
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
            modifier = Modifier.combinedClickable(onClick = onSelect, onLongClick = { open = true }),
        )
        Box(Modifier.align(Alignment.CenterEnd)) {
            DropdownMenu(open, { open = false }) {
                MenuItem(stringResource(R.string.edit), R.drawable.ic_edit) { open = false; onEdit() }
                MenuItem(stringResource(R.string.remove), R.drawable.ic_delete, destructive = true) { open = false; onRemove() }
            }
        }
    }
}

/** Название для выбора в настройках. */
val StreamQuality.title: String
    @Composable get() = stringResource(when (this) {
        StreamQuality.Original -> R.string.original
        StreamQuality.Kbps320 -> R.string.high_320_kbps
        StreamQuality.Kbps192 -> R.string.standard_192_kbps
        StreamQuality.Kbps128 -> R.string.low_128_kbps
    })
