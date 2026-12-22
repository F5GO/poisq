package app.poisq.playback

import app.poisq.core.Song
import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.toJavaDuration

/** Дата как миллисекунды эпохи. */
object InstantAsEpochMillis : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("Instant", PrimitiveKind.LONG)
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeLong(value.toEpochMilli())
    override fun deserialize(decoder: Decoder): Instant = Instant.ofEpochMilli(decoder.decodeLong())
}

/**
 * История прослушиваний на устройстве: в стандартном Subsonic нет списка недавних треков.
 * Новые записи — в начале; одна запись на трек; размер ограничен.
 * Значение неизменяемое (как struct в Swift): [record] возвращает новую историю.
 */
@Serializable
data class PlayHistoryLog(@SerialName("entries") private val stored: List<Entry> = emptyList()) {
    @Serializable
    data class Entry(
        val song: Song,
        @Serializable(with = InstantAsEpochMillis::class) val lastPlayed: Instant,
        val count: Int,
    )

    val entries: List<Entry> get() = if (stored.size > CAPACITY) stored.subList(0, CAPACITY) else stored

    /** Трек дослушан: поднимаем наверх и увеличиваем счётчик. Самые старые записи сверх лимита выбрасываются. */
    fun record(song: Song, at: Instant): PlayHistoryLog {
        val count = entries.firstOrNull { it.song.id == song.id }?.count ?: 0
        val next = ArrayList<Entry>(entries.size + 1)
        next.add(Entry(song, at, count + 1))
        entries.filterTo(next) { it.song.id != song.id }
        return PlayHistoryLog(next.take(CAPACITY))
    }

    fun recent(limit: Int): List<Song> = if (limit > 0) entries.take(limit).map { it.song } else emptyList()

    fun lastPlayed(songId: String): Instant? = entries.firstOrNull { it.song.id == songId }?.lastPlayed

    /**
     * «Давно не слушал»: любимые, которые не играли дольше [olderThan]. Сначала те, что слушали давнее всего,
     * затем не игравшие на этом устройстве ни разу — в исходном порядке.
     */
    fun notRecently(from: List<Song>, olderThan: Duration, now: Instant, limit: Int): List<Song> {
        if (limit <= 0) return emptyList()
        val cutoff = now.minus(olderThan.toJavaDuration())
        val played = HashMap<String, Instant>()
        for (e in entries) played.putIfAbsent(e.song.id, e.lastPlayed)
        val unique = from.distinctBy { it.id }
        val old = unique.filter { played[it.id]?.isBefore(cutoff) == true }.sortedBy { played[it.id] }
        val never = unique.filter { it.id !in played }
        return (old + never).take(limit)
    }

    companion object {
        const val CAPACITY = 500
    }
}
