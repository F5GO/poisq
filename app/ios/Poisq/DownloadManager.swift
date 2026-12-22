import Foundation
import CryptoKit
import UIKit
import PoisqCore

struct DownloadedTrack: Codable, Identifiable, Hashable {
    let song: Song
    let serverID: UUID
    /// Путь относительно папки загрузок (папка приложения может переехать при обновлении).
    let relativePath: String
    let bytes: Int64
    /// Качество, в котором трек скачан (kbps; 0 — оригинал). nil у загрузок из прошлых версий — это оригинал.
    var qualityKbps: Int? = nil
    var id: String { Self.key(serverID, song.id) }
    static func key(_ server: UUID, _ songID: String) -> String { "\(server.uuidString)|\(songID)" }
}

/// Загрузки на устройство. Скачивание идёт фоновой сессией: продолжается, когда приложение свернуто.
@MainActor @Observable
final class DownloadManager: NSObject {
    private(set) var tracks: [String: DownloadedTrack] = [:]
    /// Прогресс активных загрузок 0…1 по ключу трека.
    private(set) var active: [String: Double] = [:]
    /// Ключи загрузок, которые закончились ошибкой: показываем «повторить».
    private(set) var failedKeys: Set<String> = []
    /// Разрешить скачивание по мобильной сети. Иначе загрузка ждёт Wi-Fi.
    var allowsCellular = false
    /// Предел занятого места под загрузки, в байтах; nil — без ограничений.
    var limitBytes: Int64?

    private let root: URL
    private let indexURL: URL
    private let pending = PendingStore()
    private var session: URLSession!
    /// Система передаёт это при пробуждении приложения в фоне; вызываем, когда все события обработаны.
    nonisolated(unsafe) static var backgroundCompletion: (() -> Void)?

    override init() {
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0]
        root = base.appending(path: "Downloads", directoryHint: .isDirectory)
        indexURL = base.appending(path: "downloads-index.json")
        super.init()
        try? FileManager.default.createDirectory(at: root, withIntermediateDirectories: true)
        var values = URLResourceValues(); values.isExcludedFromBackup = true      // большие файлы не нужны в iCloud-копии
        var rootCopy = root
        try? rootCopy.setResourceValues(values)
        loadIndex()
        let config = URLSessionConfiguration.background(withIdentifier: "app.poisq.ios.downloads")
        config.sessionSendsLaunchEvents = true
        config.isDiscretionary = false
        session = URLSession(configuration: config, delegate: self, delegateQueue: nil)
        session.getAllTasks { tasks in
            // Задачи, пережившие перезапуск приложения, снова показываем как активные.
            Task { @MainActor in for t in tasks { if let k = t.taskDescription { self.active[k] = self.active[k] ?? 0 } } }
        }
    }

    // MARK: Запросы состояния

    func localURL(for song: Song, serverID: UUID) -> URL? {
        guard let t = tracks[DownloadedTrack.key(serverID, song.id)] else { return nil }
        let url = root.appending(path: t.relativePath)
        return FileManager.default.fileExists(atPath: url.path) ? url : nil
    }

    func hasFailed(_ song: Song, serverID: UUID) -> Bool { failedKeys.contains(DownloadedTrack.key(serverID, song.id)) }

    /// Идущие сейчас загрузки с прогрессом (для списка в «Загружено»).
    func activeDownloads(serverID: UUID) -> [(song: Song, progress: Double)] {
        active.compactMap { key, p in
            guard key.hasPrefix(serverID.uuidString + "|"), let item = pending.get(key) else { return nil }
            return (item.song, p)
        }.sorted { $0.song.title < $1.song.title }
    }

    /// Размер будущего файла: для оригинала — из метаданных, для перекодированного — по битрейту и длительности.
    static func estimatedSize(of song: Song, quality: StreamQuality) -> Int64 {
        guard let rate = quality.maxBitRate, let duration = song.duration else { return Int64(min(song.size ?? 0, 1 << 50)) }
        return Int64((Double(duration) * Double(rate) * 125).clampedInt)          // кбит/с → байт/с = ×125
    }

    /// В каком качестве скачан трек.
    func quality(of song: Song, serverID: UUID) -> StreamQuality {
        tracks[DownloadedTrack.key(serverID, song.id)].flatMap { $0.qualityKbps }.flatMap(StreamQuality.init(rawValue:)) ?? .original
    }

    func isDownloaded(_ song: Song, serverID: UUID) -> Bool { tracks[DownloadedTrack.key(serverID, song.id)] != nil }

    func progress(for song: Song, serverID: UUID) -> Double? { active[DownloadedTrack.key(serverID, song.id)] }

    func songs(serverID: UUID) -> [Song] {
        tracks.values.filter { $0.serverID == serverID }.map(\.song)
            .sorted { ($0.album ?? "", $0.track ?? 0) < ($1.album ?? "", $1.track ?? 0) }
    }

    func totalBytes(serverID: UUID? = nil) -> Int64 {
        tracks.values.filter { serverID == nil || $0.serverID == serverID }.reduce(0) { $0 + $1.bytes }
    }

    // MARK: Действия

    /// Ставит треки в очередь. Возвращает, сколько треков не поместилось в лимит и осталось нескачанными.
    @discardableResult
    /// `cached` — готовый файл кеша прослушивания в этом качестве: такой трек не качается заново.
    func download(_ songs: [Song], client: SubsonicClient, serverID: UUID, quality: StreamQuality,
                  cached: (Song, StreamQuality) -> URL? = { _, _ in nil }) -> Int {
        // Занято = уже скачанное + то, что скачивается сейчас (по размеру из метаданных сервера).
        var used = totalBytes() + active.keys.reduce(Int64(0)) { $0 + (pending.get($1).map { Self.estimatedSize(of: $0.song, quality: $0.quality) } ?? 0) }
        var skipped = 0
        if let channel = client.channel {
            // Защищённый профиль: исходный файл по билету из канала; CDN видит только шифротекст.
            for song in songs {
                let key = DownloadedTrack.key(serverID, song.id)
                guard tracks[key] == nil, active[key] == nil else { continue }
                let size = Self.estimatedSize(of: song, quality: .original)
                if let limit = limitBytes, used + size > limit { skipped += 1; continue }
                used += size
                failedKeys.remove(key)
                if let file = cached(song, .original), copyFromCache(song, quality: .original, serverID: serverID, key: key, cached: file) { continue }
                pending.set(key, song, quality: .original)
                active[key] = 0
                Task {
                    do {
                        let ticket = try await channel.downloadTicket(songID: song.id)
                        guard active[key] != nil else { return }        // загрузку успели отменить
                        pending.setTicket(key, ticket)
                        var request = URLRequest(url: ticket.url)
                        request.allowsCellularAccess = allowsCellular
                        let task = session.downloadTask(with: request)
                        task.taskDescription = key
                        task.resume()
                    } catch {
                        failed(key: key)
                    }
                }
            }
            return skipped
        }
        for song in songs {
            let key = DownloadedTrack.key(serverID, song.id)
            guard tracks[key] == nil, active[key] == nil, let url = try? client.fileURL(for: song, quality: quality) else { continue }
            let size = Self.estimatedSize(of: song, quality: quality)
            if let limit = limitBytes, used + size > limit { skipped += 1; continue }
            used += size
            failedKeys.remove(key)
            if let file = cached(song, quality), copyFromCache(song, quality: quality, serverID: serverID, key: key, cached: file) { continue }
            pending.set(key, song, quality: quality)
            var request = client.request(for: url)
            request.allowsCellularAccess = allowsCellular
            failedKeys.remove(key)
            let task = session.downloadTask(with: request)
            task.taskDescription = key
            active[key] = 0
            task.resume()
        }
        return skipped
    }

    func remove(_ songs: [Song], serverID: UUID) {
        for song in songs {
            let key = DownloadedTrack.key(serverID, song.id)
            if let t = tracks.removeValue(forKey: key) { try? FileManager.default.removeItem(at: root.appending(path: t.relativePath)) }
            if active[key] != nil {
                session.getAllTasks { tasks in tasks.first { $0.taskDescription == key }?.cancel() }
                active[key] = nil; pending.remove(key)
            }
        }
        saveIndex()
    }

    /// Удаляет все загрузки (всего приложения или одного сервера) и отменяет активные.
    func removeAll(serverID: UUID? = nil) {
        let prefix = serverID.map { $0.uuidString + "|" }
        for t in tracks.values where prefix == nil || t.id.hasPrefix(prefix!) {
            try? FileManager.default.removeItem(at: root.appending(path: t.relativePath))
            tracks[t.id] = nil
        }
        for key in active.keys where prefix == nil || key.hasPrefix(prefix!) { active[key] = nil; pending.remove(key) }
        failedKeys = failedKeys.filter { prefix != nil && !$0.hasPrefix(prefix!) }
        session.getAllTasks { tasks in tasks.filter { t in prefix == nil || (t.taskDescription ?? "").hasPrefix(prefix!) }.forEach { $0.cancel() } }
        if let serverID { try? FileManager.default.removeItem(at: root.appending(path: serverID.uuidString)) }
        saveIndex()
    }

    // MARK: Хранение

    private func loadIndex() {
        guard let data = try? Data(contentsOf: indexURL), let list = try? JSONDecoder().decode([DownloadedTrack].self, from: data) else { return }
        tracks = Dictionary(uniqueKeysWithValues: list.map { ($0.id, $0) })
    }

    private func saveIndex() {
        try? JSONEncoder().encode(Array(tracks.values)).write(to: indexURL, options: .atomic)
    }

    fileprivate func finished(key: String, track: DownloadedTrack) {
        tracks[key] = track; active[key] = nil; pending.remove(key); saveIndex()
    }
    fileprivate func failed(key: String) { active[key] = nil; pending.remove(key); failedKeys.insert(key) }
    fileprivate func updated(key: String, progress: Double) { if active[key] != nil { active[key] = progress } }
    fileprivate var rootURL: URL { root }
}

extension DownloadManager: URLSessionDownloadDelegate {
    nonisolated func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didWriteData _: Int64,
                                totalBytesWritten: Int64, totalBytesExpectedToWrite: Int64) {
        guard let key = downloadTask.taskDescription, totalBytesExpectedToWrite > 0 else { return }
        let p = Double(totalBytesWritten) / Double(totalBytesExpectedToWrite)
        Task { @MainActor in self.updated(key: key, progress: p) }
    }

    /// Файл надо переместить прямо здесь: после выхода из метода система его удаляет.
    nonisolated func urlSession(_ session: URLSession, downloadTask: URLSessionDownloadTask, didFinishDownloadingTo location: URL) {
        guard let key = downloadTask.taskDescription, let item = pending.item(key),
              let http = downloadTask.response as? HTTPURLResponse, http.statusCode == 200,
              let serverID = UUID(uuidString: String(key.split(separator: "|").first ?? "")) else {
            if let key = downloadTask.taskDescription { Task { @MainActor in self.failed(key: key) } }
            return
        }
        let ct = (http.value(forHTTPHeaderField: "Content-Type") ?? "").lowercased()
        if ct.contains("json") || ct.contains("xml") || ct.contains("html") {
            Task { @MainActor in self.failed(key: key) }
            return
        }
        let (rel, dest) = Self.destination(for: item.song, quality: item.quality, serverID: serverID)
        let song = item.song
        do {
            try FileManager.default.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true)
            try? FileManager.default.removeItem(at: dest)
            if let ticket = item.ticket {
                // Расшифровываем один раз здесь (система удалит файл после выхода из метода); дальше трек
                // хранится под защитой данных iOS и не расшифровывается при каждом воспроизведении.
                try SecureBlob.decrypt(from: location, to: dest, key: ticket.key, size: ticket.size, chunkSize: ticket.chunkSize)
            } else {
                try FileManager.default.moveItem(at: location, to: dest)
            }
            let bytes = (try? FileManager.default.attributesOfItem(atPath: dest.path)[.size] as? Int64) ?? 0
            let track = DownloadedTrack(song: song, serverID: serverID, relativePath: rel, bytes: bytes, qualityKbps: item.quality.rawValue)
            Task { @MainActor in self.finished(key: key, track: track) }
        } catch {
            Task { @MainActor in self.failed(key: key) }
        }
    }

    /// Куда кладётся загруженный трек: путь относительно папки загрузок и полный адрес.
    nonisolated static func destination(for song: Song, quality: StreamQuality, serverID: UUID) -> (String, URL) {
        let rawExt = quality.fileExtension ?? (song.suffix ?? "")
        let cleanExt = String(rawExt.filter { $0.isASCII && ($0.isLetter || $0.isNumber) })
        let ext = cleanExt.isEmpty ? "audio" : cleanExt
        let cleanID = String(song.id.map { ($0.isASCII && ($0.isLetter || $0.isNumber || $0 == "_" || $0 == "-")) ? $0 : "_" })
        let safeID: String
        if cleanID == song.id, !cleanID.isEmpty, !cleanID.hasPrefix("."), cleanID.count <= 80 {
            safeID = cleanID
        } else {
            let digest = SHA256.hash(data: Data(song.id.utf8)).prefix(8).map { String(format: "%02x", $0) }.joined()
            safeID = "\(cleanID.prefix(40))_\(digest)"
        }
        let rel = "\(serverID.uuidString)/\(safeID).\(ext)"
        let base = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appending(path: "Downloads", directoryHint: .isDirectory)
        return (rel, base.appending(path: rel))
    }

    /// Трек уже целиком в кеше прослушивания в нужном качестве — копируем его (на APFS это клон без копирования данных)
    /// вместо повторной загрузки из сети.
    private func copyFromCache(_ song: Song, quality: StreamQuality, serverID: UUID, key: String, cached: URL) -> Bool {
        let (rel, dest) = Self.destination(for: song, quality: quality, serverID: serverID)
        do {
            try FileManager.default.createDirectory(at: dest.deletingLastPathComponent(), withIntermediateDirectories: true)
            try? FileManager.default.removeItem(at: dest)
            try FileManager.default.copyItem(at: cached, to: dest)
            let bytes = (try? FileManager.default.attributesOfItem(atPath: dest.path)[.size] as? Int64) ?? 0
            finished(key: key, track: DownloadedTrack(song: song, serverID: serverID, relativePath: rel, bytes: bytes, qualityKbps: quality.rawValue))
            return true
        } catch {
            return false
        }
    }

    /// Редиректы у загрузок защищённого профиля не выполняются: билет действует только на адресе Studio.
    nonisolated func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                                newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        let secure = task.taskDescription.flatMap { pending.item($0)?.ticket } != nil
        completionHandler(secure ? nil : request)
    }

    nonisolated func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        if let error, (error as? URLError)?.code != .cancelled,
           let key = task.taskDescription {
            Task { @MainActor in self.failed(key: key) }
        }
    }

    nonisolated func urlSessionDidFinishEvents(forBackgroundURLSession session: URLSession) {
        Task { @MainActor in
            DownloadManager.backgroundCompletion?()
            DownloadManager.backgroundCompletion = nil
        }
    }
}

/// Метаданные загружаемых треков: нужны делегату, который может сработать после перезапуска приложения.
final class PendingStore: @unchecked Sendable {
    struct Item: Codable { let song: Song; let qualityKbps: Int
        /// Билет защищённого профиля: ссылка и ключ файла. Файл лежит в Application Support под защитой данных iOS.
        var ticket: SecureDownloadTicket?
        var quality: StreamQuality { StreamQuality(rawValue: qualityKbps) ?? .original }
    }
    private let lock = NSLock()
    private var items: [String: Item] = [:]
    private var url = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask)[0].appending(path: "downloads-pending.json")

    init() {
        if let data = try? Data(contentsOf: url), let dict = try? JSONDecoder().decode([String: Item].self, from: data) { items = dict }
    }
    func set(_ key: String, _ song: Song, quality: StreamQuality) { lock.withLock { items[key] = Item(song: song, qualityKbps: quality.rawValue); persist() } }
    func get(_ key: String) -> (song: Song, quality: StreamQuality)? { lock.withLock { items[key].map { ($0.song, $0.quality) } } }
    func item(_ key: String) -> (song: Song, quality: StreamQuality, ticket: SecureDownloadTicket?)? {
        lock.withLock { items[key].map { ($0.song, $0.quality, $0.ticket) } }
    }
    func setTicket(_ key: String, _ ticket: SecureDownloadTicket) { lock.withLock { items[key]?.ticket = ticket; persist() } }
    func remove(_ key: String) { lock.withLock { items[key] = nil; persist() } }
    private func persist() {
        try? JSONEncoder().encode(items).write(to: url, options: [.atomic, .completeFileProtectionUntilFirstUserAuthentication])
        // Ключам файлов в резервной копии не место; атомарная запись создаёт файл заново, поэтому отметка — каждый раз.
        var values = URLResourceValues(); values.isExcludedFromBackup = true
        try? url.setResourceValues(values)
    }
}

/// Нужен, чтобы система могла разбудить приложение и дозавершить фоновые загрузки.
final class AppDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication, handleEventsForBackgroundURLSession identifier: String, completionHandler: @escaping () -> Void) {
        DownloadManager.backgroundCompletion = completionHandler
    }
}
