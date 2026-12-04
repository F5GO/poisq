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
        return URLSession(configuration: config)
    }()
}
