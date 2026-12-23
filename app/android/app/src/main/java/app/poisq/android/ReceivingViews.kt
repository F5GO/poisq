package app.poisq.android

import android.app.Activity
import android.app.KeyguardManager
import android.content.Context
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.activity.compose.LocalActivity
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import app.poisq.core.MusicImport
import app.poisq.core.MusicInvitation
import app.poisq.core.MusicLibrary
import app.poisq.core.MusicOffer
import app.poisq.core.OfferedSong
import app.poisq.core.SecureChannel
import app.poisq.core.SharingException
import app.poisq.core.cancelMusicImport
import app.poisq.core.decideMusicImport
import app.poisq.core.musicImportSongs
import app.poisq.core.previewMusic
import app.poisq.core.requestMusic
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.time.Duration.Companion.seconds

/** Приглашение, с которым открыли лист, и состояние листа: поворот не спрашивает чужой сервер заново. */
class ReceivedInvitation(val text: String) {
    var offer by mutableStateOf<MusicOffer?>(null)
    var library by mutableStateOf<Long?>(null)
    var failure by mutableStateOf<String?>(null)
    var error by mutableStateOf<String?>(null)
    var busy by mutableStateOf(false)
    var created by mutableStateOf<String?>(null)
}

/** Листы обмена поверх любого экрана, в том числе плеера. Приглашение, открытое до входа, ждёт его. */
@Composable
fun MusicSharingPresenter() {
    val model = AppModel.shared
    if (!model.isSignedIn) return
    model.sendTarget?.let { target -> key(target) { SendMusicSheet(target) { model.sendTarget = null } } }
    model.receivedInvitation?.let { invitation -> key(invitation) { ReceiveMusicSheet(invitation) { model.receivedInvitation = null } } }
}

/** «Получить музыку»: вставить приглашение или отсканировать QR. */
@Composable
fun ReceiveSection() {
    val model = AppModel.shared
    val context = LocalContext.current
    var scanning by remember { mutableStateOf(false) }
    var wrong by remember { mutableStateOf(false) }

    fun open(text: String) {
        val invitation = MusicInvitation.find(text)
        if (invitation == null) wrong = true else model.receivedInvitation = ReceivedInvitation(invitation)
    }

    Column {
        SectionHeader(stringResource(R.string.get_music))
        SettingRow(stringResource(R.string.scan_qr_code), icon = R.drawable.ic_qr_code_scanner) { scanning = true }
        SettingRow(stringResource(R.string.paste_invitation), icon = R.drawable.ic_content_paste) { open(pastedText(context).orEmpty()) }
        SectionFooter(stringResource(R.string.copy_the_whole_message_with_the_invitation))
    }
    if (scanning) SecureQRScanner(::open, stringResource(R.string.copy_the_invitation_and_paste_it_here)) { scanning = false }
    if (wrong) MessageDialog(stringResource(R.string.couldnt_open_the_invitation), SharingText.describe(context, SharingException.Code.Invite)) { wrong = false }
}

/** Чужую просьбу разрешает владелец телефона, а не тот, кто взял его в руки. Свой приём администратор не подтверждает. Без блокировки экрана проверять нечем. */
private suspend fun confirmOwner(activity: Activity): Boolean {
    if (!activity.getSystemService(KeyguardManager::class.java).isDeviceSecure) return true
    return suspendCancellableCoroutine { continuation ->
        val cancel = CancellationSignal()
        continuation.invokeOnCancellation { cancel.cancel() }
        BiometricPrompt.Builder(activity)
            .setTitle(activity.getString(R.string.confirm_adding_music_from_another_server))
            .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
            .build()
            .authenticate(cancel, activity.mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
                override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) { if (continuation.isActive) continuation.resume(true) }
                override fun onAuthenticationError(code: Int, message: CharSequence) { if (continuation.isActive) continuation.resume(false) }
            })
    }
}

/** Чужая раздача: что внутри, от кого, и согласие. */
@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun ReceiveMusicSheet(invitation: ReceivedInvitation, onDismiss: () -> Unit) {
    val model = AppModel.shared
    val context = LocalContext.current

    suspend fun load() {
        if (invitation.offer != null || invitation.created != null) return
        val channel = model.client?.channel
        if (channel == null) { invitation.failure = context.getString(R.string.music_is_received_only_over_a_secure); return }
        try {
            val offer = channel.previewMusic(invitation.text)
            invitation.library = offer.libraries?.singleOrNull()?.id
            invitation.offer = offer
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            invitation.failure = if (e is SharingException && e.code == SharingException.Code.NotFound) context.getString(R.string.the_invitation_has_expired_was_already_used)
            else SharingText.describe(context, e, channel.pairing.origin.host)
        }
    }

    fun request(offer: MusicOffer) {
        if (invitation.busy || model.client?.channel == null) return
        invitation.busy = true
        model.runSharing(context, { invitation.error = it }, { invitation.busy = false }) { channel ->
            try {
                val id = channel.requestMusic(invitation.text, offer.digest, if (offer.admin) invitation.library else null)
                model.loadImports()
                invitation.created = id
            } catch (e: SharingException) {
                if (e.code != SharingException.Code.Changed) throw e
                invitation.offer = null
                invitation.failure = SharingText.describe(context, e, "")
            }
        }
    }

    LaunchedEffect(invitation.failure == null) { if (invitation.failure == null) load() }
    SharingSheet(stringResource(R.string.get_music), onDismiss) {
        val created = invitation.created
        val offer = invitation.offer
        val failure = invitation.failure
        when {
            created != null -> ImportDetail(created)
            offer != null -> OfferForm(offer, invitation) { request(offer) }
            failure != null -> ContentUnavailableView(stringResource(R.string.couldnt_open_the_invitation), R.drawable.ic_error, description = failure) {
                FilledTonalButton({ invitation.failure = null }) { Text(stringResource(R.string.try_again)) }
            }
            else -> Column(Modifier.fillMaxWidth().padding(48.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                LoadingIndicator()
                Text(stringResource(R.string.contacting_the_senders_server), color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    invitation.error?.let { MessageDialog(stringResource(R.string.couldnt_complete_the_action), it) { invitation.error = null } }
}

@Composable
private fun OfferForm(offer: MusicOffer, invitation: ReceivedInvitation, onRequest: () -> Unit) = LazyColumn(contentPadding = PaddingValues(bottom = 24.dp)) {
    item {
        MusicTitle(offer.title, offer.count, offer.size)
        ValueRow(stringResource(R.string.from), offer.owner)
        ValueRow(stringResource(R.string.server), offer.host)
        if (offer.have > 0) ValueRow(stringResource(R.string.already_in_your_library), "${offer.have}")
        ServerHistory(offer.known, offer.changed)
    }
    val libraries = offer.libraries
    if (!libraries.isNullOrEmpty()) item { ImportLibraryPicker(libraries, invitation.library, visible = null) { invitation.library = it } }
    item {
        Button(onRequest, Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).heightIn(min = 56.dp), enabled = !invitation.busy && (!offer.admin || invitation.library != null)) {
            Icon(painterResource(R.drawable.ic_download), contentDescription = null)
            Spacer(Modifier.width(ButtonDefaults.IconSpacing))
            Text(stringResource(if (offer.admin) R.string.add_to_library else R.string.ask_to_add))
        }
        SectionFooter(stringResource(if (offer.admin) R.string.the_files_come_from_another_server_poisq else R.string.an_administrator_of_your_server_decides_whether))
    }
    songList(offer.items)
}

@Composable
private fun MusicTitle(title: String, count: Int, size: Long) = Column(Modifier.padding(horizontal = 16.dp, vertical = 8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
    Text(title, style = MaterialTheme.typography.titleLarge, maxLines = 3, overflow = TextOverflow.Ellipsis)
    Text(SharingText.summary(LocalContext.current, count, size), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

/** Знаком ли сервер отправителя. */
@Composable
private fun ServerHistory(known: Int, changed: Boolean) = when {
    changed -> WarningRow(stringResource(R.string.this_server_has_a_different_key_than), error = true)
    known > 0 -> SectionFooter(stringResource(R.string.you_have_received_music_from_this_server, known))
    else -> SectionFooter(stringResource(R.string.first_time_receiving_music_from_this_server))
}

/** [visible] — что видит просивший; null — не проверяем. */
@Composable
private fun ImportLibraryPicker(libraries: List<MusicLibrary>, selection: Long?, visible: List<Long>?, onSelect: (Long) -> Unit) = Column {
    val selected = libraries.firstOrNull { it.id == selection }
    if (libraries.size > 1) {
        val choose = stringResource(R.string.choose)
        ChoiceRow(stringResource(R.string.add_to), libraries, selected, R.drawable.ic_library_music, label = { it?.name ?: choose }) { library -> library?.let { onSelect(it.id) } }
    }
    if (selected != null) ValueRow(stringResource(R.string.free_space), SharingText.size(LocalContext.current, selected.free))
    SectionFooter(stringResource(if (selection != null && visible != null && selection !in visible) R.string.the_user_who_asked_cant_see_this else R.string.everyone_with_access_to_this_library_will))
}

private fun LazyListScope.songList(songs: List<OfferedSong>) {
    item { SectionHeader(stringResource(R.string.songs)) }
    items(songs) { song ->
        ListItem(
            headlineContent = { Text(song.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            supportingContent = { Text(song.artist, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            trailingContent = if (song.have == true) ({ Icon(painterResource(R.drawable.ic_check_circle), stringResource(R.string.already_in_your_library)) }) else null,
            colors = ListItemDefaults.colors(containerColor = Color.Transparent),
        )
    }
}

@Composable
fun ImportRow(item: MusicImport, modifier: Modifier = Modifier, badge: Boolean = false, onClick: () -> Unit) {
    val state = item.stateText(LocalContext.current)
    TransferRow(item.title, if (item.mine) state else "${item.user} · $state", item.progress.takeIf { item.isDownloading }, if (badge) 1 else 0, modifier, onClick)
}

private fun MusicImport.stateText(context: Context): String = when (state) {
    "pending" -> context.getString(R.string.waiting_for_the_administrator)
    "accepted" -> when (note) {
        "space" -> context.getString(R.string.paused_not_enough_free_space_on_the)
        "offline", "identity" -> context.getString(R.string.paused_the_senders_server_isnt_answering)
        "write" -> context.getString(R.string.paused_poisq_cant_write_to_the_music)
        "retry" -> context.getString(R.string.paused_will_try_again)
        else -> when (claim) {
            "granted" -> context.getString(R.string.downloading_x, (progress * 100).toInt())
            "sent" -> context.getString(R.string.waiting_for_the_sender_to_allow_access)
            else -> context.getString(R.string.contacting_the_senders_server)
        }
    }
    "publishing" -> context.getString(if (note.isEmpty()) R.string.adding_to_the_library else R.string.paused_poisq_cant_write_to_the_music)
    "indexing" -> context.getString(R.string.waiting_for_navidrome_to_find_the_songs)
    "done" -> context.getString(R.string.added)
    "declined" -> context.getString(R.string.the_administrator_declined)
    "cancelled" -> context.getString(R.string.stopped)
    else -> context.getString(when (note) {
        "denied" -> R.string.the_sender_declined
        "closed" -> R.string.the_sender_closed_the_access_or_it
        "files" -> R.string.none_of_the_songs_could_be_received
        "approver" -> R.string.stopped_whoever_allowed_it_is_no_longer
        "identity" -> R.string.stopped_another_server_is_answering_at_the
        else -> R.string.expired
    })
}

private fun MusicImport.resultText(context: Context): String? {
    if (state != "done") return null
    return listOfNotNull(
        if (skipped > 0) context.getString(R.string.couldnt_be_received_x, skipped) else null,
        if (note == "scan") context.getString(R.string.navidrome_hasnt_found_all_the_songs_yet) else null,
        if (note == "playlist") context.getString(R.string.the_songs_were_added_but_the_playlist) else null,
    ).joinToString("\n").ifEmpty { null }
}

/** Экран одного приёма; в листе «Получить музыку» показывается только [ImportDetail]. */
@Composable
fun ImportDetailView(id: String) = TitledScreen(stringResource(R.string.get_music)) { padding ->
    RefreshBox({ AppModel.shared.loadImports() }, padding) { ImportDetail(id, padding) }
}

/** Один приём: ход, эмодзи для отправителя и решение администратора. */
@Composable
private fun ImportDetail(id: String, padding: PaddingValues = PaddingValues(bottom = 24.dp)) {
    val model = AppModel.shared
    val context = LocalContext.current
    val activity = LocalActivity.current
    val haptic = rememberHaptic()
    var songs by remember { mutableStateOf<List<OfferedSong>>(emptyList()) }
    var library by remember { mutableStateOf<Long?>(null) }
    var busy by remember { mutableStateOf(false) }
    var stopping by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val item = model.imports.firstOrNull { it.id == id }
    val libraries = model.importLibraries

    LaunchedEffect(id) { songs = quietly { model.client?.channel?.musicImportSongs(id) }.orEmpty() }
    WhileVisible(id) {
        var previous = model.imports.firstOrNull { it.id == id }?.state
        while (true) {
            model.loadImports()
            model.importLibraries.singleOrNull()?.let { library = it.id }
            val current = model.imports.firstOrNull { it.id == id }
            if (current?.state == "done" && previous != null && previous != "done") haptic(Haptic.Confirm)
            if (current != null && !current.isActive) break
            previous = current?.state
            delay(3.seconds)
        }
    }

    fun run(action: suspend (SecureChannel) -> Unit) {
        if (busy || model.client?.channel == null) return
        busy = true
        model.runSharing(context, { error = it }, { model.loadImports(); model.refreshSharing(); busy = false }, action)
    }

    LazyColumn(Modifier.fillMaxWidth(), contentPadding = padding) {
        if (item == null) { item { ContentUnavailableView(stringResource(R.string.not_available), R.drawable.ic_download) }; return@LazyColumn }
        item {
            MusicTitle(item.title, item.count, item.size)
            ValueRow(stringResource(R.string.status), item.stateText(context), maxLines = 3)
            if (item.isDownloading) TransferProgress(item.progress, Modifier.padding(horizontal = 16.dp))
            ValueRow(stringResource(R.string.from), item.owner)
            ValueRow(stringResource(R.string.server), item.host)
            if (!item.mine) ValueRow(stringResource(R.string.asked_by), item.user)
            if (item.have > 0) ValueRow(stringResource(R.string.already_in_your_library), "${item.have}")
            item.resultText(context)?.let { SectionFooter(it) }
        }
        // По QR доступ даётся сразу, но сверить эмодзи всё равно можно: отправителю показаны такие же.
        if (item.canCancel && item.mine) item {
            SectionHeader(stringResource(R.string.your_emoji))
            Box(Modifier.fillMaxWidth().padding(8.dp), contentAlignment = Alignment.Center) { Text(item.emoji, style = MaterialTheme.typography.displaySmall) }
            SectionFooter(stringResource(if (item.awaitsSender) R.string.tell_the_sender_these_four_emoji_by else R.string.the_sender_should_see_the_same_emoji))
        }
        if (item.isPending && model.sharing?.admin == true) item {
            SectionHeader(stringResource(R.string.your_decision))
            ImportLibraryPicker(libraries, library, item.visible) { library = it }
            DecisionButtons(stringResource(R.string.add_to_library), !busy, library != null, onDecline = { run { it.decideMusicImport(item, allow = false) } }) {
                val chosen = library
                run { channel -> if (activity != null && confirmOwner(activity)) channel.decideMusicImport(item, allow = true, library = chosen) }
            }
            ServerHistory(item.known, item.changed)
        }
        if (item.state == "accepted" || item.isPending) item { SectionFooter(stringResource(R.string.you_can_close_the_app_the_server)) }
        if (item.canCancel && (item.mine || !item.isPending)) item {
            Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                OutlinedButton({ stopping = true }, enabled = !busy, colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.stop_receiving)) }
            }
        }
        if (songs.isNotEmpty()) songList(songs)
    }
    if (stopping) ConfirmDialog(stringResource(R.string.stop_receiving_2), stringResource(R.string.stop_receiving), stringResource(R.string.what_has_been_downloaded_will_be_deleted), onDismiss = { stopping = false }) { run { it.cancelMusicImport(id) } }
    error?.let { MessageDialog(stringResource(R.string.couldnt_complete_the_action), it) { error = null } }
}
