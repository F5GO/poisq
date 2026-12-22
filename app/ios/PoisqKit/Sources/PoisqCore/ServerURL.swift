import Foundation

public enum ServerURL {
    /// Имя хоста для сравнения: без регистра и завершающей точки (`example.com.` — тот же хост).
    public static func canonicalHost(_ host: String) -> String {
        var h = host.lowercased()
        while h.hasSuffix(".") { h.removeLast() }
        return h
    }

    /// Один и тот же сервер: схема, хост и порт совпадают.
    public static func sameOrigin(_ a: URL, _ b: URL) -> Bool {
        func port(_ u: URL) -> Int { u.port ?? (u.scheme?.lowercased() == "http" ? 80 : 443) }
        guard let ha = a.host(), let hb = b.host() else { return false }
        return a.scheme?.lowercased() == b.scheme?.lowercased() && canonicalHost(ha) == canonicalHost(hb) && port(a) == port(b)
    }

    /// Превращает ввод пользователя в список адресов-кандидатов.
    /// Без схемы — только https: молча переходить на http нельзя, токен и заголовки уйдут открытым текстом.
    /// Сервер без TLS пользователь указывает явно через http://.
    public static func candidates(from input: String) -> [URL] {
        let text = input.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !text.isEmpty else { return [] }
        let raw: [String] = text.contains("://") ? [text] : ["https://" + text]
        return raw.compactMap { s in
            var s = s
            while s.hasSuffix("/") { s.removeLast() }
            guard let u = URL(string: s), let host = u.host(), !host.isEmpty else { return nil }
            let scheme = u.scheme?.lowercased()
            guard scheme == "http" || scheme == "https" else { return nil }
            return u
        }
    }
}
