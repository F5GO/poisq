import Foundation

/// Когда переспросить, прежде чем включить музыку на выбранной колонке: если на ней давно ничего не играло
/// (или приложение долго не работало). Или телефон с тех пор сменил Wi-Fi на мобильную сеть либо обратно. Выбор колонки начинает отсчёт заново.
public struct CastConfirmation: Sendable {
    public static let lifetime: TimeInterval = 30 * 60
    private var lastActive: Date?
    private var mobile: Bool?
    /// Согласие снято сменой сети, а не временем.
    public private(set) var networkChanged = false

    public init() {}

    public func needed(now: Date = Date()) -> Bool {
        guard let lastActive else { return true }
        let age = now.timeIntervalSince(lastActive)
        return age < 0 || age >= Self.lifetime
    }
    /// Пользователь согласился в этой сети. О сети, в которой приложение запустилось, система может не сообщить — запоминаем её здесь.
    public mutating func grant(mobile: Bool, now: Date = Date()) { lastActive = now; self.mobile = mobile; networkChanged = false }
    /// Музыка играет. Истёкшее согласие не продлевает: после долгого сна приложения состояние «играет» могло устареть.
    public mutating func touch(now: Date = Date()) { if !needed(now: now) { lastActive = now } }
    /// Потеря связи — не смена сети: в лифте или метро не переспрашиваем.
    public mutating func network(connected: Bool, mobile: Bool) {
        guard connected, mobile != self.mobile else { return }
        if self.mobile != nil, lastActive != nil { lastActive = nil; networkChanged = true }
        self.mobile = mobile
    }
}
