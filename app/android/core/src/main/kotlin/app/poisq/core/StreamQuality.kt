package app.poisq.core

/** Качество звука при воспроизведении и загрузке. Сервер перекодирует «на лету» (параметры format и maxBitRate стандарта Subsonic). */
enum class StreamQuality(val raw: Int) {
    Original(0), Kbps320(320), Kbps192(192), Kbps128(128);

    /** Максимальный битрейт в кбит/с; null — без перекодирования. */
    val maxBitRate: Int? get() = if (this == Original) null else raw

    /** Формат, в который сервер перекодирует. MP3 понимают все плееры и серверы. */
    val format: String? get() = if (this == Original) null else "mp3"

    /** Метка для имён файлов: файлы разного качества не смешиваются. */
    val tag: String get() = if (this == Original) "orig" else "$raw"

    /** Расширение файла на устройстве; для оригинала берётся расширение трека. */
    val fileExtension: String? get() = format

    companion object {
        fun fromRaw(raw: Int): StreamQuality? = entries.firstOrNull { it.raw == raw }
    }
}
