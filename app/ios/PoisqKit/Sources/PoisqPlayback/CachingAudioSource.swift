import Foundation
import os
import AudioToolbox
import AudioStreaming
import PoisqCore

/// Источник аудио, который читает трек из общей загрузки (`TrackFetch`): звук идёт из уже пришедших байт,
/// а сама загрузка — одна на плеер и подкачку кеша. Используется для защищённого профиля всегда
/// и для обычного — когда трек играет в исходном качестве.
///
/// Поведение повторяет сетевой источник AudioStreaming, которого ждёт плеер:
/// - перемотка (`seek`) снимает паузу: после неё плеер не вызывает `resume()`;
/// - первые данные после старта или перемотки тоже снимают паузу: плеер просит перемотку сразу после старта,
///   откладывает её до разбора заголовка и без данных так и остался бы ждать;
/// - данные отдаются по одному срезу за проход очереди: пауза и перемотка плеера встают между срезами.
/// Очередь источника может надолго встать внутри `dataAvailable` (буфер плеера полон), поэтому загрузка
/// на неё не опирается: файл потокобезопасен, а очередь только читает его.
final class CachingAudioSource: NSObject, CoreAudioStreamSource, @unchecked Sendable {
    static let slice = 64 << 10

    weak var delegate: AudioStreamSourceDelegate?
    /// Сколько трека уже на устройстве (доля длины) — для полосы прокрутки.
    var onBuffered: (@Sendable (Double) -> Void)?
    /// Файл трека целиком сохранён в кеш.
    var onStored: (@Sendable () -> Void)?
    let underlyingQueue: DispatchQueue
    let audioFileHint: AudioFileTypeID

    private(set) var position = 0
    private(set) var length = 0

    private let fetch: TrackFetch
    private let registry: TrackFetches
    private var observer: UUID?

    private var generation = 0
    private let suspendedFlag = OSAllocatedUnfairLock(initialState: false)
    private var suspended: Bool {
        get { suspendedFlag.withLock { $0 } }
        set { suspendedFlag.withLock { $0 = newValue } }
    }
    private var deliveryScheduled = false
    private var firstDataPending = true
    private var endReported = false
    private var failure: Error?
    private var errorReported = false

    /// `fetch` уже взят из `registry` (acquire); источник отпускает его, когда больше не нужен.
    init(fetch: TrackFetch, registry: TrackFetches = .shared, suffix: String?, queue: DispatchQueue) {
        self.fetch = fetch
        self.registry = registry
        underlyingQueue = queue
        audioFileHint = Self.fileType(suffix: suffix)
        super.init()
        observer = fetch.observe { [weak self] event in self?.handle(event) }
    }

    deinit {
        if let observer { fetch.unobserve(observer) }
        registry.release(fetch)
    }

    private func handle(_ event: TrackFetch.Event) {
        switch event {
        case .progress(let fraction): onBuffered?(fraction)
        case .stored: onStored?()
        case .notStored: break
        case .data: underlyingQueue.async { self.scheduleDelivery() }
        case .failed(let error):
            // Ошибка важна, только когда плееру не хватит уже скачанного: это решает deliver().
            underlyingQueue.async {
                self.failure = error
                self.scheduleDelivery()
            }
        }
    }

    func seek(at offset: Int) {
        generation += 1
        suspended = false
        firstDataPending = true
        endReported = false
        position = max(0, offset)
        if let file = fetch.file { length = file.size }
        failure = nil
        errorReported = false
        fetch.need(from: position)
        scheduleDelivery()
    }

    func close() {
        generation += 1
    }

    func suspend() { suspended = true }

    func resume() {
        suspended = false
        underlyingQueue.async { self.scheduleDelivery() }
    }

    /// Ставит отдачу следующего среза в очередь, если она ещё не стоит.
    private func scheduleDelivery() {
        guard !deliveryScheduled else { return }
        deliveryScheduled = true
        underlyingQueue.async {
            self.deliveryScheduled = false
            self.deliver()
        }
    }

    /// Отдаёт плееру один срез и уступает очередь; следующий срез — отдельным проходом.
    private func deliver() {
        guard let file = fetch.file else { reportFailureIfAny(); return }
        length = file.size
        let ready = file.available(from: position)
        if firstDataPending, ready > 0 || position >= length {
            firstDataPending = false
            suspended = false            // как ответ сервера у сетевого источника
        }
        guard !suspended else { return }
        if ready > 0, let data = file.read(at: position, count: min(Self.slice, ready)), !data.isEmpty {
            position += data.count
            delegate?.dataAvailable(source: self, data: data)
            scheduleDelivery()
        } else if position >= length, !endReported {
            endReported = true
            delegate?.endOfFileOccurred(source: self)
        } else if ready == 0 {
            reportFailureIfAny()
        }
    }

    private func reportFailureIfAny() {
        guard let failure, !errorReported else { return }
        errorReported = true
        delegate?.errorOccurred(source: self, error: failure)
    }

    static func fileType(suffix: String?) -> AudioFileTypeID {
        switch suffix?.lowercased() {
        case "mp3": kAudioFileMP3Type
        case "flac": kAudioFileFLACType
        case "m4a", "m4b", "mp4", "alac": kAudioFileM4AType
        case "aac": kAudioFileAAC_ADTSType
        case "wav": kAudioFileWAVEType
        case "aif", "aiff": kAudioFileAIFFType
        case "caf": kAudioFileCAFType
        default: 0
        }
    }
}
