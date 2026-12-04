import Foundation

/// Открытые байты трека на диске, которые приходят частями и не по порядку (после перемотки).
/// Файл сразу заводится полного размера, а набор `filled` помнит, какие байты уже записаны.
/// Потокобезопасен: пишет задача загрузки, читает очередь источника.
final class TrackFile: @unchecked Sendable {
    /// Размер сообщает сервер, поэтому он ограничен: под файл сразу заводится место такого размера.
    static let maxSize = 4 << 30

    let url: URL
    let size: Int
    private let lock = NSLock()
    private var filled = IndexSet()
    private var writer: FileHandle?
    private var reader: FileHandle?
    /// Файл уже лежал в кеше или перенесён туда: удалять его нельзя.
    private var kept = false

    /// Новый пустой файл полного размера. Прежний файл с тем же именем заменяется.
    init(creating url: URL, size: Int) throws {
        guard size >= 0, size <= Self.maxSize else { throw CocoaError(.fileWriteUnknown) }
        self.url = url
        self.size = size
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        try? FileManager.default.removeItem(at: url)
        // Как у офлайн-загрузок: файл недоступен до первой разблокировки после включения, но играет в фоне.
        #if os(iOS)
        let attributes: [FileAttributeKey: Any] = [.protectionKey: FileProtectionType.completeUntilFirstUserAuthentication]
        #else
        let attributes: [FileAttributeKey: Any] = [:]
        #endif
        guard FileManager.default.createFile(atPath: url.path, contents: nil, attributes: attributes) else { throw CocoaError(.fileWriteUnknown) }
        let w = try FileHandle(forWritingTo: url)
        try w.truncate(atOffset: UInt64(size))
        writer = w
        reader = try FileHandle(forReadingFrom: url)
    }

    /// Готовый файл из кеша: читается целиком, ничего не качается.
    init?(existing url: URL) {
        guard let attrs = try? FileManager.default.attributesOfItem(atPath: url.path),
              let size = (attrs[.size] as? NSNumber)?.intValue, size > 0,
              let reader = try? FileHandle(forReadingFrom: url) else { return nil }
        self.url = url
        self.size = size
        self.reader = reader
        filled = IndexSet(integersIn: 0..<size)
        kept = true
    }

    deinit {
        try? writer?.close()
        try? reader?.close()
    }

    func write(_ data: Data, at offset: Int) throws {
        guard !data.isEmpty else { return }
        guard offset >= 0, offset + data.count <= size else { throw CocoaError(.fileWriteUnknown) }
        try lock.withLock {
            guard let writer else { return }
            try writer.seek(toOffset: UInt64(offset))
            try writer.write(contentsOf: data)
            filled.insert(integersIn: offset..<offset + data.count)
        }
    }

    /// Сколько байт подряд уже записано начиная с `offset`.
    func available(from offset: Int) -> Int {
        lock.withLock {
            guard let r = filled.rangeView.first(where: { $0.contains(offset) }) else { return 0 }
            return r.upperBound - offset
        }
    }

    func read(at offset: Int, count: Int) -> Data? {
        guard let reader, count > 0 else { return nil }
        do {
            try reader.seek(toOffset: UInt64(offset))
            return try reader.read(upToCount: count)
        } catch { return nil }
    }

    /// Первый незаписанный участок не раньше `offset`, а если дальше всё есть — с начала файла. nil — файл готов.
    func firstGap(from offset: Int) -> Range<Int>? {
        lock.withLock {
            let all = IndexSet(integersIn: 0..<size).subtracting(filled)
            let later = all.rangeView.first { $0.upperBound > offset }
            guard let r = later ?? all.rangeView.first else { return nil }
            return max(r.lowerBound, later == nil ? r.lowerBound : offset)..<r.upperBound
        }
    }

    var filledCount: Int { lock.withLock { filled.count } }
    var isComplete: Bool { lock.withLock { filled.count == size } }

    /// Переносит готовый файл в кеш. Открытое чтение продолжает работать: файл тот же, меняется только имя.
    func keep(at destination: URL) -> Bool {
        lock.withLock {
            guard !kept, filled.count == size else { return false }
            try? writer?.close()
            writer = nil
            if FileManager.default.fileExists(atPath: destination.path) {
                return false          // кеш успел записать этот трек сам — наша копия останется временной
            }
            guard (try? FileManager.default.moveItem(at: url, to: destination)) != nil else { return false }
            kept = true
            return true
        }
    }

    /// Удаляет файл, если он не попал в кеш.
    func discard() {
        lock.withLock {
            try? writer?.close()
            writer = nil
            if !kept { try? FileManager.default.removeItem(at: url) }
        }
    }
}
