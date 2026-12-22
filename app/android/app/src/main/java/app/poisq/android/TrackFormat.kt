package app.poisq.android

import android.content.Context
import android.icu.text.ListFormatter
import android.text.format.Formatter
import app.poisq.core.Song
import app.poisq.core.StreamQuality
import java.util.Locale

/** Подписи про формат и качество трека для плеера и экрана информации. */
object TrackFormat {
    /** «FLAC», «MP3», «AAC»… */
    fun name(s: Song): String? =
        (s.suffix?.takeIf { it.isNotEmpty() } ?: s.contentType?.substringAfterLast('/')?.takeIf { it.isNotEmpty() })?.uppercase(Locale.ROOT)

    /** «24-bit/96 kHz» — только если сервер сообщил оба значения. */
    fun resolution(s: Song): String? {
        val rate = s.samplingRate ?: return null
        val khz = if (rate % 1000 == 0) "${rate / 1000}" else String.format(Locale.ROOT, "%.1f", rate / 1000.0)
        return s.bitDepth?.let { "$it-bit/$khz kHz" } ?: "$khz kHz"
    }

    fun bitrate(s: Song): String? = s.bitRate?.let { "$it kbps" }

    /** Одна строка под полосой прогресса: «FLAC · 24-bit/96 kHz · 1411 kbps». */
    fun summary(s: Song): String = listOfNotNull(name(s), resolution(s), bitrate(s)).joinToString(" · ")

    /** С учётом качества: перекодированный трек показываем как «MP3 · 320 kbps» (разрядность и частота оригинала уже не про него). */
    fun summary(s: Song, quality: StreamQuality): String {
        val rate = quality.maxBitRate ?: return summary(s)
        val format = quality.format ?: return summary(s)
        // перекодировать выше исходного битрейта сервер не станет
        return "${format.uppercase(Locale.ROOT)} · ${minOf(rate, s.bitRate ?: rate)} kbps"
    }

    fun size(context: Context, s: Song): String? = s.size?.let { Formatter.formatShortFileSize(context, it) }
}

/** Исполнители для показа: «A, B и C» по правилам языка, если их несколько, иначе строка `artist`. */
val Song.displayArtist: String?
    get() = artists?.takeIf { it.size > 1 }?.let { list -> ListFormatter.getInstance().format(list.map { it.name }) } ?: artist
