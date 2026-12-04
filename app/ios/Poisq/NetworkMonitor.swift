import Foundation
import Network

/// Состояние сети устройства: есть ли соединение и не мобильная ли это (платная) сеть.
@MainActor @Observable
final class NetworkMonitor {
    private(set) var isConnected = true
    /// Мобильная сеть или режим экономии трафика — тяжёлые фоновые закачки лучше не начинать.
    private(set) var isExpensive = false
    /// Режим экономии трафика (Low Data Mode): пользователь просит не качать лишнего.
    private(set) var isConstrained = false
    /// Мобильная сеть или раздача с телефона. Экономия трафика на домашнем Wi-Fi сюда не входит.
    private(set) var isMobile = false
    /// Вызывается при любом изменении состояния сети.
    var onChange: (() -> Void)?

    private let monitor = NWPathMonitor()

    init() {
        monitor.pathUpdateHandler = { [weak self] path in
            let connected = path.status == .satisfied
            let expensive = path.isExpensive || path.isConstrained
            let mobile = path.isExpensive || path.usesInterfaceType(.cellular)
            Task { @MainActor in
                guard let self else { return }
                let changed = self.isConnected != connected || self.isExpensive != expensive || self.isConstrained != path.isConstrained || self.isMobile != mobile
                self.isMobile = mobile
                self.isConnected = connected
                self.isExpensive = expensive
                self.isConstrained = path.isConstrained
                if changed { self.onChange?() }
            }
        }
        monitor.start(queue: DispatchQueue(label: "app.poisq.network"))
    }
}
