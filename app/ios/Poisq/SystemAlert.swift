import UIKit

/// Системный вопрос поверх любого открытого экрана. SwiftUI `.alert` корневого экрана не показывается поверх плеера, очереди
/// и окна колонок, а запустить музыку можно с каждого из них.
@MainActor
enum SystemAlert {
    struct Action {
        let title: String
        var style: UIAlertAction.Style = .default
        var run: @MainActor () -> Void = {}
    }

    private static weak var shown: UIAlertController?

    /// Вопрос виден, только пока приложение на экране: команда с экрана блокировки, из виджета или CarPlay просто не выполняется.
    static func show(title: String, message: String, actions: [Action]) {
        guard shown == nil,
              let scene = UIApplication.shared.connectedScenes.compactMap({ $0 as? UIWindowScene }).first(where: { $0.activationState == .foregroundActive }),
              var top = scene.keyWindow?.rootViewController else { return }
        while let next = top.presentedViewController, !next.isBeingDismissed { top = next }
        let alert = UIAlertController(title: title, message: message, preferredStyle: .alert)
        for a in actions { alert.addAction(UIAlertAction(title: a.title, style: a.style) { _ in a.run() }) }
        shown = alert
        top.present(alert, animated: true)
    }
}
