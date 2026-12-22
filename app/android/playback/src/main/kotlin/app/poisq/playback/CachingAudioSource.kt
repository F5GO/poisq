@file:androidx.annotation.OptIn(androidx.media3.common.util.UnstableApi::class)

package app.poisq.playback

import android.net.Uri
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.BaseDataSource
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DataSourceException
import androidx.media3.datasource.DataSpec
import java.io.IOException
import java.io.InterruptedIOException
import java.util.UUID

/**
 * Источник аудио, который читает трек из общей загрузки ([TrackFetch]): звук идёт из уже пришедших байт,
 * а сама загрузка — одна на плеер и подкачку кеша. Используется для защищённого профиля всегда
 * и для обычного — когда трек играет в исходном качестве.
 *
 * ExoPlayer читает в своём потоке загрузки: [read] ждёт, пока нужные байты не придут, а отмену ExoPlayer
 * делает прерыванием потока. Паузу и заполненный буфер ExoPlayer выдерживает сам, просто не читая,
 * поэтому загрузка на это не опирается.
 *
 * Загрузку источник не берёт и не отпускает: ею владеет движок.
 */
class CachingAudioSource(private val fetch: TrackFetch) : BaseDataSource(true) {

    class Factory(private val fetch: TrackFetch) : DataSource.Factory {
        override fun createDataSource(): DataSource = CachingAudioSource(fetch)
    }

    /** На нём [read] ждёт событий загрузки; под ним же [failure]. */
    private val signal = Object()
    private var failure: Throwable? = null
    private var observer: UUID? = null
    private var position = 0L
    private var remaining = 0L
    private var uri: Uri? = null
    private var opened = false

    override fun open(dataSpec: DataSpec): Long {
        uri = dataSpec.uri
        transferInitializing(dataSpec)
        val length = openAt(dataSpec.position, dataSpec.length)
        opened = true
        transferStarted(dataSpec)
        return length
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        val n = readAt(buffer, offset, length)
        if (n > 0) bytesTransferred(n)
        return n
    }

    override fun getUri(): Uri? = uri

    override fun close() {
        release()
        uri = null
        if (opened) {
            opened = false
            transferEnded()
        }
    }

    /** Ждёт, пока станет известен размер, и возвращает, сколько байт отдать с [from]; [length] — `C.LENGTH_UNSET` до конца. */
    internal fun openAt(from: Long, length: Long): Long {
        release()
        position = from
        observer = fetch.observe { event ->
            synchronized(signal) {
                if (event is TrackFetch.Event.Failed) failure = event.error
                signal.notifyAll()
            }
        }
        try {
            val size = await { fetch.file?.size }
            if (from < 0 || from > size) throw DataSourceException(PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE)
            remaining = if (length == C.LENGTH_UNSET.toLong()) size - from else minOf(length, size - from)
            return remaining
        } catch (e: IOException) {
            release()
            throw e
        }
    }

    internal fun readAt(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (remaining <= 0) return C.RESULT_END_OF_INPUT
        val file = fetch.file ?: throw IOException("track is not open")
        val ready = await { file.available(position).takeIf { it > 0 } }
        val n = file.read(position, buffer, offset, minOf(ready, remaining, length.toLong()).toInt())
        if (n <= 0) throw IOException("cannot read the track file")
        position += n
        remaining -= n
        return n
    }

    internal fun release() {
        observer?.let(fetch::unobserve)
        observer = null
        remaining = 0
        synchronized(signal) { failure = null }
    }

    /**
     * Ждёт значения от [ready], прося загрузку дойти до текущего места. Ошибка важна, только когда
     * уже скачанного не хватает.
     */
    private fun <T : Any> await(ready: () -> T?): T {
        while (true) {
            if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
            ready()?.let { return it }
            synchronized(signal) { failure }?.let { throw IOException("track download failed", it) }
            if (fetch.isCancelled) throw IOException("track download cancelled")
            // Идущая загрузка не перезапускается, если место у неё по пути; закончившаяся или ушедшая — начнётся заново.
            fetch.need(position)
            try {
                synchronized(signal) {
                    // Проверка под блокировкой: сигнал между проверкой и ожиданием не потеряется.
                    // Тайм-аут — на случай отмены и перемотки загрузки другим читателем: о них событий нет.
                    if (failure == null && ready() == null) signal.wait(RECHECK_MILLIS)
                }
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                throw InterruptedIOException()
            }
        }
    }

    private companion object {
        const val RECHECK_MILLIS = 250L
    }
}
