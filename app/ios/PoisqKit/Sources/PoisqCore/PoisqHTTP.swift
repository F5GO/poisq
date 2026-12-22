import Foundation

/// Одна HTTP-сессия на всё приложение для канала и загрузок треков: запросы к одному серверу идут по одному
/// соединению (HTTP/2), и на LTE не тратятся лишние рукопожатия TLS и пробуждения модема ради новых соединений.
/// Без кеша URL и cookie: ответы канала и шифротекст не оседают на диске.
public enum PoisqHTTP {
    public static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.httpCookieStorage = nil
        config.httpShouldSetCookies = false
        config.urlCache = nil
        config.requestCachePolicy = .reloadIgnoringLocalCacheData
        config.timeoutIntervalForRequest = 30
        return URLSession(configuration: config, delegate: redirectGuard, delegateQueue: nil)
    }()

    /// Делегат для сессий, у задач которых нет своего.
    public static let redirectGuard: any URLSessionTaskDelegate = RedirectGuard()

    /// Заголовки без секретов: их при перенаправлении на другой сервер оставляем.
    private static let neutralHeaders: Set<String> = ["accept", "accept-encoding", "accept-language", "content-length", "content-type", "range", "user-agent"]

    /// Запрос после перенаправления; nil — не переходим. С https на http токен входа и свои заголовки не отправляем,
    /// а свои заголовки (токены Cloudflare Access и т. п.) получает только сервер, которому их задали.
    public static func redirect(from original: URLRequest?, to next: URLRequest) -> URLRequest? {
        guard let original, let from = original.url, let to = next.url else { return next }
        let secret = (original.allHTTPHeaderFields ?? [:]).keys.filter { !neutralHeaders.contains($0.lowercased()) }
        if from.scheme?.lowercased() == "https", to.scheme?.lowercased() != "https",
           !secret.isEmpty || from.path().contains("/rest/") { return nil }
        guard from.host()?.lowercased() != to.host()?.lowercased() else { return next }
        var request = next
        secret.forEach { request.setValue(nil, forHTTPHeaderField: $0) }
        return request
    }

    private final class RedirectGuard: NSObject, URLSessionTaskDelegate {
        func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                        newRequest request: URLRequest) async -> URLRequest? {
            PoisqHTTP.redirect(from: task.originalRequest, to: request)
        }
    }
}
