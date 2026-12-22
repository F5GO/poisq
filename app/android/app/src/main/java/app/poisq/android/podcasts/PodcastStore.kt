package app.poisq.android.podcasts

import android.content.SharedPreferences
import android.icu.text.MeasureFormat
import android.icu.util.Measure
import android.icu.util.MeasureUnit
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import app.poisq.android.AppFiles
import app.poisq.core.PodcastEpisode
import app.poisq.core.Song
import app.poisq.playback.Player
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.serialization.encodeToString
import java.util.Locale

/** Выпуск как песня для общего плеера: id — `streamId`, поэтому работает обычный `stream`. */
fun PodcastEpisode.asSong(channelTitle: String?): Song? = streamId?.let {
    Song(id = it, title = title, artist = channelTitle, album = channelTitle, coverArt = coverArt,
        duration = duration, suffix = suffix, size = size, contentType = contentType)
}

/** Локальные данные подкастов: место, где остановились, и отметка «прослушано». Сервер этого не хранит. */
class PodcastStore(private val defaults: SharedPreferences, private val scope: CoroutineScope) {
    var positions by mutableStateOf(read<Map<String, Double>>("podcastPositions").orEmpty())
        private set
    var listened by mutableStateOf(read<Set<String>>("podcastListened").orEmpty())
        private set
    private var trackingTask: Job? = null

    private inline fun <reified T> read(key: String): T? =
        defaults.getString(key, null)?.let { runCatching { AppFiles.json.decodeFromString<T>(it) }.getOrNull() }

    private fun save() = defaults.edit {
        putString("podcastPositions", AppFiles.json.encodeToString(positions))
        putString("podcastListened", AppFiles.json.encodeToString(listened))
    }

    fun clear() {
        trackingTask?.cancel()
        positions = emptyMap(); listened = emptySet()
        save()
    }

    fun position(e: PodcastEpisode): Double = e.streamId?.let { positions[it] } ?: 0.0
    fun isListened(e: PodcastEpisode): Boolean = e.streamId in listened

    fun setListened(value: Boolean, e: PodcastEpisode) {
        val id = e.streamId ?: return
        if (value) { listened = listened + id; positions = positions - id } else listened = listened - id
        save()
    }

    /** Запускает выпуск с запомненного места (прослушанный — сначала). */
    fun play(e: PodcastEpisode, channelTitle: String?, player: Player) {
        val song = e.asSong(channelTitle) ?: return
        val start = if (isListened(e)) 0.0 else position(e)
        if (isListened(e)) setListened(false, e)
        player.playSpoken(listOf(song), position = start)
        track(player)
    }

    /** Раз в несколько секунд сохраняет место, пока играет подкаст; в конце выпуска ставит «прослушано». */
    private fun track(player: Player) {
        trackingTask?.cancel()
        trackingTask = scope.launch {
            while (isActive) {
                delay(4000)
                val id = player.current?.id
                if (!player.isSpoken || id == null || !player.isPlaying) continue
                val total = player.duration
                val at = player.progress
                if (total > 60 && at >= total - 20) { listened = listened + id; positions = positions - id }
                else if (at > 5) positions = positions + (id to at)
                save()
            }
        }
    }
}

/** Доступные скорости речи. */
val speechRates = listOf(0.75f, 1f, 1.25f, 1.5f, 1.75f, 2f)
fun rateLabel(r: Float): String = (if (r % 1f == 0f) "${r.toInt()}" else "$r") + "×"

fun formatEpisodeDuration(seconds: Int): String {
    val minutes = maxOf(seconds, 60) / 60
    val measures = listOfNotNull(
        if (minutes >= 60) Measure(minutes / 60, MeasureUnit.HOUR) else null,
        if (minutes < 60 || minutes % 60 > 0) Measure(minutes % 60, MeasureUnit.MINUTE) else null,
    )
    return MeasureFormat.getInstance(Locale.getDefault(), MeasureFormat.FormatWidth.SHORT).formatMeasures(*measures.toTypedArray())
}
