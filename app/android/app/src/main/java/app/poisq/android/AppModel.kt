package app.poisq.android

import android.app.Application
import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.Settings
import androidx.annotation.StringRes
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import app.poisq.android.podcasts.PodcastStore
import app.poisq.core.MusicImport
import app.poisq.core.MusicLibrary
import app.poisq.core.MusicShare
import app.poisq.core.SharingException
import app.poisq.core.SharingStatus
import app.poisq.core.musicImports
import app.poisq.core.shares
import app.poisq.core.sharingStatus
import app.poisq.core.Album
import app.poisq.core.Artist
import app.poisq.core.Capabilities
import app.poisq.core.ConnectionProblem
import app.poisq.core.MusicFolder
import app.poisq.core.PlainAccessGate
import app.poisq.core.PlainSignInPolicy
import app.poisq.core.Playlist
import app.poisq.core.PoisqHttp
import app.poisq.core.SecureChannel
import app.poisq.core.SecureChannelException
import app.poisq.core.ServerUrl
import app.poisq.core.Song
import app.poisq.core.StreamQuality
import app.poisq.core.SubsonicClient
import app.poisq.core.SubsonicException
import app.poisq.playback.CastConfirmation
import app.poisq.playback.CastEngine
import app.poisq.playback.Equalizer
import app.poisq.playback.ExoPlayerEngine
import app.poisq.playback.NowPlayingBridge
import app.poisq.playback.PlaybackEngine
import app.poisq.playback.Player
import app.poisq.playback.PlayerSnapshot
import app.poisq.playback.RepeatMode
import app.poisq.playback.TrackSource
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.encodeToString
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.time.Duration
import java.time.Instant
import java.util.UUID
import kotlin.time.Duration.Companion.seconds

/** Ошибка входа текстом для пользователя (на iOS — SignInError). */
sealed class SignInException(private val text: (Context) -> String) : Exception() {
    constructor(@StringRes id: Int) : this({ it.getString(id) })

    fun text(context: Context): String = text.invoke(context)

    class EmptyFields : SignInException(R.string.fill_in_the_address_username_and_password)
    class BadAddress : SignInException(R.string.check_the_server_address)
    class BadCredentials : SignInException(R.string.wrong_username_or_password)
    class Unreachable : SignInException(R.string.couldnt_connect_to_the_server)
    class HttpsUnreachable : SignInException(R.string.couldnt_connect_over_https_if_the_server)
    class NotSubsonic : SignInException(R.string.this_doesnt_look_like_a_subsonic_server)

    /** Адрес уже известен как защищённый: обычный вход отправил бы пароль в обход шифрования. */
    class SecureAddress : SignInException(R.string.this_server_is_protected_sign_in_with)

    /** Сервер ответил, что принимает только защищённый вход; логин и пароль не отправлены. */
    class SecureRequired : SignInException(R.string.this_server_accepts_only_a_secure_sign)

    /** Сервер умеет защищённый вход, но пускает и обычный: выбор за пользователем, логин и пароль ещё не отправлены. */
    class SecureAvailable : SignInException(R.string.this_server_supports_encrypted_sign_in)
    /** Сервер в домашней сети, а доступ к ней человек не разрешил. */
    class LocalNetworkDenied : SignInException({ it.getString(R.string.local_network_denied) })
    class Secure(val failure: SecureChannelException, host: String) : SignInException({ describe(it, failure, host) })
    class Connection(problem: ConnectionProblem, host: String) : SignInException({ describe(it, problem, host) })

    /** Форма предлагает отсканировать QR. */
    val offersQr: Boolean get() = this is SecureAddress || this is SecureRequired || this is SecureAvailable

    companion object {
        private fun describe(context: Context, f: SecureChannelException, host: String): String = when (f) {
            is SecureChannelException.UntrustedCertificate, is SecureChannelException.HandshakeFailed -> context.getString(R.string.the_server_key_doesnt_match_the_qr)
            is SecureChannelException.Disabled -> context.getString(R.string.poisq_studio_wasnt_found_at_x_or, host)
            is SecureChannelException.RateLimited -> context.getString(R.string.too_many_attempts_try_again_later)
            is SecureChannelException.WrongCredentials -> context.getString(R.string.wrong_username_or_password)
            is SecureChannelException.ServerUnavailable -> context.getString(R.string.poisq_studio_couldnt_reach_navidrome_try_again)
            is SecureChannelException.TooManyDevices -> context.getString(R.string.this_account_has_too_many_devices_revoke)
            is SecureChannelException.Revoked -> context.getString(R.string.this_device_was_revoked_sign_in_again)
            is SecureChannelException.InvalidInput -> context.getString(R.string.fill_in_the_address_username_and_password)
            is SecureChannelException.Http -> describe(context, ConnectionProblem.ofHttpStatus(f.status), host)
            is SecureChannelException.MalformedResponse -> describe(context, ConnectionProblem.UnexpectedReply, host)
            else -> context.getString(R.string.couldnt_connect_to_the_server)
        }

        private fun describe(context: Context, problem: ConnectionProblem, host: String): String = when (problem) {
            ConnectionProblem.Offline -> context.getString(R.string.no_internet_connection)
            ConnectionProblem.HostNotFound -> context.getString(R.string.the_address_x_wasnt_found, host)
            ConnectionProblem.TimedOut -> context.getString(R.string.x_isnt_responding, host)
            ConnectionProblem.Refused -> context.getString(R.string.x_isnt_accepting_connections, host)
            ConnectionProblem.Interrupted -> context.getString(R.string.the_connection_to_x_was_interrupted, host)
            ConnectionProblem.CertificateMismatch -> context.getString(R.string.the_certificate_doesnt_match_the_domain_x, host)
            ConnectionProblem.CertificateExpired -> context.getString(R.string.the_certificate_for_x_has_expired_or, host)
            ConnectionProblem.CertificateUntrusted -> context.getString(R.string.the_certificate_for_x_isnt_trusted, host)
            ConnectionProblem.TlsFailed -> context.getString(R.string.couldnt_establish_an_https_connection_to_x, host)
            ConnectionProblem.Redirected -> context.getString(R.string.x_redirects_to_another_address, host)
            ConnectionProblem.AccessDenied -> context.getString(R.string.x_denied_access, host)
            ConnectionProblem.ServerDown -> context.getString(R.string.the_server_behind_x_is_unavailable, host)
            ConnectionProblem.UnexpectedReply -> context.getString(R.string.x_sent_an_unexpected_response, host)
        }

        /** Любая ошибка соединения — текстом для пользователя. */
        fun describe(context: Context, error: Throwable, host: String): String {
            if (error is SignInException) return error.text(context)
            if (error is SecureChannelException) return describe(context, error, host)
            return ConnectionProblem.of(error)?.let { describe(context, it, host) } ?: context.getString(R.string.couldnt_connect_to_the_server)
        }
    }
}

/** Корневое состояние: серверы, активная сессия, медиатеки, плеер. Одно на процесс, только с главного потока. */
class AppModel private constructor(private val context: Application) {
    val settings: SharedPreferences = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private val defaults get() = settings
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    var servers by mutableStateOf<List<ServerProfile>>(emptyList())
        private set
    var activeId by mutableStateOf<UUID?>(null)
        private set
    var player by mutableStateOf<Player?>(null)
        private set
    var capabilities by mutableStateOf(Capabilities.Baseline)
        private set

    /** Колонка, на которой играет музыка (трансляция poisq). null — играет телефон. */
    var castZone by mutableStateOf<SubsonicClient.CastZone?>(null)
        private set

    /** Колонки, разрешённые в poisq Studio. */
    var castZones by mutableStateOf<List<SubsonicClient.CastZone>>(emptyList())
        private set
    var libraries by mutableStateOf<List<MusicFolder>>(emptyList())
        private set
    var client by mutableStateOf<SubsonicClient?>(null)
        private set
    val homeLayout = HomeLayout(defaults)
    val tabLayout = TabBarLayout(defaults)
    val network = NetworkMonitor(context)
    val cache = CacheManager(defaults, scope)
    val equalizer = Equalizer(defaults)
    val podcasts = PodcastStore(defaults, scope)

    /** Сервер отвечает. Сеть может быть, а домашний сервер — недоступен (VPN, выключен). */
    var serverReachable by mutableStateOf(true)
        private set

    /** Короткая плашка «снова онлайн» после возвращения связи. */
    var showBackOnline by mutableStateOf(false)
        private set

    private var autoOfflineState by mutableStateOf(defaults.getBoolean("autoOffline", true))

    /** Автоматически переключаться на загрузки, когда нет сети или сервера. */
    var autoOffline: Boolean
        get() = autoOfflineState
        set(value) { autoOfflineState = value; defaults.edit { putBoolean("autoOffline", value) }; applyOfflineState() }

    private var cacheOnCellularState by mutableStateOf(defaults.getBoolean("cacheOnCellular", false))

    /** Кешировать ближайшие треки и в мобильной сети. */
    var cacheOnCellular: Boolean
        get() = cacheOnCellularState
        set(value) { cacheOnCellularState = value; defaults.edit { putBoolean("cacheOnCellular", value) } }

    private var downloadOnCellularState by mutableStateOf(defaults.getBoolean("downloadOnCellular", false))

    /** Скачивать на устройство и в мобильной сети. */
    var downloadOnCellular: Boolean
        get() = downloadOnCellularState
        set(value) { downloadOnCellularState = value; defaults.edit { putBoolean("downloadOnCellular", value) }; downloads.allowsCellular = value }

    private var downloadLimitState by mutableIntStateOf(defaults.getInt("downloadLimitGB", 0))

    /** Предел места под загрузки в гигабайтах; 0 — без ограничений. */
    var downloadLimitGB: Int
        get() = downloadLimitState
        set(value) { downloadLimitState = value; defaults.edit { putInt("downloadLimitGB", value) }; applyDownloadLimit() }

    /** Показывает окно «лимит загрузок исчерпан». */
    var downloadLimitReached by mutableStateOf(false)

    private var replayGainState by mutableStateOf(Player.ReplayGainMode.entries.getOrElse(defaults.getInt("replayGainMode", 0)) { Player.ReplayGainMode.Off })

    /** Выравнивание громкости. */
    var replayGainMode: Player.ReplayGainMode
        get() = replayGainState
        set(value) { replayGainState = value; defaults.edit { putInt("replayGainMode", value.ordinal) }; player?.replayGainMode = value }

    private var playbackQualityState by mutableStateOf(StreamQuality.fromRaw(defaults.getInt("playbackQuality", 0)) ?: StreamQuality.Original)

    /** Качество воспроизведения. Кеш подкачивает треки в том же качестве. */
    var playbackQuality: StreamQuality
        get() = playbackQualityState
        set(value) { playbackQualityState = value; defaults.edit { putInt("playbackQuality", value.raw) }; player?.streamQuality = value }

    private var downloadQualityState by mutableStateOf(StreamQuality.fromRaw(defaults.getInt("downloadQuality", 0)) ?: StreamQuality.Original)

    /** Качество новых загрузок (уже скачанное остаётся как есть). */
    var downloadQuality: StreamQuality
        get() = downloadQualityState
        set(value) { downloadQualityState = value; defaults.edit { putInt("downloadQuality", value.raw) } }

    private var scrobbleState by mutableStateOf(defaults.getBoolean("scrobbleEnabled", true))

    /** Отправлять на сервер «сейчас играет» и прослушанные песни (скробблинг). */
    var scrobbleEnabled: Boolean
        get() = scrobbleState
        set(value) { scrobbleState = value; defaults.edit { putBoolean("scrobbleEnabled", value) } }

    private var syncQueueState by mutableStateOf(defaults.getBoolean("syncQueueEnabled", true))

    /** Хранить очередь на сервере, чтобы продолжить с другого устройства. */
    var syncQueueEnabled: Boolean
        get() = syncQueueState
        set(value) { syncQueueState = value; defaults.edit { putBoolean("syncQueueEnabled", value) } }

    private val scrobbles = ScrobbleQueue()
    private var sessionSaveTask: Job? = null
    private var sessionTickTask: Job? = null
    private var lastServerSave = Instant.MIN
    private var pingClient: SubsonicClient? = null
    private var engine: PlaybackEngine? = null

    /** Защищённое соединение проверено последним обменом через канал (зелёная точка на главной). */
    var secureVerified by mutableStateOf(false)
        private set
    private var reachabilityTask: Job? = null
    private var lastOffline = false

    private var downloadedOnlyState by mutableStateOf(false)

    /** Режим «только загруженные»: музыка берётся с устройства, сеть не нужна. */
    var downloadedOnly: Boolean
        get() = downloadedOnlyState
        set(value) { downloadedOnlyState = value; applyOfflineState() }

    /** Работаем без сервера: вручную выбрано «Загруженные» либо нет связи (и включено автопереключение). */
    val offline by derivedStateOf { downloadedOnly || (autoOffline && (!network.isConnected || !serverReachable)) }

    /** Офлайн включился сам, а не по выбору пользователя. */
    val isAutoOffline: Boolean get() = offline && !downloadedOnly

    /** Альбом, который нужно открыть на текущей вкладке (например, из меню плеера). */
    var pendingAlbum by mutableStateOf<Album?>(null)
    var pendingArtist by mutableStateOf<Artist?>(null)
    var pendingPlaylist by mutableStateOf<Playlist?>(null)

    /** Песни, которые сейчас добавляют в плейлист (показывает окно выбора плейлиста). */
    var playlistTarget by mutableStateOf<PlaylistTarget?>(null)

    /** Растёт, когда нужно открыть полный экран плеера (нажатие на виджет). */
    var openPlayerRequest by mutableIntStateOf(0)

    /** Что показать в системном окне «Поделиться». */
    var shareText by mutableStateOf<String?>(null)

    /** Обмен музыкой: null, если сервер его не умеет или профиль без шифрования. */
    var sharing by mutableStateOf<SharingStatus?>(null)
        private set
    var shares by mutableStateOf<List<MusicShare>>(emptyList())
        private set
    var imports by mutableStateOf<List<MusicImport>>(emptyList())
        private set
    /** Куда администратор может добавить музыку из запросов. */
    var importLibraries by mutableStateOf<List<MusicLibrary>>(emptyList())
        private set
    /** Приглашение, которое открыли, вставили или отсканировали (показывает лист «Получить музыку»). */
    var receivedInvitation by mutableStateOf<ReceivedInvitation?>(null)
    /** Чем делятся (показывает лист «Поделиться»). */
    var sendTarget by mutableStateOf<SendTarget?>(null)

    /** Закреплённое на главной. */
    val pins = PinStore(defaults)
    val history = PlayHistoryStore()

    /** Растёт после изменения плейлистов — списки перезагружаются. */
    var playlistsVersion by mutableIntStateOf(0)
    private val covers = CoverCache(defaults)

    /** Отказы обычного входа и хосты защищённых профилей: одно хранилище на все клиенты приложения. */
    private val gate = PlainAccessGate(
        load = { defaults.getString("plainAccessRefused", null)?.lines().orEmpty().filter { it.isNotEmpty() } },
        save = { list -> defaults.edit { putString("plainAccessRefused", list.joinToString("\n")) } },
    )
    val downloads = DownloadManager(context, scope) { id -> withContext(Dispatchers.Main) { downloadClient(id) } }

    val isSignedIn: Boolean get() = player != null
    val activeServer: ServerProfile? get() = servers.firstOrNull { it.id == activeId }
    val serverName: String get() = activeServer?.name ?: "poisq"
    val selectedLibraryId: String? get() = activeServer?.libraryId

    /** Мост к системе у текущего плеера; сервис воспроизведения показывает его в шторке. */
    var bridge: NowPlayingBridge? = null
        private set
    var onBridgeChanged: ((NowPlayingBridge?) -> Unit)? = null

    private fun start() {
        downloads.allowsCellular = downloadOnCellular
        applyDownloadLimit()
        network.onChange = {
            castConfirmation.network(connected = network.isConnected, mobile = network.isMobile)
            scope.launch { checkServer() }
        }
        loadServers()
        guardSecureHosts()
        val saved = defaults.getString(ACTIVE_KEY, null)
        activeId = (servers.firstOrNull { it.id.toString() == saved } ?: servers.firstOrNull())?.id
        activeServer?.let(::connect)
    }

    fun string(@StringRes id: Int, vararg args: Any): String = context.getString(id, *args)
    fun songCount(count: Int): String = context.resources.getQuantityString(R.plurals.x_songs, count, count)

    // Серверы

    /** Спрашивает доступ к домашней сети, если он нужен текущему серверу: разрешение могли отозвать в настройках. */
    suspend fun prepareLocalNetwork() {
        val server = activeServer ?: return
        if (LocalNetwork.isMissing(context) && LocalNetwork.prepare(context, listOf(server.url) + server.alternateUrls)) checkServer()
    }

    private fun client(url: HttpUrl, username: String, password: String, headers: Map<String, String>, short: Boolean = false) =
        SubsonicClient(url, username, password, headers, if (short) shortHttp else PoisqHttp.client, gate)

    suspend fun signIn(
        name: String, address: String, username: String, password: String,
        headers: Map<String, String> = emptyMap(), alternates: List<String> = emptyList(), allowPlain: Boolean = false,
    ) {
        val user = username.trim()
        if (address.isBlank() || user.isEmpty() || password.isEmpty()) throw SignInException.EmptyFields()
        // До любого сетевого запроса: на известный защищённый адрес пароль обычным входом не отправляем.
        rejectSecureAddresses(listOf(address) + alternates)
        val url = verify(address, user, password, headers, allowPlain)
        val title = name.trim()
        val alt = parseAlternates(alternates)
        // Тот же сервер и пользователь — обновляем.
        val known = servers.firstOrNull { it.url == url && it.username == user }
        val profile = known?.copy(name = title.ifEmpty { known.name }, alternateUrls = alt, headerNames = headers.keys.sorted())
            ?: ServerProfile(name = title.ifEmpty { url.host }, url = url, username = user, alternateUrls = alt, headerNames = headers.keys.sorted())
        if (!Keystore.save(password, profile.id.toString())) throw SignInException.Unreachable()
        ServerHeaders.save(headers, profile.id)
        servers = if (known != null) servers.map { if (it.id == profile.id) profile else it } else servers + profile
        saveServers()
        if (profile.id == activeId && player != null) {
            player?.stop()                             // пароль или заголовки могли смениться: старое соединение их не знает
            connect(profile)
        } else {
            switchServer(profile.id)
        }
    }

    /** Обычный профиль не может вести на адрес защищённого: учётные данные ушли бы в обход канала. */
    private fun rejectSecureAddresses(addresses: List<String>) {
        if (addresses.flatMap(ServerUrl::candidates).any { secureProfile(it.host) != null }) throw SignInException.SecureAddress()
    }

    /**
     * Для формы входа, до логина и пароля: предложить ли по этому адресу ключ сервера и обязателен ли он.
     * null — обычный сервер или он не ответил: форма остаётся как есть, причину покажет сам вход.
     */
    suspend fun secureOffer(address: String, username: String, headers: Map<String, String>): SignInException? {
        val url = ServerUrl.candidates(address).firstOrNull() ?: return null
        if (secureProfile(url.host) != null) return SignInException.SecureAddress()
        return try {
            if (!LocalNetwork.prepare(context, listOf(url))) return null
            secureOffer(client(url, username.trim(), "", headers), url, headers)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
    }

    private suspend fun secureOffer(client: SubsonicClient, url: HttpUrl, headers: Map<String, String>): SignInException? = when {
        client.plainSignInPolicy() == PlainSignInPolicy.SecureRequired -> SignInException.SecureRequired()
        SecureChannel.isOffered(url, headers) -> SignInException.SecureAvailable()
        else -> null
    }

    /** Защищённый профиль с этим хостом (без учёта схемы и порта). */
    fun secureProfile(host: String): ServerProfile? {
        val wanted = ServerUrl.canonicalHost(host)
        return servers.firstOrNull { p -> p.secure?.pairing?.let { ServerUrl.canonicalHost(it.origin.host) } == wanted }
    }

    /**
     * Защищённый вход: канал [channel] уже подтверждён формой, логин и пароль уходят только внутри него.
     * [profileId] — тот же, под которым канал хранит токен устройства в Keystore.
     */
    suspend fun signInSecure(profileId: UUID, name: String, channel: SecureChannel, username: String, password: String) {
        val user = username.trim()
        val pairing = channel.pairing
        val host = pairing.origin.host
        if (user.isEmpty() || password.isEmpty()) throw SignInException.EmptyFields()
        if (!channel.hasValidSession) throw SignInException.Secure(SecureChannelException.HandshakeFailed(), host)
        try {
            channel.signIn(user, password, deviceName())
        } catch (e: CancellationException) {
            throw e
        } catch (e: SecureChannelException) {
            throw SignInException.Secure(e, host)
        } catch (e: Exception) {
            throw ConnectionProblem.of(e)?.let { SignInException.Connection(it, host) } ?: SignInException.Unreachable()
        }
        val record = SecurePairingRecord(pairing.code, channel.certificate?.rawValue?.toHexString(), channel.acceptedEpoch)
        // Тот же аккаунт той же установки входит заново — прежний профиль заменяется.
        for (old in servers) {
            if (old.secure?.pairing?.installationId == pairing.installationId && old.username == user && old.id != profileId) removeServer(old.id)
        }
        servers = servers + ServerProfile(profileId, name.trim().ifEmpty { host }, pairing.origin, user, secure = record)
        saveServers()
        switchServer(profileId)
    }

    /** Имя телефона из настроек системы; его показывает poisq Studio в списке устройств. */
    private fun deviceName(): String =
        Settings.Global.getString(context.contentResolver, Settings.Global.DEVICE_NAME)?.takeIf { it.isNotBlank() } ?: Build.MODEL

    /** Сохраняет обновлённый сертификат и эпоху защищённого профиля (ротация рабочего ключа). */
    private fun persistSecureState(profileId: UUID, channel: SecureChannel) {
        val profile = servers.firstOrNull { it.id == profileId } ?: return
        val record = profile.secure ?: return
        val fresh = record.copy(certificate = channel.certificate?.rawValue?.toHexString(), acceptedEpoch = channel.acceptedEpoch)
        if (fresh == record) return
        updateProfile(profileId) { it.copy(secure = fresh) }
    }

    private fun updateProfile(id: UUID, change: (ServerProfile) -> ServerProfile) {
        servers = servers.map { if (it.id == id) change(it) else it }
        saveServers()
    }

    /**
     * Проверяет доступность и логин/пароль, возвращает рабочий адрес.
     * Без схемы в адресе пробуем только https.
     */
    private suspend fun verify(address: String, user: String, password: String, headers: Map<String, String>, allowPlain: Boolean): HttpUrl {
        val candidates = ServerUrl.candidates(address)
        if (candidates.isEmpty()) throw SignInException.BadAddress()
        if (!LocalNetwork.prepare(context, candidates)) throw SignInException.LocalNetworkDenied()   // без доступа ответа не будет, только долгое ожидание
        var last: SignInException = SignInException.Unreachable()
        for (url in candidates) {
            try {
                val client = client(url, user, password, headers)
                // Наш сервер с Secure Transport: сначала предлагаем QR, пароль без согласия не отправляем.
                secureOffer(client, url, headers)?.let { if (!allowPlain || it !is SignInException.SecureAvailable) throw it }
                client.ping()
                return url
            } catch (e: CancellationException) {
                throw e
            } catch (e: SignInException) {
                throw e
            } catch (e: SubsonicException) {
                last = when {
                    e is SubsonicException.Server && (e.code == 40 || e.code == 41) -> throw SignInException.BadCredentials()
                    e is SubsonicException.SecureRequired -> throw SignInException.SecureRequired()
                    e is SubsonicException.Http && (e.status == 401 || e.status == 403) -> throw SignInException.BadCredentials()
                    else -> SignInException.NotSubsonic()
                }
            } catch (e: IOException) {
                val problem = ConnectionProblem.of(e)
                last = if ("://" !in address && (problem == null || problem == ConnectionProblem.Refused || problem == ConnectionProblem.TlsFailed)) {
                    // Схему подставили сами — подсказываем, как явно выбрать http, но сами на него не переходим.
                    SignInException.HttpsUnreachable()
                } else {
                    problem?.let { SignInException.Connection(it, url.host) } ?: SignInException.Unreachable()
                }
            } catch (_: Exception) {
                last = SignInException.NotSubsonic()
            }
        }
        throw last
    }

    /**
     * Какая часть трека уже на устройстве — для затемнения полосы прокрутки: загруженный трек целиком, иначе кеш.
     * Играющий потоком трек показывает загруженное плеером, если его больше, чем в кеше.
     * null — ничего не известно (кеш выключен или трек ещё не начал качаться).
     */
    fun bufferedFraction(song: Song): Double? {
        val sid = activeId ?: return null
        val client = client ?: return null
        if (downloads.isDownloaded(song, sid)) return 1.0
        val cached = cache.fraction(song, sid, cacheQuality(client))
        val streamed = player?.streamBuffered(song) ?: return cached
        return maxOf(cached ?: 0.0, streamed)
    }

    /**
     * Сколько следующих треков подкачивать. Подкачка идёт сразу за загрузкой играющего трека одной «пачкой»:
     * модем просыпается один раз и потом надолго засыпает. Wi-Fi — три трека (переходы мгновенные, обрывы не страшны),
     * сотовая сеть — один (переход без ожидания, но без лишнего трафика), экономия трафика или энергии — ни одного.
     */
    private val prefetchDepth: Int
        get() = when {
            network.isConstrained || context.getSystemService(PowerManager::class.java).isPowerSaveMode -> 0
            network.isExpensive -> 1
            else -> 3
        }

    /** Подкачка следующих треков, отложенная до того, как играющий трек скачан целиком. */
    private var deferredPrefetch: Pair<String, () -> Unit>? = null

    /**
     * Трек качается один раз общей загрузкой, плеер играет из неё, готовый файл становится кешем:
     * у защищённого профиля всегда (файл по билету, запасной путь — канал), у обычного — в исходном качестве.
     * Перекодированный поток и радио идут обычным сетевым потоком.
     */
    private fun attachMedia(engine: ExoPlayerEngine, client: SubsonicClient, sid: UUID) {
        if (client.channel != null) engine.secureMedia = client
        // Все адреса профиля, а не только текущий: в очереди могут стоять ссылки, собранные до перехода на запасной.
        val addresses = servers.firstOrNull { it.id == sid }?.let { listOf(it.url) + it.alternateUrls } ?: listOf(client.baseUrl)
        fun own(url: String): Boolean = url.toHttpUrlOrNull()?.let { u -> addresses.any { ServerUrl.sameOrigin(u, it) } } == true
        engine.isServerUrl = ::own
        engine.cacheSlot = slot@{ url ->
            val uri = Uri.parse(url)
            if (uri.isOpaque) return@slot null
            val id = uri.getQueryParameter("id") ?: return@slot null
            // Только трек своего сервера в исходном качестве: у перекодированного размер заранее неизвестен.
            if (client.channel == null &&
                (playbackQuality != StreamQuality.Original || !own(url) || uri.path?.endsWith("/rest/stream") != true)
            ) return@slot null
            val suffix = player?.song(url)?.suffix ?: uri.getQueryParameter("suffix")
            cache.slot(id, suffix, sid, store = cacheOnCellular || !network.isExpensive)
        }
        engine.onTrackDownloaded = { url ->
            cache.didStore()
            val pending = deferredPrefetch
            if (pending != null && pending.first == Uri.parse(url).takeIf { it.isHierarchical }?.getQueryParameter("id")) {
                deferredPrefetch = null
                pending.second()
            }
        }
    }

    /** Канал отдаёт только исходный файл, поэтому кеш защищённого профиля всегда хранит оригинал. */
    private fun cacheQuality(client: SubsonicClient) = if (client.channel == null) playbackQuality else StreamQuality.Original

    /** Изменение имени, адреса, логина и пароля. Пустой пароль — оставить прежний. */
    suspend fun updateServer(
        id: UUID, name: String, address: String, username: String, password: String,
        alternates: List<String> = emptyList(), headers: Map<String, String>? = null,
    ) {
        val old = servers.firstOrNull { it.id == id } ?: return
        // Защищённый профиль привязан к ключу из QR: менять в нём можно только имя.
        if (old.isSecure) return renameServer(id, name)
        val user = username.trim()
        val effectivePassword = password.ifEmpty { Keystore.load(id.toString()).orEmpty() }
        if (user.isEmpty() || address.isBlank() || effectivePassword.isEmpty()) throw SignInException.EmptyFields()

        rejectSecureAddresses(listOf(address) + alternates)
        val alt = parseAlternates(alternates)
        val oldHeaders = ServerHeaders.load(id)
        val newHeaders = headers ?: oldHeaders
        val first = ServerUrl.candidates(address).firstOrNull()
        val connectionChanged = password.isNotEmpty() || user != old.username || first != old.url || newHeaders != oldHeaders || alt != old.alternateUrls
        var url = old.url
        if (connectionChanged) {
            url = verify(address, user, effectivePassword, newHeaders, allowPlain = first?.host == old.url.host)
            if (!Keystore.save(effectivePassword, id.toString())) throw SignInException.Unreachable()
            ServerHeaders.save(newHeaders, id)
        }
        // Список мог измениться за время запроса.
        updateProfile(id) { p ->
            val title = name.trim().ifEmpty { p.name }
            if (!connectionChanged) p.copy(name = title)
            else p.copy(
                name = title, url = url, username = user, alternateUrls = alt, headerNames = newHeaders.keys.sorted(),
                // Другой сервер — старый выбор не подходит.
                libraryId = if (url == p.url) p.libraryId else null, aliases = if (url == p.url) p.aliases else emptyMap(),
            )
        }
        val profile = servers.firstOrNull { it.id == id } ?: return
        if (connectionChanged && id == activeId) player?.stop()
        if (user != old.username) deleteAccountData(id)          // чужие очередь и прослушивания новому пользователю не нужны
        if (connectionChanged && id == activeId) connect(profile)
    }

    fun switchServer(id: UUID) {
        val profile = servers.firstOrNull { it.id == id } ?: return
        if (id == activeId && player != null) return
        saveSession()
        player?.stop()
        activeId = id
        defaults.edit { putString(ACTIVE_KEY, id.toString()) }
        connect(profile)
    }

    fun removeServer(id: UUID) {
        servers.firstOrNull { it.id == id }?.secure?.pairing?.let { pairing ->
            // Токен стираем сразу, даже без сети; отзыв в Studio идёт следом с копией в памяти.
            val stored = SecureCredentialKeystore(id)
            val channel = SecureChannel(pairing, SecureCredentialMemory(stored.loadCredential()))
            stored.deleteCredential()
            scope.launch { runCatching { channel.signOut() } }
        }
        Keystore.delete(id.toString())
        ServerHeaders.save(emptyMap(), id)
        defaults.edit { remove(PinStore.key(id)) }
        covers.clear()                         // обложки удалённого сервера не нужны
        downloads.removeAll(id)
        cache.clear(id)
        deleteAccountData(id)
        val wasActive = id == activeId
        servers = servers.filter { it.id != id }
        if (servers.isEmpty()) {
            podcasts.clear()
            RecentSearches(defaults).clear()
        }
        saveServers()
        if (!wasActive) return
        player?.stop()
        disconnect()
        onBridgeChanged?.invoke(null)
        activeId = null
        defaults.edit { remove(ACTIVE_KEY) }
        servers.firstOrNull()?.let { switchServer(it.id) }
    }

    /** Данные аккаунта: очередь, неотправленные прослушивания, история, главный экран. */
    private fun deleteAccountData(id: UUID) {
        SessionStore.delete(id)
        scrobbles.removeAll(id)
        PlayHistoryStore.delete(id)
        HomeSnapshot.delete(id)
    }

    fun renameServer(id: UUID, name: String) {
        val trimmed = name.trim()
        if (trimmed.isNotEmpty()) updateProfile(id) { it.copy(name = trimmed) }
    }

    /** Клиент для загрузок: у активного сервера — его собственный (одна сессия канала), у остальных — отдельный. */
    private fun downloadClient(id: UUID): SubsonicClient? =
        if (id == activeId) client else servers.firstOrNull { it.id == id }?.let(::makeClient)

    /** null — войти не с чем: нет пароля в Keystore или QR сопряжения не читается. */
    private fun makeClient(profile: ServerProfile): SubsonicClient? {
        val record = profile.secure
        if (record != null) {
            // Защищённый профиль: всё идёт через канал, пароля на устройстве нет.
            val pairing = record.pairing ?: return null
            val certificate = record.certificate?.let { runCatching { it.hexToByteArray() }.getOrNull() }
            return SubsonicClient(SecureChannel(pairing, SecureCredentialKeystore(profile.id), certificate, record.acceptedEpoch), profile.username)
        }
        val password = Keystore.load(profile.id.toString()) ?: return null
        return client(profile.url, profile.username, password, ServerHeaders.load(profile.id))
    }

    /** Сервера больше нет или войти на него нечем: плеер прежнего сервера не должен остаться под новым именем. */
    private fun disconnect() {
        reachabilityTask?.cancel()
        sessionTickTask?.cancel()
        sessionSaveTask?.cancel()
        deferredPrefetch = null
        cache.stopPrefetch()
        engine?.release()
        engine = null
        pingClient = null
        player = null
        client = null
        libraries = emptyList()
        capabilities = Capabilities.Baseline
        sharing = null
        shares = emptyList()
        imports = emptyList()
        importLibraries = emptyList()
        castZone = null
        castZones = emptyList()
        bridge = null
    }

    private fun connect(profile: ServerProfile) {
        disconnect()
        val client = makeClient(profile) ?: run { onBridgeChanged?.invoke(null); return }
        val sid = profile.id
        val pingClient = if (client.channel != null) client else client(profile.url, profile.username, Keystore.load(sid.toString()).orEmpty(), client.headers, short = true)
        pins.load(sid)
        val engine = ExoPlayerEngine(context, scope)
        engine.requestHeaders = client.headers
        attachMedia(engine, client, sid)
        prewarmStartupCovers(sid)
        equalizer.attach(engine)
        this.engine = engine
        val player = Player(client, engine, defaults, scope)
        player.equalizer = equalizer
        player.libraryId = profile.libraryId
        player.localUrlProvider = { song -> downloads.localUrl(song, sid) }
        player.streamQuality = playbackQuality
        player.replayGainMode = replayGainMode
        player.cachedUrlProvider = { song -> cache.url(song, sid, cacheQuality(client)) }
        // Без сети играем загруженное.
        player.offlineSongsProvider = { if (offline) downloads.songs(sid) else null }
        player.onTrackChange = { current, upcoming ->
            deferredPrefetch = null
            if (!offline && (cacheOnCellular || !network.isExpensive)) {
                val quality = cacheQuality(client)
                val isDownloaded = { song: Song -> downloads.isDownloaded(song, sid) }
                // Играющий трек качает сам плеер (одной загрузкой, сразу в кеш). Следующие подкачиваются, когда он скачан,
                // — иначе загрузки делили бы связь и звук ждал.
                val next = upcoming.take(prefetchDepth)
                val prefetch = { cache.prefetch(next, client, sid, quality, isDownloaded) }
                if (isDownloaded(current) || cache.fraction(current, sid, quality) == 1.0) {
                    prefetch()
                } else {
                    cache.stopPrefetch()          // подкачка прежних «следующих» не делит связь с играющим треком
                    deferredPrefetch = current.id to prefetch
                }
            }
        }
        player.onNowPlaying = { song ->
            if (scrobbleEnabled && !offline) attempt { client.scrobble(song.id, submission = false) }
        }
        history.load(sid)
        player.onListened = { song, started ->
            history.record(song, started, sid)
            if (scrobbleEnabled) {
                scrobbles.add(sid, song.id, started)
                scope.launch { flushScrobbles() }
            }
        }
        player.holdCastStart = ::holdCastStart
        player.onCastFailed = {
            castZone?.let { zone ->
                SystemAlert.show(string(R.string.x_isnt_playing, zone.name), string(R.string.try_again_or_pick_another_speaker),
                    listOf(SystemAlert.Action(string(R.string.ok), SystemAlert.Style.Cancel)))
            }
        }
        player.onSessionChange = {
            if (this.player?.isPlaying == true) castConfirmation.touch()
            scheduleSessionSave()
        }
        val bridge = NowPlayingBridge(player)
        // Тот же размер, что у экрана плеера: второй раз не качается.
        bridge.artworkUri = { song -> song.coverArt?.let { coverUri(it, CoverProvider.FULL) } }
        bridge.onActivate = { PlaybackService.start(context) }
        bridge.onCastVolume = ::setCastVolume
        player.bridge = bridge
        this.bridge = bridge
        this.pingClient = pingClient
        this.client = client
        this.player = player
        onBridgeChanged?.invoke(bridge)
        sessionTickTask = scope.launch {                       // пока играет — сохраняем место каждые 30 секунд
            while (isActive) {
                delay(30.seconds)
                // Только на устройство: на сервер очередь уходит при событиях (смена трека, пауза, уход в фон),
                // иначе модем просыпался бы каждые 30 секунд.
                if (player.isPlaying) {
                    castConfirmation.touch()
                    saveSession(toServer = false)
                }
            }
        }
        scope.launch { restoreSession(player, client, sid) }
        secureVerified = false
        startReachability()
        scope.launch {
            val caps = client.detectCapabilities()
            if (this@AppModel.client !== client) return@launch       // за время запроса сервер могли сменить
            capabilities = caps
            reloadLibraries()
        }
    }

    /** Необязательный запрос: ошибка сети или сервера ничего не меняет. */
    private fun attempt(block: suspend () -> Unit): Job = scope.launch { quietly { block() } }

    /** Обновить список колонок (окно выбора колонок). */
    suspend fun loadCastZones() {
        val client = client
        if (client == null || !capabilities.hasCast) { castZones = emptyList(); return }
        val zones = quietly { client.castZones() }
        if (zones != null && this.client === client) castZones = zones
    }

    /** Перенести воспроизведение на колонку или обратно на телефон (null). Очередь и место сохраняются, игравшее продолжает играть. */
    fun cast(zone: SubsonicClient.CastZone?) {
        if (zone?.id == castZone?.id) return
        if (zone == null) return switchOutput(null)
        // В мобильной сети колонка, скорее всего, в другом месте: подключаемся только с согласия. На Wi-Fi выбор и есть согласие.
        if (!network.isMobile) {
            castConfirmation.grant(mobile = false)
            return switchOutput(zone)
        }
        askCastStart(string(R.string.connect_to_x, zone.name), string(R.string.looks_like_youre_not_at_home), string(R.string.connect), phone = null) { switchOutput(zone) }
    }

    private fun switchOutput(zone: SubsonicClient.CastZone?) {
        val player = player ?: return
        val client = client ?: return
        val sid = activeId ?: return
        if (zone?.id == castZone?.id) return
        val wasPlaying = player.isPlaying
        val new: PlaybackEngine = if (zone != null) {
            CastEngine(client, zone.id, scope).apply { onVolumeChanged = { castVolumeReported(it, zone.id) } }
        } else {
            ExoPlayerEngine(context, scope).also {
                it.requestHeaders = client.headers
                attachMedia(it, client, sid)
            }
        }
        val old = engine
        equalizer.attach(new)
        engine = new
        player.useEngine(new, casting = zone != null)
        old?.release()
        castZone = zone
        bridge?.castVolume = zone?.volume?.takeIf { it >= 0 }
        if (wasPlaying) player.resume()
    }

    private val castConfirmation = CastConfirmation()

    /** Колонка выбрана, но давно молчит или телефон сменил сеть: спрашиваем на любой сети, а действие держим до ответа. */
    private fun holdCastStart(action: () -> Unit): Boolean {
        val zone = castZone ?: return false
        if (!castConfirmation.needed()) return false
        val message = when {
            !castConfirmation.networkChanged -> R.string.the_speaker_has_been_quiet_for_a
            network.isMobile -> R.string.looks_like_youve_left_home
            else -> R.string.youre_back_on_wi_fi
        }
        askCastStart(string(R.string.play_on_x, zone.name), string(message), string(R.string.on_speaker), phone = { cast(null); action() }, speaker = action)
        return true
    }

    private fun askCastStart(title: String, message: String, button: String, phone: (() -> Unit)?, speaker: () -> Unit) {
        val server = client
        // Пока вопрос на экране, могли сменить сервер: тогда ответ уже ни к чему не относится.
        SystemAlert.show(title, message, listOfNotNull(
            SystemAlert.Action(button) {
                if (client === server) {
                    castConfirmation.grant(mobile = network.isMobile)
                    speaker()
                }
            },
            phone?.let { SystemAlert.Action(string(R.string.on_this_phone)) { if (client === server) it() } },
            SystemAlert.Action(string(R.string.cancel), SystemAlert.Style.Cancel),
        ))
    }

    /**
     * Громкость, которую ещё надо отправить на колонку, и идёт ли отправка. При перетаскивании ползунка значения
     * идут часто: отправляем по одному запросу за раз и всегда последнее значение, чтобы старый запрос не обогнал новый.
     */
    private var castVolumeTarget: Int? = null
    private var castVolumeSending = false
    private var castVolumeTouched = Long.MIN_VALUE / 2

    /** Громкость колонки 0…100. */
    fun setCastVolume(volume: Int) {
        val client = client ?: return
        val zone = castZone ?: return
        val value = volume.coerceIn(0, 100)
        storeCastVolume(value, zone.id)
        castVolumeTouched = SystemClock.elapsedRealtime()
        castVolumeTarget = value
        if (castVolumeSending) return
        castVolumeSending = true
        scope.launch {
            while (true) {
                val next = castVolumeTarget ?: break
                if (castZone?.id != zone.id || this@AppModel.client !== client) break
                castVolumeTarget = null
                quietly { client.castControl(zone.id, "volume", volume = next) }
            }
            castVolumeTarget = null
            castVolumeSending = false
            castVolumeTouched = SystemClock.elapsedRealtime()
        }
    }

    /**
     * Громкость из опроса колонки (могли поменять в Music Assistant или другим пультом).
     * Пока своя ещё в пути или только что отправлена, опрос сообщает старое значение — его не берём.
     */
    private fun castVolumeReported(volume: Int, zone: String) {
        if (castZone?.id != zone || castVolumeSending || SystemClock.elapsedRealtime() - castVolumeTouched <= 2000) return
        storeCastVolume(volume, zone)
    }

    private fun storeCastVolume(volume: Int, zone: String) {
        castZone?.let { if (it.id == zone && it.volume != volume) castZone = it.copy(volume = volume) }
        castZones = castZones.map { if (it.id == zone) it.copy(volume = volume) else it }
        if (castZone?.id == zone) bridge?.castVolume = volume.takeIf { it >= 0 }
    }

    /** «Поделиться песней»: ссылка с сервера, если он умеет шары; иначе текст «Название — Исполнитель». */
    suspend fun share(song: Song) {
        val text = listOfNotNull(song.title, song.displayArtist).joinToString(" — ")
        val link = quietly { client?.createShare(song.id) }
        shareText = listOfNotNull(text, link).joinToString("\n")
    }

    // Обмен музыкой

    val canSendMusic: Boolean get() = sharing?.send == true && !offline

    /** Разрешена ли отправка и сколько запросов ждёт решения: раз в минуту, пока приложение на экране. Ошибка связи прежнего ответа не стирает. */
    suspend fun refreshSharing() {
        val client = client ?: return
        val channel = client.channel ?: return
        if (offline) return
        try {
            val status = channel.sharingStatus()
            if (this.client === client) sharing = status
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (e is SharingException && e.code == SharingException.Code.Unsupported && this.client === client) sharing = null
        }
    }

    /** Возвращает false, если список получить не удалось: прежний остаётся. */
    suspend fun loadShares(): Boolean {
        val client = client ?: return false
        val list = quietly { client.channel?.shares() } ?: return false
        if (this.client !== client) return false
        shares = list
        return true
    }

    suspend fun loadImports(): Boolean {
        val client = client ?: return false
        val reply = quietly { client.channel?.musicImports() } ?: return false
        if (this.client !== client) return false
        imports = reply.imports
        reply.libraries?.let { importLibraries = it }
        return true
    }

    /** «Показать альбом» из плеера. */
    suspend fun showAlbum(song: Song) {
        val id = song.albumId ?: return
        quietly { client?.album(id) }?.let { pendingAlbum = it.first }
    }

    /** «Показать артиста» из плеера и меню. */
    fun showArtist(song: Song) {
        pendingArtist = Artist(id = song.artistId ?: return, name = song.artist ?: return)
    }

    // Связь и офлайн

    /** Проверка, отвечает ли сервер. Ошибку сети считаем недоступностью; ответ сервера (даже «ошибка») — доступностью. */
    suspend fun checkServer() {
        val pingClient = pingClient ?: return
        val profileId = activeId ?: return
        // За время запроса сервер могли сменить: ответ прежнего ничего не говорит о новом.
        fun stale() = this.pingClient !== pingClient
        if (!network.isConnected) { setReachable(false); secureVerified = false; return }
        val channel = pingClient.channel
        if (channel != null) {
            // Был успешный обмен за последнюю минуту — он уже доказал и связь, и шифрование: радио лишний раз не будим.
            val last = channel.lastVerified
            if (last != null && Duration.between(last, Instant.now()).seconds < 55) {
                secureVerified = true
                setReachable(true)
                return
            }
        }
        try {
            pingClient.ping()
            if (channel != null) persistSecureState(profileId, channel)
            if (stale()) return
            if (channel != null) secureVerified = channel.lastVerified != null
            setReachable(true)
            returnToPrimaryIfPossible()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (stale()) return
            when {
                e is SecureChannelException -> {
                    // Ключ не прошёл проверку, ответ не расшифровался или устройство отозвано — соединение не считается защищённым.
                    secureVerified = false
                    // Ответ пришёл — сервер доступен; ошибка 5xx за CDN означает, что Studio сейчас недоступен.
                    setReachable(!(e is SecureChannelException.Http && e.status >= 500))
                }
                e is IOException -> { secureVerified = false; failover().let { if (!stale()) setReachable(it) } }
                e is SubsonicException.Http && (e.status >= 500 || e.status == 404) || e is SubsonicException.Decoding ->
                    failover().let { if (!stale()) setReachable(it) }
                e is SubsonicException.SecureRequired -> plainAccessRefused(pingClient)
                else -> setReachable(true)
            }
        }
    }

    /**
     * Адрес принимает только защищённый вход. Без токена спрашиваем, не выключили ли режим; иначе пробуем запасной
     * (домашний) адрес, а если его нет — объясняем, что делать.
     */
    private suspend fun plainAccessRefused(pingClient: SubsonicClient) {
        val allowed = quietly { pingClient.plainSignInPolicy() } == PlainSignInPolicy.Allowed
        val answered = allowed && quietly { pingClient.ping(); true } == true || failover()
        if (this.pingClient !== pingClient) return
        setReachable(answered)
        val id = activeId
        if (answered || id == null || secureNoticeShown == id || !SystemAlert.isForeground) return
        secureNoticeShown = id
        SystemAlert.show(string(R.string.secure_sign_in_required), string(R.string.this_server_accepts_only_the_secure_connection), listOf(
            SystemAlert.Action(string(R.string.cancel), SystemAlert.Style.Cancel),
            SystemAlert.Action(string(R.string.scan_poisq_qr)) { qrSignInRequested = true },
        ))
    }

    /** Просьба открыть форму входа сразу со сканером QR. */
    var qrSignInRequested by mutableStateOf(false)
    private var secureNoticeShown: UUID? = null

    /** Основной адрес не отвечает — пробуем запасные по порядку. Нашли живой — переключаем клиент на него на лету. */
    private suspend fun failover(): Boolean {
        val profile = activeServer ?: return false
        val client = client ?: return false
        val pingClient = pingClient ?: return false
        if (profile.isSecure || profile.alternateUrls.isEmpty()) return false
        val password = Keystore.load(profile.id.toString()) ?: return false
        val headers = ServerHeaders.load(profile.id)
        for (url in listOf(profile.url) + profile.alternateUrls) {
            if (url == client.baseUrl || secureProfile(url.host) != null) continue
            if (answers(client(url, profile.username, password, headers, short = true))) {
                client.setBaseUrl(url)
                pingClient.setBaseUrl(url)
                return true
            }
        }
        return false
    }

    /** Ответ сервера (даже «ошибка») — это живой адрес; сетевая ошибка — нет. */
    private suspend fun answers(c: SubsonicClient): Boolean = try {
        if (c.plainSignInPolicy() == PlainSignInPolicy.SecureRequired) false      // до отправки токена
        else { c.ping(); true }
    } catch (e: CancellationException) {
        throw e
    } catch (e: Exception) {
        !(e is IOException || e is SubsonicException.Decoding || e is SubsonicException.SecureRequired ||
            e is SubsonicException.Http && (e.status >= 500 || e.status == 404))
    }

    /** Когда работаем на запасном адресе, а основной ожил — возвращаемся на основной. */
    private suspend fun returnToPrimaryIfPossible() {
        val profile = activeServer ?: return
        val client = client ?: return
        val pingClient = pingClient ?: return
        if (profile.isSecure || client.baseUrl == profile.url) return
        val password = Keystore.load(profile.id.toString()) ?: return
        if (answers(client(profile.url, profile.username, password, ServerHeaders.load(profile.id), short = true))) {
            client.setBaseUrl(profile.url)
            pingClient.setBaseUrl(profile.url)
        }
    }

    private fun setReachable(value: Boolean) {
        val returned = value && !serverReachable
        serverReachable = value
        applyOfflineState()
        // Приложение запустили без связи: список медиатек ещё не загружен.
        if (returned && libraries.isEmpty()) scope.launch { reloadLibraries() }
        if (value) scope.launch { flushScrobbles() }          // связь вернулась — досылаем прослушанное офлайн
    }

    /**
     * Приложение на экране или нет. В фоне сервер не проверяется по таймеру: каждая проверка будит модем,
     * а связь и так видна по смене сети и по ошибкам самих запросов. На экране — раз в минуту.
     */
    fun setForeground(active: Boolean) {
        SystemAlert.isForeground = active
        if (active == isForeground) return
        isForeground = active
        if (active) {
            startReachability()
            downloads.resume()
        } else {
            reachabilityTask?.cancel()
            reachabilityTask = null
        }
    }
    private var isForeground = false

    /** Раз в минуту, а при пропавшем сервере каждые несколько секунд, проверяем, не вернулся ли он. */
    private fun startReachability() {
        reachabilityTask?.cancel()
        if (!isForeground) return
        reachabilityTask = scope.launch {
            while (isActive) {
                checkServer()
                refreshSharing()
                delay(if (serverReachable) 60.seconds else 6.seconds)
            }
        }
    }

    /** Реагирует на смену офлайн-состояния: перестраивает очередь и показывает плашку возврата. */
    private fun applyOfflineState() {
        val now = offline
        if (now == lastOffline) return
        val wasAuto = lastOffline && !downloadedOnly
        lastOffline = now
        player?.offlineChanged(now)
        if (!now && wasAuto) {
            showBackOnline = true
            scope.launch { delay(3.seconds); showBackOnline = false }
        }
    }

    // Скробблинг и сессия

    private suspend fun flushScrobbles() {
        val client = client ?: return
        val sid = activeId ?: return
        if (!offline) scrobbles.flush(client, sid)
    }

    /** Сохраняет сессию не чаще раза в пару секунд (смена трека, пауза и перемотка приходят пачками). */
    private fun scheduleSessionSave() {
        sessionSaveTask?.cancel()
        sessionSaveTask = scope.launch {
            delay(2.seconds)
            saveSession()
        }
    }

    /** Пишет сессию на устройство, а при включённой синхронизации — и на сервер (не чаще раза в 20 секунд). */
    fun saveSession(toServer: Boolean = true) {
        val player = player ?: return
        val sid = activeId ?: return
        val snapshot = player.snapshot() ?: return
        SessionStore.save(snapshot, sid)
        val client = client ?: return
        val now = Instant.now()
        if (!toServer || !syncQueueEnabled || offline || lastServerSave > now.minusSeconds(20)) return
        lastServerSave = now
        val ids = snapshot.songs.map { it.id }
        attempt { client.savePlayQueue(ids, ids.firstOrNull(), (snapshot.position * 1000).toLong()) }
    }

    /** При запуске поднимает последнюю сессию: из файла на устройстве или, если на сервере она новее (играли на другом устройстве), с сервера. */
    private suspend fun restoreSession(player: Player, client: SubsonicClient, sid: UUID) {
        val local = SessionStore.load(sid)
        var chosen = local
        val remote = if (syncQueueEnabled && !offline) quietly { client.playQueue() } else null
        val changed = remote?.changed
        if (remote != null && changed != null && changed > Instant.ofEpochMilli(local?.savedAt ?: 0).plusSeconds(10)) {
            // Сервер новее: берём его очередь с текущего трека (то, что уже прослушано, не нужно).
            val start = remote.songs.indexOfFirst { it.id == remote.current }.coerceAtLeast(0)
            chosen = PlayerSnapshot(remote.songs.drop(start), remote.positionMs / 1000.0, local?.shuffleOn ?: false,
                local?.repeatMode ?: RepeatMode.Off, endless = false, savedAt = changed.toEpochMilli(), favoriteOverrides = local?.favoriteOverrides)
        }
        if (chosen == null || this.player !== player) return       // за время запроса сервер могли сменить
        player.restore(chosen)
        covers.prewarm(chosen.songs.take(6).mapNotNull { it.coverArt }.map { coverKey(sid, it, 200) })
    }

    // Обложки

    private fun coverSize(pixels: Int): Int = COVER_SIZES.firstOrNull { it >= pixels } ?: COVER_SIZES.last()
    private fun coverKey(server: UUID, id: String, size: Int) = "${server}_${id}_$size"

    fun cachedCoverImage(id: String, pixels: Int): Bitmap? = activeId?.let { covers.cachedImage(coverKey(it, id, coverSize(pixels))) }

    /** Обложка из памяти в любом размере, начиная с большего: временная замена, пока грузится нужный. */
    fun anyCachedCoverImage(id: String): Bitmap? = activeId?.let { sid -> COVER_SIZES.asReversed().firstNotNullOfOrNull { covers.cachedImage(coverKey(sid, id, it)) } }

    suspend fun coverImageResult(id: String, pixels: Int): CoverCache.Result {
        val client = client
        val sid = activeId
        if (client == null || sid == null) return CoverCache.Result(null, fromCache = false)
        val size = coverSize(pixels)
        val larger = COVER_SIZES.filter { it > size }.map { coverKey(sid, id, it) }
        return covers.imageResult(coverKey(sid, id, size), larger, size) { client.coverArtData(id, size) }
    }

    suspend fun coverImage(id: String, pixels: Int): Bitmap? = coverImageResult(id, pixels).image

    /** Локальная ссылка на обложку для системы и машины. */
    fun coverUri(id: String, pixels: Int): Uri? = activeId?.let { CoverProvider.uri(context, it, id, pixels) }

    /** Байты картинки для системы. */
    suspend fun coverJpeg(id: String, pixels: Int, quality: Int = 85): ByteArray? {
        val image = coverImage(id, pixels) ?: return null
        return withContext(Dispatchers.Default) {
            // Аппаратный снимок сжимать нельзя: сначала обычная копия.
            val copy = if (image.config == Bitmap.Config.HARDWARE) image.copy(Bitmap.Config.ARGB_8888, false) ?: return@withContext null else image
            ByteArrayOutputStream().also { copy.compress(Bitmap.CompressFormat.JPEG, quality, it) }.toByteArray()
        }
    }

    private fun prewarmStartupCovers(sid: UUID) {
        val keys = pins.pins.mapNotNull { it.album?.coverArt ?: it.playlist?.coverArt }.map { coverKey(sid, it, 200) }.toMutableList()
        SessionStore.load(sid)?.let { local ->
            keys += local.songs.take(4).mapNotNull { it.coverArt }.map { coverKey(sid, it, 200) }
            local.songs.firstOrNull()?.coverArt?.let { keys += coverKey(sid, it, 900) }
        }
        covers.prewarm(keys)
    }

    // Медиатеки

    suspend fun reloadLibraries() {
        val client = client ?: return
        val fresh = quietly { client.musicFolders() } ?: return
        if (this.client !== client) return
        libraries = fresh
        val id = selectedLibraryId
        if (id != null && fresh.none { it.id == id }) select(null)   // пропала с сервера
    }

    /** Своё имя побеждает имя с сервера. */
    fun name(folder: MusicFolder): String = activeServer?.aliases?.get(folder.id)?.takeIf { it.isNotEmpty() } ?: folder.name

    fun rename(folder: MusicFolder, newName: String) {
        val id = activeId ?: return
        val trimmed = newName.trim()
        updateProfile(id) { it.copy(aliases = if (trimmed.isEmpty()) it.aliases - folder.id else it.aliases + (folder.id to trimmed)) }
    }

    fun select(library: String?) {
        val id = activeId ?: return
        updateProfile(id) { it.copy(libraryId = library) }
        player?.libraryId = library        // при активном shuffle очередь пересоберётся
    }

    /** Подзаголовок главной. null, если медиатека одна и выбирать нечего. */
    val libraryTitle: String?
        get() {
            if (libraries.size <= 1) return null
            return libraries.firstOrNull { it.id == selectedLibraryId }?.let(::name) ?: string(R.string.all_libraries)
        }

    /** Меняется при смене сервера или медиатеки — по нему главная перезагружает данные. */
    val contentKey: String get() = "${activeId ?: ""}|${selectedLibraryId ?: ""}"

    // Загрузки

    fun download(songs: List<Song>) {
        val client = client ?: return
        val id = activeId ?: return
        val skipped = downloads.download(songs, client, id, downloadQuality) { song, quality -> cache.file(song, id, quality, touch = true) }
        if (skipped > 0) downloadLimitReached = true
    }

    private fun applyDownloadLimit() { downloads.limitBytes = if (downloadLimitGB > 0) downloadLimitGB * 1_073_741_824L else null }
    fun removeDownloads(songs: List<Song>) { activeId?.let { downloads.remove(songs, it) } }

    /** Качество, в котором трек реально играет сейчас (для строки под полосой прогресса). */
    fun qualityInUse(song: Song): StreamQuality = when (player?.source(song)) {
        TrackSource.Downloaded -> activeId?.let { downloads.quality(song, it) } ?: StreamQuality.Original
        else -> client?.let(::cacheQuality) ?: playbackQuality
    }

    fun isDownloaded(song: Song): Boolean = activeId?.let { downloads.isDownloaded(song, it) } == true

    /** Загруженные песни текущего сервера. */
    val downloadedSongs: List<Song> get() = activeId?.let { downloads.songs(it) }.orEmpty()

    /** Альбомы, собранные из загруженных песен. */
    val downloadedAlbums: List<Album>
        get() = downloadedSongs.filter { it.albumId != null }.distinctBy { it.albumId }
            .map { Album(id = it.albumId!!, name = it.album.orEmpty(), artist = it.artist, coverArt = it.coverArt) }

    val hasSwitcher: Boolean get() = servers.size > 1 || libraries.size > 1

    // Хранение

    private fun loadServers() {
        val text = defaults.getString(SERVERS_KEY, null) ?: return
        servers = runCatching { AppFiles.json.decodeFromString<List<ServerProfile>>(text) }.getOrDefault(emptyList())
    }

    private fun saveServers() {
        defaults.edit { putString(SERVERS_KEY, AppFiles.json.encodeToString(servers)) }
        guardSecureHosts()
    }

    /** На хосты защищённых профилей обычные запросы с токеном не строятся ни одним клиентом приложения. */
    private fun guardSecureHosts() = gate.setSecureHosts(servers.mapNotNull { it.secure?.pairing?.origin?.host })

    companion object {
        private const val SERVERS_KEY = "servers"
        private const val ACTIVE_KEY = "activeServer"

        /** Обложки запрашиваются тремя размерами: больше попаданий в кеш, меньше загрузок одной и той же картинки. */
        private val COVER_SIZES = listOf(200, 500, 900)
        private val shortHttp = PoisqHttp.client.newBuilder().callTimeout(Duration.ofSeconds(6)).build()

        lateinit var shared: AppModel
            private set

        fun create(context: Application) {
            AppFiles.init(context)
            Keystore.init(context)
            shared = AppModel(context)
            shared.start()
        }

        /** Запасные адреса из текстовых полей: пустые и повторы убираем, схему подбираем как для основного. */
        fun parseAlternates(raw: List<String>): List<HttpUrl> = raw.flatMap(ServerUrl::candidates).distinct()
    }
}

/** Результат запроса или null при любой ошибке; отмену не глотает. */
suspend fun <T> quietly(block: suspend () -> T): T? = try {
    block()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}
