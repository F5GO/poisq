package app.poisq.core

/**
 * Что умеет сервер. Интерфейс спрашивает «есть ли X», а не «какой это сервер».
 * Без poisq всё работает на стандартном Subsonic.
 */
data class Capabilities(
    val isOpenSubsonic: Boolean = false,
    /** Версия расширения `poisq`, объявленная через getOpenSubsonicExtensions. null — сервер не poisq. */
    val poisqVersion: Int? = null,
    /** Сервер отвечает на `getPodcasts` (иначе раздела «Подкасты» нет). */
    val hasPodcasts: Boolean = false,
    /** Сервер отвечает на `getInternetRadioStations`. */
    val hasRadio: Boolean = false,
    /** Прокси poisq транслирует на колонки (Music Assistant настроен в Studio, есть хотя бы одна колонка). */
    val hasCast: Boolean = false,
) {
    val hasPoisq: Boolean get() = poisqVersion != null

    companion object {
        val Baseline = Capabilities()
    }
}
