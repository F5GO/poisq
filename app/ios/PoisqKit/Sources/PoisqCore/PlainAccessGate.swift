import Foundation
import os

/// Где обычный вход запрещён: имя, токен и пароль на такой адрес не уходят ни одним запросом приложения.
/// Отказ сервера запоминается (переживает перезапуск) по паре «пользователь + адрес»: домашний адрес того же сервера
/// продолжает работать. Хосты защищённых профилей закрыты для обычных целиком.
public final class PlainAccessGate: Sendable {
    public static let shared = PlainAccessGate(defaults: .standard)
    private static let key = "secureRequiredServers"
    private static let limit = 64

    private struct State { var refused: [String]; var secureHosts: Set<String> = [] }
    private let state: OSAllocatedUnfairLock<State>
    private let save: @Sendable ([String]) -> Void

    public init(defaults: UserDefaults?) {
        nonisolated(unsafe) let store = defaults          // UserDefaults потокобезопасен
        state = .init(initialState: State(refused: store?.stringArray(forKey: Self.key) ?? []))
        save = { store?.set($0, forKey: Self.key) }
    }

    private static func id(_ url: URL, _ user: String) -> String {
        let port = url.port.map { ":\($0)" } ?? ""
        return user.lowercased() + " " + (url.scheme?.lowercased() ?? "") + "://" + ServerURL.canonicalHost(url.host() ?? "") + port
    }

    public func isBlocked(_ url: URL, user: String) -> Bool {
        state.withLock { $0.secureHosts.contains(ServerURL.canonicalHost(url.host() ?? "")) || $0.refused.contains(Self.id(url, user)) }
    }

    public func setSecureHosts(_ hosts: [String]) {
        let set = Set(hosts.map(ServerURL.canonicalHost))
        state.withLock { $0.secureHosts = set }
    }

    func record(_ url: URL, user: String, refused: Bool) {
        let id = Self.id(url, user)
        let list: [String]? = state.withLock { s in
            guard s.refused.contains(id) != refused else { return nil }
            s.refused.removeAll { $0 == id }
            if refused { s.refused = s.refused.suffix(Self.limit - 1) + [id] }
            return s.refused
        }
        if let list { save(list) }
    }
}

/// Ответ сервера на вопрос, принимает ли он обычный вход.
public enum PlainSignInPolicy: Sendable { case allowed, secureRequired, unknown }
