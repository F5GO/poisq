package app.poisq.playback

import android.content.Context
import android.media.audiofx.DynamicsProcessing
import android.util.Log
import androidx.annotation.OptIn
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.Metadata
import androidx.media3.common.PlaybackException
import androidx.media3.common.PlaybackParameters
import androidx.media3.common.Player.Events
import androidx.media3.common.Player.Listener
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DataSource
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.okhttp.OkHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.exoplayer.source.LoadEventInfo
import androidx.media3.exoplayer.source.MediaLoadData
import androidx.media3.exoplayer.source.MediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy
import androidx.media3.extractor.DefaultExtractorsFactory
import androidx.media3.extractor.metadata.icy.IcyInfo
import app.poisq.core.PoisqHttp
import app.poisq.core.SecureMediaFetching
import app.poisq.core.ServerUrl
import app.poisq.core.SubsonicClient
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.io.IOException
import java.util.UUID
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Движок на Media3 ExoPlayer (на iOS — AudioStreaming): очередь ExoPlayer даёт gapless,
 * аудиофокус, отключение наушников и удержание процессора и Wi-Fi — его же штатными средствами.
 */
@OptIn(UnstableApi::class)
class ExoPlayerEngine(context: Context, private val scope: CoroutineScope) : PlaybackEngine {
    private val player = ExoPlayer.Builder(context)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(C.USAGE_MEDIA).setContentType(C.AUDIO_CONTENT_TYPE_MUSIC).build(), true)
        .setHandleAudioBecomingNoisy(true)
        .setWakeMode(C.WAKE_MODE_NETWORK)
        .build()
    override var state = EngineState.Idle
        private set
    override var currentUrl: String? = null
        private set
    override var onTrackStarted: ((String) -> Unit)? = null
    override var onStateChanged: ((EngineState) -> Unit)? = null
    override var onError: ((Throwable) -> Unit)? = null

    override val progress: Double get() = player.currentPosition / 1000.0
    override val duration: Double get() = player.duration.let { if (it == C.TIME_UNSET) 0.0 else it / 1000.0 }
    override var volume: Float
        get() = player.volume
        set(value) { player.volume = value }

    override var requestHeaders: Map<String, String> = emptyMap()

    /** Адрес принадлежит серверу профиля: только ему уходят [requestHeaders]. Стороннему радио свои заголовки не раскрываем. */
    var isServerUrl: (String) -> Boolean = { true }

    /** Чтение треков защищённого профиля через канал. Ссылки `poisq-secure://` без него не воспроизводятся. */
    var secureMedia: SecureMediaFetching? = null

    /**
     * Файл кеша для трека. Есть файл — трек качается один раз общей загрузкой ([TrackFetches]) и играет из неё,
     * готовый файл становится кешем. null у обычной ссылки — сетевой поток (радио, перекодирование).
     */
    var cacheSlot: ((String) -> CacheSlot?)? = null

    /** Трек скачан целиком: сохранён в кеш или сетевой поток дочитан до конца. Сигнал начать подкачку следующих. */
    var onTrackDownloaded: ((String) -> Unit)? = null

    private val appContext = context.applicationContext
    private val extractors = DefaultExtractorsFactory().setConstantBitrateSeekingEnabled(true)
    private val effects = SystemEffects(player.audioSessionId)

    /** Очередь ExoPlayer: места совпадают с местами его плейлиста. */
    private val items = ArrayList<Item>()
    /** Трек сменился, но звука ещё нет: о начале сообщаем, когда он готов играть. */
    private var startPending = false
    private var metadataHandler: ((String) -> Unit)? = null
    private var bufferHandler: ((String, Double) -> Unit)? = null

    init {
        player.addListener(object : Listener {
            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) { startPending = mediaItem != null }

            override fun onEvents(player: androidx.media3.common.Player, events: Events) = sync()

            override fun onAudioSessionIdChanged(audioSessionId: Int) { effects.sessionId = audioSessionId }

            override fun onPlayerError(error: PlaybackException) {
                // Без адреса: в ссылке подпись пользователя.
                Log.w("poisq", "playback error ${error.errorCodeName}")
                onError?.invoke(error)
            }

            override fun onMetadata(metadata: Metadata) {
                // ICY: поле StreamTitle обычно «Исполнитель - Название».
                for (i in 0 until metadata.length()) {
                    (metadata[i] as? IcyInfo)?.title?.takeIf { it.isNotEmpty() }?.let { metadataHandler?.invoke(it) }
                }
            }
        })
        player.addAnalyticsListener(object : AnalyticsListener {
            // Сетевой поток дочитан: следующие треки можно подкачивать, не деля с ним связь.
            override fun onLoadCompleted(eventTime: AnalyticsListener.EventTime, loadEventInfo: LoadEventInfo, mediaLoadData: MediaLoadData) {
                val item = items.getOrNull(eventTime.windowIndex) ?: return
                if (item.origin == null && !item.url.isFileUrl) onTrackDownloaded?.invoke(item.url)
            }
        })
    }

    /** Приводит наше состояние к состоянию ExoPlayer. */
    private fun sync() {
        val index = player.currentMediaItemIndex
        if (startPending && player.playbackState == androidx.media3.common.Player.STATE_READY && index in items.indices) {
            startPending = false
            val url = items[index].url
            if (index > 0) {                                    // отыгравшие треки больше не нужны
                repeat(index) { items.removeAt(0).release() }
                player.removeMediaItems(0, index)
            }
            currentUrl = url
            onTrackStarted?.invoke(url)
        }
        update(when (player.playbackState) {
            androidx.media3.common.Player.STATE_READY ->
                if (player.playWhenReady && player.playbackSuppressionReason == androidx.media3.common.Player.PLAYBACK_SUPPRESSION_REASON_NONE) EngineState.Playing
                else EngineState.Paused
            androidx.media3.common.Player.STATE_BUFFERING -> if (player.playWhenReady) EngineState.Loading else EngineState.Paused
            else -> EngineState.Idle
        })
    }

    private fun update(new: EngineState) {
        if (new == state) return
        state = new
        onStateChanged?.invoke(new)
    }

    /** Трек очереди. Общую загрузку берёт при первом чтении и держит, пока трек стоит в очереди: перемотка не качает заново. */
    private inner class Item(val url: String, val origin: TrackOrigin?, private val slot: CacheSlot?) {
        private var fetch: TrackFetch? = null
        private var observer: UUID? = null
        private var released = false

        @Synchronized
        fun fetch(): TrackFetch {
            if (released) throw IOException("released")
            return fetch ?: TrackFetches.shared.acquire(origin!!, slot).also { f ->
                fetch = f
                observer = f.observe { event ->
                    when (event) {
                        is TrackFetch.Event.Progress -> scope.launch { bufferHandler?.invoke(url, event.fraction) }
                        TrackFetch.Event.Stored -> scope.launch { onTrackDownloaded?.invoke(url) }
                        else -> {}
                    }
                }
            }
        }

        @Synchronized
        fun release() {
            released = true
            val f = fetch ?: return
            observer?.let(f::unobserve)
            TrackFetches.shared.release(f)
            fetch = null
        }

        fun mediaSource(): MediaSource {
            val factory = if (origin != null) DataSource.Factory { CachingAudioSource.Factory(fetch()).createDataSource() }
            else DefaultDataSource.Factory(appContext, OkHttpDataSource.Factory(PoisqHttp.client).setDefaultRequestProperties(headers(url)))
            return ProgressiveMediaSource.Factory(factory, extractors)
                // Общая загрузка сама повторяет запросы, поэтому поверх неё — только одна попытка.
                .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(if (origin != null) 1 else 3))
                .createMediaSource(MediaItem.Builder().setMediaId(url).setUri(url).build())
        }
    }

    private fun headers(url: String): Map<String, String> = if (url.isFileUrl || !isServerUrl(url)) emptyMap() else requestHeaders

    /**
     * Kill switch: при активном защищённом профиле прямая http(s)-ссылка на его сервер не открывается никогда —
     * трафик к серверу идёт только через канал или не идёт вовсе. Сторонние адреса (интернет-радио) не затрагиваются.
     */
    private fun bypassesChannel(url: String): Boolean {
        val secure = secureMedia ?: return false
        val host = url.toHttpUrlOrNull()?.host ?: return false
        return ServerUrl.canonicalHost(host) == ServerUrl.canonicalHost(secure.secureOrigin.host)
    }

    /** null — ссылку играть нельзя. Защищённый трек идёт из общей загрузки всегда, обычный — когда у него есть файл кеша. */
    private fun item(url: String): Item? {
        val slot = cacheSlot?.invoke(url)
        val secure = secureMedia
        return when {
            url.startsWith(SubsonicClient.secureStreamScheme + ":") ->
                if (secure == null) null else Item(url, TrackOrigin.Secure(url, secure), slot)
            bypassesChannel(url) -> null
            // Обычная ссылка — только у обычного профиля. У защищённого трек идёт лишь каналом и файлом по билету,
            // а остальные ссылки (интернет-радио) — прежним путём через kill switch.
            secure == null && slot != null && !url.isFileUrl -> Item(url, TrackOrigin.Http(url, headers(url)), slot)
            else -> Item(url, null, null)
        }
    }

    private fun clear() {
        items.forEach { it.release() }
        items.clear()
    }

    override fun play(url: String) {
        val next = item(url)
        clear()
        currentUrl = url
        if (next == null) {
            player.stop()
            player.clearMediaItems()
            update(EngineState.Idle)
            return
        }
        items += next
        update(EngineState.Loading)
        player.setMediaSource(next.mediaSource(), true)
        player.playWhenReady = true
        player.prepare()
    }

    override fun enqueue(url: String) = enqueueAll(listOf(url))

    override fun enqueueAll(urls: List<String>) {
        val added = urls.mapNotNull(::item)
        items += added
        player.addMediaSources(added.map { it.mediaSource() })
    }

    override fun dequeue(url: String) {
        val i = items.indexOfLast { it.url == url }
        if (i <= player.currentMediaItemIndex) return             // играющий трек не трогаем
        items.removeAt(i).release()
        player.removeMediaItem(i)
    }

    override fun skipToNext() = player.seekToNextMediaItem()
    override fun setRepeatOne(on: Boolean) {
        player.repeatMode = if (on) androidx.media3.common.Player.REPEAT_MODE_ONE else androidx.media3.common.Player.REPEAT_MODE_OFF
    }
    override fun pause() = player.pause()
    override fun resume() = player.play()
    override fun seek(seconds: Double) = player.seekTo((seconds * 1000).toLong())

    override fun stop() {
        player.stop()
        player.clearMediaItems()
        clear()
        startPending = false
        currentUrl = null
        update(EngineState.Idle)
    }

    override fun release() {
        stop()
        effects.release()
        player.release()
    }

    override fun setRate(rate: Float) { player.playbackParameters = PlaybackParameters(rate.coerceIn(0.5f, 2f)) }
    override fun setMetadataHandler(handler: ((String) -> Unit)?) { metadataHandler = handler }
    override fun setBufferHandler(handler: ((String, Double) -> Unit)?) { bufferHandler = handler }
    override fun setEqualizer(config: EQConfig) = effects.setEqualizer(config)
    override fun setReplayGain(db: Float) = effects.setReplayGain(db)
}

/**
 * Эквалайзер, выравнивание громкости и пик-лимитер — системный `DynamicsProcessing`. Его полосы — ступени по частоте,
 * а наши пресеты — пики и полки с добротностью, поэтому считаем их общую кривую и задаём её по точкам.
 * Эффекта может не быть на устройстве: тогда звук играет без обработки.
 */
internal class SystemEffects(sessionId: Int) {
    /** 0 — плеер ещё не завёл свою сессию: на общий выход система эффекты не пускает, поэтому ждём настоящую. */
    var sessionId: Int = sessionId
        set(value) {
            if (field == value) return
            field = value
            runCatching { effect?.release() }
            effect = null
            unavailable = false
            apply()
        }

    private var config = EQConfig(enabled = false, bands = emptyList(), preampDb = 0f)
    private var replayGain = 0f
    private var effect: DynamicsProcessing? = null
    private var unavailable = false
    private var released = false

    fun setEqualizer(value: EQConfig) { if (value != config) { config = value; apply() } }

    fun setReplayGain(db: Float) {
        val value = db.coerceIn(-24f, 24f)
        if (value != replayGain) { replayGain = value; apply() }
    }

    fun release() {
        released = true
        runCatching { effect?.release() }
        effect = null
    }

    private fun apply() {
        val active = config.enabled || abs(replayGain) >= 0.05f
        if (!active && effect == null || unavailable || released || sessionId == 0) return
        try {
            val dp = effect ?: DynamicsProcessing(0, sessionId, dspConfig()).also { effect = it }
            val eq = DynamicsProcessing.Eq(true, config.enabled, BANDS)
            for (i in 0 until BANDS) {
                val gain = if (config.enabled) responseDb(config.bands, center(i)).coerceIn(-24f, 24f) else 0f
                eq.setBand(i, DynamicsProcessing.EqBand(true, edge(i), gain))
            }
            dp.setPreEqAllChannelsTo(eq)
            dp.setInputGainAllChannelsTo(((if (config.enabled) config.preampDb.coerceIn(-24f, 24f) else 0f) + replayGain))
            dp.enabled = active
        } catch (e: RuntimeException) {
            Log.w("poisq", "DynamicsProcessing недоступен: ${e.javaClass.simpleName}")
            unavailable = true
            runCatching { effect?.release() }
            effect = null
        }
    }

    private fun dspConfig(): DynamicsProcessing.Config =
        DynamicsProcessing.Config.Builder(DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION, 2, true, BANDS, false, 0, false, 0, true)
            // Пик-лимитер: даже при сильных усилениях звук не клиппует.
            .setLimiterAllChannelsTo(DynamicsProcessing.Limiter(true, true, 0, 1f, 60f, 10f, -1f, 0f))
            .build()

    companion object {
        /** Точек кривой: примерно пять на октаву. */
        const val BANDS = 48
        private const val LOW = 20.0
        private const val HIGH = 20_000.0
        private const val RATE = 48_000.0

        /** Верхняя граница ступени и её середина (по логарифму). */
        internal fun edge(i: Int): Float = (LOW * (HIGH / LOW).pow((i + 1.0) / BANDS)).toFloat()
        internal fun center(i: Int): Float = (LOW * (HIGH / LOW).pow((i + 0.5) / BANDS)).toFloat()

        /** Общее усиление всех полос на частоте, дБ (биквады RBJ Audio EQ Cookbook). */
        internal fun responseDb(bands: List<EQBand>, frequency: Float): Float =
            bands.sumOf { gainDb(it, frequency.toDouble()) }.toFloat()

        private fun gainDb(band: EQBand, frequency: Double): Double {
            if (band.gain == 0f) return 0.0
            val a = 10.0.pow(band.gain.coerceIn(-24f, 24f) / 40.0)
            val w0 = 2 * PI * band.frequency.coerceIn(10f, 23_000f) / RATE
            val c = cos(w0)
            val alpha = sin(w0) / (2 * band.q.coerceAtLeast(0.1f))
            val k = 2 * sqrt(a) * alpha
            val f = when (band.kind) {
                EQBand.Kind.Peak -> doubleArrayOf(1 + alpha * a, -2 * c, 1 - alpha * a, 1 + alpha / a, -2 * c, 1 - alpha / a)
                EQBand.Kind.LowShelf -> doubleArrayOf(
                    a * ((a + 1) - (a - 1) * c + k), 2 * a * ((a - 1) - (a + 1) * c), a * ((a + 1) - (a - 1) * c - k),
                    (a + 1) + (a - 1) * c + k, -2 * ((a - 1) + (a + 1) * c), (a + 1) + (a - 1) * c - k)
                EQBand.Kind.HighShelf -> doubleArrayOf(
                    a * ((a + 1) + (a - 1) * c + k), -2 * a * ((a - 1) + (a + 1) * c), a * ((a + 1) + (a - 1) * c - k),
                    (a + 1) - (a - 1) * c + k, 2 * ((a - 1) - (a + 1) * c), (a + 1) - (a - 1) * c - k)
            }
            val w = 2 * PI * frequency / RATE
            fun power(b0: Double, b1: Double, b2: Double): Double {
                val re = b0 + b1 * cos(w) + b2 * cos(2 * w)
                val im = b1 * sin(w) + b2 * sin(2 * w)
                return re * re + im * im
            }
            return 10 * log10(power(f[0], f[1], f[2]) / power(f[3], f[4], f[5]))
        }
    }
}
