package app.poisq.core

import kotlinx.serialization.Serializable
import java.time.Instant
import kotlin.math.log10

@Serializable
data class Song(
    val id: String,
    val title: String,
    val artist: String? = null,
    val album: String? = null,
    val albumId: String? = null,
    val artistId: String? = null,
    val coverArt: String? = null,
    val duration: Int? = null,
    val track: Int? = null,
    val suffix: String? = null,
    // Технические данные (есть у большинства серверов; OpenSubsonic добавляет разрядность и частоту)
    val bitRate: Int? = null,
    val size: Long? = null,
    val year: Int? = null,
    val genre: String? = null,
    val path: String? = null,
    val contentType: String? = null,
    val bitDepth: Int? = null,
    val samplingRate: Int? = null,
    val channelCount: Int? = null,
    /** Дата добавления в избранное; null — не в избранном. */
    val starred: String? = null,
    /** Оценка пользователя 1–5; null — не оценена. */
    val userRating: Int? = null,
    /** Данные ReplayGain (OpenSubsonic); null — сервер их не отдаёт. */
    val replayGain: ReplayGain? = null,
    /** Все исполнители песни с их id (OpenSubsonic); null — сервер отдаёт только одну строку `artist`. */
    val artists: List<Artist>? = null,
)

/** ReplayGain из OpenSubsonic: усиление в дБ, чтобы выровнять громкость, и пики для защиты от клиппинга. */
@Serializable
data class ReplayGain(
    val trackGain: Double? = null,
    val albumGain: Double? = null,
    val trackPeak: Double? = null,
    val albumPeak: Double? = null,
    val baseGain: Double? = null,
    val fallbackGain: Double? = null,
) {
    /** Усиление в дБ для режима; пик ограничивает его, чтобы не получить клиппинг. null — данных нет. */
    fun gainDb(album: Boolean): Double? {
        val g = if (album) albumGain ?: trackGain else trackGain ?: albumGain
        var db = g ?: fallbackGain ?: return null
        val peak = if (album) albumPeak ?: trackPeak else trackPeak ?: albumPeak
        if (peak != null && peak > 0) db = minOf(db, -20 * log10(peak))
        return db.coerceIn(-24.0, 24.0)
    }
}

/** Текст песни. Если сервер отдаёт построчные тайминги, [isSynced] = true. */
data class Lyrics(val lines: List<Line>) {
    /** [startMs] — начало строки в миллисекундах; null у несинхронизированного текста. */
    data class Line(val id: Int, val startMs: Int?, val text: String)

    val isSynced: Boolean get() = lines.any { it.startMs != null }
}

@Serializable
data class Album(
    val id: String,
    val name: String,
    val artist: String? = null,
    val artistId: String? = null,
    /** Все исполнители альбома с их id (OpenSubsonic). */
    val artists: List<Artist>? = null,
    val coverArt: String? = null,
    val songCount: Int? = null,
    val year: Int? = null,
)

@Serializable
data class Artist(
    val id: String,
    val name: String,
    val albumCount: Int? = null,
    val coverArt: String? = null,
)

/** Описание артиста и похожие исполнители (`getArtistInfo2`). Пусто, если на сервере не настроен источник данных. */
data class ArtistInfo(val biography: String? = null, val similar: List<Artist> = emptyList())

@Serializable
data class Playlist(
    val id: String,
    val name: String,
    val songCount: Int? = null,
    val duration: Int? = null,
    val coverArt: String? = null,
    val owner: String? = null,
    val comment: String? = null,
)

data class SearchResults(
    val songs: List<Song> = emptyList(),
    val albums: List<Album> = emptyList(),
    val artists: List<Artist> = emptyList(),
) {
    val isEmpty: Boolean get() = songs.isEmpty() && albums.isEmpty() && artists.isEmpty()
}

/** Медиатека на сервере (Subsonic «music folder»). Имя задаёт сервер; своё имя хранит приложение. */
data class MusicFolder(val id: String, val name: String)

// Подкасты и интернет-радио (стандартный Subsonic API)

/** Выпуск подкаста. Играть можно только скачанный на сервере (`streamId` есть, статус `completed`). */
@Serializable
data class PodcastEpisode(
    val id: String,
    /** id для `stream`; сервер отдаёт его только у скачанных выпусков. */
    val streamId: String? = null,
    val channelId: String? = null,
    val title: String,
    val description: String? = null,
    val publishDate: String? = null,
    val status: String? = null,
    val duration: Int? = null,
    val coverArt: String? = null,
    val size: Long? = null,
    val suffix: String? = null,
    val contentType: String? = null,
) {
    val isDownloaded: Boolean get() = streamId != null && (status == null || status == "completed")
    val isDownloading: Boolean get() = status == "downloading"
    val published: Instant? get() = publishDate?.let(SubsonicClient::parseDate)
}

@Serializable
data class PodcastChannel(
    val id: String,
    val url: String? = null,
    val title: String? = null,
    val description: String? = null,
    val coverArt: String? = null,
    val status: String? = null,
    val errorMessage: String? = null,
    val episode: List<PodcastEpisode>? = null,
) {
    val displayTitle: String get() = title ?: url ?: id
    val episodes: List<PodcastEpisode> get() = episode.orEmpty()
}

@Serializable
data class RadioStation(
    val id: String,
    val name: String,
    val streamUrl: String,
    val homePageUrl: String? = null,
)
