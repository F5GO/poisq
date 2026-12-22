package app.poisq.android.radio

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
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import app.poisq.android.*
import app.poisq.android.R
import app.poisq.core.RadioStation
import app.poisq.playback.Player
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private class RadioModel {
    var stations by mutableStateOf<List<RadioStation>>(emptyList())
    var loaded by mutableStateOf(false)
    var loadFailed by mutableStateOf(false)

    suspend fun load() {
        val fresh = quietly { AppModel.shared.client?.radioStations() }
        if (fresh != null) stations = fresh
        loadFailed = fresh == null && stations.isEmpty()
        loaded = true
    }
}

/** Интернет-радио сервера. Раздел виден, только если сервер поддерживает радио (`Capabilities.hasRadio`). */
@Composable
fun RadioView() {
    val model = AppModel.shared
    val scope = rememberCoroutineScope()
    val state = screenState { RadioModel() }
    var adding by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<RadioStation?>(null) }
    var deleting by remember { mutableStateOf<RadioStation?>(null) }
    var failed by remember { mutableStateOf(false) }
    LoadOnce(model.contentKey) { state.stations = emptyList(); state.loaded = false; state.load() }

    TitledScreen(stringResource(R.string.radio), actions = { IconButton({ adding = true }) { Icon(painterResource(R.drawable.ic_add), stringResource(R.string.add_station)) } }) { padding ->
        when {
            !state.loaded -> LoadingView(Modifier.padding(padding))
            state.loadFailed -> LoadFailedView(Modifier.padding(padding)) { state.loaded = false; scope.launch { state.load() } }
            state.stations.isEmpty() -> ContentUnavailableView(stringResource(R.string.no_stations), R.drawable.ic_sensors, Modifier.padding(padding).fillMaxSize(), stringResource(R.string.add_an_internet_radio_stream_to_listen)) {
                Button({ adding = true }) { Text(stringResource(R.string.add_station)) }
            }
            else -> RefreshBox({ state.load() }, padding) {
                LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                    items(state.stations, key = { it.id }) { station ->
                        SwipeToDelete({ deleting = station }, Modifier.animateItem()) {
                            val url = station.streamUrl.toHttpUrlOrNull()
                            var open by remember { mutableStateOf(false) }
                            Box {
                                ListItem(
                                    modifier = Modifier.combinedClickable(onLongClick = { open = true }) { if (url != null) model.player?.playRadio(station.id, station.name, station.streamUrl) else failed = true },
                                    leadingContent = {
                                        Surface(Modifier.size(48.dp), shape = MaterialTheme.shapes.medium, color = MaterialTheme.colorScheme.secondaryContainer) {
                                            Box(contentAlignment = Alignment.Center) { Icon(painterResource(R.drawable.ic_sensors), contentDescription = null) }
                                        }
                                    },
                                    headlineContent = {
                                        val current = model.player?.current?.id == Player.RADIO_PREFIX + station.id
                                        Text(station.name, maxLines = 1, overflow = TextOverflow.Ellipsis, color = if (current) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface)
                                    },
                                    supportingContent = url?.let { { Text(it.host, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                                    trailingContent = { IconButton({ open = true }) { Icon(painterResource(R.drawable.ic_more_vert), stringResource(R.string.more)) } },
                                )
                                DropdownMenu(open, { open = false }) {
                                    MenuItem(stringResource(R.string.edit), R.drawable.ic_edit) { open = false; editing = station }
                                    MenuItem(stringResource(R.string.delete), R.drawable.ic_delete, destructive = true) { open = false; deleting = station }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
    if (adding) StationForm(null, { adding = false }) { state.load() }
    editing?.let { s -> StationForm(s, { editing = null }) { state.load() } }
    deleting?.let { s ->
        ConfirmDialog(stringResource(R.string.delete_this_station_from_the_server), stringResource(R.string.delete), s.name, onDismiss = { deleting = null }) {
            model.scope.launch { if (quietly { model.client?.deleteRadioStation(s.id) } != null) state.stations = state.stations.filter { it.id != s.id } else failed = true }
        }
    }
    if (failed) MessageDialog(stringResource(R.string.couldnt_complete_the_action)) { failed = false }
}

/** Добавление и правка станции. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StationForm(station: RadioStation?, onDismiss: () -> Unit, onDone: suspend () -> Unit) {
    val model = AppModel.shared
    val scope = rememberCoroutineScope()
    var name by remember { mutableStateOf(station?.name.orEmpty()) }
    var stream by remember { mutableStateOf(station?.streamUrl.orEmpty()) }
    var home by remember { mutableStateOf(station?.homePageUrl.orEmpty()) }
    var failed by remember { mutableStateOf(false) }
    var saving by remember { mutableStateOf(false) }
    val valid = name.isNotBlank() && stream.trim().toHttpUrlOrNull() != null

    fun save() {
        saving = true
        scope.launch {
            val ok = quietly {
                val client = model.client ?: return@quietly null
                if (station != null) client.updateRadioStation(station.id, name.trim(), stream.trim(), home.trim()) else client.createRadioStation(name.trim(), stream.trim(), home.trim())
            } != null
            if (ok) { onDone(); onDismiss() } else { failed = true; saving = false }
        }
    }
    ModalBottomSheet(onDismiss) {
        Column(Modifier.verticalScroll(rememberScrollState()).padding(horizontal = 24.dp).padding(bottom = 24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            Text(stringResource(if (station == null) R.string.add_station else R.string.edit_station), style = MaterialTheme.typography.titleLarge)
            val url = KeyboardOptions(keyboardType = KeyboardType.Uri, autoCorrectEnabled = false)
            OutlinedTextField(name, { name = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.name)) }, singleLine = true)
            OutlinedTextField(stream, { stream = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.stream_address)) }, singleLine = true, keyboardOptions = url)
            OutlinedTextField(home, { home = it }, Modifier.fillMaxWidth(), label = { Text(stringResource(R.string.website_optional)) }, singleLine = true, keyboardOptions = url)
            if (failed) Text(stringResource(R.string.couldnt_save_the_station), color = MaterialTheme.colorScheme.error)
            Button({ save() }, Modifier.fillMaxWidth(), enabled = valid && !saving) { Text(stringResource(R.string.save)) }
        }
    }
}
