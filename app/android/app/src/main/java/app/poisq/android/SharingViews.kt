package app.poisq.android

import android.content.Context
import android.text.format.DateUtils
import android.text.format.Formatter
import androidx.activity.compose.LocalActivity
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.content.edit
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import app.poisq.core.Album
import app.poisq.core.CreatedShare
import app.poisq.core.MusicImport
import app.poisq.core.MusicShare
import app.poisq.core.Playlist
import app.poisq.core.QRCode
import app.poisq.core.SecureChannel
import app.poisq.core.ShareInvitation
import app.poisq.core.ShareKind
import app.poisq.core.SharingException
import app.poisq.core.Song
import app.poisq.core.closeShare
import app.poisq.core.createShare
import app.poisq.core.decideShare
import app.poisq.core.hideShareQR
import app.poisq.core.shareInvitation
import app.poisq.core.shareQR
import app.poisq.core.shares
import app.poisq.core.sharingStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.time.Instant
import kotlin.time.Duration.Companion.seconds

/** Чем собираются поделиться. Здесь же состояние листа: поворот экрана не создаёт вторую раздачу. */
class SendTarget private constructor(val kind: ShareKind, val itemId: String, val title: String, val subtitle: String?, val coverId: String?, val song: Song? = null) {
    constructor(song: Song) : this(ShareKind.Track, song.id, song.title, song.displayArtist, song.coverArt, song)
    constructor(album: Album) : this(ShareKind.Album, album.id, album.name, album.artist, album.coverArt)
    constructor(playlist: Playlist) : this(ShareKind.Playlist, playlist.id, playlist.name, null, playlist.coverArt)

    var created by mutableStateOf<CreatedShare?>(null)
    val invitation = InvitationState()
}

/**
 * Пункт «Поделиться…», один на все случаи: где администратор разрешил обмен, открывает лист с приглашением,
 * иначе у песни остаётся системное окно, а у альбома и плейлиста пункта нет.
 */
@Composable
fun ShareMenuItem(onDismiss: () -> Unit, target: () -> SendTarget) {
    val model = AppModel.shared
    if (model.canSendMusic) {
        MenuItem(stringResource(R.string.share), R.drawable.ic_share) { onDismiss(); model.sendTarget = target() }
    } else {
        val song = target().song ?: return
        MenuItem(stringResource(R.string.share), R.drawable.ic_share) { onDismiss(); model.scope.launch { model.share(song) } }
    }
}

object SharingText {
    fun describe(context: Context, error: Exception, host: String): String {
        if (error !is SharingException) return SignInException.describe(context, error, host)
        return context.getString(when (error.code) {
            SharingException.Code.Disabled -> R.string.sending_music_is_turned_off_for_you
            SharingException.Code.NoAddress -> R.string.the_server_has_no_external_address_the
            SharingException.Code.Unreachable -> R.string.the_server_doesnt_answer_at_its_external
            SharingException.Code.DownloadsForbidden -> R.string.navidrome_doesnt_allow_you_to_download_music
            SharingException.Code.NotFound -> R.string.this_music_is_no_longer_available
            SharingException.Code.TooLarge -> R.string.too_much_for_one_time_up_to
            SharingException.Code.TooMany -> R.string.too_many_open_shares_close_the_ones
            SharingException.Code.Taken -> R.string.this_has_already_been_decided
            SharingException.Code.RateLimited -> R.string.too_many_attempts_try_again_later
            SharingException.Code.ReceiveDisabled -> R.string.receiving_music_is_turned_off_on_this
            SharingException.Code.Invite -> R.string.this_isnt_a_poisq_invitation_or_it
            SharingException.Code.Own -> R.string.this_invitation_was_created_on_your_own
            SharingException.Code.Peer -> R.string.the_senders_server_isnt_answering_try_again
            SharingException.Code.Changed -> R.string.the_list_has_changed_open_the_invitation
            SharingException.Code.NoSpace -> R.string.there_isnt_enough_free_space_on_the
            SharingException.Code.NotAdmin -> R.string.only_an_administrator_can_do_this
            SharingException.Code.Unavailable, SharingException.Code.BadRequest, SharingException.Code.Unsupported -> R.string.the_server_couldnt_do_this_try_again
        })
    }

    fun describe(context: Context, code: SharingException.Code): String = describe(context, SharingException(code), "")

    fun size(context: Context, bytes: Long): String = Formatter.formatShortFileSize(context, bytes)

    fun summary(context: Context, count: Int, size: Long): String = "${AppModel.shared.songCount(count)} · ${size(context, size)}"
}

// Общие части листов и экранов обмена

/** Повторяет [action], пока экран виден: в фоне сервер не опрашиваем. */
@Composable
internal fun WhileVisible(key: Any? = Unit, action: suspend () -> Unit) {
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, key) { owner.repeatOnLifecycle(Lifecycle.State.STARTED) { action() } }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SharingSheet(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) =
    ModalBottomSheet(onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Text(title, Modifier.padding(horizontal = 16.dp, vertical = 8.dp), style = MaterialTheme.typography.titleLarge)
        content()
    }

/** Название и значение; значение может быть чужой строкой любой длины. */
@Composable
internal fun ValueRow(title: String, value: String, maxLines: Int = 1) = ListItem(
    headlineContent = { Text(title) }, supportingContent = { Text(value, maxLines = maxLines, overflow = TextOverflow.Ellipsis) },
    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
)

@Composable
internal fun WarningRow(text: String, error: Boolean = false) {
    val color = if (error) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant
    ListItem(
        headlineContent = { Text(text, style = MaterialTheme.typography.bodyMedium, color = color) },
        leadingContent = { Icon(painterResource(R.drawable.ic_warning_filled), contentDescription = null, tint = color) },
        colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    )
}

@Composable
internal fun TransferProgress(value: Double, modifier: Modifier = Modifier) = LinearProgressIndicator({ value.toFloat() }, modifier.fillMaxWidth())

/** Два ответа на запрос: согласие и отказ. Друг под другом: русские подписи в половину ширины не помещаются. */
@Composable
internal fun DecisionButtons(accept: String, enabled: Boolean, acceptEnabled: Boolean = true, onDecline: () -> Unit, onAccept: () -> Unit) =
    Column(Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp)) {
        Button(onAccept, Modifier.fillMaxWidth(), enabled = enabled && acceptEnabled) { Text(accept) }
        OutlinedButton(onDecline, Modifier.fillMaxWidth(), enabled = enabled, colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.decline)) }
    }

/** Выполняет действие с сервером; лист или экран могут закрыться раньше ответа. */
internal fun AppModel.runSharing(context: Context, onError: (String) -> Unit, onFinish: suspend () -> Unit, action: suspend (SecureChannel) -> Unit) {
    val channel = client?.channel ?: return
    scope.launch {
        try {
            action(channel)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            onError(SharingText.describe(context, e, channel.pairing.origin.host))
        }
        onFinish()
    }
}

/** Приглашение на экране: переживает поворот. */
class InvitationState {
    /** Номер раздачи и её QR. */
    var qr by mutableStateOf<Pair<String, ShareInvitation>?>(null)
    var busy by mutableStateOf(false)
    var error by mutableStateOf<String?>(null)
}

/** Приглашение: QR, если получатель рядом, или сообщение. Раздача создаётся только по нажатию, [share] возвращает её номер. */
@Composable
private fun InvitationSection(title: String, state: InvitationState, share: suspend () -> String) {
    val model = AppModel.shared
    val context = LocalContext.current
    var hours by remember { mutableIntStateOf(model.settings.getInt("shareInvitationHours", 24)) }

    fun run(action: suspend (SecureChannel) -> Unit) {
        if (state.busy || model.client?.channel == null) return
        state.busy = true
        model.runSharing(context, { state.error = it }, { state.busy = false }, action)
    }

    Column {
        SettingRow(stringResource(R.string.show_qr_code), icon = R.drawable.ic_qr_code_2, enabled = !state.busy) {
            run { channel ->
                val id = share()
                state.qr = id to channel.shareQR(id)
            }
        }
        SectionFooter(stringResource(R.string.if_the_recipient_is_nearby_the_code))
        ChoiceRow(stringResource(R.string.valid_for), listOf(1, 24, 168), hours, R.drawable.ic_schedule, label = {
            stringResource(when (it) { 1 -> R.string._1_hour; 24 -> R.string._24_hours; else -> R.string._7_days })
        }) { hours = it; model.settings.edit { putInt("shareInvitationHours", it) } }
        SettingRow(stringResource(R.string.send_invitation), icon = R.drawable.ic_chat, enabled = !state.busy) {
            run { channel ->
                val invitation = channel.shareInvitation(share(), hours)
                model.shareText = context.getString(R.string.music_from_poisq_x_to_get_it, title, invitation.invite)
            }
        }
        SectionFooter(stringResource(R.string.the_recipient_asks_for_access_and_you))
    }
    state.qr?.let { (id, invitation) -> ShareQRView(id, invitation) { state.qr = null; model.scope.launch { model.loadShares() } } }
    state.error?.let { MessageDialog(stringResource(R.string.couldnt_complete_the_action), it) { state.error = null } }
}

/** «Поделиться»: что уйдёт и как пригласить получателя. */
@Composable
fun SendMusicSheet(target: SendTarget, onDismiss: () -> Unit) {
    val model = AppModel.shared
    val context = LocalContext.current
    SharingSheet(stringResource(R.string.share_2), onDismiss) {
        LazyColumn {
            item {
                val created = target.created
                ListItem(
                    headlineContent = { Text(target.title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    supportingContent = (created?.let { SharingText.summary(context, it.count, it.size) } ?: target.subtitle)?.let { { Text(it, maxLines = 1, overflow = TextOverflow.Ellipsis) } },
                    leadingContent = { CoverArtView(target.coverId, 48.dp, radius = 8.dp) },
                    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
                )
                if (created != null && created.skipped > 0) SectionFooter(stringResource(R.string.not_included_because_they_are_unavailable_x, created.skipped))
            }
            item {
                InvitationSection(target.title, target.invitation) {
                    val channel = model.client?.channel ?: throw SharingException(SharingException.Code.Unavailable)
                    // Раздача — на одного получателя: занятую или закрытую заменяет новая.
                    val previous = target.created
                    if (previous != null && channel.shares().any { it.id == previous.share && it.isOpen && it.recipient == null }) return@InvitationSection previous.share
                    channel.sharingStatus()          // обновляет сессию: само создание после обрыва не повторяется
                    channel.createShare(target.kind, target.itemId).also { target.created = it }.share
                }
            }
            target.song?.let { song ->
                item {
                    SettingRow(stringResource(R.string.share_title_or_link), icon = R.drawable.ic_link) { model.scope.launch { model.share(song) } }
                    SectionFooter(stringResource(R.string.without_the_file_for_any_app))
                }
            }
            item {
                HorizontalDivider(Modifier.padding(horizontal = 16.dp, vertical = 8.dp))
                SectionFooter(stringResource(R.string.the_recipient_will_see_your_servers_address))
            }
        }
    }
}

/** QR на весь лист. Закрыли — код гаснет. Как только его отсканировали, показываем, кто подключился. */
@Composable
fun ShareQRView(share: String, invitation: ShareInvitation, onDismiss: () -> Unit) {
    val model = AppModel.shared
    val context = LocalContext.current
    val activity = LocalActivity.current
    val haptic = rememberHaptic()
    val recipient = model.shares.firstOrNull { it.id == share }?.recipient
    val close by rememberUpdatedState(onDismiss)

    LaunchedEffect(recipient?.id) { if (recipient != null) haptic(Haptic.Confirm) }
    WhileVisible(share) {
        while (true) {
            val connected = model.shares.firstOrNull { it.id == share }?.recipient != null
            if (invitation.expiresAt <= Instant.now() && !connected) { close(); break }
            model.loadShares()
            delay(if (connected) 5.seconds else 2.seconds)
        }
    }
    DisposableEffect(share) {
        onDispose {
            // Поворот — не закрытие: код остаётся на экране.
            val channel = model.client?.channel
            if (channel != null && activity?.isChangingConfigurations != true) model.scope.launch { quietly { channel.hideShareQR(share) } }
        }
    }

    SharingSheet(stringResource(R.string.invitation), onDismiss) {
        AnimatedContent(recipient, Modifier.fillMaxWidth(), contentKey = { it?.id }, label = "recipient") { grant ->
            LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(16.dp), horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(20.dp)) {
                if (grant != null) {
                    item { Icon(painterResource(R.drawable.ic_check_circle_filled), contentDescription = null, Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary) }
                    item { Text(stringResource(R.string.recipient_connected), style = MaterialTheme.typography.headlineSmall) }
                    item { RecipientEmoji(grant) }
                    item { Explanation(stringResource(R.string.the_recipient_should_see_the_same_emoji)) }
                    item { CloseShareButton(share, onDismiss) }
                } else {
                    item { QRImage(invitation.invite) }
                    item { Text(stringResource(R.string.scan_this_code_in_poisq_on_the), style = MaterialTheme.typography.titleLarge, textAlign = TextAlign.Center) }
                    item { Explanation(stringResource(R.string.valid_until_x_dont_show_it_to, DateUtils.formatDateTime(context, invitation.expiresAt.toEpochMilli(), DateUtils.FORMAT_SHOW_TIME))) }
                }
            }
        }
    }
}

@Composable
private fun Explanation(text: String) = Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center)

@Composable
private fun QRImage(text: String) {
    val code = remember(text) { QRCode.make(text) } ?: return
    val label = stringResource(R.string.qr_code_with_the_invitation)
    // Чёрное на белом и в тёмной теме: иначе камера не прочтёт код.
    Canvas(Modifier.widthIn(max = 332.dp).fillMaxWidth().aspectRatio(1f).background(Color.White, MaterialTheme.shapes.extraLarge).semantics { contentDescription = label }) {
        val side = (size.width / (code.size + 8)).toInt().toFloat()            // целое число точек: без щелей между модулями
        val start = (size.width - side * code.size) / 2
        for (y in 0 until code.size) for (x in 0 until code.size) if (code[x, y]) drawRect(Color.Black, Offset(start + x * side, start + y * side), Size(side, side))
    }
}

/** Эмодзи получателя и имя, которым он назвался. */
@Composable
private fun RecipientEmoji(grant: MusicShare.Grant) = Column(
    Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp).semantics(mergeDescendants = true) {},
    horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(6.dp),
) {
    Text(grant.emoji, style = MaterialTheme.typography.displaySmall)
    if (grant.peer.isNotEmpty()) Text(grant.peer, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
}

@Composable
private fun CloseShareButton(share: String, onClosed: () -> Unit = {}) {
    val model = AppModel.shared
    var confirm by remember { mutableStateOf(false) }
    var failed by remember { mutableStateOf(false) }
    OutlinedButton({ confirm = true }, colors = ButtonDefaults.outlinedButtonColors(contentColor = MaterialTheme.colorScheme.error)) { Text(stringResource(R.string.close_access)) }
    if (confirm) ConfirmDialog(stringResource(R.string.close_access_2), stringResource(R.string.close_access), stringResource(R.string.the_transfer_stops_right_away_songs_already), onDismiss = { confirm = false }) {
        model.scope.launch {
            if (quietly { model.client?.channel?.closeShare(share); true } == true) { model.loadShares(); onClosed() } else failed = true
        }
    }
    if (failed) MessageDialog(stringResource(R.string.couldnt_complete_the_action)) { failed = false }
}

/** Экран одной раздачи и одного приёма. */
data class ShareRoute(val id: String)
data class ImportRoute(val id: String)

private class SharingModel {
    var loaded by mutableStateOf(false)
    var failed by mutableStateOf(false)

    suspend fun load() {
        val shares = AppModel.shared.loadShares()
        val imports = AppModel.shared.loadImports()
        failed = !shares || !imports
        loaded = true
    }
}

/** «Обмен музыкой» в настройках: ждут решения, открытые и прошлые раздачи. */
@Composable
fun SharingView() {
    val model = AppModel.shared
    val context = LocalContext.current
    val state = screenState { SharingModel() }
    val status = model.sharing
    val (waiting, others) = model.shares.partition { it.mine && it.pending.isNotEmpty() }
    val (open, past) = others.partition { it.isOpen }
    val (active, received) = model.imports.partition { it.isActive }
    val (requests, receiving) = active.partition { it.isPending && status?.admin == true }
    val notice = when {
        status == null -> null
        !status.send -> if (status.receive) null else SharingText.describe(context, SharingException.Code.Disabled)
        status.address == "none" -> SharingText.describe(context, SharingException.Code.NoAddress)
        status.address == "unreachable" -> SharingText.describe(context, SharingException.Code.Unreachable)
        else -> null
    }
    val empty = model.shares.isEmpty() && model.imports.isEmpty()
    // Пока экран открыт, видно ход передачи и новые запросы.
    WhileVisible { while (true) { state.load(); delay(5.seconds) } }

    TitledScreen(stringResource(R.string.music_sharing)) { padding ->
        RefreshBox({ state.load() }, padding) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                if (status?.receive == true) item(key = "receive") { ReceiveSection() }
                if (notice != null) item(key = "notice") { WarningRow(notice) }
                imports(R.string.requests_to_add_music, requests, badge = true)
                shares(R.string.waiting_for_you, waiting)
                imports(R.string.receiving, receiving)
                shares(R.string.open, open)
                shares(R.string.sent_earlier, past)
                imports(R.string.received_earlier, received)
                if (!state.loaded) item(key = "loading") { LoadingView(Modifier.fillMaxWidth().padding(32.dp)) }
                else if (state.failed && empty) item(key = "failed") { ContentUnavailableView(stringResource(R.string.couldnt_load), R.drawable.ic_wifi_off) }
                else if (empty && notice == null && status?.receive != true) item(key = "empty") {
                    ContentUnavailableView(stringResource(R.string.nothing_sent_yet), R.drawable.ic_send, description = stringResource(R.string.touch_and_hold_a_song_album_or))
                }
            }
        }
    }
}

private fun LazyListScope.imports(@StringRes title: Int, items: List<MusicImport>, badge: Boolean = false) {
    if (items.isEmpty()) return
    item(key = "header-$title") { SectionHeader(stringResource(title)) }
    items(items, key = { "import-${it.id}" }) { item ->
        val navigator = LocalNavigator.current
        ImportRow(item, Modifier.animateItem(), badge) { navigator.push(ImportRoute(item.id)) }
    }
}

private fun LazyListScope.shares(@StringRes title: Int, shares: List<MusicShare>) {
    if (shares.isEmpty()) return
    item(key = "header-$title") { SectionHeader(stringResource(title)) }
    items(shares, key = { "share-${it.id}" }) { share ->
        val navigator = LocalNavigator.current
        val state = share.stateText(LocalContext.current)
        TransferRow(share.title, if (share.mine) state else "${share.owner} · $state", share.progress.takeIf { share.isOpen && share.recipient != null }, share.pending.size, Modifier.animateItem()) {
            navigator.push(ShareRoute(share.id))
        }
    }
}

/** Строка раздачи или приёма: название, состояние, ход и число ждущих решений. */
@Composable
internal fun TransferRow(title: String, state: String, progress: Double?, badge: Int, modifier: Modifier = Modifier, onClick: () -> Unit) = ListItem(
    headlineContent = { Text(title, maxLines = 1, overflow = TextOverflow.Ellipsis) },
    supportingContent = {
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Text(state, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (progress != null) TransferProgress(progress)
        }
    },
    trailingContent = if (badge > 0) ({ Badge { Text("$badge") } }) else null,
    colors = ListItemDefaults.colors(containerColor = Color.Transparent),
    modifier = modifier.clickable(onClick = onClick),
)

private fun MusicShare.stateText(context: Context): String {
    when (state) {
        "done" -> return context.getString(R.string.sent)
        "closed" -> return context.getString(R.string.access_closed)
        "expired" -> return context.getString(R.string.expired)
    }
    if (!mine) return context.getString(R.string.access_is_open)       // получателей чужой раздачи сервер не показывает
    if (pending.isNotEmpty()) return context.getString(R.string.access_requested)
    if (recipient != null) return if (progress > 0) context.getString(R.string.downloading_x, (progress * 100).toInt()) else context.getString(R.string.allowed_not_started_yet)
    val until = invites?.filter { it.expiresAt > Instant.now() }?.maxOfOrNull { it.expiresAt } ?: return context.getString(R.string.no_active_invitation)
    return context.getString(R.string.invitation_valid_until_x, DateUtils.formatDateTime(context, until.toEpochMilli(), DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_ALL))
}

@Composable
fun ShareDetailView(id: String) {
    val model = AppModel.shared
    val context = LocalContext.current
    val invitation = screenState { InvitationState() }
    var deciding by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val share = model.shares.firstOrNull { it.id == id }
    WhileVisible(id) { while (true) { delay(3.seconds); model.loadShares() } }

    fun decide(grant: MusicShare.Grant, allow: Boolean) {
        if (model.client?.channel == null) return
        deciding = true
        model.runSharing(context, { error = it }, { model.loadShares(); model.refreshSharing(); deciding = false }) { it.decideShare(id, grant.id, allow) }
    }

    TitledScreen(share?.title.orEmpty()) { padding ->
        RefreshBox({ model.loadShares() }, padding) {
            LazyColumn(Modifier.fillMaxSize(), contentPadding = padding) {
                if (share == null) { item { ContentUnavailableView(stringResource(R.string.not_available), R.drawable.ic_send) }; return@LazyColumn }
                item {
                    ValueRow(stringResource(R.string.contents), SharingText.summary(context, share.count, share.size))
                    if (!share.mine) ValueRow(stringResource(R.string.user), share.owner)
                    ValueRow(stringResource(R.string.status), share.stateText(context), maxLines = 3)
                    if (share.isOpen && share.recipient != null) TransferProgress(share.progress, Modifier.padding(horizontal = 16.dp))
                }
                if (share.pending.size > 1) item { WarningRow(stringResource(R.string.several_requests_came_in_someone_else_may)) }
                items(share.pending, key = { it.id }) { grant ->
                    SectionHeader(stringResource(R.string.request))
                    RecipientEmoji(grant)
                    DecisionButtons(stringResource(R.string.allow), !deciding, onDecline = { decide(grant, false) }) { decide(grant, true) }
                    SectionFooter(stringResource(R.string.ask_the_recipient_which_emoji_they_see))
                }
                share.recipient?.let { item { SectionHeader(stringResource(R.string.recipient)); RecipientEmoji(it) } }
                if (share.isOpen && share.mine && share.recipient == null) item { InvitationSection(share.title, invitation) { share.id } }
                if (share.isOpen) item { Box(Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) { CloseShareButton(share.id) } }
            }
        }
    }
    error?.let { MessageDialog(stringResource(R.string.couldnt_complete_the_action), it) { error = null } }
}
