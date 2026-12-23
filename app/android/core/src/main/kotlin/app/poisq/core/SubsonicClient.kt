package app.poisq.core

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import kotlinx.serialization.KSerializer
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import okhttp3.Headers.Companion.toHeaders
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.coroutines.executeAsync
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.Instant
import java.time.OffsetDateTime
import java.util.concurrent.atomic.AtomicReference

sealed class SubsonicException(message: String) : Exception(message) {
    class InvalidUrl : SubsonicException("invalid URL")
    class Http(val status: Int) : SubsonicException("HTTP $status")
    class Server(val code: Int, message: String) : SubsonicException(message)
    class Decoding : SubsonicException("unexpected response")

    /** Прямая ссылка с учётными данными для защищённого профиля запрещена: запрос идёт только через канал. */
    class SecureChannelOnly : SubsonicException("secure channel only")

    /** Сервер принимает этого пользователя только через Secure Transport: обычный запрос с токеном не отправляется. */
    class SecureRequired : SubsonicException("secure transport required")
}

/** Кусок исходного аудио защищённого профиля. */
class SecureMediaChunk(
    val data: ByteArray,
    /** Полный размер файла, если сервер его сообщил. */
    val total: Long?,
    /** Запрошенное место за концом файла. */
    val pastEnd: Boolean,
)

/** Чтение аудио кусками через защищённый канал; реализует [SubsonicClient] защищённого профиля. */
interface SecureMediaFetching {
    suspend fun mediaChunk(url: String, offset: Long, length: Int): SecureMediaChunk

    /** Адрес защищённого сервера: прямые http(s)-запросы к нему мимо канала запрещены (kill switch). */
    val secureOrigin: HttpUrl

    /**
     * Билет на зашифрованный файл трека: быстрый путь чтения одной HTTP-загрузкой. Ключ приходит только по каналу.
     * Без билетов трек читается кусками через канал.
     */
    suspend fun mediaTicket(url: String): SecureDownloadTicket = throw SubsonicException.SecureChannelOnly()
}

/** Клиент стандартного Subsonic/OpenSubsonic API. Работает с любым сервером. */
class SubsonicClient private constructor(
    /** Защищённый профиль: все запросы идут через зашифрованный канал, ни одна ссылка не несёт учётных данных. */
    val channel: SecureChannel?,
    baseUrl: HttpUrl,
    private val username: String,
    private val password: String,
    /** Свои HTTP-заголовки (Cloudflare Access, Authelia и т. п.) — уходят с каждым запросом к серверу. */
    val headers: Map<String, String>,
    private val http: OkHttpClient,
    private val gate: PlainAccessGate,
    /** Где ждём и читаем ответы сервера (в тестах — в потоке теста). */
    private val io: CoroutineDispatcher = Dispatchers.IO,
) : SecureMediaFetching {
    constructor(
        baseUrl: HttpUrl,
        username: String,
        password: String,
        headers: Map<String, String> = emptyMap(),
        http: OkHttpClient = PoisqHttp.client,
        gate: PlainAccessGate = PlainAccessGate(),
        io: CoroutineDispatcher = Dispatchers.IO,
    ) : this(null, baseUrl, username, password, headers, http, gate, io)

    /** Клиент защищённого профиля: Studio узнаёт запросы по сессии канала, поэтому пароль здесь не хранится. */
    constructor(channel: SecureChannel, username: String) :
        this(channel, channel.pairing.origin, username, "", emptyMap(), PoisqHttp.client, PlainAccessGate())

    private val base = AtomicReference(baseUrl)

    /** Текущий рабочий адрес. Может смениться на запасной ([setBaseUrl]), поэтому читается каждый раз. */
    val baseUrl: HttpUrl get() = base.get()
    fun setBaseUrl(url: HttpUrl) = base.set(url)

    // Одна соль на клиента: ссылки на стрим стабильны для одного трека.
    private val salt = SecureRandom().let { r -> String(CharArray(12) { SALT_ALPHABET[r.nextInt(SALT_ALPHABET.length)] }) }
    private val token = md5Hex(password + salt)
    private val requestHeaders = headers.toHeaders()

    // Построение ссылок

    internal fun url(method: String, extra: List<Pair<String, String>> = emptyList()): HttpUrl {
        if (channel != null) throw SubsonicException.SecureChannelOnly()
        val baseUrl = this.baseUrl                          // проверяем и используем один и тот же адрес
        if (gate.isBlocked(baseUrl, username)) throw SubsonicException.SecureRequired()
        return baseUrl.newBuilder().addPathSegments("rest/$method").apply {
            addQueryParameter("u", username)
            addQueryParameter("t", token)
            addQueryParameter("s", salt)
            addCommon()
            extra.forEach { (k, v) -> addQueryParameter(k, v) }
        }.build()
    }

    /**
     * Ссылка на стрим. Оригинал отдаётся как есть, остальное сервер перекодирует.
     * У защищённого профиля — всегда исходные байты: перекодированный поток нельзя читать с произвольного места.
     * Строка, а не [HttpUrl]: у защищённого профиля схема [secureStreamScheme].
     */
    fun streamUrl(song: Song, quality: StreamQuality = StreamQuality.Original): String {
        if (channel != null) {
            val suffix = listOfNotNull(song.suffix?.let { "suffix" to it })
            return "$secureStreamScheme://stream?" + percentEncodedQuery(listOf("id" to song.id) + suffix)
        }
        val q = mutableListOf("id" to song.id)
        val format = quality.format
        val rate = quality.maxBitRate
        if (format != null && rate != null) {
            q += "format" to format
            q += "maxBitRate" to rate.toString()
        }
        return url("stream", q).toString()
    }

    /** Ссылка на файл для скачивания: оригинал через `download`, иное качество — перекодированный стрим. */
    fun fileUrl(song: Song, quality: StreamQuality): String =
        if (quality == StreamQuality.Original) downloadUrl(song).toString() else streamUrl(song, quality)

    /** Оригинальный файл без перекодирования — для загрузок на устройство. */
    fun downloadUrl(song: Song): HttpUrl = url("download", listOf("id" to song.id))

    fun coverArtUrl(id: String, size: Int = 600): HttpUrl = url("getCoverArt", listOf("id" to id, "size" to size.toString()))

    // Транспорт

    /** Запрос с нашими заголовками. Для загрузок, кеша и обложек — те же заголовки, что и у API. */
    fun request(url: HttpUrl): Request = Request.Builder().url(url).headers(requestHeaders).build()

    /** Байты обложки: у защищённого профиля — через канал, иначе по ссылке с заголовками этого сервера. */
    suspend fun coverArtData(id: String, size: Int = 600): ByteArray {
        val r = fetch("getCoverArt", listOf("id" to id, "size" to size.toString()))
        if (r.status != 200 || "json" in r.contentType || "xml" in r.contentType) throw SubsonicException.Http(r.status)
        return r.body
    }

    private class Reply(val body: ByteArray, val status: Int, val contentType: String)

    private suspend fun fetch(method: String, extra: List<Pair<String, String>>): Reply {
        if (channel != null) {
            val common = listOf("v" to API_VERSION, "c" to CLIENT_NAME, "f" to "json")
            val r = channel.subsonic(method, common + extra)
            return Reply(r.body, r.httpStatus, r.contentType.lowercase())
        }
        return withContext(io) {                    // тело читается из сети, а зовут нас и с главного потока
            http.newCall(request(url(method, extra))).executeAsync().use { response ->
                Reply(
                    body = response.body.bytes(),
                    status = response.code,
                    contentType = response.header("Content-Type").orEmpty().lowercase(),
                )
            }
        }
    }

    private suspend fun call(method: String, extra: List<Pair<String, String>> = emptyList()): JsonObject {
        val origin = baseUrl
        val r = fetch(method, extra)
        if (r.status !in 200..299) throw SubsonicException.Http(r.status)
        val body = parseResponse(r.body) ?: throw SubsonicException.Decoding()
        if (body.str("status") == "failed") {
            val err = body.obj("error")
            if (channel == null && err?.str("poisqSecure") == "required") {
                gate.record(origin, username, refused = true)
                throw SubsonicException.SecureRequired()
            }
            throw SubsonicException.Server(err?.int("code") ?: 0, err?.str("message").orEmpty())
        }
        return body
    }

    // Возможности сервера

    suspend fun detectCapabilities(): Capabilities = coroutineScope {
        val ping = runCatching { call("ping") }.getOrNull() ?: return@coroutineScope Capabilities.Baseline
        // Подкасты и радио есть не у каждого сервера: раздел показываем, только если запрос проходит.
        val pod = async { runCatching { podcasts(includeEpisodes = false) }.isSuccess }
        val radio = async { runCatching { radioStations() }.isSuccess }
        var caps = Capabilities(
            isOpenSubsonic = ping.bool("openSubsonic") ?: false,
            hasPodcasts = pod.await(),
            hasRadio = radio.await(),
        )
        if (!caps.isOpenSubsonic) return@coroutineScope caps
        val list = runCatching { call("getOpenSubsonicExtensions") }.getOrNull()?.arr("openSubsonicExtensions")
            ?: return@coroutineScope caps
        val poisq = list.filterIsInstance<JsonObject>().firstOrNull { it.str("name") == "poisq" }
        val versions = poisq?.arr("versions")?.mapNotNull { (it as? JsonPrimitive)?.intOrNull }
        if (!versions.isNullOrEmpty()) {
            // Эндпоинты трансляции есть только у poisq.
            caps = caps.copy(poisqVersion = versions.max(), hasCast = runCatching { castZones() }.isSuccess)
        }
        caps
    }

    /**
     * Спрашивает сервер до отправки токена и пароля, принимает ли он обычный вход. Имя отправляется,
     * только если сервер ответил, что это зависит от аккаунта. Итог запоминается в [PlainAccessGate].
     * Без имени (форма входа ещё не заполнена) узнаём только общий режим сервера и ничего не запоминаем.
     */
    suspend fun plainSignInPolicy(): PlainSignInPolicy {
        if (channel != null) return PlainSignInPolicy.Unknown
        val origin = baseUrl
        var hint = secureHint(origin, named = false)
        if (hint == "accounts") hint = if (username.isEmpty()) null else secureHint(origin, named = true)
        hint ?: return PlainSignInPolicy.Unknown
        val required = hint == "required"
        if (username.isNotEmpty()) gate.record(origin, username, refused = required)
        return if (required) PlainSignInPolicy.SecureRequired else PlainSignInPolicy.Allowed
    }

    /** Признак `poisqSecure` из ответа; пустая строка — сервер ответил без него, null — ответил не Subsonic. */
    private suspend fun secureHint(origin: HttpUrl, named: Boolean): String? {
        val url = origin.newBuilder().addPathSegments("rest/ping").apply {
            addCommon()
            if (named) addQueryParameter("u", username)
        }.build()
        return withContext(io) {
            http.newCall(request(url)).executeAsync().use { response ->
                if (response.code != 200) return@withContext null
                val body = parseResponse(response.body.bytes()) ?: return@withContext null
                body.obj("error")?.str("poisqSecure").orEmpty()
            }
        }
    }

    suspend fun ping() { call("ping") }

    // Трансляция poisq

    /** Колонка Music Assistant, разрешённая в poisq Studio. [volume] 0…100, -1 — колонка не сообщает. */
    data class CastZone(val id: String, val name: String, val state: String = "idle", val volume: Int = -1)

    /** Состояние колонки. [index] — номер песни в очереди колонки (-1 — нет), [position] — секунды внутри песни. */
    data class CastStatus(val state: String, val index: Int, val position: Double, val volume: Int)

    suspend fun castZones(): List<CastZone> =
        call("poisqCastZones").arr("castZones").orEmpty().filterIsInstance<JsonObject>().mapNotNull { z ->
            val id = z.str("id") ?: return@mapNotNull null
            CastZone(id, z.str("name") ?: id, z.str("state") ?: "idle", z.int("volume") ?: -1)
        }

    /** Заменить очередь колонки песнями и играть первую с [offset] секунд. */
    suspend fun castPlay(zone: String, ids: List<String>, offset: Int = 0) {
        call("poisqCastPlay", listOf("zone" to zone, "offset" to offset.toString()) + ids.map { "id" to it })
    }

    /** Пульт: play, pause, stop, clear, next, previous, seek (position), volume (0…100), add (ids), remove (position — индекс). */
    suspend fun castControl(zone: String, action: String, position: Int? = null, volume: Int? = null, ids: List<String> = emptyList()) {
        val q = mutableListOf("zone" to zone, "action" to action)
        if (position != null) q += "position" to position.toString()
        if (volume != null) q += "volume" to volume.toString()
        q += ids.map { "id" to it }
        call("poisqCastControl", q)
    }

    suspend fun castStatus(zone: String): CastStatus {
        val s = call("poisqCastStatus", listOf("zone" to zone)).obj("castStatus") ?: throw SubsonicException.Decoding()
        return CastStatus(s.str("state") ?: "idle", s.int("index") ?: -1, s.double("position") ?: 0.0, s.int("volume") ?: -1)
    }

    // Медиатека

    /** Медиатеки, доступные пользователю. Если параметр musicFolderId не передавать, сервер использует все. */
    suspend fun musicFolders(): List<MusicFolder> =
        call("getMusicFolders").obj("musicFolders")?.arr("musicFolder").orEmpty().filterIsInstance<JsonObject>().mapNotNull { d ->
            val id = d.str("id") ?: return@mapNotNull null
            MusicFolder(id, d.str("name") ?: id)
        }

    /** Похожие на трек песни (Navidrome 0.60+: Last.fm, Deezer, ListenBrainz или плагин). На старых серверах пусто. */
    suspend fun similarSongs(id: String, count: Int = 30): List<Song> =
        decode(Song.serializer(), call("getSimilarSongs2", listOf("id" to id, "count" to count.toString())).obj("similarSongs2")?.get("song"))

    suspend fun randomSongs(count: Int = 50, genre: String? = null, musicFolderId: String? = null): List<Song> {
        val q = mutableListOf("size" to count.toString())
        if (genre != null) q += "genre" to genre
        if (musicFolderId != null) q += "musicFolderId" to musicFolderId
        return decode(Song.serializer(), call("getRandomSongs", q).obj("randomSongs")?.get("song"))
    }

    /** type: recent, newest, frequent, random, starred, alphabeticalByName… */
    suspend fun albumList(type: String, size: Int = 20, offset: Int = 0, musicFolderId: String? = null): List<Album> {
        val q = mutableListOf("type" to type, "size" to size.toString(), "offset" to offset.toString())
        if (musicFolderId != null) q += "musicFolderId" to musicFolderId
        return decode(Album.serializer(), call("getAlbumList2", q).obj("albumList2")?.get("album"))
    }

    /** Альбом и его треки. */
    suspend fun album(id: String): Pair<Album, List<Song>> {
        val a = call("getAlbum", listOf("id" to id)).obj("album") ?: throw SubsonicException.Decoding()
        return decodeOne(Album.serializer(), a) to decode(Song.serializer(), a["song"])
    }

    // Прослушивание и очередь на сервере

    /**
     * Отчёт о прослушивании. `submission == false` — «сейчас играет» (не считается прослушиванием),
     * `true` — песня засчитана; [time] — когда трек начался (важно для отложенной отправки).
     */
    suspend fun scrobble(songId: String, time: Instant? = null, submission: Boolean) {
        val q = mutableListOf("id" to songId, "submission" to submission.toString())
        if (time != null) q += "time" to time.toEpochMilli().toString()
        call("scrobble", q)
    }

    /** Сохраняет очередь на сервере, чтобы продолжить с другого устройства. */
    suspend fun savePlayQueue(ids: List<String>, current: String?, positionMs: Long) {
        val q = ids.map { "id" to it }.toMutableList()
        if (current != null) q += "current" to current
        q += "position" to positionMs.toString()
        call("savePlayQueue", q)
    }

    data class ServerPlayQueue(
        val songs: List<Song>,
        val current: String?,
        val positionMs: Long,
        val changed: Instant?,
        val changedBy: String?,
    )

    /** Очередь, сохранённая на сервере (null — пусто или сервер не поддерживает). */
    suspend fun playQueue(): ServerPlayQueue? {
        val q = call("getPlayQueue").obj("playQueue") ?: return null
        val songs = decode(Song.serializer(), q["entry"])
        if (songs.isEmpty()) return null
        return ServerPlayQueue(
            songs = songs,
            current = q.str("current"),
            positionMs = (q["position"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: 0,
            changed = q.str("changed")?.let(::parseDate),
            changedBy = q.str("changedBy"),
        )
    }

    // Избранное, оценки и тексты

    /** Публичная ссылка на песню (`createShare`). Бросает ошибку, если на сервере шары выключены. */
    suspend fun createShare(songId: String): String {
        val share = call("createShare", listOf("id" to songId)).obj("shares")?.arr("share")?.firstOrNull() as? JsonObject
        return share?.str("url") ?: throw SubsonicException.Decoding()
    }

    /** Оценка 1–5; 0 снимает оценку. */
    suspend fun setRating(rating: Int, songId: String) {
        call("setRating", listOf("id" to songId, "rating" to rating.coerceIn(0, 5).toString()))
    }

    suspend fun setStarred(starred: Boolean, songId: String) {
        call(if (starred) "star" else "unstar", listOf("id" to songId))
    }

    /** Текст трека. Сначала OpenSubsonic (getLyricsBySongId: умеет тайминги), затем классический getLyrics. */
    suspend fun lyrics(song: Song): Lyrics? {
        val list = runCatching { call("getLyricsBySongId", listOf("id" to song.id)) }.getOrNull()
            ?.obj("lyricsList")?.arr("structuredLyrics")?.filterIsInstance<JsonObject>()
        if (!list.isNullOrEmpty()) {
            val best = list.firstOrNull { it.bool("synced") == true } ?: list[0]
            val offset = best.int("offset") ?: 0
            val lines = best.arr("line").orEmpty().filterIsInstance<JsonObject>().mapIndexedNotNull { i, l ->
                val text = l.str("value") ?: return@mapIndexedNotNull null
                Lyrics.Line(i, l.int("start")?.plus(offset), text)
            }
            if (lines.isNotEmpty()) return Lyrics(lines)
        }
        val artist = song.artist ?: return null
        val text = runCatching { call("getLyrics", listOf("artist" to artist, "title" to song.title)) }.getOrNull()
            ?.obj("lyrics")?.str("value")
        if (text.isNullOrBlank()) return null
        return Lyrics(text.split("\n").mapIndexed { i, line -> Lyrics.Line(i, null, line) })
    }

    suspend fun search(query: String, limit: Int = 20, musicFolderId: String? = null): SearchResults {
        val q = mutableListOf("query" to query, "songCount" to limit.toString(), "albumCount" to limit.toString(), "artistCount" to "8")
        if (musicFolderId != null) q += "musicFolderId" to musicFolderId
        return results(call("search3", q).obj("searchResult3"))
    }

    /** Все исполнители, по алфавиту. */
    suspend fun artists(musicFolderId: String? = null): List<Artist> {
        val q = listOfNotNull(musicFolderId?.let { "musicFolderId" to it })
        val indexes = call("getArtists", q).obj("artists")?.arr("index").orEmpty().filterIsInstance<JsonObject>()
        return indexes.flatMap { decode(Artist.serializer(), it["artist"]) }.sortedWith(compareBy(String.CASE_INSENSITIVE_ORDER) { it.name })
    }

    /** Все песни порциями. Пустой запрос search3 возвращает всю медиатеку (Navidrome и совместимые серверы). */
    suspend fun allSongs(offset: Int, count: Int = 100, musicFolderId: String? = null): List<Song> {
        val q = mutableListOf(
            "query" to "", "songCount" to count.toString(), "songOffset" to offset.toString(),
            "albumCount" to "0", "artistCount" to "0",
        )
        if (musicFolderId != null) q += "musicFolderId" to musicFolderId
        return decode(Song.serializer(), call("search3", q).obj("searchResult3")?.get("song"))
    }

    /** Избранное: песни, альбомы, исполнители. */
    suspend fun starred(musicFolderId: String? = null): SearchResults =
        results(call("getStarred2", listOfNotNull(musicFolderId?.let { "musicFolderId" to it })).obj("starred2"))

    suspend fun playlists(): List<Playlist> = decode(Playlist.serializer(), call("getPlaylists").obj("playlists")?.get("playlist"))

    suspend fun playlist(id: String): Pair<Playlist, List<Song>> {
        val p = call("getPlaylist", listOf("id" to id)).obj("playlist") ?: throw SubsonicException.Decoding()
        return decodeOne(Playlist.serializer(), p) to decode(Song.serializer(), p["entry"])
    }

    /** Популярные песни артиста (по данным сервера). Пустой список, если источника нет. */
    suspend fun topSongs(artist: String, count: Int = 10): List<Song> =
        decode(Song.serializer(), call("getTopSongs", listOf("artist" to artist, "count" to count.toString())).obj("topSongs")?.get("song"))

    /** Биография и похожие артисты. Ошибки не пробрасываем: это необязательная часть страницы. */
    suspend fun artistInfo(id: String, similarCount: Int = 12): ArtistInfo {
        val info = runCatching { call("getArtistInfo2", listOf("id" to id, "count" to similarCount.toString())) }.getOrNull()
            ?.obj("artistInfo2") ?: return ArtistInfo()
        val similar = runCatching { decode(Artist.serializer(), info["similarArtist"]) }.getOrDefault(emptyList())
        return ArtistInfo(info.str("biography")?.let(::plainText), similar)
    }

    // Изменение плейлистов

    /** Создаёт плейлист и возвращает его id (если сервер его отдал). */
    suspend fun createPlaylist(name: String, songIds: List<String> = emptyList()): String? =
        call("createPlaylist", listOf("name" to name) + songIds.map { "songId" to it }).obj("playlist")?.str("id")

    suspend fun addToPlaylist(id: String, songIds: List<String>) {
        call("updatePlaylist", listOf("playlistId" to id) + songIds.map { "songIdToAdd" to it })
    }

    /** Удаляет песни по позициям в плейлисте (индексы с нуля). */
    suspend fun removeFromPlaylist(id: String, indexes: List<Int>) {
        call("updatePlaylist", listOf("playlistId" to id) + indexes.map { "songIndexToRemove" to it.toString() })
    }

    suspend fun renamePlaylist(id: String, name: String) {
        call("updatePlaylist", listOf("playlistId" to id, "name" to name))
    }

    /** Полная замена состава (так сохраняется новый порядок): `createPlaylist` с существующим id перезаписывает песни. */
    suspend fun replacePlaylistSongs(id: String, songIds: List<String>) {
        call("createPlaylist", listOf("playlistId" to id) + songIds.map { "songId" to it })
    }

    suspend fun deletePlaylist(id: String) { call("deletePlaylist", listOf("id" to id)) }

    /** Исполнитель и его альбомы. */
    suspend fun artist(id: String): Pair<Artist, List<Album>> {
        val a = call("getArtist", listOf("id" to id)).obj("artist") ?: throw SubsonicException.Decoding()
        return decodeOne(Artist.serializer(), a) to decode(Album.serializer(), a["album"])
    }

    // Подкасты

    /** Каналы подкастов (с выпусками или без). Бросает ошибку, если сервер не поддерживает подкасты. */
    suspend fun podcasts(includeEpisodes: Boolean = true): List<PodcastChannel> =
        decode(PodcastChannel.serializer(), call("getPodcasts", listOf("includeEpisodes" to includeEpisodes.toString())).obj("podcasts")?.get("channel"))

    suspend fun newestPodcasts(count: Int = 30): List<PodcastEpisode> =
        decode(PodcastEpisode.serializer(), call("getNewestPodcasts", listOf("count" to count.toString())).obj("newestPodcasts")?.get("episode"))

    /** Выпуски одного канала (`getPodcasts` с id канала). */
    suspend fun podcastEpisodes(channelId: String): List<PodcastEpisode> {
        val body = call("getPodcasts", listOf("id" to channelId, "includeEpisodes" to "true"))
        return decode(PodcastChannel.serializer(), body.obj("podcasts")?.get("channel")).firstOrNull()?.episodes.orEmpty()
    }

    suspend fun refreshPodcasts() { call("refreshPodcasts") }
    suspend fun createPodcastChannel(url: String) { call("createPodcastChannel", listOf("url" to url)) }
    suspend fun deletePodcastChannel(id: String) { call("deletePodcastChannel", listOf("id" to id)) }

    /** Просит сервер скачать выпуск. */
    suspend fun downloadPodcastEpisode(id: String) { call("downloadPodcastEpisode", listOf("id" to id)) }
    suspend fun deletePodcastEpisode(id: String) { call("deletePodcastEpisode", listOf("id" to id)) }

    // Интернет-радио

    suspend fun radioStations(): List<RadioStation> =
        decode(RadioStation.serializer(), call("getInternetRadioStations").obj("internetRadioStations")?.get("internetRadioStation"))

    suspend fun createRadioStation(name: String, streamUrl: String, homePageUrl: String?) {
        call("createInternetRadioStation", radioQuery(name, streamUrl, homePageUrl))
    }

    suspend fun updateRadioStation(id: String, name: String, streamUrl: String, homePageUrl: String?) {
        call("updateInternetRadioStation", listOf("id" to id) + radioQuery(name, streamUrl, homePageUrl))
    }

    suspend fun deleteRadioStation(id: String) { call("deleteInternetRadioStation", listOf("id" to id)) }

    // Чтение аудио защищённого профиля

    override val secureOrigin: HttpUrl get() = baseUrl

    override suspend fun mediaTicket(url: String): SecureDownloadTicket {
        val (channel, id) = secureTrack(url)
        return channel.downloadTicket(id)
    }

    override suspend fun mediaChunk(url: String, offset: Long, length: Int): SecureMediaChunk {
        val (channel, id) = secureTrack(url)
        val r = channel.media("stream", listOf("id" to id), offset, length)
        return when (r.httpStatus) {
            200, 206 -> SecureMediaChunk(r.body, r.total, pastEnd = false)
            416 -> SecureMediaChunk(ByteArray(0), r.total, pastEnd = true)
            else -> throw SubsonicException.Http(r.httpStatus)
        }
    }

    /** Канал и id трека из синтетической ссылки [secureStreamScheme]. */
    private fun secureTrack(url: String): Pair<SecureChannel, String> {
        val channel = channel
        val id = url.takeIf { it.startsWith("$secureStreamScheme:") }?.substringAfter('?', "")?.split('&')
            ?.firstOrNull { it.startsWith("id=") }?.let { percentDecoded(it.removePrefix("id=")) }
        if (channel == null || id == null) throw SubsonicException.SecureChannelOnly()
        return channel to id
    }

    private fun results(r: JsonObject?) = SearchResults(
        songs = decode(Song.serializer(), r?.get("song")),
        albums = decode(Album.serializer(), r?.get("album")),
        artists = decode(Artist.serializer(), r?.get("artist")),
    )

    companion object {
        /**
         * Схема синтетической ссылки на трек защищённого профиля: в ней только id и расширение, без учётных данных.
         * Плеер передаёт её движку, а тот читает байты через канал ([SecureMediaFetching]).
         */
        const val secureStreamScheme = "poisq-secure"

        /** `+` остаётся плюсом, как в Swift; неверная %-последовательность — null. */
        private fun percentDecoded(text: String): String? = try {
            URLDecoder.decode(text.replace("+", "%2B"), "UTF-8")
        } catch (_: IllegalArgumentException) {
            null
        }

        private const val API_VERSION = "1.16.1"
        private const val CLIENT_NAME = "poisq"
        private const val SALT_ALPHABET = "abcdefghijklmnopqrstuvwxyz0123456789"

        internal val json = Json { ignoreUnknownKeys = true; explicitNulls = false; isLenient = true }

        private fun HttpUrl.Builder.addCommon() {
            addQueryParameter("v", API_VERSION)
            addQueryParameter("c", CLIENT_NAME)
            addQueryParameter("f", "json")
        }

        private fun md5Hex(text: String): String =
            MessageDigest.getInstance("MD5").digest(text.toByteArray()).joinToString("") { "%02x".format(it) }

        /** Тело `subsonic-response` или null, если ответ — не JSON Subsonic. */
        private fun parseResponse(bytes: ByteArray): JsonObject? =
            runCatching { json.parseToJsonElement(bytes.decodeToString()) }.getOrNull()
                ?.let { it as? JsonObject }?.obj("subsonic-response")

        fun parseDate(text: String): Instant? = runCatching { OffsetDateTime.parse(text).toInstant() }.getOrNull()

        /** Убирает HTML-ссылки и теги из биографии (Last.fm добавляет «Read more on…»). */
        internal fun plainText(html: String): String? {
            var s = html.replace(Regex("<br\\s*/?>"), "\n")
            s = s.replace(Regex("<a [^>]*>.*?</a>"), "")
            s = s.replace(Regex("<[^>]+>"), "")
            for ((k, v) in ENTITIES) s = s.replace(k, v)
            return s.trim().ifEmpty { null }
        }

        private val ENTITIES = listOf("&amp;" to "&", "&quot;" to "\"", "&#39;" to "'", "&lt;" to "<", "&gt;" to ">", "&nbsp;" to " ")

        private fun radioQuery(name: String, streamUrl: String, home: String?): List<Pair<String, String>> =
            listOf("name" to name, "streamUrl" to streamUrl) + listOfNotNull(home?.takeIf { it.isNotEmpty() }?.let { "homepageUrl" to it })

        private fun <T> decode(serializer: KSerializer<T>, element: JsonElement?): List<T> {
            if (element == null || element is JsonNull) return emptyList()
            return try {
                json.decodeFromJsonElement(ListSerializer(serializer), element)
            } catch (_: IllegalArgumentException) {
                throw SubsonicException.Decoding()
            }
        }

        private fun <T> decodeOne(serializer: KSerializer<T>, element: JsonElement): T = try {
            json.decodeFromJsonElement(serializer, element)
        } catch (_: IllegalArgumentException) {
            throw SubsonicException.Decoding()
        }
    }
}

// Навигация по JSON ответа Subsonic: сервер присылает объект, где поле может отсутствовать или иметь другой тип.

internal fun JsonObject.obj(key: String): JsonObject? = this[key] as? JsonObject
internal fun JsonObject.arr(key: String): JsonArray? = this[key] as? JsonArray
private fun JsonObject.prim(key: String): JsonPrimitive? = this[key] as? JsonPrimitive

/** Строка или число как строка: старые серверы отдают id числами. */
internal fun JsonObject.str(key: String): String? = prim(key)?.takeUnless { it is JsonNull }?.contentOrNull
internal fun JsonObject.int(key: String): Int? = prim(key)?.takeUnless { it.isString }?.intOrNull
internal fun JsonObject.double(key: String): Double? = prim(key)?.takeUnless { it.isString }?.doubleOrNull
internal fun JsonObject.bool(key: String): Boolean? = prim(key)?.takeUnless { it.isString }?.booleanOrNull
