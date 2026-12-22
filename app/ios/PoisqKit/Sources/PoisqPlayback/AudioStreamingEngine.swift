import Foundation
import AVFoundation
import AudioToolbox
import AudioStreaming
import PoisqCore

@MainActor
public final class AudioStreamingEngine: NSObject, PlaybackEngine {
    /// Как у AudioStreaming по умолчанию, кроме запаса после опустошения буфера: там 7 с звука.
    /// Перемотка на ещё не скачанное место через полсекунды тишины считается опустошением, и с 7 с
    /// звук после неё ждал несколько секунд даже на быстрой связи. 2 с хватает: загрузка трека
    /// идёт своим ходом и не зависит от буфера плеера, а сам буфер (10 с) по-прежнему заполняется до конца.
    static let configuration = AudioPlayerConfiguration(
        flushQueueOnSeek: false, bufferSizeInSeconds: 10, secondsRequiredToStartPlaying: 1,
        gracePeriodAfterSeekInSeconds: 0.5, secondsRequiredToStartPlayingAfterBufferUnderrun: 2, enableLogs: false)
    private let player = AudioPlayer(configuration: AudioStreamingEngine.configuration)
    public private(set) var state: EngineState = .idle
    public private(set) var currentURL: URL?

    public var onTrackStarted: ((URL) -> Void)?
    public var onStateChanged: ((EngineState) -> Void)?
    public var onError: ((Error) -> Void)?

    public var progress: Double { player.progress }
    public var duration: Double { player.duration }

    /// Эквалайзер (до 16 полос) и пик-лимитер после него: даже при сильных усилениях звук не клиппует.
    private let eq = AVAudioUnitEQ(numberOfBands: 16)
    /// Отдельный узел выравнивания громкости: работает независимо от эквалайзера.
    private let gain = AVAudioUnitEQ(numberOfBands: 1)
    private let limiter = AVAudioUnitEffect(audioComponentDescription: AudioComponentDescription(
        componentType: kAudioUnitType_Effect, componentSubType: kAudioUnitSubType_PeakLimiter,
        componentManufacturer: kAudioUnitManufacturer_Apple, componentFlags: 0, componentFlagsMask: 0))

    public override init() {
        super.init()
        player.delegate = self
        eq.bypass = true
        limiter.bypass = true
        gain.bypass = true
        gain.bands[0].bypass = true
        player.attach(nodes: [gain, eq, limiter])
    }

    public var volume: Float {
        get { player.volume }
        set { player.volume = newValue }
    }

    public func setReplayGain(_ db: Float) {
        gain.globalGain = min(max(db, -24), 24)
        gain.bypass = abs(db) < 0.05
    }

    public func setEqualizer(_ config: EQConfig) {
        eq.bypass = !config.enabled
        limiter.bypass = !config.enabled
        eq.globalGain = min(max(config.preampDb, -24), 24)
        for (i, band) in eq.bands.enumerated() {
            guard i < config.bands.count else { band.bypass = true; continue }
            let b = config.bands[i]
            switch b.kind {
            case .peak: band.filterType = .parametric
            case .lowShelf: band.filterType = .lowShelf
            case .highShelf: band.filterType = .highShelf
            }
            band.frequency = b.frequency
            band.bandwidth = Self.bandwidthOctaves(q: b.q)
            band.gain = min(max(b.gain, -24), 24)
            band.bypass = false
        }
    }

    /// Ширина полосы в октавах по добротности Q: BW = 2·asinh(1/(2Q))/ln 2.
    nonisolated static func bandwidthOctaves(q: Float) -> Float {
        let q = max(q, 0.1)
        return min(max(2 * asinh(1 / (2 * q)) / Float(M_LN2), 0.05), 5)
    }

    public var requestHeaders: [String: String] = [:]
    /// Адрес принадлежит серверу профиля: только ему уходят `requestHeaders`. В них бывают секреты (токены Cloudflare Access),
    /// поэтому стороннему радио они не раскрываются.
    public var isServerURL: ((URL) -> Bool) = { _ in true }
    private func headers(for url: URL) -> [String: String] { url.isFileURL || !isServerURL(url) ? [:] : requestHeaders }

    /// Чтение треков защищённого профиля через канал. Ссылки `poisq-secure://` без него не воспроизводятся.
    public var secureMedia: SecureMediaFetching?
    /// Файл кеша для трека. Есть файл — трек качается один раз общей загрузкой (`TrackFetches`) и играет из неё,
    /// готовый файл становится кешем. nil у обычной ссылки — сетевой поток AudioStreaming (радио, перекодирование).
    public var cacheSlot: ((URL) -> CacheSlot?)?
    /// Трек скачан целиком: сохранён в кеш или сетевой поток дочитан до конца. Сигнал начать подкачку следующих.
    public var onTrackDownloaded: ((URL) -> Void)?
    /// Формат вывода AudioPlayer по умолчанию; источник со своим потоком данных должен его указать.
    private static let outputFormat = AVAudioFormat(commonFormat: .pcmFormatFloat32, sampleRate: 44100, channels: 2, interleaved: true)!

    /// Kill switch: при активном защищённом профиле прямая http(s)-ссылка на его сервер не открывается никогда —
    /// трафик к серверу идёт только через канал или не идёт вовсе. Сторонние адреса (интернет-радио) не затрагиваются.
    private func bypassesChannel(_ url: URL) -> Bool {
        guard let secureMedia, let scheme = url.scheme?.lowercased(), scheme == "http" || scheme == "https" else { return false }
        return url.host().map(ServerURL.canonicalHost) == secureMedia.secureOrigin.host().map(ServerURL.canonicalHost)
    }

    /// Источник из общей загрузки: защищённый трек — всегда, обычный — когда у трека есть файл кеша.
    private func cachingSource(for url: URL) -> CachingAudioSource? {
        let slot = cacheSlot?(url)
        let origin: TrackOrigin
        if url.scheme == SubsonicClient.secureStreamScheme {
            guard let secureMedia else { return nil }
            origin = .secure(url: url, fetcher: secureMedia)
        } else if secureMedia == nil, let slot, !url.isFileURL {
            // Обычная ссылка — только у обычного профиля. У защищённого трек идёт лишь каналом и файлом по билету,
            // а остальные ссылки (интернет-радио) — прежним путём через kill switch.
            origin = .http(url: url, headers: headers(for: url))
        } else {
            return nil
        }
        let suffix = slot?.url.pathExtension ?? URLComponents(url: url, resolvingAgainstBaseURL: false)?.queryItems?.first { $0.name == "suffix" }?.value
        let source = CachingAudioSource(fetch: TrackFetches.shared.acquire(origin: origin, slot: slot), suffix: suffix, queue: player.sourceQueue)
        source.onBuffered = { [weak self] fraction in
            Task { @MainActor in self?.bufferHandler?(url, fraction) }
        }
        source.onStored = { [weak self] in
            Task { @MainActor in self?.onTrackDownloaded?(url) }
        }
        return source
    }

    public func play(_ url: URL) {
        update(.loading)
        currentURL = url
        if let source = cachingSource(for: url) {
            player.play(source: source, entryId: url.absoluteString, format: Self.outputFormat)
            return
        }
        guard url.scheme != SubsonicClient.secureStreamScheme, !bypassesChannel(url) else { update(.idle); return }
        player.play(url: url, headers: headers(for: url))
    }

    public func setRate(_ rate: Float) { player.rate = min(max(rate, 0.5), 2) }
    public func setMetadataHandler(_ handler: ((String) -> Void)?) { metadataHandler = handler }
    private var metadataHandler: ((String) -> Void)?
    public func setBufferHandler(_ handler: ((URL, Double) -> Void)?) { bufferHandler = handler }
    private var bufferHandler: ((URL, Double) -> Void)?

    /// Очередь AudioPlayer правим только с его `sourceQueue`. `play` ставит трек сразу, а запускает его позже,
    /// на `sourceQueue`, и при запуске очищает очередь: треки, поставленные следом за `play` прямо отсюда,
    /// стирались, и после первого трека музыка вставала. Очередь последовательная, поэтому всё, что поставлено
    /// после `play`, выполняется после этой очистки и в том же порядке, что и вызовы.
    private func onSourceQueue(_ change: @escaping @Sendable (AudioPlayer) -> Void) {
        nonisolated(unsafe) let player = player
        player.sourceQueue.async { change(player) }
    }

    public func enqueue(_ url: URL) {
        if let source = cachingSource(for: url) {
            nonisolated(unsafe) let source = source
            let id = url.absoluteString, format = Self.outputFormat
            onSourceQueue { $0.queue(source: source, entryId: id, format: format) }
            return
        }
        guard url.scheme != SubsonicClient.secureStreamScheme, !bypassesChannel(url) else { return }
        let headers = headers(for: url)
        onSourceQueue { $0.queue(url: url, headers: headers) }
    }
    public func dequeue(_ url: URL) { onSourceQueue { $0.removeFromQueue(url: url) } }
    public func skipToNext() { onSourceQueue { $0.playNextInQueue() } }
    public func setRepeatOne(_ on: Bool) { player.loopMode = on ? .single(times: nil) : .off }
    public func pause() { player.pause() }
    public func resume() { player.resume() }
    public func seek(to seconds: Double) { player.seek(to: seconds) }

    public func stop() {
        player.stop()
        currentURL = nil
        update(.idle)
    }

    fileprivate func update(_ new: EngineState) {
        guard new != state else { return }
        state = new
        onStateChanged?(new)
    }
}

// Колбэки AudioStreaming приходят не с главного потока — переносим на MainActor.
extension AudioStreamingEngine: AudioPlayerDelegate {
    nonisolated public func audioPlayerDidStartPlaying(player: AudioPlayer, with entryId: AudioEntryId) {
        let id = entryId.id
        Task { @MainActor in
            guard let url = URL(string: id) else { return }
            self.currentURL = url
            self.onTrackStarted?(url)
        }
    }
    nonisolated public func audioPlayerDidFinishBuffering(player: AudioPlayer, with entryId: AudioEntryId) {
        // Сетевой поток дочитан: следующие треки можно подкачивать, не деля с ним связь.
        let id = entryId.id
        Task { @MainActor in
            guard let url = URL(string: id), !url.isFileURL, url.scheme != SubsonicClient.secureStreamScheme else { return }
            self.onTrackDownloaded?(url)
        }
    }
    nonisolated public func audioPlayerStateChanged(player: AudioPlayer, with newState: AudioPlayerState, previous: AudioPlayerState) {
        let mapped: EngineState? = switch newState {
        case .playing: .playing
        case .bufferring, .running, .ready: .loading
        case .paused: .paused
        case .stopped, .disposed, .error: .idle
        }
        guard let mapped else { return }
        Task { @MainActor in self.update(mapped) }
    }
    nonisolated public func audioPlayerDidFinishPlaying(player: AudioPlayer, entryId: AudioEntryId, stopReason: AudioPlayerStopReason, progress: Double, duration: Double) {}
    nonisolated public func audioPlayerUnexpectedError(player: AudioPlayer, error: AudioPlayerError) {
        Task { @MainActor in self.onError?(error) }
    }
    nonisolated public func audioPlayerDidCancel(player: AudioPlayer, queuedItems: [AudioEntryId]) {}
    nonisolated public func audioPlayerDidReadMetadata(player: AudioPlayer, metadata: [String: String]) {
        // ICY: поле StreamTitle обычно «Исполнитель - Название».
        let title = metadata.first { $0.key.lowercased().contains("streamtitle") }?.value
            ?? metadata.first { $0.key.lowercased() == "title" }?.value
        guard let title, !title.isEmpty else { return }
        Task { @MainActor in self.metadataHandler?(title) }
    }
}
