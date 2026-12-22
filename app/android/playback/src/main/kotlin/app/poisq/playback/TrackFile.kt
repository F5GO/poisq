package app.poisq.playback

import java.io.File
import java.io.IOException
import java.io.RandomAccessFile

/**
 * Открытые байты трека на диске, которые приходят частями и не по порядку (после перемотки).
 * Файл сразу заводится полного размера, а набор `filled` помнит, какие байты уже записаны.
 * Потокобезопасен: пишет задача загрузки, читает поток источника.
 *
 * `RandomAccessFile`, а не `FileChannel`: прерывание потока (так ExoPlayer отменяет загрузку) закрыло бы канал
 * насовсем для всех читателей. Дескриптор чтения закрывает сборщик мусора: читать можно и после [keep] и [discard].
 */
internal class TrackFile private constructor(
    val url: File,
    val size: Long,
    private var writer: RandomAccessFile?,
    private val reader: RandomAccessFile,
    /** Файл уже лежал в кеше или перенесён туда: удалять его нельзя. */
    private var kept: Boolean,
) {
    private val lock = Any()
    private val readLock = Any()

    /** Записанные участки: отсортированы, не пересекаются и не соприкасаются; конец не включается. */
    private val filled = ArrayList<LongArray>()

    fun write(data: ByteArray, at: Long, from: Int = 0, count: Int = data.size - from) {
        if (count <= 0) return
        if (at < 0 || count > size - at) throw IOException("write outside the track file")
        synchronized(lock) {
            val writer = writer ?: return
            writer.seek(at)
            writer.write(data, from, count)
            insert(at, at + count)
        }
    }

    private fun insert(start: Long, end: Long) {
        var lo = start
        var hi = end
        var i = 0
        while (i < filled.size && filled[i][1] < lo) i++
        while (i < filled.size && filled[i][0] <= hi) {
            lo = minOf(lo, filled[i][0])
            hi = maxOf(hi, filled[i][1])
            filled.removeAt(i)
        }
        filled.add(i, longArrayOf(lo, hi))
    }

    /** Сколько байт подряд уже записано начиная с [from]. */
    fun available(from: Long): Long = synchronized(lock) {
        filled.firstOrNull { from >= it[0] && from < it[1] }?.let { it[1] - from } ?: 0
    }

    /** Читает записанное в [buffer]; возвращает число прочитанных байт или -1. */
    fun read(at: Long, buffer: ByteArray, offset: Int, count: Int): Int = synchronized(readLock) {
        reader.seek(at)
        reader.read(buffer, offset, count)
    }

    /** Первый незаписанный участок не раньше [from], а если дальше всё есть — с начала файла. null — файл готов. */
    fun firstGap(from: Long): LongRange? = synchronized(lock) {
        val gaps = ArrayList<LongRange>()
        var at = 0L
        for (r in filled) {
            if (r[0] > at) gaps.add(at until r[0])
            at = r[1]
        }
        if (at < size) gaps.add(at until size)
        val later = gaps.firstOrNull { it.last >= from }
        if (later != null) maxOf(later.first, from)..later.last else gaps.firstOrNull()
    }

    val filledCount: Long get() = synchronized(lock) { filled.sumOf { it[1] - it[0] } }
    val isComplete: Boolean get() = filledCount == size

    /** Переносит готовый файл в кеш. Открытое чтение продолжает работать: файл тот же, меняется только имя. */
    fun keep(at: File): Boolean = synchronized(lock) {
        if (kept || filledCount != size) return false
        closeWriter()
        // кеш успел записать этот трек сам — наша копия останется временной
        if (at.exists() || !url.renameTo(at)) return false
        kept = true
        true
    }

    /** Удаляет файл, если он не попал в кеш. */
    fun discard() = synchronized(lock) {
        closeWriter()
        if (!kept) url.delete()
    }

    private fun closeWriter() {
        runCatching { writer?.close() }
        writer = null
    }

    companion object {
        /** Размер сообщает сервер, поэтому он ограничен: под файл сразу заводится место такого размера. */
        const val MAX_SIZE = 4L shl 30

        /** Новый пустой файл полного размера. Прежний файл с тем же именем заменяется. */
        fun creating(url: File, size: Long): TrackFile {
            if (size < 0 || size > MAX_SIZE) throw IOException("unacceptable track size: $size")
            url.parentFile?.mkdirs()
            url.delete()
            val writer = RandomAccessFile(url, "rw")
            try {
                writer.setLength(size)
                return TrackFile(url, size, writer, RandomAccessFile(url, "r"), kept = false)
            } catch (e: IOException) {
                writer.close()
                url.delete()
                throw e
            }
        }

        /** Готовый файл из кеша: читается целиком, ничего не качается. */
        fun existing(url: File): TrackFile? {
            val size = url.length()
            if (size <= 0 || !url.isFile) return null
            val reader = runCatching { RandomAccessFile(url, "r") }.getOrNull() ?: return null
            return TrackFile(url, size, null, reader, kept = true).apply { filled.add(longArrayOf(0, size)) }
        }
    }
}
