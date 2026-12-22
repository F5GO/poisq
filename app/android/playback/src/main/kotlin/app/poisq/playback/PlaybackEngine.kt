package app.poisq.playback

enum class EngineState { Idle, Loading, Playing, Paused }

/**
 * Всё, что нужно плееру от аудиодвижка. Движок можно заменить (телефон ↔ колонка), интерфейс при этом не меняется.
 * Вызывается только с главного потока. Ссылки — строки: у защищённого профиля своя схема `poisq-secure://`.
 */
interface PlaybackEngine {
    val state: EngineState
    val currentUrl: String?
    val progress: Double
    val duration: Double

    /** Начать с этого URL; следующие ставятся в очередь для gapless. */
    fun play(url: String)
    fun enqueue(url: String)

    /** Несколько треков разом: длинная очередь не перестраивается по одному. */
    fun enqueueAll(urls: List<String>) = urls.forEach(::enqueue)

    /** Убрать ещё не начавший играть трек из очереди. */
    fun dequeue(url: String)

    /** Перейти к следующему треку очереди. */
    fun skipToNext()

    /** Зациклить текущий трек средствами движка. */
    fun setRepeatOne(on: Boolean)
    fun pause()
    fun resume()
    fun stop()
    fun seek(seconds: Double)

    /** Громкость движка 0…1 (для плавного затухания таймера сна). */
    var volume: Float

    /** Свои HTTP-заголовки для сетевых запросов стрима (не для файлов на устройстве). */
    var requestHeaders: Map<String, String>

    /** Эквалайзер: полосы и предусилитель применяются на лету. */
    fun setEqualizer(config: EQConfig)

    /** Выравнивание громкости (ReplayGain) в дБ; 0 — без изменений. */
    fun setReplayGain(db: Float)

    // Движки без поддержки скорости и метаданных остаются рабочими.

    /** Скорость воспроизведения (подкасты) с сохранением высоты голоса. 1 — обычная. */
    fun setRate(rate: Float) {}

    /** Метаданные потока (ICY `StreamTitle` у радио). null — убрать обработчик. */
    fun setMetadataHandler(handler: ((String) -> Unit)?) {}

    /** Докуда загружен трек по ссылке (доля длины) — для полосы прокрутки. null — убрать обработчик. */
    fun setBufferHandler(handler: ((String, Double) -> Unit)?) {}

    /** Движок больше не нужен (сменили сервер или вывод звука): освободить системные ресурсы. */
    fun release() = stop()

    /** Вызывается, когда трек начал играть (в т. ч. при gapless-переходе). */
    var onTrackStarted: ((String) -> Unit)?
    var onStateChanged: ((EngineState) -> Unit)?
    var onError: ((Throwable) -> Unit)?
}
