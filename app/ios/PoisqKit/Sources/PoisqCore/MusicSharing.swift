import Foundation

/// Чем делятся.
public enum ShareKind: String, Codable, Sendable { case track, album, playlist }

/// Может ли пользователь отправлять музыку и чего для этого не хватает. Состояние готовит сервер, приложение его не вычисляет.
public struct SharingStatus: Decodable, Equatable, Sendable {
    public let send: Bool
    public let admin: Bool
    /// "ready", "none" или "unreachable"; пусто, если отправка выключена.
    public let address: String
    /// Запросы получателей, ждущие решения этого пользователя.
    public let pending: Int
    /// Приём чужой музыки включён.
    public let receive: Bool
    /// Запросы на добавление музыки, ждущие администратора; остальным всегда 0.
    public let imports: Int
    public var waiting: Int { pending + imports }
}

/// Раздача: неизменный список файлов для одного получателя.
public struct MusicShare: Decodable, Identifiable, Equatable, Sendable {
    public struct Invite: Decodable, Equatable, Sendable {
        public let qr: Bool
        public let expiresAt: Date
    }

    public struct Grant: Decodable, Identifiable, Equatable, Sendable {
        public let id: Int64
        public let emoji: String
        /// Имя, которым назвался сервер получателя: чужая строка, доверять ей нельзя.
        public let peer: String
        public let state: String
        public let createdAt: Date
        public let sent: Int64
        public var isPending: Bool { state == "pending" }
        public var isAccepted: Bool { state == "approved" || state == "done" }
    }

    public let id: String
    public let mine: Bool
    public let owner: String
    public let kind: String
    public let title: String
    public let count: Int
    public let size: Int64
    /// "open", "done", "closed" или "expired".
    public let state: String
    public let createdAt: Date
    public let invites: [Invite]?
    public let grants: [Grant]?

    public var isOpen: Bool { state == "open" }
    public var pending: [Grant] { isOpen ? (grants ?? []).filter(\.isPending) : [] }
    public var recipient: Grant? { grants?.first(where: \.isAccepted) }
    /// Доля отправленного: повторная докачка может дать больше размера.
    public var progress: Double { size > 0 ? min(1, Double(recipient?.sent ?? 0) / Double(size)) : 0 }
}

public struct CreatedShare: Decodable, Equatable, Sendable {
    public let share: String
    public let title: String
    public let count: Int
    public let size: Int64
    /// Недоступные отправителю или пропавшие треки: в раздачу не вошли.
    public let skipped: Int
}

public struct ShareInvitation: Decodable, Equatable, Sendable {
    public let invite: String
    public let expiresAt: Date
}

/// Приглашение внутри произвольного текста: сообщение вставляют целиком.
public enum MusicInvitation {
    public static let prefix = "poisq://share#"

    public static func find(in text: String) -> String? {
        guard let start = text.range(of: prefix) else { return nil }
        let code = text[start.upperBound...].prefix { $0.isASCII && ($0.isLetter || $0.isNumber || $0 == "-" || $0 == "_") }
        return code.isEmpty || code.utf8.count > 512 ? nil : prefix + code
    }
}

public struct MusicLibrary: Decodable, Identifiable, Equatable, Sendable {
    public let id: Int64
    public let name: String
    public let free: Int64
}

public struct OfferedSong: Decodable, Equatable, Sendable {
    public let title: String
    public let artist: String
    public let duration: Int
    /// Такой трек уже есть.
    public let have: Bool?
}

/// Чужая раздача до согласия. Названия и имена пришли с чужого сервера: доверять им нельзя.
public struct MusicOffer: Decodable, Equatable, Sendable {
    public let owner: String
    public let host: String
    public let qr: Bool
    public let kind: String
    public let title: String
    public let count: Int
    public let size: Int64
    public let have: Int
    /// Отпечаток списка: согласие относится только к нему.
    public let digest: String
    /// Сколько раз уже принимали от этого сервера.
    public let known: Int
    /// Ключ сервера сменился с прошлого раза.
    public let changed: Bool
    public let admin: Bool
    public let libraries: [MusicLibrary]?
    public let items: [OfferedSong]
}

/// Приём музыки: идёт на сервере, приложение можно закрыть.
public struct MusicImport: Decodable, Identifiable, Equatable, Sendable {
    public let id: String
    public let mine: Bool
    public let user: String
    public let owner: String
    public let host: String
    public let kind: String
    public let title: String
    public let count: Int
    public let size: Int64
    public let digest: String
    /// "pending", "accepted", "publishing", "indexing", "done", "failed", "declined" или "cancelled".
    public let state: String
    /// Согласие отправителя: пусто — ещё не спросили, "sent" — ждём, "granted" — получено.
    public let claim: String
    /// Почему стоит или чем закончилось.
    public let note: String
    public let emoji: String
    public let received: Int64
    public let total: Int64
    public let have: Int
    public let skipped: Int
    public let known: Int
    public let changed: Bool
    /// Библиотеки, которые видит просивший.
    public let visible: [Int64]?
    public let createdAt: Date

    public var isActive: Bool { ["pending", "accepted", "publishing", "indexing"].contains(state) }
    public var isPending: Bool { state == "pending" }
    public var canCancel: Bool { state == "pending" || state == "accepted" }
    /// Отправитель ещё не решил: эмодзи нужны, чтобы он узнал получателя.
    public var awaitsSender: Bool { canCancel && claim != "granted" }
    public var isDownloading: Bool { state == "accepted" && claim == "granted" }
    public var progress: Double { total > 0 ? min(1, Double(received) / Double(total)) : 0 }
}

public struct MusicImports: Decodable, Equatable, Sendable {
    public let imports: [MusicImport]
    /// Куда можно добавить; приходит администратору вместе с ожидающими запросами.
    public let libraries: [MusicLibrary]?
}

/// Отказ сервера; значения — коды из ответа.
public enum SharingError: String, Error, Sendable {
    case disabled, unreachable, taken, unavailable
    case noAddress = "no_address"
    case downloadsForbidden = "downloads_forbidden"
    case notFound = "not_found"
    case tooLarge = "too_large"
    case tooMany = "too_many"
    case badRequest = "bad_request"
    case rateLimited = "rate_limited"
    case receiveDisabled = "receive_disabled"
    case invite, own, peer, changed
    case noSpace = "no_space"
    case notAdmin = "not_admin"
    /// На сервере версия poisq без обмена.
    case unsupported
}

/// Действие с раздачами. Имени пользователя в нём нет: сервер берёт его из защищённого входа.
struct ShareAction: Encodable {
    static let operation: UInt8 = 0x13
    /// Повтор этих действий ничего не меняет, их можно отправить снова после обрыва сессии.
    static let repeatable: Set<String> = ["status", "list", "hideQR", "close", "preview", "request", "imports", "importItems", "cancelImport"]

    var action: String
    var kind: ShareKind?
    var id: String?
    var share: String?
    var qr: Bool?
    var hours: Int?
    var grant: Int64?
    var allow: Bool?
    var invite: String?
    var digest: String?
    var `import`: String?
    var library: Int64?

    private struct Name: Decodable { let action: String }
    private struct Refusal: Decodable { let error: String }

    static func isRepeatable(_ request: Data) -> Bool {
        guard let name = try? JSONDecoder().decode(Name.self, from: Data(request.dropFirst())) else { return false }
        return repeatable.contains(name.action)
    }

    static func decode<T: Decodable>(_ reply: Data, as type: T.Type) throws -> T {
        switch reply.first {
        case 0x00: break
        case 0x01: throw SharingError.unsupported
        case 0x02: throw SecureChannel.Failure.forbidden
        case 0x05: throw SharingError.rateLimited
        case 0x06: throw SharingError.unavailable
        default: throw SecureChannel.Failure.malformedResponse
        }
        let body = Data(reply.dropFirst()), decoder = JSONDecoder()
        decoder.dateDecodingStrategy = .secondsSince1970
        if let refusal = try? decoder.decode(Refusal.self, from: body) {
            throw SharingError(rawValue: refusal.error) ?? .unavailable
        }
        guard let value = try? decoder.decode(type, from: body) else { throw SecureChannel.Failure.malformedResponse }
        return value
    }
}

/// Управление раздачами. Работает только в защищённом профиле.
public extension SecureChannel {
    func sharingStatus() async throws -> SharingStatus { try await perform(ShareAction(action: "status")) }

    func shares() async throws -> [MusicShare] {
        struct List: Decodable { let shares: [MusicShare] }
        return try await perform(ShareAction(action: "list"), as: List.self).shares
    }

    func createShare(_ kind: ShareKind, id: String) async throws -> CreatedShare {
        try await perform(ShareAction(action: "create", kind: kind, id: id))
    }

    /// QR живёт 10 минут и впускает первого, кто его отсканировал. Новый гасит прежний.
    func shareQR(_ share: String) async throws -> ShareInvitation {
        try await perform(ShareAction(action: "invite", share: share, qr: true))
    }

    /// Приглашение для сообщения: получателя потом нужно разрешить.
    func shareInvitation(_ share: String, hours: Int) async throws -> ShareInvitation {
        try await perform(ShareAction(action: "invite", share: share, hours: hours))
    }

    func hideShareQR(_ share: String) async throws { try await run(ShareAction(action: "hideQR", share: share)) }
    func closeShare(_ share: String) async throws { try await run(ShareAction(action: "close", share: share)) }

    func decideShare(_ share: String, grant: Int64, allow: Bool) async throws {
        try await run(ShareAction(action: "decide", share: share, grant: grant, allow: allow))
    }

    // MARK: Приём

    func previewMusic(_ invitation: String) async throws -> MusicOffer { try await perform(ShareAction(action: "preview", invite: invitation)) }

    /// Повтор той же просьбы возвращает уже созданный приём. `library` выбирает только администратор.
    func requestMusic(_ invitation: String, digest: String, library: Int64?) async throws -> String {
        struct Created: Decodable { let `import`: String }
        return try await perform(ShareAction(action: "request", invite: invitation, digest: digest, library: library), as: Created.self).import
    }

    func musicImports() async throws -> MusicImports { try await perform(ShareAction(action: "imports")) }

    func musicImportSongs(_ id: String) async throws -> [OfferedSong] {
        struct List: Decodable { let items: [OfferedSong] }
        return try await perform(ShareAction(action: "importItems", import: id), as: List.self).items
    }

    func decideMusicImport(_ item: MusicImport, allow: Bool, library: Int64? = nil) async throws {
        try await run(ShareAction(action: "decideImport", allow: allow, digest: item.digest, import: item.id, library: library))
    }

    func cancelMusicImport(_ id: String) async throws { try await run(ShareAction(action: "cancelImport", import: id)) }

    private func run(_ action: ShareAction) async throws {
        struct Done: Decodable { let ok: Bool }
        _ = try await perform(action, as: Done.self)
    }

    private func perform<T: Decodable>(_ action: ShareAction, as type: T.Type = T.self) async throws -> T {
        let body = Data([ShareAction.operation]) + (try JSONEncoder().encode(action))
        return try ShareAction.decode(try await request(body, responseLimit: 1 << 20), as: type)
    }
}
