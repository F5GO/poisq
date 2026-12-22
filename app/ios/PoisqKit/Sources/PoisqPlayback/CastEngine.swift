import Foundation
import PoisqCore

enum CastError: Error { case skipping }

/// Движок-пульт: звук играет на колонке Music Assistant через прокси poisq (`poisqCast*`), телефон только управляет.
/// Очередью по-прежнему ведает Player: движок получает текущую и следующую песню, как обычный движок для gapless.
/// Песню узнаём по `id` в ссылке на стрим, поэтому Player в этом режиме всегда отдаёт ссылки сервера, а не файлы с устройства.
@MainActor
public final class CastEngine: PlaybackEngine {
    private let client: SubsonicClient
    public let zone: String
    public private(set) var state: EngineState = .idle
    public private(set) var currentURL: URL?

    public var onTrackStarted: ((URL) -> Void)?
    public var onStateChanged: ((EngineState) -> Void)?
    public var onError: ((Error) -> Void)?
    /// Громкость колонки 0…100 из опроса: сообщаем только изменения, в том числе сделанные не из приложения.
    public var onVolumeChanged: ((Int) -> Void)?
    private var reportedVolume: Int?

    /// Зеркало очереди колонки: индексы совпадают с индексами очереди MA.
    private var items: [URL] = []
    private var index = -1
    private var basePosition = 0.0
    private var baseTime = Date()
    private var chain: Task<Void, Never> = Task {}     // команды идут строго по очереди: запуск → add → seek
    private var pending = 0                            // пока команды в пути, ответы опроса устарели
    private var poll: Task<Void, Never>?
    private let pollInterval: Duration
    private let startGrace: TimeInterval
    /// Команда запуска вернула ошибку, но MA мог её выполнить (ответ не дождались): до этого момента ждём, что колонка заиграет.
    private var failedStart: (error: Error, until: Date)?
    /// Колонка сама перешла к следующей песне: когда и сколько раз подряд — слишком быстро.
    private var lastChange = Date.distantPast
    private var quickChanges = 0
    static let maxQuickChanges = 3
    static let quickChange: TimeInterval = 5

    public init(client: SubsonicClient, zone: String, pollInterval: Duration = .seconds(1), startGrace: TimeInterval = 8) {
        self.startGrace = startGrace
        self.client = client
        self.zone = zone
        self.pollInterval = pollInterval
    }

    public var progress: Double { state == .playing ? basePosition + Date().timeIntervalSince(baseTime) : basePosition }
    public var duration: Double { 0 }                 // длину Player берёт из метаданных песни
    // shortcut: громкость колонки — ползунком в окне колонок и плашкой на обложке (AppModel.setCastVolume); эквалайзер, ReplayGain, повтор трека и затухание таймера сна на колонке не работают.
    public var volume: Float = 1
    public var requestHeaders: [String: String] = [:]
    public func setEqualizer(_ config: EQConfig) {}
    public func setReplayGain(_ db: Float) {}
    public func setRepeatOne(_ on: Bool) {}

    static func songID(_ url: URL) -> String? {
        URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "id" }?.value
    }

    /// Запуск, ещё не отправленный на колонку. Пока он ждёт своей очереди, новые play/enqueue правят его, а не копят команды:
    /// Player на каждое «вперёд» запускает песню и заново ставит весь хвост очереди — это одна команда, а не по запросу на песню.
    private struct Start { var urls: [URL]; var seek: Int? }
    private var start: Start?
    private var adds: [URL]?                             // так же склеиваем добавления в конец
    private var seekTarget: (position: Double, until: Date)? // MA сообщает новую позицию только после перезапуска: до тех пор счётчик держим сами
    private var expected: Int?                           // после запуска MA не сразу сообщает новый индекс: до тех пор опрос устарел

    public func play(_ url: URL) {
        guard Self.songID(url) != nil else { onError?(SubsonicError.invalidURL); return }
        basePosition = 0; baseTime = Date()
        seekTarget = nil
        failedStart = nil; quickChanges = 0; lastChange = .distantPast
        update(.loading)
        adds = nil                                     // очередь всё равно заменится
        if start == nil { send(onFailure: { [weak self] in self?.startFailed($0) }) { [weak self] in try await self?.sendStart() } }
        start = Start(urls: [url])
        startPolling()
    }

    public func enqueue(_ url: URL) {
        guard Self.songID(url) != nil else { return }
        if start != nil { start?.urls.append(url); return }
        if adds == nil { adds = []; send { [weak self] in try await self?.sendAdds() } }
        adds?.append(url)
    }

    public func dequeue(_ url: URL) {
        if let i = start?.urls.lastIndex(of: url), i > 0 { start?.urls.remove(at: i); return }
        if start != nil { return }                     // песня из старой очереди, её и так заменит запуск
        if let i = adds?.lastIndex(of: url) { adds?.remove(at: i); return }
        guard let i = items.lastIndex(of: url), i > index else { return }
        items.remove(at: i)
        send { [client, zone] in try await client.castControl(zone: zone, action: "remove", position: i) }
    }

    /// Если новая очередь — хвост той, что уже на колонке (вперёд, назад, переход по очереди), просто переходим к песне:
    /// MA не пересобирает очередь и не перечитывает файлы. Иначе заменяем очередь целиком.
    private func sendStart() async throws {
        guard let s = start else { return }
        start = nil
        let ids = s.urls.compactMap(Self.songID)
        let k = items.count - ids.count
        index = -1; currentURL = nil                   // опрос сообщит о запуске, как о смене трека
        // С места посреди песни — только заменой очереди: переход по индексу сначала заиграл бы с нуля.
        if s.seek ?? 0 == 0, k >= 0, items[k...].map(Self.songID) == ids.map(Optional.some) {
            items.replaceSubrange(k..., with: s.urls)  // ссылки новые (свежая подпись), песни те же
            expected = k
            try await client.castControl(zone: zone, action: "index", position: k)
        } else {
            items = s.urls
            expected = 0
            try await client.castPlay(zone: zone, ids: ids, offset: s.seek ?? 0)
        }
    }

    /// Ошибка запуска не значит, что песня плохая: чаще колонка отвечает дольше, чем мы ждём. Сначала смотрим на саму колонку.
    private func startFailed(_ error: Error) {
        guard poll != nil, start == nil else { return }    // остановили или уже запускают другое
        failedStart = (error, Date().addingTimeInterval(startGrace))
    }

    /// Колонка не играет: останавливаемся на месте. Зеркалу очереди больше не верим — следующий запуск отправит её целиком.
    private func fail(_ error: Error) {
        poll?.cancel(); poll = nil
        basePosition = progress; baseTime = Date()
        items = []; index = -1; currentURL = nil
        start = nil; adds = nil; expected = nil; seekTarget = nil; failedStart = nil; quickChanges = 0
        update(.idle)
        onError?(error)
    }

    private func sendAdds() async throws {
        guard let urls = adds, !urls.isEmpty else { adds = nil; return }
        adds = nil
        items += urls
        try await client.castControl(zone: zone, action: "add", ids: urls.compactMap(Self.songID))
    }

    public func skipToNext() {
        guard items.indices.contains(index + 1) else { return }
        send { [client, zone] in try await client.castControl(zone: zone, action: "next") }
    }

    public func seek(to seconds: Double) {
        basePosition = seconds; baseTime = Date()
        seekTarget = (seconds, Date().addingTimeInterval(10))
        quickChanges = 0
        if start != nil { start?.seek = seconds.clampedInt; return }
        send(onFailure: { [weak self] _ in self?.seekTarget = nil }) { [weak self, client, zone] in
            try await client.castControl(zone: zone, action: "seek", position: seconds.clampedInt)
            await self?.holdSeek()
        }
    }

    /// Команда может идти дольше, чем держим счётчик: отсчёт — с момента, когда колонка её приняла.
    private func holdSeek() {
        guard seekTarget != nil else { return }
        seekTarget?.until = Date().addingTimeInterval(10)
    }

    public func pause() {
        basePosition = progress; baseTime = Date()
        update(.paused)
        send { [client, zone] in try await client.castControl(zone: zone, action: "pause") }
    }

    public func resume() {
        baseTime = Date()
        update(.playing)
        send { [client, zone] in try await client.castControl(zone: zone, action: "play") }
    }

    public func stop() {
        poll?.cancel(); poll = nil
        items = []; index = -1; currentURL = nil; basePosition = 0
        start = nil; adds = nil; expected = nil; seekTarget = nil; failedStart = nil; quickChanges = 0
        update(.idle)
        send { [client, zone] in
            try await client.castControl(zone: zone, action: "stop")
            try await client.castControl(zone: zone, action: "clear")
        }
    }

    /// Команды выполняются по одной. Ошибка одной не ломает очередь команд.
    private func send(onFailure: (@MainActor (Error) -> Void)? = nil, _ body: @escaping @Sendable () async throws -> Void) {
        pending += 1
        let previous = chain
        chain = Task { [weak self] in
            await previous.value
            do { try await body() } catch { onFailure?(error) }
            self?.pending -= 1
            if self?.pending == 0 { await self?.refresh() }   // команды отработали — сразу узнаём состояние, не ждём такта опроса
        }
    }

    private func startPolling() {
        guard poll == nil else { return }
        poll = Task { [weak self, pollInterval] in
            while !Task.isCancelled {
                guard let self else { return }
                await self.refresh()
                try? await Task.sleep(for: pollInterval)
            }
        }
    }

    private func refresh() async {
        guard pending == 0 else { return }
        let s = try? await client.castStatus(zone: zone)
        guard pending == 0, poll != nil, !Task.isCancelled else { return }
        if let s { apply(s) }
        if let f = failedStart, Date() >= f.until { fail(f.error) }
    }

    /// Состояние колонки → зеркало и события для Player.
    func apply(_ s: SubsonicClient.CastStatus) {
        if s.volume >= 0, s.volume != reportedVolume {      // -1 — колонка громкость не сообщает
            reportedVolume = s.volume
            onVolumeChanged?(s.volume)
        }
        if failedStart != nil {
            guard s.index == expected, s.state == "playing" else { return }
            failedStart = nil                          // команда всё-таки выполнилась
        }
        if let e = expected { guard s.index == e else { return }; expected = nil }
        let idle = s.state != "playing" && s.state != "paused"
        let restarting: Bool
        if let t = seekTarget, Date() < t.until { restarting = idle || s.position < t.position - 2 || s.position > progress + 2 } else { restarting = false }
        // Старая позиция до перезапуска — счётчик не откатываем. Молчащая колонка сообщает 0 — место тоже не теряем.
        if !restarting, !idle {
            seekTarget = nil
            basePosition = s.position; baseTime = Date()
        }
        if s.index != index, items.indices.contains(s.index) {
            // Песни сменяются сами каждые несколько секунд — колонка не может играть и листает очередь. Не даём листать бесконечно.
            let now = Date()
            quickChanges = index >= 0 && now.timeIntervalSince(lastChange) < Self.quickChange ? quickChanges + 1 : 0
            lastChange = now
            if quickChanges >= Self.maxQuickChanges {
                send { [client, zone] in try await client.castControl(zone: zone, action: "stop") }
                fail(CastError.skipping)
                return
            }
            basePosition = idle ? 0 : s.position; baseTime = now
            index = s.index
            currentURL = items[s.index]
            onTrackStarted?(items[s.index])
        }
        switch s.state {
        case "playing": update(.playing)
        case "paused": update(.paused)
        default: if index >= 0, !restarting { update(.idle) }      // очередь доиграла; при перемотке колонка молчит, пока перезапускается
        }
    }

    private func update(_ new: EngineState) {
        guard new != state else { return }
        state = new
        onStateChanged?(new)
    }
}
