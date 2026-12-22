import Foundation
import os
import PoisqCore

/// Куда положить файл трека: готовый файл кеша и можно ли сохранить туда новый.
public struct CacheSlot: Sendable {
    public let url: URL
    public let store: Bool
    public init(url: URL, store: Bool) { self.url = url; self.store = store }
}

/// Откуда качать трек.
public enum TrackOrigin: Sendable {
    /// Защищённый профиль: зашифрованный файл по билету одной загрузкой, при неудаче — куски через канал.
    case secure(url: URL, fetcher: SecureMediaFetching)
    /// Обычный профиль: исходный файл по HTTP с диапазонами.
    case http(url: URL, headers: [String: String])
}

/// Одна загрузка одного трека в файл. Её делят плеер и подкачка кеша (`TrackFetches`): трек качается ровно один раз,
/// плеер читает уже пришедшие байты, а готовый файл становится файлом кеша — как кеш-при-воспроизведении
/// у Subsonic-клиентов на ExoPlayer.
///
/// Защищённый профиль: ключ файла приходит только по каналу, каждый кусок 64 КБ проверяется AES-GCM (номер и число
/// кусков в AAD). Билет не выдан, загрузка не удалась или кусок не прошёл проверку — остаток дочитывается через канал.
/// После перемотки за скачанное загрузка начинается с нового места, пропущенное докачивается в конце;
/// в кеш попадает только целый файл.
public final class TrackFetch: @unchecked Sendable {
    public enum Event: Sendable {
        /// Доля файла на устройстве; не чаще, чем на каждый 1 %.
        case progress(Double)
        /// Пришли новые байты (для отдачи плееру).
        case data
        case failed(Error)
        /// Файл целиком сохранён в кеш.
        case stored
        /// Файл скачан целиком, но в кеш не попал (нет места или сохранять не просили).
        case notStored
    }

    static let firstChunk = 256 << 10
    static let chunk = 4 << 20
    static let retryDelays: [Duration] = [.milliseconds(500), .seconds(1), .seconds(2)]
    /// Место чуть впереди уже записанного считается «по пути» у идущей загрузки — её не перезапускаем.
    static let aheadWindow = 1 << 20
    /// Сколько байт копить перед записью: меньше системных вызовов, а звук всё равно начинается быстро.
    static let writeBatch = 128 << 10
    /// Первая запись после запроса — раньше: плееру для старта нужна примерно секунда звука.
    static let firstWrite = 32 << 10

    let origin: TrackOrigin
    let slot: CacheSlot?
    private let transport: RangeTransport

    private struct State {
        var file: TrackFile?
        var ticket: SecureDownloadTicket?
        var ticketTried = false
        var channelOnly = false
        var noRanges = false
        var task: Task<Void, Never>?
        var taskID = 0
        var cursor: Int?                 // докуда дошла идущая загрузка
        var reported = -1.0
        var observers: [UUID: @Sendable (Event) -> Void] = [:]
        var stored = false
        var cancelled = false
    }
    private let state = OSAllocatedUnfairLock(initialState: State())

    init(origin: TrackOrigin, slot: CacheSlot?, transport: RangeTransport) {
        self.origin = origin
        self.slot = slot
        self.transport = transport
        if let slot, let cached = TrackFile(existing: slot.url) {
            state.withLock { $0.file = cached; $0.stored = true }
        }
    }

    deinit { state.withLock { $0.task }?.cancel() }

    var file: TrackFile? { state.withLock { $0.file } }
    var isStored: Bool { state.withLock { $0.stored } }

    func observe(_ handler: @escaping @Sendable (Event) -> Void) -> UUID {
        let id = UUID()
        state.withLock { $0.observers[id] = handler }
        return id
    }

    func unobserve(_ id: UUID) { _ = state.withLock { $0.observers.removeValue(forKey: id) } }

    /// Нужен звук с места `offset`. Идущая загрузка не прерывается, если это место уже есть или оно у неё по пути.
    func need(from offset: Int) {
        let restart = state.withLock { s -> Bool in
            guard !s.cancelled else { return false }
            if let file = s.file {
                if file.isComplete { return false }
                if s.task != nil {
                    if file.available(from: offset) > 0 { return false }
                    if let cursor = s.cursor, offset >= cursor, offset - cursor < Self.aheadWindow { return false }
                }
                return true
            }
            return s.task == nil || s.cursor != offset
        }
        if restart { start(from: offset) }
    }

    /// Останавливает загрузку и удаляет недокачанный файл. Готовый файл кеша остаётся.
    func cancel() {
        let (task, file) = state.withLock { s -> (Task<Void, Never>?, TrackFile?) in
            s.cancelled = true
            defer { s.task = nil }
            return (s.task, s.file)
        }
        task?.cancel()
        file?.discard()
    }

    private func start(from offset: Int) {
        let (old, id) = state.withLock { s -> (Task<Void, Never>?, Int) in
            s.taskID += 1
            s.cursor = offset
            return (s.task, s.taskID)
        }
        old?.cancel()
        // Под блокировкой: задача, закончившаяся раньше, чем её записали, иначе осталась бы «идущей» навсегда.
        state.withLock { s in
            guard s.taskID == id, !s.cancelled else { return }
            s.task = Task.detached(priority: .userInitiated) { [weak self] in
                await self?.fill(from: offset)
                self?.state.withLock { if $0.taskID == id { $0.task = nil; $0.cursor = nil } }
            }
        }
    }

    // MARK: - Загрузка

    private func fill(from start: Int) async {
        switch origin {
        case .secure(let url, let fetcher): await fillSecure(url: url, fetcher: fetcher, from: start)
        case .http(let url, let headers): await fillHTTP(url: url, headers: headers, from: start)
        }
    }

    /// Заводит файл, если его ещё нет. Под блокировкой: имя у файла одно на трек, и вторая загрузка (перемотка до первого
    /// байта) иначе стёрла бы файл первой, а в кеш мог попасть пустой.
    private func adopt(size: Int) throws -> TrackFile {
        try state.withLock { s in
            if s.cancelled { throw CancellationError() }
            if let file = s.file { return file }
            let made = try TrackFile(creating: partialURL(), size: size)
            s.file = made
            return made
        }
    }

    private func fillSecure(url: URL, fetcher: SecureMediaFetching, from start: Int) async {
        if !state.withLock({ $0.ticketTried }) {
            let ticket = try? await fetcher.mediaTicket(for: url)
            guard !Task.isCancelled else { return }
            let file = ticket.flatMap { t in t.size > 0 && t.chunkSize > 0 ? try? adopt(size: t.size) : nil }
            state.withLock {
                $0.ticketTried = true
                // Файл уже заведён другого размера — билет к нему не подходит.
                if let file, file.size == ticket?.size { $0.ticket = ticket } else { $0.channelOnly = true }
            }
        }
        var size = Self.firstChunk
        while !Task.isCancelled {
            let (file, ticket, channelOnly) = state.withLock { ($0.file, $0.ticket, $0.channelOnly) }
            guard let file else {
                // Через канал размер файла узнаётся из первого куска.
                guard let chunk = await channelChunk(fetcher, url: url, offset: start, length: size) else { return }
                guard let total = chunk.total, total > 0, let made = try? adopt(size: total) else {
                    emit(.failed(SubsonicError.decoding)); return
                }
                if start < made.size, !chunk.data.isEmpty { try? made.write(chunk.data.prefix(made.size - start), at: start) }
                size = min(size * 2, Self.chunk)
                written(at: start + chunk.data.count)
                continue
            }
            guard let gap = file.firstGap(from: start) else { completed(file); return }
            if !channelOnly, let ticket {
                do {
                    try await readBlob(ticket, gap: gap, into: file)
                } catch {
                    guard !Task.isCancelled else { return }
                    state.withLock { $0.channelOnly = true }   // дальше — через канал, он проверяет всё сам
                }
                continue
            }
            guard let chunk = await channelChunk(fetcher, url: url, offset: gap.lowerBound, length: min(size, gap.count)) else { return }
            guard !chunk.data.isEmpty else { emit(.failed(SubsonicError.decoding)); return }
            do { try file.write(chunk.data.prefix(file.size - gap.lowerBound), at: gap.lowerBound) } catch { emit(.failed(error)); return }
            size = min(size * 2, Self.chunk)
            written(at: gap.lowerBound + chunk.data.count)
        }
    }

    /// Зашифрованные куски участка `gap` одной загрузкой; каждый кусок проверяется и сразу пишется в файл.
    private func readBlob(_ ticket: SecureDownloadTicket, gap: Range<Int>, into file: TrackFile) async throws {
        let cs = ticket.chunkSize
        let first = gap.lowerBound / cs
        let last = (gap.upperBound - 1) / cs
        let start = first * (cs + SecureBlob.chunkOverhead)
        let end = last * (cs + SecureBlob.chunkOverhead) + SecureBlob.cipherChunkSize(index: last, size: ticket.size, chunkSize: cs) - 1
        let response = try await transport.open(ticket.url, headers: [:], start: start, end: end, followRedirects: false)
        // Ответ целиком (200) годится только для чтения с начала: иначе номера кусков не совпали бы с местом.
        guard response.status == 206 || (response.status == 200 && start == 0) else { throw URLError(.badServerResponse) }
        var buffer = Data()
        var index = first
        for try await data in response.body {
            buffer.append(data)
            // Сервер прислал больше запрошенного — дальше не читаем: ни памяти, ни трафика на лишнее.
            if index > last { throw SecureBlob.Failure.size }
            while index <= last {
                let need = SecureBlob.cipherChunkSize(index: index, size: ticket.size, chunkSize: cs)
                guard buffer.count >= need else { break }
                let plain = try SecureBlob.openChunk(Data(buffer.prefix(need)), index: index, size: ticket.size, chunkSize: cs, key: ticket.key)
                buffer.removeFirst(need)
                try file.write(plain, at: index * cs)
                index += 1
                written(at: index * cs)
            }
            if Task.isCancelled { return }
        }
        guard index > last, buffer.isEmpty else { throw SecureBlob.Failure.size }
    }

    private func channelChunk(_ fetcher: SecureMediaFetching, url: URL, offset: Int, length: Int) async -> SecureMediaChunk? {
        var attempt = 0
        while !Task.isCancelled {
            do {
                return try await fetcher.mediaChunk(for: url, offset: offset, length: length)
            } catch {
                // Отказ сервера в доступе или в чтении с места повтором не исправить.
                let fatal = (error as? SecureChannel.Failure).map { [.forbidden, .rangeUnsupported, .revoked, .notSignedIn].contains($0) } ?? false
                guard !fatal, attempt < Self.retryDelays.count else { emit(.failed(error)); return nil }
                try? await Task.sleep(for: Self.retryDelays[attempt])
                attempt += 1
            }
        }
        return nil
    }

    /// Обычный профиль: участок за участком GET с диапазоном. Сервер без диапазонов отдаёт файл целиком с начала.
    private func fillHTTP(url: URL, headers: [String: String], from start: Int) async {
        var attempt = 0
        while !Task.isCancelled {
            let (existing, noRanges) = state.withLock { ($0.file, $0.noRanges) }
            let gap: Range<Int>?
            if let existing {
                guard let g = existing.firstGap(from: start) else { completed(existing); return }
                gap = g
            } else {
                gap = nil
            }
            let from = noRanges ? 0 : (gap?.lowerBound ?? start)
            do {
                let response = try await transport.open(url, headers: headers, start: from, end: gap.map { $0.upperBound - 1 }, followRedirects: true)
                let type = response.contentType.lowercased()
                // Ошибка Subsonic приходит телом JSON/XML с кодом 200 — это не звук.
                guard [200, 206].contains(response.status), !type.contains("json"), !type.contains("xml"), !type.contains("html") else {
                    throw SubsonicError.http(response.status)
                }
                var offset = response.status == 206 ? from : 0
                if response.status == 200, from > 0 { state.withLock { $0.noRanges = true } }
                let file: TrackFile
                if let existing { file = existing } else {
                    guard let total = response.total, total > 0 else { throw SubsonicError.decoding }
                    file = try adopt(size: total)
                }
                var pending = Data()
                var batch = Self.firstWrite
                let filled = file.filledCount
                for try await data in response.body {
                    // Всё, что нужно файлу, уже пришло: лишнее (сервер не уважает диапазон или длину) не качаем.
                    if offset + pending.count >= file.size { break }
                    pending.append(data)
                    if pending.count >= batch {
                        try file.write(pending.prefix(max(file.size - offset, 0)), at: offset)
                        offset += pending.count
                        pending.removeAll(keepingCapacity: true)
                        written(at: offset)
                        batch = Self.writeBatch
                        attempt = 0
                    }
                    if Task.isCancelled { return }
                }
                if !pending.isEmpty, offset < file.size {
                    try file.write(pending.prefix(file.size - offset), at: offset)
                    offset += pending.count
                    written(at: offset)
                }
                // Пустой ответ с кодом 206: без этой проверки запросы шли бы подряд без паузы и без конца.
                if file.filledCount == filled { throw SubsonicError.decoding }
            } catch {
                guard !Task.isCancelled else { return }
                let fatal: Bool = if case SubsonicError.http(let code) = error { code != 0 && code < 500 } else { false }
                guard !fatal, attempt < Self.retryDelays.count else { emit(.failed(error)); return }
                try? await Task.sleep(for: Self.retryDelays[attempt])
                attempt += 1
            }
        }
    }

    private func partialURL() -> URL {
        slot.map { $0.url.appendingPathExtension("play") }
            ?? FileManager.default.temporaryDirectory.appending(path: "poisq-track-\(UUID().uuidString)")
    }

    private func completed(_ file: TrackFile) {
        // Готовый файл переносится в кеш; если трек успел сохраниться другим путём, он тоже уже в кеше.
        if let slot, slot.store, file.keep(at: slot.url) || FileManager.default.fileExists(atPath: slot.url.path) {
            let first = state.withLock { s -> Bool in defer { s.stored = true }; return !s.stored }
            if first { emit(.stored) }
        } else {
            emit(.notStored)                 // иначе подкачка ждала бы сохранения вечно
        }
        written(at: nil)
    }

    /// В файл пришли новые байты: отчёт о доле и сигнал для отдачи плееру.
    private func written(at cursor: Int?) {
        let (fraction, due) = state.withLock { s -> (Double, Bool) in
            if let cursor { s.cursor = cursor }
            guard let file = s.file else { return (0, false) }
            let fraction = file.size > 0 ? Double(file.filledCount) / Double(file.size) : 1
            guard fraction >= 1 || fraction - s.reported >= 0.01 else { return (fraction, false) }
            s.reported = fraction
            return (fraction, true)
        }
        if due { emit(.progress(fraction)) }
        emit(.data)
    }

    private func emit(_ event: Event) {
        let observers = state.withLock { Array($0.observers.values) }
        observers.forEach { $0(event) }
    }
}

/// Идущие загрузки треков по файлу кеша. Плеер и подкачка, запросившие один трек, получают одну загрузку;
/// когда она больше никому не нужна, недокачанное удаляется.
public final class TrackFetches: @unchecked Sendable {
    public static let shared = TrackFetches()

    private struct Entry { let fetch: TrackFetch; var users: Int }
    private let lock = NSLock()
    private var entries: [String: Entry] = [:]

    /// Загрузка трека; каждый `acquire` закрывается своим `release`.
    public func acquire(origin: TrackOrigin, slot: CacheSlot?, transport: RangeTransport = URLSessionRangeTransport.shared) -> TrackFetch {
        lock.withLock {
            // Без файла кеша делить нечего: у каждого своя загрузка во временный файл.
            let key = slot?.url.path ?? UUID().uuidString
            if var entry = entries[key] {
                entry.users += 1
                entries[key] = entry
                return entry.fetch
            }
            let fetch = TrackFetch(origin: origin, slot: slot, transport: transport)
            entries[key] = Entry(fetch: fetch, users: 1)
            return fetch
        }
    }

    public func release(_ fetch: TrackFetch) {
        let last = lock.withLock { () -> Bool in
            guard let key = entries.first(where: { $0.value.fetch === fetch })?.key, var entry = entries[key] else { return false }
            entry.users -= 1
            if entry.users > 0 { entries[key] = entry; return false }
            entries[key] = nil
            return true
        }
        if last { fetch.cancel() }
    }

    /// Сколько загрузок сейчас открыто (для тестов).
    var count: Int { lock.withLock { entries.count } }
}

extension TrackFetch {
    /// Подкачка для кеша: качает с начала, сообщает о доле и окончании. Возвращает, когда трек сохранён или не вышло.
    public func prefetch(progress: @escaping @Sendable (Double) -> Void) async -> Bool {
        if isStored { return true }
        let done = OSAllocatedUnfairLock<CheckedContinuation<Bool, Never>?>(initialState: nil)
        let finish: @Sendable (Bool) -> Void = { ok in done.withLock { c in c?.resume(returning: ok); c = nil } }
        let id = observe { event in
            switch event {
            case .progress(let f): progress(f)
            case .stored: finish(true)
            case .failed, .notStored: finish(false)
            case .data: break
            }
        }
        defer { unobserve(id) }
        return await withTaskCancellationHandler {
            await withCheckedContinuation { (c: CheckedContinuation<Bool, Never>) in
                done.withLock { $0 = c }
                if isStored { finish(true) } else { need(from: 0) }
            }
        } onCancel: { finish(false) }
    }
}
