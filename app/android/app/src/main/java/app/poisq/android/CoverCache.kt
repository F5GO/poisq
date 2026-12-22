// CoverCache — двухуровневый кеш обложек (память + диск) с синхронным чтением из памяти и предзагрузкой при запуске.
package app.poisq.android

import android.content.SharedPreferences
import android.graphics.Bitmap
import android.graphics.ImageDecoder
import android.util.LruCache
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.security.MessageDigest
import kotlin.coroutines.cancellation.CancellationException
import kotlin.math.max

/** Кеш обложек: память + диск. Ключ не зависит от токена в URL, поэтому кеш переживает перезапуск. */
class CoverCache(private val defaults: SharedPreferences) {
    class Result(val image: Bitmap?, val fromCache: Boolean)

    // Обложки хранятся распакованными (900 px ≈ 3 МБ), поэтому предел по объёму: 100 МБ, но не больше четверти памяти приложения.
    private val memory = object : LruCache<String, Bitmap>(minOf(100L shl 20, Runtime.getRuntime().maxMemory() / 4).toInt()) {
        override fun sizeOf(key: String, value: Bitmap) = value.allocationByteCount
    }
    private val dir = File(AppFiles.cacheDir, "covers").apply { mkdirs() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val lock = Any()
    private val inflight = HashMap<String, Deferred<Result>>()
    private var recentKeys: List<String> = defaults.getString(RECENT_KEY, null)?.lines().orEmpty().filter { it.isNotEmpty() }
    private var flushScheduled = false

    init { prewarm(recentKeys) }

    /** Мгновенное чтение из памяти без переключения потоков (для первого кадра Compose). */
    fun cachedImage(key: String): Bitmap? = memory.get(key)

    /**
     * Обложка с диска или от сервера ([fetch]). [larger] — ключи той же обложки большего размера: если такая уже есть
     * на диске, меньшая делается из неё уменьшением до [pixels], без запроса к серверу.
     */
    suspend fun imageResult(key: String, larger: List<String> = emptyList(), pixels: Int, fetch: suspend () -> ByteArray): Result {
        memory.get(key)?.let { recordRecent(key); return Result(it, fromCache = true) }
        val task = synchronized(lock) {
            inflight[key] ?: scope.async {
                val result = load(key, larger, pixels, fetch)
                result.image?.let { memory.put(key, it) }
                synchronized(lock) { inflight.remove(key) }
                result
            }.also { inflight[key] = it }
        }
        val result = try {
            task.await()
        } catch (e: CancellationException) {
            if (!task.isCancelled) throw e                      // отменили нас, а не загрузку: она нужна и другим
            Result(null, fromCache = false)                     // кеш очистили
        }
        if (result.image != null) recordRecent(key)
        return result
    }

    private suspend fun load(key: String, larger: List<String>, pixels: Int, fetch: suspend () -> ByteArray): Result {
        val file = file(key)
        decode(file, pixels)?.let { return Result(it, fromCache = true) }
        for (big in larger) decode(file(big), pixels)?.let { return Result(it, fromCache = true) }
        val data = try {
            fetch()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            return Result(null, fromCache = false)
        }
        val image = decode(ImageDecoder.createSource(ByteBuffer.wrap(data)), pixels) ?: return Result(null, fromCache = false)
        val partial = File(dir, "${file.name}.${System.nanoTime()}")
        if (runCatching { partial.writeBytes(data) }.isFailure || !partial.renameTo(file)) partial.delete()
        return Result(image, fromCache = false)
    }

    /** Фоновый прогрев обложек с диска в память (используется при холодном запуске). */
    fun prewarm(keys: List<String>) {
        if (keys.isEmpty()) return
        scope.launch {
            for (key in keys) {
                if (memory.get(key) != null) continue
                decode(file(key), key.substringAfterLast('_').toIntOrNull() ?: 900)?.let { memory.put(key, it) }
            }
        }
    }

    fun clear() {
        synchronized(lock) {
            scope.coroutineContext[kotlinx.coroutines.Job]?.cancelChildren()
            inflight.clear()
            recentKeys = emptyList()
            flushScheduled = false
        }
        memory.evictAll()
        defaults.edit { remove(RECENT_KEY) }
        scope.launch { dir.listFiles()?.forEach { it.delete() } }
    }

    private fun recordRecent(key: String) {
        synchronized(lock) {
            if (recentKeys.firstOrNull() == key) return
            recentKeys = (listOf(key) + (recentKeys - key)).take(MAX_RECENT)
            if (flushScheduled) return
            flushScheduled = true
        }
        scope.launch {
            delay(2000)
            val snapshot = synchronized(lock) { flushScheduled = false; recentKeys }
            defaults.edit { putString(RECENT_KEY, snapshot.joinToString("\n")) }
        }
    }

    private fun decode(file: File, pixels: Int): Bitmap? = if (file.exists()) decode(ImageDecoder.createSource(file), pixels) else null

    /** Уменьшает при распаковке: картинку сервера произвольного размера целиком в память не берём. */
    private fun decode(source: ImageDecoder.Source, pixels: Int): Bitmap? = try {
        ImageDecoder.decodeBitmap(source) { decoder, info, _ ->
            val side = max(info.size.width, info.size.height)
            if (side > pixels) {
                val k = pixels.toDouble() / side
                decoder.setTargetSize(max(1, (info.size.width * k).toInt()), max(1, (info.size.height * k).toInt()))
            }
        }
    } catch (_: IOException) {
        null
    }

    private fun file(key: String) = File(dir, MessageDigest.getInstance("SHA-256").digest(key.toByteArray()).toHexString())

    private companion object {
        const val RECENT_KEY = "coverCache.recentKeys"
        const val MAX_RECENT = 36
    }
}
