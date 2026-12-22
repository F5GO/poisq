package app.poisq.playback

import app.poisq.core.PoisqHttp
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.Closeable
import java.io.IOException
import java.time.Duration
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** Тело ответа по мере прихода. [close] закрывает соединение, если тело не дочитано. */
interface RangeBody : Closeable {
    /** Очередной кусок; null — тело кончилось. Отмена корутины обрывает запрос. */
    suspend fun read(): ByteArray?
}

/** Ответ на GET с диапазоном: статус, полный размер файла (если сервер его сообщил) и тело по мере прихода. */
class RangeResponse(
    val status: Int,
    /** Полный размер файла: из `Content-Range` у 206 или `Content-Length` у 200. */
    val total: Long?,
    val contentType: String,
    val body: RangeBody,
) : Closeable {
    override fun close() = body.close()
}

/** HTTP-загрузка части файла трека. Тело отдаётся кусками, как приходит, и пишется сразу в файл. */
interface RangeTransport {
    /**
     * [end] включительно; null — до конца файла. [followRedirects] — false для шифротекста по билету:
     * его берём только с адреса билета, как в офлайн-загрузках. Ответ закрывает вызывающий.
     */
    suspend fun open(url: String, headers: Map<String, String>, start: Long, end: Long?, followRedirects: Boolean): RangeResponse
}

/** Загрузка через общий клиент приложения ([PoisqHttp]): то же соединение, что у канала, без кеша и cookie. */
class OkHttpRangeTransport(client: OkHttpClient = PoisqHttp.client) : RangeTransport {
    // Трек качается дольше общего тайм-аута вызова: ограничиваем только простой, как на iOS (30 с).
    private val following = client.newBuilder().callTimeout(Duration.ZERO).readTimeout(Duration.ofSeconds(30)).build()
    private val direct = following.newBuilder().followRedirects(false).followSslRedirects(false).build()

    override suspend fun open(url: String, headers: Map<String, String>, start: Long, end: Long?, followRedirects: Boolean): RangeResponse {
        val request = Request.Builder().url(url.toHttpUrl())
        headers.forEach { (k, v) -> request.header(k, v) }
        request.header("Range", "bytes=$start-${end ?: ""}")
        // Иначе OkHttp молча распаковал бы gzip, и диапазоны и длины разошлись бы с файлом.
        request.header("Accept-Encoding", "identity")
        val call = (if (followRedirects) following else direct).newCall(request.build())
        val response = suspendCancellableCoroutine { cont ->
            cont.invokeOnCancellation { call.cancel() }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) = cont.resumeWithException(e)
                override fun onResponse(call: Call, response: Response) = cont.resume(response) { _, value, _ -> value.close() }
            })
        }
        val total = when (response.code) {
            206 -> response.header("Content-Range")?.substringAfterLast('/', "")?.toLongOrNull()
            200 -> response.body.contentLength().takeIf { it > 0 }
            else -> null
        }
        return RangeResponse(response.code, total, response.header("Content-Type").orEmpty(), Body(call, response))
    }

    private class Body(private val call: Call, private val response: Response) : RangeBody {
        private val buffer = ByteArray(64 shl 10)
        private var ended = false

        override suspend fun read(): ByteArray? = coroutineScope {
            var finished = false
            // Чтение сокета не прерывается: отмена корутины обрывает сам запрос.
            val watcher = launch(start = CoroutineStart.UNDISPATCHED) {
                try {
                    awaitCancellation()
                } finally {
                    if (!finished) call.cancel()
                }
            }
            try {
                withContext(Dispatchers.IO) {
                    val n = response.body.source().read(buffer)
                    if (n < 0) {
                        ended = true
                        null
                    } else {
                        buffer.copyOf(n)
                    }
                }
            } finally {
                finished = true
                watcher.cancel()
            }
        }

        override fun close() {
            if (!ended) call.cancel()
            runCatching { response.close() }
        }
    }

    companion object {
        val shared = OkHttpRangeTransport()
    }
}
