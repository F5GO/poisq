package app.poisq.core

import okhttp3.OkHttpClient
import java.net.ProtocolException
import java.time.Duration

/**
 * Один HTTP-клиент на всё приложение: запросы к одному серверу идут по одному соединению (HTTP/2),
 * и на LTE не тратятся лишние рукопожатия TLS и пробуждения модема ради новых соединений.
 * Без кеша и cookie: ответы канала и шифротекст не оседают на диске.
 */
object PoisqHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(Duration.ofSeconds(30))
        .addNetworkInterceptor { chain ->
            val original = chain.call().request()
            val request = chain.request()
            val secret = original.headers.names().filter { it.lowercase() !in NEUTRAL_HEADERS }
            // Перенаправление с https на http раскрыло бы токен входа и свои заголовки. Радио без них живёт как раньше.
            if (original.isHttps && !request.isHttps && (secret.isNotEmpty() || "/rest/" in original.url.encodedPath)) {
                throw ProtocolException("redirect from https to http")
            }
            // Свои заголовки (токены Cloudflare Access и т. п.) — только серверу, которому их задали.
            if (request.url.host == original.url.host) chain.proceed(request)
            else chain.proceed(request.newBuilder().apply { secret.forEach(::removeHeader) }.build())
        }
        .build()

    /** Заголовки без секретов: их при перенаправлении на другой сервер оставляем. */
    private val NEUTRAL_HEADERS get() = setOf("accept", "accept-encoding", "content-length", "content-type", "icy-metadata", "range", "user-agent")
}
