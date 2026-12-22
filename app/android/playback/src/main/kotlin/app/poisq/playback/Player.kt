package app.poisq.playback

import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import app.poisq.core.Song
import app.poisq.core.StreamQuality
import app.poisq.core.SubsonicClient
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import java.time.Instant
import kotlin.math.max
import kotlin.math.min
import kotlin.time.Duration.Companion.seconds

enum class PlayerState { Idle, Loading, Active }

@Serializable
enum class RepeatMode { Off, All, One }

/** Откуда играет трек: стрим с сервера, кеш (докачано при прослушивании) или загрузка на устройство. */
enum class TrackSource { Streaming, Cached, Downloaded }

/** Состояние плеера для сохранения: что играет, откуда и с какого места. */
@Serializable
data class PlayerSnapshot(
    /** songs[0] — играющий трек. */
    val songs: List<Song>,
    /** Секунды. */
    val position: Double,
    val shuffleOn: Boolean,
    val repeatMode: RepeatMode,
    val endless: Boolean,
    /** Миллисекунды с начала эпохи. */
    val savedAt: Long = System.currentTimeMillis(),
    /** Локальные изменения избранного перекрывают устаревшее поле `starred` в сохранённых Song. */
    val favoriteOverrides: Map<String, Boolean>? = null,
)

/**
 * Очередь, shuffle и повтор поверх любого PlaybackEngine. Работает только со стандартным Subsonic.
 * Используется только с главного потока; наблюдаемые поля — состояние Compose.
 */
class Player(
    private val client: SubsonicClient,
    private var engine: PlaybackEngine,
    private val defaults: SharedPreferences,
    private val scope: CoroutineScope,
) {
    var state by mutableStateOf(PlayerState.Idle)
        private set
    var current by mutableStateOf<Song?>(null)
        private set
    var isPlaying by mutableStateOf(false)
        private set

    /** queue[0] — играющий трек, дальше — очередь. */
    var queue by mutableStateOf<List<Song>>(emptyList())
        private set
    var shuffleOn by mutableStateOf(false)
        private set
    var repeatMode by mutableStateOf(RepeatMode.Off)
        private set

    /** Идентификаторы избранных треков, с которыми мы работали в этой сессии. */
    var favoriteIds by mutableStateOf<Set<String>>(emptySet())
        private set
    private var favoriteOverrides by mutableStateOf<Map<String, Boolean>>(emptyMap())

    /** Качество стрима. Смена перестраивает очередь: текущий трек доиграет как есть, следующие пойдут в новом качестве. */
    var streamQuality: StreamQuality = StreamQuality.Original
        set(value) {
            if (field == value) return
            field = value
            if (state != PlayerState.Active) return
            if (endless) scope.launch { rebuildUpcoming() } else replaceUpcoming(upcoming)
        }

    /** Ограничение shuffle одной медиатекой; null — все. */
    var libraryId: String? = null
        set(value) {
            if (field == value) return
            field = value
            if (endless && state == PlayerState.Active) scope.launch { rebuildUpcoming() }
        }

    /** Локальный файл трека, если он загружен на устройство. Тогда играем его, а не стрим. */
    var localUrlProvider: ((Song) -> String?)? = null

    /** Файл из кеша прослушивания, если трек уже докачан. */
    var cachedUrlProvider: ((Song) -> String?)? = null

    /** Вызывается при смене трека: текущий и ближайшие — их приложение может подкачать в кеш. */
    var onTrackChange: ((current: Song, upcoming: List<Song>) -> Unit)? = null

    /** Трек начал играть: отправить серверу «сейчас играет». */
    var onNowPlaying: ((Song) -> Unit)? = null

    /** Трек прослушан достаточно (половина или 4 минуты): засчитать прослушивание. Второй параметр — когда трек начался. */
    var onListened: ((Song, Instant) -> Unit)? = null

    /** Что-то изменилось в очереди, треке или паузе: пора сохранить сессию. */
    var onSessionChange: (() -> Unit)? = null

    /** Песни для режима «только загруженные»: null — обычный режим (случайные треки берём у сервера). */
    var offlineSongsProvider: (() -> List<Song>?)? = null

    /** Звук играет на колонке (трансляция poisq): локальные и кешированные файлы не используются, нужны ссылки сервера. */
    var isCasting by mutableStateOf(false)
        private set

    /** Прямые ссылки на поток для радио (id песни → URL). Радио играет не через `stream` сервера. */
    private val streamOverrides = mutableMapOf<String, String>()

    /** Подкасты и другая речь: у них своя скорость, они не засчитываются как прослушивание музыки и за ними не идёт автоподборка. */
    var spokenIds by mutableStateOf<Set<String>>(emptySet())
        private set
    val isRadio: Boolean get() = current?.id?.startsWith(RADIO_PREFIX) == true

    /** Помечает песни как речь (подкасты): после перезапуска приложения скорость возвращается. */
    fun markSpoken(ids: List<String>) { spokenIds = spokenIds + ids }
    val isSpoken: Boolean get() = current?.let { it.id in spokenIds } == true

    /** Название текущего эфира из ICY-метаданных потока. */
    var streamTitle by mutableStateOf<String?>(null)
        private set

    private var _speechRate by mutableStateOf(defaults.getFloat("speechRate", 0f).let { if (it == 0f) 1f else it })

    /** Скорость речи 0.75–2×. Применяется только к подкастам, музыка идёт как обычно. */
    var speechRate: Float
        get() = _speechRate
        set(value) {
            _speechRate = value
            defaults.edit { putFloat("speechRate", value) }
            applyRate()
        }

    private fun applyRate() = engine.setRate(if (isSpoken) speechRate else 1f)

    /** Эквалайзер приложения: подбирает пресет по жанру каждого нового трека. */
    var equalizer: Equalizer? = null
    private val urlToSong = mutableMapOf<String, Song>()

    /** Ссылка, под которой трек стоит в очереди движка (нужна, чтобы убрать его, даже если качество с тех пор сменилось). */
    private val queuedUrl = mutableMapOf<String, String>()
    private val enqueuedIds = mutableSetOf<String>()
    private var history by mutableStateOf<List<Song>>(emptyList())

    /** Исходный порядок списка (альбом, плейлист) — к нему возвращаемся при выключении shuffle. */
    private var original: List<Song> = emptyList()

    /** Бесконечный shuffle по всей медиатеке (кнопка Play на главной). */
    private var endless = false

    private var _autoplay by mutableStateOf(defaults.getBoolean("autoplay", false))

    /** «Продолжать автоматически»: когда очередь кончается, дальше идут похожие треки. */
    var autoplay: Boolean
        get() = _autoplay
        set(value) {
            _autoplay = value
            defaults.edit { putBoolean("autoplay", value) }
            if (!value) dropAuto() else if (state == PlayerState.Active) scope.launch { refillMix() }
        }

    /** Треки, которые добавили мы, а не пользователь — в очереди они идут отдельным блоком. */
    var autoIds by mutableStateOf<Set<String>>(emptySet())
        private set
    val autoUpcoming: List<Song> get() = upcoming.filter { it.id in autoIds }
    val manualUpcoming: List<Song> get() = upcoming.filter { it.id !in autoIds }
    private var refilling = false
    private var suppressIdle = false
    private var playingUrl by mutableStateOf<String?>(null)

    /** Докуда загружены треки, которые движок читает потоком (ключ — ссылка трека в очереди). */
    private var streamBuffer by mutableStateOf<Map<String, Double>>(emptyMap())

    /** Не null — очередь восстановлена после перезапуска, движок ещё не запущен; значение — позиция в секундах. */
    private var restoredPosition by mutableStateOf<Double?>(null)
    private var listenTask: Job? = null

    /** Мост к системе: экран блокировки, шторка, гарнитура. Ставит приложение. */
    var bridge: NowPlayingBridge? = null

    init { wire(engine) }

    /** Старый движок больше не управляет плеером: его запоздалая ошибка иначе переключала бы песни на новом. */
    private fun unwire(engine: PlaybackEngine) {
        engine.onTrackStarted = null
        engine.onStateChanged = null
        engine.onError = null
        engine.setMetadataHandler(null)
        engine.setBufferHandler(null)
    }

    /** Спрашивает, можно ли сейчас запускать музыку на колонке. Вернул true — действие отложено: владелец выполнит его после подтверждения. */
    var holdCastStart: ((() -> Unit) -> Boolean)? = null

    /** Колонка не начала играть или листала песни: музыка остановлена на месте. */
    var onCastFailed: (() -> Unit)? = null

    private fun held(action: () -> Unit): Boolean = isCasting && holdCastStart?.invoke(action) == true

    private fun wire(engine: PlaybackEngine) {
        engine.onTrackStarted = ::trackStarted
        engine.onStateChanged = ::engineStateChanged
        engine.onError = { playbackFailed() }
        engine.setMetadataHandler { streamTitle = it }
        engine.setBufferHandler { url, fraction ->
            if (url in urlToSong) streamBuffer = streamBuffer + (url to fraction)
        }
    }

    /** Меняет движок (телефон ↔ колонка). Очередь и место сохраняются, воспроизведение остаётся на паузе. */
    fun useEngine(new: PlaybackEngine, casting: Boolean) {
        val saved = snapshot()
        val savedHistory = history
        val savedOriginal = original
        val savedAutoIds = autoIds
        val savedSpokenIds = spokenIds
        val savedContinuation = continuation
        unwire(engine)
        stop()
        engine = new
        isCasting = casting
        wire(new)
        saved?.let(::restore)
        history = savedHistory
        original = savedOriginal
        autoIds = savedAutoIds
        spokenIds = savedSpokenIds
        continuation = savedContinuation
        bridge?.update()
    }

    val isActive: Boolean get() = state == PlayerState.Active

    /** Трек очереди по ссылке, которую получил движок. */
    fun song(url: String): Song? = urlToSong[url]

    /** Докуда движок загрузил трек из очереди при чтении потоком; null — трек не читается потоком или ещё не начал. */
    fun streamBuffered(song: Song): Double? = queuedUrl[song.id]?.let { streamBuffer[it] }
    val isLoading: Boolean get() = state == PlayerState.Loading
    val progress: Double get() = restoredPosition ?: engine.progress
    val duration: Double get() = if (engine.duration > 0) engine.duration else (current?.duration ?: 0).toDouble()
    val hasNext: Boolean get() = queue.size > 1

    /** Треки после текущего. */
    val upcoming: List<Song> get() = queue.drop(1)

    /** Для играющего трека — откуда он играет на самом деле; для остальных — где он доступен. */
    fun source(song: Song): TrackSource {
        val url = playingUrl
        if (song == current && url != null) {
            if (!url.isFileUrl) return TrackSource.Streaming
            return if (localUrlProvider?.invoke(song) == url) TrackSource.Downloaded else TrackSource.Cached
        }
        if (localUrlProvider?.invoke(song) != null) return TrackSource.Downloaded
        return if (cachedUrlProvider?.invoke(song) != null) TrackSource.Cached else TrackSource.Streaming
    }

    // ReplayGain

    enum class ReplayGainMode { Off, Track, Album }

    /** Выравнивание громкости треков по данным сервера. Без данных — без изменений. */
    var replayGainMode: ReplayGainMode = ReplayGainMode.Off
        set(value) { field = value; applyReplayGain() }

    private fun applyReplayGain() {
        val db = if (replayGainMode == ReplayGainMode.Off) null
        else current?.replayGain?.gainDb(album = replayGainMode == ReplayGainMode.Album)
        engine.setReplayGain(db?.toFloat() ?: 0f)
    }

    fun isFavorite(song: Song): Boolean =
        favoriteOverrides[song.id] ?: (song.id in favoriteIds || song.starred != null)

    /** Сверяет локальное состояние со свежим списком сервера, не затирая ещё не отражённые в Song действия пользователя. */
    fun synchronizeFavorites(songs: List<Song>) { favoriteIds = favoriteIds + songs.map { it.id } }

    /** Оценки, выставленные в этой сессии (поверх того, что пришло с сервером). */
    var ratingOverrides by mutableStateOf<Map<String, Int>>(emptyMap())
        private set

    fun rating(song: Song): Int = ratingOverrides[song.id] ?: song.userRating ?: 0

    suspend fun setRating(rating: Int, song: Song) {
        val old = rating(song)
        ratingOverrides = ratingOverrides + (song.id to rating)               // сразу, не дожидаясь сети
        attempt { client.setRating(rating, song.id) } ?: run { ratingOverrides = ratingOverrides + (song.id to old) }
    }

    // Запуск

    /** Кнопка Play на главной: shuffle по всей медиатеке, бесконечный. */
    suspend fun shuffleLibrary() {
        if (state != PlayerState.Idle) return
        if (held { scope.launch { shuffleLibrary() } }) return
        state = PlayerState.Loading
        endless = true
        shuffleOn = true
        original = emptyList()
        val songs = attempt { randomSongs(BATCH_SIZE) }
        if (songs.isNullOrEmpty()) { state = PlayerState.Idle; return }
        history = emptyList()
        rebuild(songs)
    }

    /**
     * Откуда брать продолжение, когда очередь подходит к концу (например, список песен на главной).
     * Вернул пусто — источник кончился: идёт автоподборка (если включена) или случайные песни, музыка не останавливается.
     */
    var continuation: (suspend () -> List<Song>)? = null
    private var continuing = false

    /** Играет список и подхватывает продолжение из [continuation]. */
    fun play(songs: List<Song>, startAt: Int = 0, continuation: suspend () -> List<Song>) {
        if (held { play(songs, startAt, continuation) }) return
        play(songs, startAt)
        this.continuation = continuation
    }

    private suspend fun refillContinuation() {
        val provider = continuation ?: return
        if (continuing) return
        continuing = true
        try {
            var more = provider()
            // Пока ждали ответ, запустили другой список: это продолжение уже не к нему.
            if (continuation !== provider) return
            val taken = queue.mapTo(HashSet()) { it.id }
            more = more.filter { it.id !in taken }
            if (more.isEmpty()) {
                if (autoplay) { continuation = null; refillMix(); return }    // источник кончился — дальше похожие
                val random: suspend () -> List<Song> = { attempt { randomSongs(40) }.orEmpty() }
                continuation = random                                         // или случайные: играем дальше
                more = random().filter { it.id !in taken }
                if (continuation !== random) return
            }
            for (s in more) append(s)
            onSessionChange?.invoke()
        } finally {
            continuing = false
        }
    }

    /** Играет список с позиции [startAt]. [shuffled] — сразу вперемешку (исходный порядок сохраняется для выключения shuffle). */
    fun play(songs: List<Song>, startAt: Int = 0, shuffled: Boolean = false) {
        if (startAt !in songs.indices) return
        if (held { play(songs, startAt, shuffled) }) return
        continuation = null
        endless = false
        autoIds = emptySet()
        original = songs
        shuffleOn = shuffled
        state = PlayerState.Loading
        history = emptyList()
        val list = if (shuffled) listOf(songs[startAt]) + songs.filterIndexed { i, _ -> i != startAt }.shuffled()
        else songs.drop(startAt)
        // Текущий трек публикуется сразу: карточки интерфейса не исчезают на время подготовки аудиодвижка.
        rebuild(list, immediate = true)
    }

    // Подкасты и радио

    /** Играет выпуски подкаста. [position] — секунды, с которых продолжить первый выпуск. */
    fun playSpoken(songs: List<Song>, startAt: Int = 0, position: Double = 0.0) {
        if (held { playSpoken(songs, startAt, position) }) return
        spokenIds = spokenIds + songs.map { it.id }
        play(songs, startAt)
        if (position > 1) engine.seek(position)
    }

    /** Включает интернет-радио: поток без перемотки, без очереди и без автоподборки. */
    fun playRadio(id: String, name: String, streamUrl: String) {
        if (held { playRadio(id, name, streamUrl) }) return
        val song = Song(id = RADIO_PREFIX + id, title = name)
        streamOverrides[song.id] = streamUrl
        play(listOf(song))
        continuation = null
    }

    // Таймер сна

    /** Когда сработает таймер сна (null — не стоит). При «до конца трека» значение обновляется под текущий трек. */
    var sleepEndsAt by mutableStateOf<Instant?>(null)
        private set
    var sleepEndOfTrack by mutableStateOf(false)
        private set
    private var sleepTask: Job? = null

    /** Через сколько минут остановить музыку; null — выключить таймер. */
    fun setSleepTimer(minutes: Int?) {
        sleepEndOfTrack = false
        if (minutes == null) cancelSleep() else startSleep(minutes * 60.0)
    }

    /** Остановить, когда доиграет текущий трек (и каждый следующий, пока включено). */
    fun setSleepAtEndOfTrack() {
        sleepEndOfTrack = true
        scheduleSleepAfterTrack()
    }

    private fun scheduleSleepAfterTrack() = startSleep(max(duration - progress, 1.0))

    private fun startSleep(after: Double) {
        sleepTask?.cancel()
        engine.volume = 1f
        sleepEndsAt = Instant.now().plusMillis((after * 1000).toLong())
        sleepTask = scope.launch {
            val fade = min(8.0, after)
            delay(max(after - fade, 0.0).seconds)
            // Плавное затухание перед остановкой.
            val steps = 40
            for (i in 1..steps) {
                engine.volume = 1 - i.toFloat() / steps
                delay((fade / steps).seconds)
            }
            pause()
            engine.volume = 1f
            sleepEndsAt = null
            sleepEndOfTrack = false
        }
    }

    private fun cancelSleep() {
        sleepTask?.cancel()
        sleepTask = null
        sleepEndsAt = null
        engine.volume = 1f
    }

    // Управление

    fun resume() {
        if (held(::resume)) return
        if (restoredPosition != null) { startRestored(); return }
        // Колонка на паузе часто отвечает «не играет»: продолжаем с места, а не с начала песни.
        if (isCasting && engine.state == EngineState.Idle && progress > 1 && (duration <= 0 || progress < duration - 2)) {
            restoredPosition = progress
            startRestored()
            return
        }
        if (engine.state == EngineState.Idle && queue.isNotEmpty()) { rebuild(queue, immediate = true); return }
        engine.resume()
    }

    fun pause() = engine.pause()
    fun togglePlayPause() = if (isPlaying) engine.pause() else resume()

    fun seek(seconds: Double) {
        if (isRadio) return                                                    // эфир не перематывается
        if (restoredPosition != null) { restoredPosition = seconds; bridge?.update(); return }  // движок ещё не запущен: запоминаем место
        // Перемотка на колонке — это перезапуск песни: на паузе она включила бы музыку. Запоминаем место до «играть».
        if (isCasting && current != null && (engine.state == EngineState.Paused || engine.state == EngineState.Idle)) {
            restoredPosition = max(seconds, 0.0)
            return
        }
        if (held { seek(seconds) }) return
        // Перемотка в самый конец (или чуть за него из-за неточной длительности) заставляет движок закончить трек
        // и перейти к следующему из своей очереди. Не даём промотать ближе чем за секунду до конца.
        var target = max(seconds, 0.0)
        val length = engine.duration
        if (length > 2) target = min(target, length - 1)
        engine.seek(target)
        bridge?.update()
    }

    /**
     * Следующий трек. Очередь — наша, поэтому не просим движок «пропустить»: его внутренняя очередь может расходиться с нашей.
     * Пересобираем со следующего трека, а интерфейс переключается сразу, не дожидаясь загрузки.
     */
    fun next() {
        if (!hasNext) return
        if (held(::next)) return
        current?.let { history = history + it }
        rebuild(queue.drop(1), immediate = true)
    }

    /** Предыдущий трек (для соседней обложки в плеере). */
    val previousSong: Song? get() = history.lastOrNull()

    private fun popHistory(): Song? = history.lastOrNull()?.also { history = history.dropLast(1) }

    /** Всегда на предыдущий трек (свайп); если его нет — в начало текущего. */
    fun playPrevious() {
        if (held(::playPrevious)) return
        val now = current
        val prev = if (now != null && restoredPosition == null) popHistory() else null
        if (now == null || prev == null) { seek(0.0); return }
        rebuild(listOf(prev, now) + queue.drop(1), immediate = true)
    }

    /** Больше трёх секунд от начала — в начало трека, иначе предыдущий трек. */
    fun previous() {
        if (current == null) return
        if (restoredPosition != null) { restoredPosition = 0.0; bridge?.update(); return }
        if (held(::previous)) return
        if (progress <= 3) playPrevious() else seek(0.0)
    }

    /** Перейти к треку очереди ([index] — позиция в `upcoming`). */
    fun jump(toUpcoming: Int) {
        val target = toUpcoming + 1
        val now = current ?: return
        if (toUpcoming < 0 || target !in queue.indices) return
        if (held { jump(toUpcoming) }) return
        history = history + now + queue.subList(1, target)
        rebuild(queue.drop(target), immediate = true)
    }

    // Правка очереди

    /** «Играть следом»: трек встаёт сразу после текущего. Если он уже в очереди, переносится. */
    fun playNext(songs: List<Song>) = insert(songs, atUpcoming = 0)

    /** «В конец очереди». */
    fun addToQueue(songs: List<Song>) = insert(songs, atUpcoming = null)

    private fun insert(songs: List<Song>, atUpcoming: Int?) {
        if (state != PlayerState.Active || current == null) { play(songs); return }   // ничего не играет — просто запускаем
        val ids = songs.mapTo(HashSet()) { it.id }
        val rest = upcoming.filterTo(ArrayList()) { it.id !in ids }
        val add = songs.filter { it.id != current?.id }
        val tail = rest.indexOfFirst { it.id in autoIds }.let { if (it < 0) rest.size else it }  // свои треки всегда перед автоподборкой
        rest.addAll(min(atUpcoming ?: tail, rest.size), add)
        autoIds = autoIds - add.mapTo(HashSet()) { it.id }
        replaceUpcoming(rest)
        val known = original.mapTo(HashSet()) { it.id }
        original = original + add.filter { it.id !in known }
        onSessionChange?.invoke()
    }

    fun removeUpcoming(at: Set<Int>) {
        replaceUpcoming(upcoming.filterIndexed { i, _ -> i !in at })
        onSessionChange?.invoke()
    }

    /** Переносит треки очереди так, чтобы они встали перед тем, кто сейчас на месте [to] (как в списках iOS). */
    fun moveUpcoming(from: Set<Int>, to: Int) {
        val rest = upcoming
        val valid = from.filter { it in rest.indices }.sorted()
        if (valid.isEmpty()) return
        val moving = valid.map { rest[it] }
        val left = rest.filterIndexedTo(ArrayList()) { i, _ -> i !in valid }
        left.addAll((to - valid.count { it < to }).coerceIn(0, left.size), moving)
        replaceUpcoming(left)
        onSessionChange?.invoke()
    }

    // Сессия

    /** Текущее состояние для сохранения (null — ничего не играет). В снимок попадает не больше 100 треков. */
    fun snapshot(): PlayerSnapshot? {
        if (state != PlayerState.Active || current == null || isRadio) return null
        return PlayerSnapshot(songs = queue.take(100), position = progress, shuffleOn = shuffleOn,
            repeatMode = repeatMode, endless = endless, favoriteOverrides = favoriteOverrides)
    }

    /** Восстанавливает очередь на паузе: движок запустится при первом нажатии Play, с сохранённого места. */
    fun restore(snapshot: PlayerSnapshot) {
        val first = snapshot.songs.firstOrNull()
        if (state != PlayerState.Idle || first == null) return
        history = emptyList()
        original = snapshot.songs
        endless = snapshot.endless
        shuffleOn = snapshot.shuffleOn
        repeatMode = snapshot.repeatMode
        favoriteOverrides = snapshot.favoriteOverrides.orEmpty()
        queue = snapshot.songs
        current = first
        restoredPosition = snapshot.position
        if (autoplay && snapshot.songs.size <= REFILL_THRESHOLD + 1) scope.launch { refillMix() }
        isPlaying = false
        state = PlayerState.Active
        if (first.starred != null) favoriteIds = favoriteIds + first.id
        bridge?.update()
        bridge?.loadArtwork(first)
    }

    /** Место уходит вместе с командой запуска: песня сразу играет с него, без старта с нуля (и телефон, и колонка). */
    private fun startRestored() {
        val position = restoredPosition ?: 0.0
        rebuild(queue, immediate = true)
        if (position > 1) engine.seek(position)
        bridge?.update()
    }

    /** Следит за временем реального прослушивания и вызывает `onListened`, когда набралась половина трека (не больше 4 минут). */
    private fun startListening(song: Song) {
        listenTask?.cancel()
        onNowPlaying?.invoke(song)
        val started = Instant.now()
        val duration = (song.duration ?: 0).toDouble()
        if (duration > 0 && duration < 30) return                              // совсем короткие треки не засчитываем
        val threshold = if (duration > 0) min(duration / 2, 240.0) else 60.0
        listenTask = scope.launch {
            var listened = 0.0
            while (isActive) {
                delay(1.seconds)
                if (isPlaying) listened += 1
                if (listened >= threshold) { onListened?.invoke(song, started); return@launch }
            }
        }
    }

    /** Связь пропала или вернулась. Без сети оставляем в очереди только то, что можно проиграть с устройства. */
    fun offlineChanged(offline: Boolean) {
        if (!offline || state != PlayerState.Active) return
        if (endless) scope.launch { attempt { randomSongs(BATCH_SIZE) }?.let(::replaceUpcoming) }
        else replaceUpcoming(upcoming.filter { localUrlProvider?.invoke(it) != null || cachedUrlProvider?.invoke(it) != null })
    }

    /** Трек не загрузился (нет сети, файл недоступен): переходим к следующему, чтобы музыка не вставала. */
    private fun playbackFailed() {
        if (isCasting) {
            // Не запустилась колонка, а не песня: следующая не запустится так же, и очередь пролистывалась бы бесконечно.
            val position = engine.progress
            if (current == null) current = queue.firstOrNull()
            if (current == null) state = PlayerState.Idle else { state = PlayerState.Active; restoredPosition = position }
            isPlaying = false
            listenTask?.cancel()
            bridge?.update()
            onCastFailed?.invoke()
            return
        }
        if (hasNext) next() else { isPlaying = false; bridge?.update() }
    }

    fun toggleShuffle() {
        shuffleOn = !shuffleOn
        if (endless) {
            if (shuffleOn && queue.size <= REFILL_THRESHOLD) scope.launch { refill() }
            return
        }
        val now = current ?: return
        val i = original.indexOfFirst { it.id == now.id }
        replaceUpcoming(when {
            shuffleOn -> original.filter { it.id != now.id }.shuffled()
            i >= 0 -> original.drop(i + 1)                                     // возвращаем исходный порядок после текущего
            else -> original.filter { it.id != now.id }
        })
    }

    fun cycleRepeat() {
        repeatMode = when (repeatMode) {
            RepeatMode.Off -> RepeatMode.All
            RepeatMode.All -> RepeatMode.One
            RepeatMode.One -> RepeatMode.Off
        }
        applyRepeat()
        extendForRepeat()
        bridge?.update()
    }

    suspend fun toggleFavorite(song: Song) {
        val old = isFavorite(song)
        setFavorite(song, !old)                                                // сразу, не дожидаясь сети
        attempt { client.setStarred(!old, song.id) } ?: setFavorite(song, old)
    }

    private fun setFavorite(song: Song, wanted: Boolean) {
        favoriteOverrides = favoriteOverrides + (song.id to wanted)
        favoriteIds = if (wanted) favoriteIds + song.id else favoriteIds - song.id
        onSessionChange?.invoke()
    }

    /** Полная остановка и сброс (выход из аккаунта). */
    fun stop() {
        engine.stop()
        clearEngineQueue()
        queue = emptyList()
        current = null
        history = emptyList()
        original = emptyList()
        endless = false
        shuffleOn = false
        restoredPosition = null
        listenTask?.cancel()
        isPlaying = false
        state = PlayerState.Idle
        bridge?.update()
    }

    // Внутреннее

    private fun clearEngineQueue() {
        urlToSong.clear()
        queuedUrl.clear()
        enqueuedIds.clear()
        streamBuffer = emptyMap()
        playingUrl = null
    }

    /**
     * Пересобирает очередь с первого трека списка. История не трогается.
     * [immediate] — интерфейс сразу показывает первый трек (кнопки «вперёд», «назад», переход по очереди), не дожидаясь его загрузки.
     */
    private fun rebuild(songs: List<Song>, immediate: Boolean = false) {
        restoredPosition = null
        suppressIdle = true
        // Без engine.stop(): play(url) сам заменяет всё, что играло и стояло в очереди.
        clearEngineQueue()
        queue = emptyList()
        if (!immediate) current = null
        autoIds = autoIds intersect songs.mapTo(HashSet()) { it.id }
        bridge?.activateSession()
        applyRepeat()
        start(songs)
        val first = queue.firstOrNull()
        if (immediate && first != null) {
            current = first
            state = PlayerState.Active
            isPlaying = true
            if (first.starred != null) favoriteIds = favoriteIds + first.id
            bridge?.update()
            bridge?.loadArtwork(first)
        }
    }

    private fun playbackUrl(song: Song): String =
        streamOverrides[song.id]
            ?: (if (isCasting) client.streamUrl(song) else null)
            ?: localUrlProvider?.invoke(song)
            ?: cachedUrlProvider?.invoke(song)
            ?: client.streamUrl(song, streamQuality)

    /** Случайные песни: из загруженных в офлайн-режиме, иначе у сервера. */
    private suspend fun randomSongs(count: Int): List<Song> =
        offlineSongsProvider?.invoke()?.shuffled()?.take(count)
            ?: client.randomSongs(count = count, musicFolderId = libraryId)

    private fun start(songs: List<Song>) {
        val first = songs.firstOrNull() ?: return
        engine.play(register(first))
        enqueueAll(songs.subList(1, songs.size))
    }

    /** Ссылка трека; сам трек в `queue` добавляет вызывающий. */
    private fun register(song: Song, publish: Boolean = true): String {
        val url = playbackUrl(song)
        urlToSong[url] = song
        queuedUrl[song.id] = url
        enqueuedIds += song.id
        if (publish) queue = queue + song
        return url
    }

    /** Ставит треки в конец очереди; уже стоящие в ней пропускает. Список публикуется один раз. */
    private fun enqueueAll(songs: List<Song>) {
        val added = songs.filter { it.id !in enqueuedIds }.distinctBy { it.id }
        if (added.isEmpty()) return
        engine.enqueueAll(added.map { register(it, publish = false) })
        queue = queue + added
    }

    /** Добавляет трек в конец; у восстановленной сессии движок ещё не запущен — только в список. */
    private fun append(song: Song) { if (restoredPosition != null) queue = queue + song else enqueueAll(listOf(song)) }

    /** Трек вышел из очереди. Ссылку забываем, только если он не стоит в ней ещё раз (повтор списка) и не играет сейчас. */
    private fun forget(song: Song, remaining: List<Song>) {
        if (remaining.any { it.id == song.id }) return
        enqueuedIds -= song.id
        queuedUrl.remove(song.id)?.let { urlToSong.remove(it) }
    }

    /** Заменяет всё, что после текущего трека. */
    private fun replaceUpcoming(songs: List<Song>) {
        val head = listOfNotNull(current)
        if (restoredPosition != null) {                                        // восстановленная сессия: движок ещё не запущен
            queue = head + songs
            return
        }
        for (song in queue.drop(1)) queuedUrl[song.id]?.let(engine::dequeue)
        for (song in queue.drop(1)) forget(song, head)
        queue = head
        autoIds = autoIds intersect songs.mapTo(HashSet()) { it.id }
        enqueueAll(songs)
        bridge?.update()
    }

    /** Повтор одного трека делает движок; повтор списка — мы (см. extendForRepeat). */
    private fun applyRepeat() =
        engine.setRepeatOne(repeatMode == RepeatMode.One || (repeatMode == RepeatMode.All && !endless && original.size == 1))

    /** Повтор списка: когда остался последний трек, ставим в очередь следующий круг. */
    private fun extendForRepeat() {
        if (repeatMode != RepeatMode.All || endless || autoplay || isRadio || original.size <= 1 || queue.size > 1) return
        if (restoredPosition != null || current == null) return
        var cycle = if (shuffleOn) original.shuffled() else original
        if (shuffleOn && cycle.first().id == current?.id) cycle = cycle.drop(1) + cycle.first()   // не один и тот же трек подряд
        enqueuedIds -= cycle.mapTo(HashSet()) { it.id }
        enqueueAll(cycle)
    }

    private fun trackStarted(url: String) {
        val song = urlToSong[url] ?: return
        suppressIdle = false
        val old = current
        if (old != null && old != song) history = history + old
        current = song
        playingUrl = url
        state = PlayerState.Active
        if (song.starred != null) favoriteIds = favoriteIds + song.id
        val i = queue.indexOf(song)
        if (i > 0) {
            val dropped = queue.take(i)
            val rest = queue.drop(i)
            for (d in dropped) forget(d, rest)
            queue = rest
            streamBuffer = streamBuffer.filterKeys { it in urlToSong }
        }
        extendForRepeat()
        onTrackChange?.invoke(song, upcoming)
        equalizer?.trackChanged(song.genre)
        applyReplayGain()
        if (sleepEndOfTrack) scheduleSleepAfterTrack()
        streamTitle = null
        applyRate()
        if (song.id !in spokenIds && !song.id.startsWith(RADIO_PREFIX)) startListening(song) else listenTask?.cancel()
        onSessionChange?.invoke()
        if (endless && shuffleOn && queue.size <= REFILL_THRESHOLD) scope.launch { refill() }
        if (song.id.startsWith(RADIO_PREFIX)) continuation = null
        if (continuation != null && queue.size <= REFILL_THRESHOLD) scope.launch { refillContinuation() }
        else if (autoplay && !endless && queue.size <= REFILL_THRESHOLD) scope.launch { refillMix() }
        bridge?.update()
        bridge?.loadArtwork(song)
    }

    private fun engineStateChanged(s: EngineState) {
        // Пока грузится следующий трек, кнопка остаётся «Пауза», если музыка играла.
        isPlaying = s == EngineState.Playing || (s == EngineState.Loading && current != null && isPlaying)
        when (s) {
            EngineState.Playing, EngineState.Paused -> state = PlayerState.Active
            EngineState.Idle -> if (current == null && !suppressIdle) state = PlayerState.Idle
            EngineState.Loading -> if (current == null) state = PlayerState.Loading
        }
        if (s == EngineState.Playing || s == EngineState.Paused) onSessionChange?.invoke()
        bridge?.update()
    }

    /** Смена медиатеки во время shuffle: текущий трек доигрывает, остальная очередь заменяется. */
    private suspend fun rebuildUpcoming() {
        val requested = libraryId
        val fresh = attempt { randomSongs(BATCH_SIZE) } ?: return
        if (requested != libraryId || !endless) return                         // за время запроса выбор мог измениться
        replaceUpcoming(fresh)
    }

    private fun dropAuto() { if (autoIds.isNotEmpty()) replaceUpcoming(manualUpcoming) }

    /** Новая подборка вместо текущей автоматической. */
    fun refreshMix() {
        if (!autoplay || state != PlayerState.Active) return
        replaceUpcoming(manualUpcoming)
        scope.launch { refillMix() }
    }

    /** Подборка ищется или ещё не найдена: для индикатора в очереди. */
    var mixLoading by mutableStateOf(false)
        private set

    /** Выполняет запрос, но не ждёт дольше [seconds]: медленный внешний сервис (Last.fm, ListenBrainz) не должен вешать очередь. */
    private suspend fun <T : Any> timed(seconds: Int, op: suspend () -> T): T? = withTimeoutOrNull(seconds.seconds) { attempt { op() } }

    /**
     * Бесконечная очередь для любого Subsonic-сервера: похожие на последний трек → тот же жанр → случайные.
     * Три запроса идут параллельно, медленный «похожий» ждём не дольше 4 секунд. Повторы и недавно сыгранное отбрасываются;
     * альбомы и исполнители чередуются: два трека одного альбома подряд не ставим.
     */
    private suspend fun refillMix() {
        val seed = queue.lastOrNull() ?: current ?: return
        if (!autoplay || endless || refilling || isRadio || isSpoken) return
        refilling = true
        mixLoading = true
        try {
            val folder = libraryId
            val offline = offlineSongsProvider?.invoke() != null
            var pool = if (offline) attempt { randomSongs(40) }.orEmpty() else coroutineScope {
                val similar = async { timed(4) { client.similarSongs(seed.id, count = 40) } }
                val sameGenre = async { seed.genre?.let { g -> timed(4) { client.randomSongs(count = 40, genre = g, musicFolderId = folder) } } }
                val anyRandom = async { timed(4) { client.randomSongs(count = 40, musicFolderId = folder) } }
                var found = similar.await().orEmpty()
                if (found.size < 15) found = found + sameGenre.await().orEmpty()
                if (found.size < 15) found = found + anyRandom.await().orEmpty()
                coroutineContext.cancelChildren()                              // остальные ответы уже не нужны
                found
            }
            if (!autoplay || endless || isRadio || isSpoken || current == null) return
            val seen = (queue + history.takeLast(60)).mapTo(HashSet()) { it.id }
            pool = pool.filter { seen.add(it.id) }
            for (s in spread(pool, after = queue.lastOrNull(), maxPerAlbum = 2, limit = 30)) {
                append(s)
                autoIds = autoIds + s.id
            }
            onSessionChange?.invoke()
            bridge?.update()
        } finally {
            refilling = false
            mixLoading = false
        }
    }

    private suspend fun refill() {
        if (refilling) return
        refilling = true
        try {
            val more = attempt { randomSongs(BATCH_SIZE) } ?: return
            if (endless) enqueueAll(more)
        } finally {
            refilling = false
        }
    }

    companion object {
        const val RADIO_PREFIX = "radio:"
        private const val BATCH_SIZE = 50
        private const val REFILL_THRESHOLD = 10

        /** Порядок без соседей из одного альбома или от одного исполнителя; не больше [maxPerAlbum] треков с альбома. */
        fun spread(pool: List<Song>, after: Song?, maxPerAlbum: Int, limit: Int): List<Song> {
            val rest = pool.toMutableList()
            val out = mutableListOf<Song>()
            val perAlbum = mutableMapOf<String, Int>()
            var prev = after
            while (out.size < limit && rest.isNotEmpty()) {
                fun eligible(s: Song) = s.albumId?.let { (perAlbum[it] ?: 0) < maxPerAlbum } ?: true
                fun sameAlbum(s: Song) = s.albumId != null && s.albumId == prev?.albumId
                fun sameArtist(s: Song) = s.artist != null && s.artist == prev?.artist
                // лучше всего другой альбом и другой исполнитель, иначе хотя бы другой альбом
                var i = rest.indexOfFirst { eligible(it) && !sameAlbum(it) && !sameArtist(it) }
                if (i < 0) i = rest.indexOfFirst { eligible(it) && !sameAlbum(it) }
                if (i < 0) break                                               // остались только соседи по альбому — лучше недобрать, чем повторить подряд
                val s = rest.removeAt(i)
                out += s
                s.albumId?.let { perAlbum[it] = (perAlbum[it] ?: 0) + 1 }
                prev = s
            }
            return out
        }
    }
}

internal val String.isFileUrl: Boolean get() = startsWith("file:")

/** Результат или null при ошибке сети; отмена корутины не глотается. */
internal suspend fun <T : Any> attempt(op: suspend () -> T): T? = try {
    op()
} catch (e: CancellationException) {
    throw e
} catch (_: Exception) {
    null
}
