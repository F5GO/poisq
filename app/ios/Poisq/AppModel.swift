import SwiftUI
import PoisqCore
import PoisqPlayback

enum SignInError: LocalizedError {
    case emptyFields, badAddress, badCredentials, unreachable, httpsUnreachable, notSubsonic
    /// Адрес уже известен как защищённый: обычный вход отправил бы пароль в обход шифрования.
    case secureAddress
    /// Сервер ответил, что принимает только защищённый вход; логин и пароль не отправлены.
    case secureRequired
    /// Сервер умеет защищённый вход, но пускает и обычный: выбор за пользователем, логин и пароль ещё не отправлены.
    case secureAvailable
    case secure(SecureChannel.Failure, host: String)
    case connection(ConnectionProblem, host: String)

    var errorDescription: String? {
        switch self {
        case .emptyFields: String(localized: "Fill in the address, username and password")
        case .badAddress: String(localized: "Check the server address")
        case .badCredentials: String(localized: "Wrong username or password")
        case .unreachable: String(localized: "Couldn't connect to the server")
        case .httpsUnreachable: String(localized: "Couldn't connect over https. If the server has no encryption, enter the address with http://")
        case .notSubsonic: String(localized: "This doesn't look like a Subsonic server")
        case .secureAddress: String(localized: "This server is protected. Sign in with its poisq QR code")
        case .secureRequired: String(localized: "This server accepts only a secure sign-in. Scan the QR code from poisq Studio → Settings → Secure Transport")
        case .secureAvailable: String(localized: "This server supports encrypted sign-in.")
        case .secure(let f, let host): Self.describe(f, host: host)
        case .connection(let problem, let host): Self.describe(problem, host: host)
        }
    }

    /// Форма предлагает отсканировать QR.
    var offersQR: Bool {
        switch self {
        case .secureAddress, .secureRequired, .secureAvailable: true
        default: false
        }
    }

    /// Обычный вход сервер не примет: без ключа не войти.
    var needsKey: Bool {
        if case .secureAvailable = self { false } else { offersQR }
    }

    static func describe(_ f: SecureChannel.Failure, host: String) -> String {
        switch f {
        case .untrustedCertificate, .handshakeFailed: String(localized: "The server key doesn't match the QR code. Sign-in is stopped")
        case .disabled: String(localized: "poisq Studio wasn't found at \(host), or Secure Transport is turned off")
        case .rateLimited: String(localized: "Too many attempts. Try again later")
        case .wrongCredentials: String(localized: "Wrong username or password")
        case .serverUnavailable: String(localized: "poisq Studio couldn't reach Navidrome. Try again later")
        case .tooManyDevices: String(localized: "This account has too many devices. Revoke one in poisq Studio")
        case .revoked: String(localized: "This device was revoked. Sign in again")
        case .invalidInput: String(localized: "Fill in the address, username and password")
        case .http(let status): describe(ConnectionProblem(httpStatus: status), host: host)
        case .malformedResponse: describe(.unexpectedReply, host: host)
        default: String(localized: "Couldn't connect to the server")
        }
    }

    static func describe(_ problem: ConnectionProblem, host: String) -> String {
        switch problem {
        case .offline: String(localized: "No internet connection")
        case .hostNotFound: String(localized: "The address \(host) wasn't found")
        case .timedOut: String(localized: "\(host) isn't responding")
        case .refused: String(localized: "\(host) isn't accepting connections")
        case .interrupted: String(localized: "The connection to \(host) was interrupted")
        case .certificateMismatch: String(localized: "The certificate doesn't match the domain \(host)")
        case .certificateExpired: String(localized: "The certificate for \(host) has expired or isn't valid yet")
        case .certificateUntrusted: String(localized: "The certificate for \(host) isn't trusted")
        case .tlsFailed: String(localized: "Couldn't establish an HTTPS connection to \(host)")
        case .redirected: String(localized: "\(host) redirects to another address")
        case .accessDenied: String(localized: "\(host) denied access")
        case .serverDown: String(localized: "The server behind \(host) is unavailable")
        case .unexpectedReply: String(localized: "\(host) sent an unexpected response")
        }
    }

    /// Любая ошибка защищённого соединения — текстом для пользователя.
    static func describe(_ error: any Error, host: String) -> String {
        if let failure = error as? SecureChannel.Failure { return describe(failure, host: host) }
        if let problem = ConnectionProblem(error) { return describe(problem, host: host) }
        return String(localized: "Couldn't connect to the server")
    }
}

/// Корневое состояние: серверы, активная сессия, медиатеки, плеер.
@MainActor @Observable
final class AppModel {
    private(set) var servers: [ServerProfile] = []
    private(set) var activeID: UUID?
    private(set) var player: Player?
    private(set) var capabilities = Capabilities.baseline
    /// Колонка, на которой играет музыка (трансляция poisq). nil — играет телефон.
    private(set) var castZone: SubsonicClient.CastZone?
    /// Колонки, разрешённые в poisq Studio.
    private(set) var castZones: [SubsonicClient.CastZone] = []
    private(set) var libraries: [MusicFolder] = []
    private(set) var client: SubsonicClient?
    let homeLayout = HomeLayout()
    /// Подборки главной: их показывают и телефон, и CarPlay.
    let home = HomeModel()
    let downloads = DownloadManager()
    let network = NetworkMonitor()
    let cache = CacheManager()
    let equalizer = Equalizer()
    /// Сервер отвечает. Сеть может быть, а домашний сервер — недоступен (VPN, выключен).
    private(set) var serverReachable = true
    /// Короткая плашка «снова онлайн» после возвращения связи.
    private(set) var showBackOnline = false
    /// Автоматически переключаться на загрузки, когда нет сети или сервера.
    var autoOffline: Bool = UserDefaults.standard.object(forKey: "autoOffline") as? Bool ?? true {
        didSet { UserDefaults.standard.set(autoOffline, forKey: "autoOffline"); applyOfflineState() }
    }
    /// Кешировать ближайшие треки и в мобильной сети.
    var cacheOnCellular: Bool = UserDefaults.standard.bool(forKey: "cacheOnCellular") {
        didSet { UserDefaults.standard.set(cacheOnCellular, forKey: "cacheOnCellular") }
    }
    /// Скачивать на устройство и в мобильной сети.
    var downloadOnCellular: Bool = UserDefaults.standard.bool(forKey: "downloadOnCellular") {
        didSet { UserDefaults.standard.set(downloadOnCellular, forKey: "downloadOnCellular"); downloads.allowsCellular = downloadOnCellular }
    }
    /// Предел места под загрузки в гигабайтах; 0 — без ограничений.
    var downloadLimitGB: Int = UserDefaults.standard.integer(forKey: "downloadLimitGB") {
        didSet { UserDefaults.standard.set(downloadLimitGB, forKey: "downloadLimitGB"); applyDownloadLimit() }
    }
    /// Показывает окно «лимит загрузок исчерпан».
    var downloadLimitReached = false
    /// Качество воспроизведения. Кеш подкачивает треки в том же качестве.
    /// Выравнивание громкости: 0 — выкл., 1 — по треку, 2 — по альбому.
    var replayGainMode: Int = UserDefaults.standard.integer(forKey: "replayGainMode") {
        didSet { UserDefaults.standard.set(replayGainMode, forKey: "replayGainMode"); player?.replayGainMode = Player.ReplayGainMode(rawValue: replayGainMode) ?? .off }
    }
    var playbackQuality: StreamQuality = StreamQuality(rawValue: UserDefaults.standard.object(forKey: "playbackQuality") as? Int ?? 0) ?? .original {
        didSet { UserDefaults.standard.set(playbackQuality.rawValue, forKey: "playbackQuality"); player?.streamQuality = playbackQuality }
    }
    /// Качество новых загрузок (уже скачанное остаётся как есть).
    var downloadQuality: StreamQuality = StreamQuality(rawValue: UserDefaults.standard.object(forKey: "downloadQuality") as? Int ?? 0) ?? .original {
        didSet { UserDefaults.standard.set(downloadQuality.rawValue, forKey: "downloadQuality") }
    }
    /// Отправлять на сервер «сейчас играет» и прослушанные песни (скробблинг).
    var scrobbleEnabled: Bool = UserDefaults.standard.object(forKey: "scrobbleEnabled") as? Bool ?? true {
        didSet { UserDefaults.standard.set(scrobbleEnabled, forKey: "scrobbleEnabled") }
    }
    /// Хранить очередь на сервере, чтобы продолжить с другого устройства.
    var syncQueueEnabled: Bool = UserDefaults.standard.object(forKey: "syncQueueEnabled") as? Bool ?? true {
        didSet { UserDefaults.standard.set(syncQueueEnabled, forKey: "syncQueueEnabled") }
    }
    private let scrobbles = ScrobbleQueue()
    private var sessionSaveTask: Task<Void, Never>?
    private var sessionTickTask: Task<Void, Never>?
    private var lastServerSave = Date.distantPast
    private var pingClient: SubsonicClient?
    /// Защищённое соединение проверено последним обменом через канал (зелёная точка на главной).
    private(set) var secureVerified = false
    private var reachabilityTask: Task<Void, Never>?
    private var lastOffline = false
    /// Режим «только загруженные»: музыка берётся с устройства, сеть не нужна.
    var downloadedOnly = false {
        didSet { applyOfflineState() }
    }
    /// Работаем без сервера: вручную выбрано «Загруженные» либо нет связи (и включено автопереключение).
    var offline: Bool { downloadedOnly || (autoOffline && (!network.isConnected || !serverReachable)) }
    /// Офлайн включился сам, а не по выбору пользователя.
    var isAutoOffline: Bool { offline && !downloadedOnly }
    /// Альбом, который нужно открыть на главной (например, из меню плеера).
    var pendingAlbum: Album?
    var pendingArtist: Artist?
    var pendingPlaylist: Playlist?
    /// Песни, которые сейчас добавляют в плейлист (показывает окно выбора плейлиста).
    var playlistTarget: PlaylistTarget?
    /// Растёт, когда нужно открыть полный экран плеера (нажатие на виджет).
    var openPlayerRequest = 0
    /// Что показать в системном окне «Поделиться».
    var shareItems: ShareItems?
    /// Обмен музыкой: nil, если сервер его не умеет или профиль без шифрования.
    private(set) var sharing: SharingStatus?
    private(set) var shares: [MusicShare] = []
    private(set) var imports: [MusicImport] = []
    /// Куда администратор может добавить музыку из запросов.
    private(set) var importLibraries: [MusicLibrary] = []
    /// Приглашение, которое открыли, вставили или отсканировали (показывает лист «Получить музыку»).
    var receivedInvitation: ReceivedInvitation?
    /// Чем делятся (показывает лист «Поделиться»).
    var sendTarget: SendTarget?
    /// Закреплённое на главной.
    let pins = PinStore()
    let history = PlayHistoryStore()
    /// Растёт после изменения плейлистов — списки перезагружаются.
    var playlistsVersion = 0
    private let covers = CoverCache()

    private let defaults = UserDefaults.standard
    private enum Key { static let servers = "servers", active = "activeServer" }

    var isSignedIn: Bool { player != nil }
    var activeServer: ServerProfile? { servers.first { $0.id == activeID } }
    var serverName: String { activeServer?.name ?? "poisq" }
    var selectedLibraryID: String? { activeServer?.libraryID }

    init() {
        // Без этого iOS может не считать приложение источником «Сейчас играет» на экране блокировки (так делает и Amperfy).
        UIApplication.shared.beginReceivingRemoteControlEvents()
        downloads.allowsCellular = downloadOnCellular
        applyDownloadLimit()
        network.onChange = { [weak self] in
            guard let self else { return }
            self.castConfirmation.network(connected: self.network.isConnected, mobile: self.network.isMobile)
            Task { await self.checkServer() }
        }
        loadServers()
        migrateLegacySession()
        guardSecureHosts()
        if let id = defaults.string(forKey: Key.active).flatMap(UUID.init(uuidString:)), servers.contains(where: { $0.id == id }) {
            activeID = id
        } else {
            activeID = servers.first?.id
        }
        if let s = activeServer { connect(s) }
    }

    // MARK: Серверы

    func signIn(name: String, address: String, username: String, password: String,
                headers: [String: String] = [:], alternates: [String] = [], allowPlain: Bool = false) async throws {
        let user = username.trimmingCharacters(in: .whitespaces)
        guard !address.trimmingCharacters(in: .whitespaces).isEmpty, !user.isEmpty, !password.isEmpty else { throw SignInError.emptyFields }
        // До любого сетевого запроса: на известный защищённый адрес пароль обычным входом не отправляем.
        try rejectSecureAddresses([address] + alternates)
        let url = try await verify(address: address, user: user, password: password, headers: headers, allowPlain: allowPlain)
        let title = name.trimmingCharacters(in: .whitespaces)
        let alt = Self.parseAlternates(alternates)
        var profile: ServerProfile
        if let i = servers.firstIndex(where: { $0.url == url && $0.username == user }) {
            profile = servers[i]                       // тот же сервер и пользователь — обновляем
            if !title.isEmpty { profile.name = title }
            profile.alternateURLs = alt; profile.headerNames = headers.keys.sorted()
            servers[i] = profile
        } else {
            profile = ServerProfile(name: title.isEmpty ? (url.host() ?? "poisq") : title, url: url, username: user,
                                    alternateURLs: alt, headerNames: headers.keys.sorted())
            servers.append(profile)
        }
        Keychain.save(password, account: profile.id.uuidString)
        ServerHeaders.save(headers, for: profile.id)
        saveServers()
        if profile.id == activeID, player != nil {
            player?.stop()                             // пароль или заголовки могли смениться: старое соединение их не знает
            connect(profile)
        } else {
            switchServer(to: profile.id)
        }
    }

    /// Обычный профиль не может вести на адрес защищённого: учётные данные ушли бы в обход канала.
    private func rejectSecureAddresses(_ addresses: [String]) throws {
        if addresses.flatMap(ServerURL.candidates).contains(where: { secureProfile(forHost: $0.host()) != nil }) {
            throw SignInError.secureAddress
        }
    }

    /// Для формы входа, до логина и пароля: предложить ли по этому адресу ключ сервера и обязателен ли он.
    /// nil — обычный сервер или он не ответил: форма остаётся как есть, причину покажет сам вход.
    func secureOffer(address: String, username: String, headers: [String: String]) async -> SignInError? {
        guard let url = ServerURL.candidates(from: address).first else { return nil }
        if secureProfile(forHost: url.host()) != nil { return .secureAddress }
        let client = SubsonicClient(baseURL: url, username: username.trimmingCharacters(in: .whitespaces), password: "", headers: headers)
        return try? await secureOffer(client: client, url: url, headers: headers)
    }

    private func secureOffer(client: SubsonicClient, url: URL, headers: [String: String]) async throws -> SignInError? {
        if try await client.plainSignInPolicy() == .secureRequired { return .secureRequired }
        return await SecureChannel.isOffered(at: url, headers: headers) ? .secureAvailable : nil
    }

    /// Защищённый профиль с этим хостом (без учёта схемы и порта).
    func secureProfile(forHost host: String?) -> ServerProfile? {
        guard let host = host.map(ServerURL.canonicalHost) else { return nil }
        return servers.first { $0.secure?.pairing?.origin.host()?.lowercased() == host }
    }

    /// Защищённый вход: канал `channel` уже подтверждён формой, логин и пароль уходят только внутри него.
    /// `profileID` — тот же, под которым канал хранит токен устройства в Keychain.
    func signInSecure(profileID: UUID, name: String, channel: SecureChannel, username: String, password: String) async throws {
        let user = username.trimmingCharacters(in: .whitespaces)
        guard !user.isEmpty, !password.isEmpty else { throw SignInError.emptyFields }
        guard await channel.hasValidSession else { throw SignInError.secure(.handshakeFailed, host: channel.pairing.origin.host() ?? "") }
        do {
            try await channel.signIn(username: user, password: password, deviceName: UIDevice.current.name)
        } catch let f as SecureChannel.Failure {
            throw SignInError.secure(f, host: channel.pairing.origin.host() ?? "")
        } catch {
            throw ConnectionProblem(error).map { .connection($0, host: channel.pairing.origin.host() ?? "") } ?? SignInError.unreachable
        }
        let pairing = channel.pairing
        let record = SecurePairingRecord(code: pairing.code, certificate: await channel.certificate?.rawValue,
                                         acceptedEpoch: await channel.acceptedEpoch)
        // Тот же аккаунт той же установки входит заново — прежний профиль заменяется.
        for old in servers where old.secure?.pairing?.installationID == pairing.installationID && old.username == user && old.id != profileID {
            removeServer(old.id)
        }
        let title = name.trimmingCharacters(in: .whitespaces)
        var profile = ServerProfile(id: profileID, name: title.isEmpty ? (pairing.origin.host() ?? "poisq") : title,
                                    url: pairing.origin, username: user)
        profile.secure = record
        servers.append(profile)
        saveServers()
        switchServer(to: profile.id)
    }

    /// Сохраняет обновлённый сертификат и эпоху защищённого профиля (ротация рабочего ключа).
    private func persistSecureState(profileID: UUID, channel: SecureChannel) async {
        let certificate = await channel.certificate?.rawValue, epoch = await channel.acceptedEpoch
        guard let i = servers.firstIndex(where: { $0.id == profileID }), var record = servers[i].secure,
              record.certificate != certificate || record.acceptedEpoch != epoch else { return }
        record.certificate = certificate
        record.acceptedEpoch = epoch
        servers[i].secure = record
        saveServers()
    }

    /// Проверяет доступность и логин/пароль, возвращает рабочий адрес.
    /// Без схемы в адресе пробуем только https.
    private func verify(address: String, user: String, password: String, headers: [String: String] = [:],
                        allowPlain: Bool) async throws -> URL {
        let candidates = ServerURL.candidates(from: address)
        guard !candidates.isEmpty else { throw SignInError.badAddress }
        var lastError: SignInError = .unreachable
        for url in candidates {
            do {
                let client = SubsonicClient(baseURL: url, username: user, password: password, headers: headers)
                // Наш сервер с Secure Transport: сначала предлагаем QR, пароль без согласия не отправляем.
                if let offer = try await secureOffer(client: client, url: url, headers: headers), !allowPlain || offer.needsKey { throw offer }
                try await client.ping()
                return url
            } catch let e as SubsonicError {
                switch e {
                case .server(let code, _) where code == 40 || code == 41: throw SignInError.badCredentials
                case .secureRequired: throw SignInError.secureRequired
                case .http(401), .http(403): throw SignInError.badCredentials
                default: lastError = .notSubsonic
                }
            } catch let e as SignInError {
                throw e
            } catch let e as URLError {
                let problem = ConnectionProblem(e)
                if !address.contains("://"), problem == nil || problem == .refused || problem == .tlsFailed {
                    // Схему подставили сами — подсказываем, как явно выбрать http, но сами на него не переходим.
                    lastError = .httpsUnreachable
                } else {
                    lastError = problem.map { .connection($0, host: url.host() ?? "") } ?? .unreachable
                }
            } catch {
                lastError = .notSubsonic
            }
        }
        throw lastError
    }

    /// Запасные адреса из текстовых полей: пустые и повторы убираем, схему подбираем как для основного.
    static func parseAlternates(_ raw: [String]) -> [URL] {
        var out: [URL] = []
        for r in raw {
            for u in ServerURL.candidates(from: r) where !out.contains(u) {
                out.append(u)
            }
        }
        return out
    }

    /// Какая часть трека уже на устройстве — для затемнения полосы прокрутки: загруженный трек целиком, иначе кеш.
    /// Играющий потоком трек показывает загруженное плеером, если его больше, чем в кеше.
    /// nil — ничего не известно (кеш выключен или трек ещё не начал качаться).
    func bufferedFraction(for song: Song) -> Double? {
        guard let sid = activeID, let client else { return nil }
        if downloads.isDownloaded(song, serverID: sid) { return 1 }
        let cached = cache.fraction(for: song, serverID: sid, quality: cacheQuality(client))
        guard let streamed = player?.streamBuffered(for: song) else { return cached }
        return max(cached ?? 0, streamed)
    }

    /// Сколько следующих треков подкачивать. Подкачка идёт сразу за загрузкой играющего трека одной «пачкой»:
    /// модем просыпается один раз и потом надолго засыпает. Wi-Fi — три трека (переходы мгновенные, обрывы не страшны),
    /// сотовая сеть — один (переход без ожидания, но без лишнего трафика), экономия трафика или энергии — ни одного.
    private var prefetchDepth: Int {
        if network.isConstrained || ProcessInfo.processInfo.isLowPowerModeEnabled { return 0 }
        return network.isExpensive ? 1 : 3
    }

    /// Подкачка следующих треков, отложенная до того, как играющий трек скачан целиком.
    @ObservationIgnored private var deferredPrefetch: (songID: String, run: () -> Void)?

    /// Трек качается один раз общей загрузкой, плеер играет из неё, готовый файл становится кешем:
    /// у защищённого профиля всегда (файл по билету, запасной путь — канал), у обычного — в исходном качестве.
    /// Перекодированный поток и радио идут обычным сетевым потоком.
    private func attachMedia(_ engine: AudioStreamingEngine, client: SubsonicClient, serverID sid: UUID) {
        if client.channel != nil { engine.secureMedia = client }
        // Все адреса профиля, а не только текущий: в очереди могут стоять ссылки, собранные до перехода на запасной.
        let addresses = servers.first { $0.id == sid }.map { [$0.url] + $0.alternateURLs } ?? [client.baseURL]
        engine.isServerURL = { url in addresses.contains { ServerURL.sameOrigin(url, $0) } }
        engine.cacheSlot = { [weak self] url in
            guard let self, let items = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems,
                  let id = items.first(where: { $0.name == "id" })?.value else { return nil }
            if client.channel == nil {
                // Только трек своего сервера в исходном качестве: у перекодированного размер заранее неизвестен.
                guard self.playbackQuality == .original, url.host() == client.baseURL.host(), url.path().hasSuffix("/rest/stream") else { return nil }
            }
            let suffix = self.player?.song(for: url)?.suffix ?? items.first { $0.name == "suffix" }?.value
            return self.cache.slot(songID: id, suffix: suffix, serverID: sid, store: self.cacheOnCellular || !self.network.isExpensive)
        }
        engine.onTrackDownloaded = { [weak self] url in
            guard let self else { return }
            self.cache.didStore()
            let id = URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "id" }?.value
            if let pending = self.deferredPrefetch, pending.songID == id {
                self.deferredPrefetch = nil
                pending.run()
            }
        }
    }

    /// Канал отдаёт только исходный файл, поэтому кеш защищённого профиля всегда хранит оригинал.
    private func cacheQuality(_ client: SubsonicClient) -> StreamQuality { client.channel == nil ? playbackQuality : .original }

    /// Изменение имени, адреса, логина и пароля. Пустой пароль — оставить прежний.
    func updateServer(_ id: UUID, name: String, address: String, username: String, password: String,
                      alternates: [String] = [], headers: [String: String]? = nil) async throws {
        guard let i = servers.firstIndex(where: { $0.id == id }) else { return }
        // Защищённый профиль привязан к ключу из QR: менять в нём можно только имя.
        if servers[i].isSecure {
            renameServer(id, to: name)
            return
        }
        let user = username.trimmingCharacters(in: .whitespaces)
        guard !user.isEmpty, !address.trimmingCharacters(in: .whitespaces).isEmpty,
              let effectivePassword = password.isEmpty ? Keychain.load(account: id.uuidString) : password
        else { throw SignInError.emptyFields }

        try rejectSecureAddresses([address] + alternates)
        var p = servers[i]
        let alt = Self.parseAlternates(alternates)
        let newHeaders = headers ?? ServerHeaders.load(id)
        let connectionChanged = password.isEmpty == false || user != p.username || ServerURL.candidates(from: address).first != p.url
            || newHeaders != ServerHeaders.load(id) || alt != p.alternateURLs
        if connectionChanged {
            let url = try await verify(address: address, user: user, password: effectivePassword, headers: newHeaders,
                                       allowPlain: ServerURL.candidates(from: address).first?.host() == p.url.host())
            if url != p.url { p.libraryID = nil; p.aliases = [:] }      // другой сервер — старый выбор не подходит
            p.url = url; p.username = user
            Keychain.save(effectivePassword, account: id.uuidString)
            ServerHeaders.save(newHeaders, for: id)
            p.alternateURLs = alt; p.headerNames = newHeaders.keys.sorted()
        }
        let title = name.trimmingCharacters(in: .whitespaces)
        if !title.isEmpty { p.name = title }
        guard let j = servers.firstIndex(where: { $0.id == id }) else { return }   // список мог измениться за время запроса
        let userChanged = servers[j].username != p.username
        servers[j] = p
        saveServers()
        if connectionChanged, id == activeID { player?.stop() }
        if userChanged { deleteAccountData(id) }          // чужие очередь и прослушивания новому пользователю не нужны
        if connectionChanged, id == activeID { connect(p) }
    }

    func switchServer(to id: UUID) {
        guard let profile = servers.first(where: { $0.id == id }) else { return }
        if id == activeID, player != nil { return }
        saveSession()
        player?.stop()
        activeID = id
        defaults.set(id.uuidString, forKey: Key.active)
        connect(profile)
    }

    func removeServer(_ id: UUID) {
        if let pairing = servers.first(where: { $0.id == id })?.secure?.pairing {
            // Токен стираем сразу, даже без сети; отзыв в Studio идёт следом с копией в памяти.
            let stored = SecureCredentialKeychain(profileID: id)
            let channel = SecureChannel(pairing: pairing, credentials: SecureCredentialMemory(stored.loadCredential()))
            stored.deleteCredential()
            Task { await channel.signOut() }
        }
        Keychain.delete(account: id.uuidString)
        ServerHeaders.save([:], for: id)
        defaults.removeObject(forKey: "pins." + id.uuidString)
        covers.clear()                         // обложки удалённого сервера не нужны
        downloads.removeAll(serverID: id)
        cache.clear(serverID: id)
        deleteAccountData(id)
        let wasActive = id == activeID
        servers.removeAll { $0.id == id }
        if servers.isEmpty {
            PodcastStore.shared.clear()
            RecentSearches().clear()
        }
        saveServers()
        guard wasActive else { return }
        player?.stop()
        disconnect()
        activeID = nil
        defaults.removeObject(forKey: Key.active)
        if let next = servers.first { switchServer(to: next.id) }
    }

    /// Данные аккаунта: очередь, неотправленные прослушивания, история, главный экран.
    private func deleteAccountData(_ id: UUID) {
        SessionStore.delete(serverID: id)
        scrobbles.removeAll(serverID: id)
        PlayHistoryStore.delete(serverID: id)
        HomeSnapshot.delete(serverID: id)
    }

    func renameServer(_ id: UUID, to name: String) {
        let trimmed = name.trimmingCharacters(in: .whitespaces)
        guard !trimmed.isEmpty, let i = servers.firstIndex(where: { $0.id == id }) else { return }
        servers[i].name = trimmed
        saveServers()
    }

    /// Сервера больше нет или войти на него нечем: плеер прежнего сервера не должен остаться под новым именем.
    private func disconnect() {
        reachabilityTask?.cancel(); sessionTickTask?.cancel(); sessionSaveTask?.cancel()
        pingClient = nil
        player = nil; client = nil; libraries = []; capabilities = .baseline
        sharing = nil; shares = []; imports = []; importLibraries = []
        castZone = nil; castZones = []
    }

    private func connect(_ profile: ServerProfile) {
        let client: SubsonicClient
        let headers: [String: String]
        let pingClient: SubsonicClient
        if let record = profile.secure {
            // Защищённый профиль: всё идёт через канал, пароля на устройстве нет.
            guard let pairing = record.pairing else { disconnect(); return }
            let channel = SecureChannel(pairing: pairing, credentials: SecureCredentialKeychain(profileID: profile.id),
                                        certificate: record.certificate, acceptedEpoch: record.acceptedEpoch)
            client = SubsonicClient(channel: channel, username: profile.username)
            headers = [:]
            pingClient = client
        } else {
            guard let password = Keychain.load(account: profile.id.uuidString) else { disconnect(); return }
            headers = ServerHeaders.load(profile.id)
            client = SubsonicClient(baseURL: profile.url, username: profile.username, password: password, headers: headers)
            pingClient = SubsonicClient(baseURL: profile.url, username: profile.username, password: password, headers: headers, session: Self.shortSession)
        }
        pins.load(serverID: profile.id)
        let engine = AudioStreamingEngine()
        engine.requestHeaders = headers
        attachMedia(engine, client: client, serverID: profile.id)
        covers.setHeaders(headers)
        prewarmStartupCovers(serverID: profile.id)
        equalizer.attach(engine)
        let player = Player(client: client, engine: engine)
        player.equalizer = equalizer
        player.libraryID = profile.libraryID
        let sid = profile.id
        player.localURLProvider = { [weak self] song in self?.downloads.localURL(for: song, serverID: sid) }
        player.streamQuality = playbackQuality
        player.replayGainMode = Player.ReplayGainMode(rawValue: replayGainMode) ?? .off
        player.cachedURLProvider = { [weak self] song in
            guard let self else { return nil }
            return self.cache.url(for: song, serverID: sid, quality: self.cacheQuality(client))
        }
        player.offlineSongsProvider = { [weak self] in
            guard let self, self.offline else { return nil }
            // Без сети играем загруженное и то, что успело попасть в кеш.
            return self.downloads.songs(serverID: sid)
        }
        player.onTrackChange = { [weak self] current, upcoming in
            guard let self else { return }
            self.deferredPrefetch = nil
            guard !self.offline, self.cacheOnCellular || !self.network.isExpensive else { return }
            let quality = self.cacheQuality(client)
            let isDownloaded = { (song: Song) in self.downloads.isDownloaded(song, serverID: sid) }
            // Играющий трек качает сам плеер (одной загрузкой, сразу в кеш). Следующие подкачиваются, когда он скачан,
            // — иначе загрузки делили бы связь и звук ждал.
            let next = Array(upcoming.prefix(self.prefetchDepth))
            let prefetch = { self.cache.prefetch(next, client: client, serverID: sid, quality: quality, isDownloaded: isDownloaded) }
            if isDownloaded(current) || self.cache.fraction(for: current, serverID: sid, quality: quality) == 1 {
                prefetch()
            } else {
                self.cache.stopPrefetch()          // подкачка прежних «следующих» не делит связь с играющим треком
                self.deferredPrefetch = (current.id, prefetch)
            }
        }
        player.onNowPlaying = { [weak self] song in
            guard let self, self.scrobbleEnabled, !self.offline else { return }
            Task { try? await client.scrobble(songID: song.id, submission: false) }
        }
        history.load(serverID: sid)
        player.onListened = { [weak self] song, started in
            guard let self else { return }
            self.history.record(song, at: started, serverID: sid)
            guard self.scrobbleEnabled else { return }
            self.scrobbles.add(serverID: sid, songID: song.id, time: started)
            Task { await self.flushScrobbles() }
        }
        player.holdCastStart = { [weak self] in self?.holdCastStart($0) ?? false }
        player.onCastFailed = { [weak self] in
            guard let zone = self?.castZone else { return }
            SystemAlert.show(title: String(localized: "\(zone.name) isn’t playing"),
                             message: String(localized: "Try again or pick another speaker."),
                             actions: [.init(title: String(localized: "OK"), style: .cancel)])
        }
        player.onSessionChange = { [weak self] in
            if self?.player?.isPlaying == true { self?.castConfirmation.touch() }
            self?.scheduleSessionSave()
        }
        sessionTickTask?.cancel()
        sessionTickTask = Task { [weak self] in                       // пока играет — сохраняем место каждые 30 секунд
            while !Task.isCancelled {
                try? await Task.sleep(for: .seconds(30))
                // Только на устройство: на сервер очередь уходит при событиях (смена трека, пауза, уход в фон),
                // иначе модем просыпался бы каждые 30 секунд.
                if self?.player?.isPlaying == true {
                    self?.castConfirmation.touch()
                    self?.saveSession(toServer: false)
                }
            }
        }
        Task { await restoreSession(player: player, client: client, serverID: sid) }
        self.pingClient = pingClient
        secureVerified = false
        startReachability()
        player.artworkProvider = { [weak self] song in
            guard let id = song.coverArt else { return nil }
            return await self?.coverImage(id, pixels: 900)       // тот же размер, что у экрана плеера: второй раз не качается
        }
        self.client = client; self.player = player
        libraries = []; capabilities = .baseline
        sharing = nil; shares = []; imports = []; importLibraries = []
        castZone = nil; castZones = []
        Task {
            let caps = await client.detectCapabilities()
            guard self.client === client else { return }       // за время запроса сервер могли сменить
            capabilities = caps
            await reloadLibraries()
        }
    }

    /// Обновить список колонок (окно выбора колонок).
    func loadCastZones() async {
        guard let client, capabilities.hasCast else { castZones = []; return }
        if let zones = try? await client.castZones(), self.client === client { castZones = zones }
    }

    /// Перенести воспроизведение на колонку или обратно на телефон (nil). Очередь и место сохраняются, игравшее продолжает играть.
    func cast(to zone: SubsonicClient.CastZone?) {
        guard zone?.id != castZone?.id else { return }
        guard let zone else { switchOutput(to: nil); return }
        // В мобильной сети колонка, скорее всего, в другом месте: подключаемся только с согласия. На Wi-Fi выбор и есть согласие.
        guard network.isMobile else { castConfirmation.grant(mobile: network.isMobile); switchOutput(to: zone); return }
        askCastStart(zone, title: String(localized: "Connect to \(zone.name)?"),
                     message: String(localized: "Looks like you’re not at home."), button: String(localized: "Connect"), phone: nil) { [weak self] in
            self?.switchOutput(to: zone)
        }
    }

    private func switchOutput(to zone: SubsonicClient.CastZone?) {
        guard let player, let client, zone?.id != castZone?.id else { return }
        let wasPlaying = player.isPlaying
        let engine: PlaybackEngine
        if let zone {
            let cast = CastEngine(client: client, zone: zone.id)
            cast.onVolumeChanged = { [weak self] in self?.castVolumeReported($0, zone: zone.id) }
            engine = cast
        } else {
            let local = AudioStreamingEngine()
            local.requestHeaders = activeID.map(ServerHeaders.load) ?? [:]
            if let sid = activeID { attachMedia(local, client: client, serverID: sid) }
            engine = local
        }
        equalizer.attach(engine)
        player.useEngine(engine, casting: zone != nil)
        castZone = zone
        if wasPlaying { player.resume() }
    }

    @ObservationIgnored private var castConfirmation = CastConfirmation()

    /// Колонка выбрана, но давно молчит или телефон сменил сеть: спрашиваем на любой сети, а действие держим до ответа.
    private func holdCastStart(_ action: @escaping @MainActor () -> Void) -> Bool {
        guard let zone = castZone, castConfirmation.needed() else { return false }
        let message = if !castConfirmation.networkChanged { String(localized: "The speaker has been quiet for a while.") }
            else if network.isMobile { String(localized: "Looks like you’ve left home.") }
            else { String(localized: "You’re back on Wi-Fi.") }
        askCastStart(zone, title: String(localized: "Play on \(zone.name)?"), message: message, button: String(localized: "On Speaker"), phone: { [weak self] in
            self?.cast(to: nil)
            action()
        }, speaker: action)
        return true
    }

    private func askCastStart(_ zone: SubsonicClient.CastZone, title: String, message: String, button: String, phone: (@MainActor () -> Void)?, speaker: @escaping @MainActor () -> Void) {
        let server = client
        // Пока вопрос на экране, могли сменить сервер: тогда ответ уже ни к чему не относится.
        var actions = [SystemAlert.Action(title: button) { [weak self] in
            guard let self, self.client === server else { return }
            self.castConfirmation.grant(mobile: self.network.isMobile)
            speaker()
        }]
        if let phone {
            actions.append(.init(title: String(localized: "On iPhone")) { [weak self] in
                if self?.client === server { phone() }
            })
        }
        actions.append(.init(title: String(localized: "Cancel"), style: .cancel))
        SystemAlert.show(title: title, message: message, actions: actions)
    }

    /// Громкость, которую ещё надо отправить на колонку, и идёт ли отправка. При перетаскивании ползунка значения
    /// идут часто: отправляем по одному запросу за раз и всегда последнее значение, чтобы старый запрос не обогнал новый.
    @ObservationIgnored private var castVolumeTarget: Int?
    @ObservationIgnored private var castVolumeSending = false
    @ObservationIgnored private var castVolumeTouched = Date.distantPast

    /// Громкость колонки 0…100.
    func setCastVolume(_ volume: Int) {
        guard let client, let zone = castZone else { return }
        let volume = min(max(volume, 0), 100)
        storeCastVolume(volume, zone: zone.id)
        castVolumeTouched = Date()
        castVolumeTarget = volume
        guard !castVolumeSending else { return }
        castVolumeSending = true
        Task {
            while let next = castVolumeTarget, castZone?.id == zone.id, self.client === client {
                castVolumeTarget = nil
                try? await client.castControl(zone: zone.id, action: "volume", volume: next)
            }
            castVolumeTarget = nil
            castVolumeSending = false
            castVolumeTouched = Date()
        }
    }

    /// Громкость из опроса колонки (могли поменять в Music Assistant или другим пультом).
    /// Пока своя ещё в пути или только что отправлена, опрос сообщает старое значение — его не берём.
    private func castVolumeReported(_ volume: Int, zone: String) {
        guard castZone?.id == zone, !castVolumeSending, Date().timeIntervalSince(castVolumeTouched) > 2 else { return }
        storeCastVolume(volume, zone: zone)
    }

    private func storeCastVolume(_ volume: Int, zone: String) {
        if castZone?.id == zone, castZone?.volume != volume { castZone?.volume = volume }
        if let i = castZones.firstIndex(where: { $0.id == zone }), castZones[i].volume != volume { castZones[i].volume = volume }
    }

    /// «Показать альбом» из плеера.
    /// «Поделиться песней»: ссылка с сервера, если он умеет шары; иначе текст «Название — Исполнитель».
    func share(_ song: Song) async { shareItems = await shareText(for: song) }

    func shareText(for song: Song) async -> ShareItems {
        let text = [song.title, song.displayArtist].compactMap { $0 }.joined(separator: " — ")
        var items: [Any] = [text]
        if let url = try? await client?.createShare(songID: song.id) { items.append(url) }
        return ShareItems(items: items)
    }

    // MARK: Обмен музыкой

    var canSendMusic: Bool { sharing?.send == true && !offline }

    /// Разрешена ли отправка и сколько запросов ждёт решения: раз в минуту, пока приложение на экране. Ошибка связи прежнего ответа не стирает.
    func refreshSharing() async {
        guard let client, let channel = client.channel, !offline else { return }
        do {
            let status = try await channel.sharingStatus()
            if self.client === client { sharing = status }
        }
        catch SharingError.unsupported { if self.client === client { sharing = nil } }
        catch {}
    }

    /// Возвращает false, если список получить не удалось: прежний остаётся.
    @discardableResult func loadShares() async -> Bool {
        guard let client, let channel = client.channel, let list = try? await channel.shares(), self.client === client else { return false }
        if list != shares { shares = list }
        return true
    }

    @discardableResult func loadImports() async -> Bool {
        guard let client, let channel = client.channel, let reply = try? await channel.musicImports(), self.client === client else { return false }
        if reply.imports != imports { imports = reply.imports }
        if let libraries = reply.libraries, libraries != importLibraries { importLibraries = libraries }
        return true
    }

    func showAlbum(of song: Song) async {
        guard let id = song.albumId, let client, let result = try? await client.album(id: id) else { return }
        pendingAlbum = result.album
    }

    /// «Показать артиста» из плеера и меню.
    func showArtist(of song: Song) {
        guard let id = song.artistId, let name = song.artist else { return }
        pendingArtist = Artist(id: id, name: name)
    }

    // MARK: Связь и офлайн

    private static let shortSession: URLSession = {
        let c = URLSessionConfiguration.ephemeral
        c.timeoutIntervalForRequest = 6
        c.waitsForConnectivity = false
        return URLSession(configuration: c, delegate: PoisqHTTP.redirectGuard, delegateQueue: nil)
    }()

    /// Проверка, отвечает ли сервер. Ошибку сети считаем недоступностью; ответ сервера (даже «ошибка») — доступностью.
    func checkServer() async {
        guard let pingClient else { return }
        let profileID = activeID
        // За время запроса сервер могли сменить: ответ прежнего ничего не говорит о новом.
        var stale: Bool { self.pingClient !== pingClient }
        guard network.isConnected else { setReachable(false); secureVerified = false; return }
        if let channel = pingClient.channel {
            // Был успешный обмен за последнюю минуту — он уже доказал и связь, и шифрование: радио лишний раз не будим.
            if let last = await channel.lastVerified, Date().timeIntervalSince(last) < 55 {
                guard !stale else { return }
                secureVerified = true
                setReachable(true)
                return
            }
        }
        do {
            try await pingClient.ping()
            if let channel = pingClient.channel, let profileID {
                let verified = await channel.lastVerified != nil
                await persistSecureState(profileID: profileID, channel: channel)
                guard !stale else { return }
                secureVerified = verified
            }
            guard !stale else { return }
            setReachable(true)
            await returnToPrimaryIfPossible()
        }
        catch where stale { return }
        catch let failure as SecureChannel.Failure {
            // Ключ не прошёл проверку, ответ не расшифровался или устройство отозвано — соединение не считается защищённым.
            secureVerified = false
            // Ответ пришёл — сервер доступен; ошибка 5xx за CDN означает, что Studio сейчас недоступен.
            if case .http(let code) = failure, code >= 500 { setReachable(false) } else { setReachable(true) }
        }
        catch is URLError { secureVerified = false; setReachable(await failover()) }
        catch SubsonicError.http(let code) where code >= 500 || code == 404 { setReachable(await failover()) }
        catch SubsonicError.decoding { setReachable(await failover()) }
        catch SubsonicError.secureRequired { await plainAccessRefused() }
        catch { setReachable(true) }
    }

    /// Адрес принимает только защищённый вход. Без токена спрашиваем, не выключили ли режим; иначе пробуем запасной
    /// (домашний) адрес, а если его нет — объясняем, что делать.
    private func plainAccessRefused() async {
        if let pingClient, let asked = try? await pingClient.plainSignInPolicy(), asked == .allowed,
           (try? await pingClient.ping()) != nil { return setReachable(true) }
        if await failover() { return setReachable(true) }
        setReachable(false)
        guard let id = activeID, secureNoticeShown != id else { return }
        secureNoticeShown = id
        SystemAlert.show(title: String(localized: "Secure sign-in required"),
                         message: String(localized: "This server accepts only the secure connection now. Add it again with the QR code from poisq Studio → Settings → Secure Transport."),
                         actions: [.init(title: String(localized: "Cancel"), style: .cancel),
                                   .init(title: String(localized: "Scan poisq QR")) { self.qrSignInRequested = true }])
    }
    /// Просьба открыть форму входа сразу со сканером QR.
    var qrSignInRequested = false
    @ObservationIgnored private var secureNoticeShown: UUID?

    /// Основной адрес не отвечает — пробуем запасные по порядку. Нашли живой — переключаем клиент на него на лету.
    private func failover() async -> Bool {
        guard let profile = activeServer, !profile.isSecure, !profile.alternateURLs.isEmpty, let client, let pingClient,
              let password = Keychain.load(account: profile.id.uuidString) else { return false }
        let headers = ServerHeaders.load(profile.id)
        for url in [profile.url] + profile.alternateURLs where url != client.baseURL && secureProfile(forHost: url.host()) == nil {
            let probe = SubsonicClient(baseURL: url, username: profile.username, password: password, headers: headers, session: Self.shortSession)
            if await Self.answers(probe) {
                client.setBaseURL(url); pingClient.setBaseURL(url)
                return true
            }
        }
        return false
    }

    /// Ответ сервера (даже «ошибка») — это живой адрес; сетевая ошибка — нет.
    private static func answers(_ c: SubsonicClient) async -> Bool {
        do {
            if try await c.plainSignInPolicy() == .secureRequired { return false }     // до отправки токена
            try await c.ping()
            return true
        }
        catch is URLError, SubsonicError.decoding, SubsonicError.secureRequired { return false }
        catch SubsonicError.http(let code) where code >= 500 || code == 404 { return false }
        catch { return true }
    }

    /// Когда работаем на запасном адресе, а основной ожил — возвращаемся на основной.
    private func returnToPrimaryIfPossible() async {
        guard let profile = activeServer, !profile.isSecure, let client, let pingClient, client.baseURL != profile.url,
              let password = Keychain.load(account: profile.id.uuidString) else { return }
        let probe = SubsonicClient(baseURL: profile.url, username: profile.username, password: password,
                                   headers: ServerHeaders.load(profile.id), session: Self.shortSession)
        if await Self.answers(probe) { client.setBaseURL(profile.url); pingClient.setBaseURL(profile.url) }
    }

    private func setReachable(_ value: Bool) {
        let returned = value && !serverReachable
        serverReachable = value
        applyOfflineState()
        // Приложение запустили без связи: список медиатек ещё не загружен.
        if returned, libraries.isEmpty { Task { await reloadLibraries() } }
        if value { Task { await flushScrobbles() } }          // связь вернулась — досылаем прослушанное офлайн
    }

    /// Приложение на экране или нет. В фоне сервер не проверяется по таймеру: каждая проверка будит модем,
    /// а связь и так видна по смене сети и по ошибкам самих запросов. На экране — раз в минуту.
    func setForeground(_ active: Bool) {
        guard active != isForeground else { return }
        isForeground = active
        if active { startReachability() } else { reachabilityTask?.cancel(); reachabilityTask = nil }
    }
    @ObservationIgnored private var isForeground = true

    /// Раз в минуту, а при пропавшем сервере каждые несколько секунд, проверяем, не вернулся ли он.
    private func startReachability() {
        reachabilityTask?.cancel()
        guard isForeground else { return }
        reachabilityTask = Task { [weak self] in
            while !Task.isCancelled {
                await self?.checkServer()
                await self?.refreshSharing()
                let ok = self?.serverReachable ?? true
                try? await Task.sleep(for: .seconds(ok ? 60 : 6))
            }
        }
    }

    /// Реагирует на смену офлайн-состояния: перестраивает очередь и показывает плашку возврата.
    private func applyOfflineState() {
        let now = offline
        guard now != lastOffline else { return }
        let wasAuto = lastOffline && !downloadedOnly
        lastOffline = now
        player?.offlineChanged(now)
        if !now && wasAuto {
            showBackOnline = true
            Task { try? await Task.sleep(for: .seconds(3)); showBackOnline = false }
        }
    }

    // MARK: Скробблинг и сессия

    func flushScrobbles() async {
        guard let client, let sid = activeID, !offline else { return }
        await scrobbles.flush(client: client, serverID: sid)
    }

    /// Сохраняет сессию не чаще раза в пару секунд (смена трека, пауза и перемотка приходят пачками).
    private func scheduleSessionSave() {
        sessionSaveTask?.cancel()
        sessionSaveTask = Task { [weak self] in
            try? await Task.sleep(for: .seconds(2))
            guard !Task.isCancelled else { return }
            self?.saveSession()
        }
    }

    /// Пишет сессию на устройство, а при включённой синхронизации — и на сервер (не чаще раза в 20 секунд).
    func saveSession(toServer: Bool = true) {
        guard let player, let sid = activeID, let snapshot = player.snapshot() else { return }
        SessionStore.save(snapshot, serverID: sid)
        guard toServer, syncQueueEnabled, !offline, let client, Date().timeIntervalSince(lastServerSave) > 20 else { return }
        lastServerSave = Date()
        let ids = snapshot.songs.map(\.id)
        Task { try? await client.savePlayQueue(ids: ids, current: ids.first, positionMs: (snapshot.position * 1000).clampedInt) }
    }

    /// При запуске поднимает последнюю сессию: из файла на устройстве или, если на сервере она новее (играли на другом устройстве), с сервера.
    private func restoreSession(player: Player, client: SubsonicClient, serverID: UUID) async {
        let local = SessionStore.load(serverID: serverID)
        var chosen = local
        if syncQueueEnabled, !offline, let remote = try? await client.playQueue(),
           let changed = remote.changed, changed > (local?.savedAt ?? .distantPast).addingTimeInterval(10) {
            // Сервер новее: берём его очередь с текущего трека (то, что уже прослушано, не нужно).
            let start = remote.songs.firstIndex { $0.id == remote.current } ?? 0
            chosen = PlayerSnapshot(songs: Array(remote.songs[start...]), position: Double(remote.positionMs) / 1000,
                                    shuffleOn: local?.shuffleOn ?? false, repeatMode: local?.repeatMode ?? .off, endless: false,
                                    savedAt: changed, favoriteOverrides: local?.favoriteOverrides)
        }
        guard let chosen, self.player === player else { return }       // за время запроса сервер могли сменить
        player.restore(chosen)
        let queueCoverKeys = chosen.songs.prefix(6).compactMap(\.coverArt).map { "\(serverID.uuidString)_\($0)_200" }
        covers.prewarm(keys: queueCoverKeys)
    }

    // MARK: Обложки

    /// Обложки запрашиваются тремя размерами: больше попаданий в кеш, меньше загрузок одной и той же картинки.
    private static let coverSizes = [200, 500, 900]
    private static func coverSize(_ pixels: Int) -> Int { coverSizes.first { $0 >= pixels } ?? coverSizes.last! }

    func cachedCoverImage(_ id: String, pixels: Int) -> UIImage? {
        guard let sid = activeID else { return nil }
        return covers.cachedImage(key: "\(sid.uuidString)_\(id)_\(Self.coverSize(pixels))")
    }

    func coverImageResult(_ id: String, pixels requested: Int) async -> CoverCache.Result {
        guard let client, let sid = activeID else { return CoverCache.Result(image: nil, fromCache: false) }
        let pixels = Self.coverSize(requested)
        let key = "\(sid.uuidString)_\(id)_\(pixels)"
        let larger = Self.coverSizes.filter { $0 > pixels }.map { "\(sid.uuidString)_\(id)_\($0)" }
        if client.channel != nil {
            return await covers.imageResult(key: key, larger: larger, pixels: pixels) { try await client.coverArtData(id: id, size: pixels) }
        }
        return await covers.imageResult(key: key, larger: larger, pixels: pixels) { try client.coverArtURL(id: id, size: pixels) }
    }

    func coverImage(_ id: String, pixels: Int) async -> UIImage? {
        await coverImageResult(id, pixels: pixels).image
    }

    private func prewarmStartupCovers(serverID: UUID) {
        var keys: [String] = []
        for pin in pins.pins {
            if let coverID = pin.album?.coverArt ?? pin.playlist?.coverArt {
                keys.append("\(serverID.uuidString)_\(coverID)_200")
            }
        }
        if let local = SessionStore.load(serverID: serverID) {
            for song in local.songs.prefix(4) {
                if let coverID = song.coverArt {
                    keys.append("\(serverID.uuidString)_\(coverID)_200")
                }
            }
            if let currentCover = local.songs.first?.coverArt {
                keys.append("\(serverID.uuidString)_\(currentCover)_900")
            }
        }
        covers.prewarm(keys: keys)
    }

    // MARK: Медиатеки

    func reloadLibraries() async {
        guard let client else { return }
        guard let fresh = try? await client.musicFolders(), self.client === client else { return }
        libraries = fresh
        if let id = selectedLibraryID, !fresh.contains(where: { $0.id == id }) { select(nil) }   // пропала с сервера
    }

    /// Своё имя побеждает имя с сервера.
    func name(of folder: MusicFolder) -> String {
        guard let alias = activeServer?.aliases[folder.id], !alias.isEmpty else { return folder.name }
        return alias
    }

    func rename(_ folder: MusicFolder, to newName: String) {
        guard let i = servers.firstIndex(where: { $0.id == activeID }) else { return }
        let trimmed = newName.trimmingCharacters(in: .whitespaces)
        servers[i].aliases[folder.id] = trimmed.isEmpty ? nil : trimmed
        saveServers()
    }

    func select(_ id: String?) {
        guard let i = servers.firstIndex(where: { $0.id == activeID }) else { return }
        servers[i].libraryID = id
        saveServers()
        player?.libraryID = id        // при активном shuffle очередь пересоберётся
    }

    /// Подзаголовок главной. nil, если медиатека одна и выбирать нечего.
    var libraryTitle: String? {
        guard libraries.count > 1 else { return nil }
        guard let id = selectedLibraryID, let f = libraries.first(where: { $0.id == id }) else { return String(localized: "All Libraries") }
        return name(of: f)
    }

    /// Есть ли что переключать по нажатию на заголовок.
    /// Меняется при смене сервера или медиатеки — по нему главная перезагружает данные.
    var contentKey: String { "\(activeID?.uuidString ?? "")|\(selectedLibraryID ?? "")" }

    // MARK: Загрузки

    func download(_ songs: [Song]) {
        guard let client, let id = activeID else { return }
        let cache = self.cache
        let skipped = downloads.download(songs, client: client, serverID: id, quality: downloadQuality) { song, quality in
            cache.url(for: song, serverID: id, quality: quality)
        }
        if skipped > 0 { downloadLimitReached = true }
    }

    private func applyDownloadLimit() {
        downloads.limitBytes = downloadLimitGB > 0 ? Int64(downloadLimitGB) * 1_073_741_824 : nil
    }
    func removeDownloads(_ songs: [Song]) { if let id = activeID { downloads.remove(songs, serverID: id) } }
    /// Качество, в котором трек реально играет сейчас (для строки под полосой прогресса).
    func qualityInUse(for song: Song) -> StreamQuality {
        guard let player else { return playbackQuality }
        switch player.source(of: song) {
        case .downloaded: return activeID.map { downloads.quality(of: song, serverID: $0) } ?? .original
        case .cached, .streaming: return playbackQuality
        }
    }

    func isDownloaded(_ song: Song) -> Bool { activeID.map { downloads.isDownloaded(song, serverID: $0) } ?? false }
    /// Загруженные песни текущего сервера.
    var downloadedSongs: [Song] { activeID.map { downloads.songs(serverID: $0) } ?? [] }
    /// Альбомы, собранные из загруженных песен.
    var downloadedAlbums: [Album] {
        var seen = Set<String>(); var out: [Album] = []
        for s in downloadedSongs {
            guard let aid = s.albumId, seen.insert(aid).inserted else { continue }
            out.append(Album(id: aid, name: s.album ?? "", artist: s.artist, coverArt: s.coverArt))
        }
        return out
    }

    var hasSwitcher: Bool { servers.count > 1 || libraries.count > 1 }

    // MARK: Хранение

    private func loadServers() {
        URLCache.shared.removeAllCachedResponses()          // прежние версии оставляли там ссылки с токеном входа
        guard let data = defaults.data(forKey: Key.servers), let list = try? JSONDecoder().decode([ServerProfile].self, from: data) else { return }
        servers = list
    }

    private func saveServers() {
        defaults.set(try? JSONEncoder().encode(servers), forKey: Key.servers)
        guardSecureHosts()
    }

    /// На хосты защищённых профилей обычные запросы с токеном не строятся ни одним клиентом приложения.
    private func guardSecureHosts() {
        PlainAccessGate.shared.setSecureHosts(servers.compactMap { $0.secure?.pairing?.origin.host() })
    }

    /// Первые сборки хранили один сервер в отдельных ключах — переносим в список.
    private func migrateLegacySession() {
        guard servers.isEmpty, let s = defaults.string(forKey: "server"), let url = URL(string: s), let user = defaults.string(forKey: "user") else { return }
        let old = "\(user)@\(url.absoluteString)"
        if let password = Keychain.load(account: old) {
            let name = defaults.string(forKey: "serverName") ?? ""
            let p = ServerProfile(name: name.isEmpty ? (url.host() ?? "poisq") : name, url: url, username: user,
                                  libraryID: defaults.string(forKey: "library"))
            Keychain.save(password, account: p.id.uuidString)
            Keychain.delete(account: old)
            servers = [p]
            saveServers()
        }
        for k in ["server", "user", "serverName", "library", "libraryAliases"] { defaults.removeObject(forKey: k) }
    }
}
