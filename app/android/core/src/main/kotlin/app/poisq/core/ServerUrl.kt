package app.poisq.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

object ServerUrl {
    /** Имя хоста для сравнения: без регистра и завершающей точки (`example.com.` — тот же хост). */
    fun canonicalHost(host: String): String = host.lowercase().trimEnd('.')

    /** Один и тот же сервер: схема, хост и порт совпадают. */
    fun sameOrigin(a: HttpUrl, b: HttpUrl): Boolean =
        a.scheme == b.scheme && canonicalHost(a.host) == canonicalHost(b.host) && a.port == b.port

    /**
     * Превращает ввод пользователя в список адресов-кандидатов.
     * Без схемы — только https: молча переходить на http нельзя, токен и заголовки уйдут открытым текстом.
     * Сервер без TLS пользователь указывает явно через http://.
     */
    fun candidates(input: String): List<HttpUrl> {
        val text = input.trim()
        if (text.isEmpty()) return emptyList()
        val raw = if ("://" in text) text else "https://$text"
        val scheme = raw.substringBefore("://").lowercase()
        if (scheme != "http" && scheme != "https") return emptyList()
        val url = raw.trimEnd('/').toHttpUrlOrNull() ?: return emptyList()
        return if (url.host.isEmpty()) emptyList() else listOf(url)
    }
}
