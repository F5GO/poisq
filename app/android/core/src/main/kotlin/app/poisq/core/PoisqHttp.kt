package app.poisq.core

import okhttp3.OkHttpClient
import java.time.Duration

/**
 * Один HTTP-клиент на всё приложение: запросы к одному серверу идут по одному соединению (HTTP/2),
 * и на LTE не тратятся лишние рукопожатия TLS и пробуждения модема ради новых соединений.
 * Без кеша и cookie: ответы канала и шифротекст не оседают на диске.
 */
object PoisqHttp {
    val client: OkHttpClient = OkHttpClient.Builder()
        .callTimeout(Duration.ofSeconds(30))
        .build()
}
