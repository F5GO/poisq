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
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.autofill.ContentType
import androidx.compose.ui.focus.FocusDirection
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentType
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import app.poisq.core.SecureChannel
import app.poisq.core.SecureChannelException
import app.poisq.core.SecureServerPairing
import app.poisq.core.ServerUrl
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import java.util.UUID

/** Поля формы входа: живут в экране, поэтому поворот их не стирает. */
private class SignInForm(startsWithScanner: Boolean) {
    var serverName by mutableStateOf("")
    var address by mutableStateOf("")
    var username by mutableStateOf("")
    var password by mutableStateOf("")
    val alternates = mutableStateListOf<String>()
    val headers = mutableStateListOf<HeaderRow>()
    var isWorking by mutableStateOf(false)
    var errorText by mutableStateOf<String?>(null)

    // Защищённый режим: включается сканированием QR poisq, вход разрешён только по подтверждённому каналу.
    var secure by mutableStateOf<SecureSetup?>(null)
    var showScanner by mutableStateOf(startsWithScanner)
    var keyChangeCode by mutableStateOf<String?>(null)
    /** Хосты, чей QR сканировали в этой форме: обычный вход на них не отправляется даже после правки адреса. */
    val scannedHosts = HashSet<String>()
    /** Сервер наш, с Secure Transport: предлагаем QR до отправки пароля. Относится к введённому адресу. */
    var qrOffer by mutableStateOf<SignInException?>(null)
    /** Идёт вопрос серверу, нужен ли ключ. */
    var probe by mutableStateOf<Job?>(null)
    /** Адрес, о котором сервер уже спрашивали. */
    var probed = ""

    /** Карточка с ключом: пока он не отсканирован. */
    val offer: SignInException? get() = qrOffer.takeIf { secure == null }
    /** Обычный вход сервер не примет: пароль до ключа не спрашиваем. */
    val needsKey: Boolean get() = offer.let { it != null && it !is SignInException.SecureAvailable }

    fun forgetOffer() {
        probe?.cancel()
        probe = null
        qrOffer = null
        probed = ""
    }

    val canSubmit: Boolean
        get() = username.isNotEmpty() && password.isNotEmpty() && !isWorking && (secure?.let { it.state == SecureState.Verified } ?: address.isNotEmpty())
}

private sealed interface SecureState {
    data object Checking : SecureState
    data object Verified : SecureState
    data class Failed(val message: String) : SecureState
}

/** [profileId] — под этим id канал хранит токен устройства в Keystore. */
private class SecureSetup(val profileId: UUID, val pairing: SecureServerPairing, val channel: SecureChannel, val address: String) {
    var state by mutableStateOf<SecureState>(SecureState.Checking)
}

/** Вход. [isSheet] — показан поверх приложения («Добавить сервер»): есть кнопка «Назад». [startsWithScanner] — сразу открыть сканер QR. */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalMaterial3ExpressiveApi::class)
@Composable
fun SignInView(isSheet: Boolean, startsWithScanner: Boolean = false, onClose: () -> Unit = {}) {
    val model = AppModel.shared
    val context = LocalContext.current
    val focus = LocalFocusManager.current
    val scope = model.scope
    val haptic = rememberHaptic()
    val form = screenState { SignInForm(startsWithScanner) }
    var showAdvanced by remember { mutableStateOf(false) }

    val scroll = rememberScrollState()
    val offerPlace = remember { BringIntoViewRequester() }
    LaunchedEffect(form.offer) { if (form.offer != null) offerPlace.bringIntoView() }
    // Ошибка — внизу формы, под клавиатурой её не видно.
    LaunchedEffect(form.errorText) { if (form.errorText != null) { haptic(Haptic.Error); scroll.animateScrollTo(scroll.maxValue) } }

    /** Контрольный обмен без учётных данных: подтверждает ключ установки и канал именно этого профиля. */
    fun verify() {
        val s = form.secure ?: return
        s.state = SecureState.Checking
        scope.launch {
            LocalNetwork.prepare(context, listOf(s.pairing.origin))
            s.state = try {
                s.channel.verify()
                SecureState.Verified
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                SecureState.Failed(SignInException.describe(context, e, s.pairing.origin.host))
            }
        }
    }

    /**
     * Спрашивает сервер, нужен ли ключ, когда человек закончил с полем: по недописанному адресу запрос ушёл бы на чужой сервер.
     * [again] — адрес тот же, но изменилось то, от чего зависит ответ (имя, заголовки).
     */
    fun probe(again: Boolean = false) {
        val address = form.address.trim()
        if (address.isEmpty() || form.secure != null || form.isWorking || !again && address == form.probed) return
        form.probe?.cancel()
        form.probed = address
        // LAZY: ответ без обращения к сети иначе пришёл бы раньше, чем задача записана в форму.
        val job = scope.launch(start = CoroutineStart.LAZY) {
            val offer = model.secureOffer(address, form.username, form.headers.dictionary)
            form.probe = null
            // Карточка раздвинула форму, а с обязательным ключом поля входа и вовсе уйдут: убираем клавиатуру, если имя ещё не набирают.
            if (offer != null && (offer !is SignInException.SecureAvailable || form.username.isEmpty()) && form.qrOffer == null) focus.clearFocus()
            form.qrOffer = offer
        }
        form.probe = job
        job.start()
    }

    fun startSecure(pairing: SecureServerPairing) {
        val id = UUID.randomUUID()
        val origin = pairing.origin
        form.scannedHosts += ServerUrl.canonicalHost(origin.host)
        val host = origin.host + if (origin.port != okhttp3.HttpUrl.defaultPort(origin.scheme)) ":${origin.port}" else ""
        form.secure = SecureSetup(id, pairing, SecureChannel(pairing, SecureCredentialKeystore(id)), host)
        form.address = host
        form.errorText = null
        verify()
    }

    /** Текст из сканера или буфера. Некорректный или чужой код оставляет форму без изменений. */
    fun accept(code: String) {
        val pairing = SecureServerPairing(code)
        if (pairing == null) { form.errorText = context.getString(R.string.this_is_not_a_poisq_qr_code); return }
        val known = model.secureProfile(pairing.origin.host)
        if (known != null && known.secure?.pairing?.rootPublicKey?.contentEquals(pairing.rootPublicKey) != true) {
            form.keyChangeCode = code              // ключ известного сервера сменился — только после явного подтверждения
            return
        }
        startSecure(pairing)
    }

    fun submit(allowPlain: Boolean = false) {
        // Обработчик сам проверяет условия: отправка с клавиатуры идёт мимо выключенной кнопки.
        if (!form.canSubmit) return
        focus.clearFocus()
        // Сервер предложил ключ: без шифрования — только отдельной кнопкой.
        if (form.offer != null && !allowPlain) { haptic(Haptic.Error); scope.launch { offerPlace.bringIntoView() }; return }
        form.probe?.cancel()
        form.probe = null
        form.isWorking = true
        scope.launch {
            try {
                val s = form.secure
                if (s != null) {
                    model.signInSecure(s.profileId, form.serverName, s.channel, form.username, form.password)
                } else {
                    if (ServerUrl.candidates(form.address).any { ServerUrl.canonicalHost(it.host) in form.scannedHosts }) throw SignInException.SecureAddress()
                    model.signIn(form.serverName, form.address, form.username, form.password, form.headers.dictionary, form.alternates.toList(), allowPlain)
                }
                form.password = ""
                if (isSheet) onClose()
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignInException) {
                when {
                    e is SignInException.Secure && e.failure is SecureChannelException.HandshakeFailed -> verify()   // сессия истекла — сначала снова подтверждаем канал
                    e.offersQr -> form.qrOffer = e
                    else -> form.errorText = e.text(context)
                }
            } catch (e: Exception) {
                form.errorText = SignInException.describe(context, e, form.address)
            } finally {
                form.isWorking = false
            }
        }
    }

    Scaffold(
        Modifier.paletteBackdrop(), containerColor = androidx.compose.ui.graphics.Color.Transparent,
        topBar = {
            if (isSheet) TopAppBar({}, navigationIcon = { BackButton(onClose) }, colors = TopAppBarDefaults.topAppBarColors(containerColor = androidx.compose.ui.graphics.Color.Transparent))
        },
    ) { padding ->
        Column(
            Modifier.fillMaxSize().padding(padding).consumeWindowInsets(padding).imePadding().verticalScroll(scroll).padding(horizontal = 24.dp, vertical = 24.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Column(Modifier.widthIn(max = 480.dp).animateContentSize(), verticalArrangement = Arrangement.spacedBy(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                if (!isSheet) Spacer(Modifier.height(32.dp))
                Icon(painterResource(R.drawable.ic_music_note), contentDescription = null, Modifier.size(64.dp), tint = MaterialTheme.colorScheme.primary)
                Text("poisq", style = MaterialTheme.typography.displaySmall)
                Spacer(Modifier.height(8.dp))
                var addressFocused by remember { mutableStateOf(false) }
                var usernameFocused by remember { mutableStateOf(false) }
                val next = KeyboardOptions(imeAction = ImeAction.Next)
                val move = KeyboardActions(onNext = { focus.moveFocus(FocusDirection.Down) })
                FormField(stringResource(R.string.name_optional), form.serverName, icon = R.drawable.ic_label, options = next, actions = move) { form.serverName = it }
                FormField(stringResource(R.string.server_address), form.address, Modifier.onFocusChanged { if (it.isFocused) addressFocused = true else if (addressFocused) { addressFocused = false; probe() } },
                    placeholder = "music.example.com", icon = R.drawable.ic_dns, options = next.copy(keyboardType = KeyboardType.Uri), actions = move,
                    trailing = if (form.probe != null) ({ LoadingIndicator(Modifier.size(24.dp)) }) else if (form.offer != null) ({ Icon(painterResource(R.drawable.ic_lock), contentDescription = null) }) else null) {
                    if (it != form.address) form.forgetOffer()
                    form.address = it; form.errorText = null
                    // Ручная правка адреса выводит форму из защищённого режима: новый адрес не закреплён QR.
                    if (form.secure != null && it != form.secure?.address) form.secure = null
                }
                Box(Modifier.bringIntoViewRequester(offerPlace)) { form.offer?.let { SecureOfferCard(it, onScan = { form.showScanner = true }, onPaste = { accept(pastedText(context).orEmpty()) }) } }
                // Уже введённое имя оставляем: ключ может требоваться только этому аккаунту.
                if (!form.needsKey || form.username.isNotEmpty()) FormField(stringResource(R.string.username), form.username,
                    Modifier.semantics { contentType = ContentType.Username }.onFocusChanged {
                        // Ответ нашего сервера может зависеть от аккаунта.
                        if (it.isFocused) usernameFocused = true else if (usernameFocused) { usernameFocused = false; if (form.offer != null && form.username.isNotEmpty()) probe(again = true) }
                    }, icon = R.drawable.ic_person, options = next, actions = move) {
                        form.username = it; form.errorText = null
                        // Имя стёрли: отказ этому аккаунту больше не в счёт, иначе поле исчезло бы насовсем.
                        if (it.isEmpty() && form.needsKey) probe(again = true)
                    }
                if (!form.needsKey) FormField(
                    stringResource(R.string.password), form.password, Modifier.semantics { contentType = ContentType.Password }, icon = R.drawable.ic_key, secret = true,
                    options = KeyboardOptions(imeAction = ImeAction.Go), actions = KeyboardActions(onGo = { submit() }),
                ) { form.password = it; form.errorText = null }

                // Свои HTTP-заголовки и запасные адреса — для серверов за Cloudflare Access, Authelia, VPN.
                val extra = form.headers.dictionary.size + form.alternates.count { it.isNotEmpty() }
                TextButton({ showAdvanced = true }) {
                    Icon(painterResource(R.drawable.ic_tune), contentDescription = null, Modifier.size(ButtonDefaults.IconSize))
                    Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                    Text(if (extra == 0) stringResource(R.string.advanced) else stringResource(R.string.advanced_x, extra))
                }

                form.secure?.let { SecureStatus(it, ::verify) }
                AnimatedVisibility(form.errorText != null) {
                    Text(form.errorText.orEmpty(), color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium, textAlign = TextAlign.Center)
                }
                if (form.offer == null) Button({ submit() }, Modifier.fillMaxWidth().heightIn(min = 56.dp), enabled = form.canSubmit) {
                    if (form.isWorking) LoadingIndicator(Modifier.size(32.dp)) else Text(stringResource(R.string.sign_in), style = MaterialTheme.typography.titleMedium)
                } else if (!form.needsKey) TextButton(
                    { submit(allowPlain = true) }, Modifier.fillMaxWidth().heightIn(min = 56.dp), enabled = form.canSubmit,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error),
                ) {
                    if (form.isWorking) LoadingIndicator(Modifier.size(32.dp)) else Text(stringResource(R.string.sign_in_without_encryption), style = MaterialTheme.typography.titleMedium)
                }
            }
        }
    }

    if (showAdvanced) ModalBottomSheet({ showAdvanced = false; probe(again = true) }, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.verticalScroll(rememberScrollState()).imePadding()) {
            SettingRow(stringResource(R.string.scan_poisq_qr), icon = R.drawable.ic_qr_code_scanner) { showAdvanced = false; form.showScanner = true }
            SettingRow(stringResource(R.string.paste), icon = R.drawable.ic_content_paste) { showAdvanced = false; accept(pastedText(context).orEmpty()) }
            SectionFooter(stringResource(R.string.encrypts_everything_between_the_app_and_poisq))
            if (form.secure == null) ServerAdvancedFields(form.alternates, form.headers)
        }
    }
    if (form.showScanner) SecureQRScanner(::accept) { form.showScanner = false }
    form.keyChangeCode?.let { code ->
        ConfirmDialog(
            stringResource(R.string.the_key_of_this_server_has_changed), stringResource(R.string.use_the_new_key),
            stringResource(R.string.the_qr_code_has_a_different_key),
            onDismiss = { form.keyChangeCode = null },
        ) { SecureServerPairing(code)?.let(::startSecure) }
    }
}

/** Ключ сервера: появляется под адресом, как только сервер ответил, что умеет или требует защищённый вход. */
@Composable
private fun SecureOfferCard(offer: SignInException, onScan: () -> Unit, onPaste: () -> Unit) {
    val optional = offer is SignInException.SecureAvailable
    Card(Modifier.fillMaxWidth(), shape = MaterialTheme.shapes.large, colors = CardDefaults.cardColors(MaterialTheme.colorScheme.secondaryContainer)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Icon(painterResource(R.drawable.ic_lock), contentDescription = null)
                Text(stringResource(if (optional) R.string.encrypted_sign_in_available else R.string.server_key_required), style = MaterialTheme.typography.titleMedium)
            }
            Text(offer.text(LocalContext.current), style = MaterialTheme.typography.bodyMedium)
            if (offer !is SignInException.SecureRequired) Text(stringResource(R.string.the_qr_code_is_in_poisq_studio), style = MaterialTheme.typography.bodyMedium)
            Button(onScan, Modifier.fillMaxWidth()) {
                Icon(painterResource(R.drawable.ic_qr_code_scanner), contentDescription = null, Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(R.string.scan_poisq_qr))
            }
            TextButton(onPaste, Modifier.fillMaxWidth()) {
                Icon(painterResource(R.drawable.ic_content_paste), contentDescription = null, Modifier.size(ButtonDefaults.IconSize))
                Spacer(Modifier.width(ButtonDefaults.IconSpacing))
                Text(stringResource(R.string.paste_key))
            }
        }
    }
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
private fun SecureStatus(s: SecureSetup, retry: () -> Unit) {
    when (val state = s.state) {
        SecureState.Checking -> Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            LoadingIndicator(Modifier.size(24.dp))
            Text(stringResource(R.string.checking_the_secure_connection), style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
        SecureState.Verified -> SecureKeyBadge(s.pairing, verified = true)
        is SecureState.Failed -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Icon(painterResource(R.drawable.ic_gpp_bad_filled), contentDescription = null, tint = MaterialTheme.colorScheme.error)
            Text(state.message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.error, textAlign = TextAlign.Center)
            TextButton(retry) { Text(stringResource(R.string.try_again)) }
        }
    }
}
