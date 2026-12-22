package app.poisq.playback

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import java.time.Instant
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.toKotlinDuration

/**
 * Когда переспросить, прежде чем включить музыку на выбранной колонке: если на ней давно ничего не играло
 * (или приложение долго не работало). Или телефон с тех пор сменил Wi-Fi на мобильную сеть либо обратно. Выбор колонки начинает отсчёт заново.
 * Только с главного потока.
 */
class CastConfirmation {
    private var lastActive: Instant? = null
    private var mobile: Boolean? = null

    /** Согласие снято сменой сети, а не временем. */
    var networkChanged by mutableStateOf(false)
        private set

    fun needed(now: Instant = Instant.now()): Boolean {
        val last = lastActive ?: return true
        val age = java.time.Duration.between(last, now).toKotlinDuration()
        return age < Duration.ZERO || age >= lifetime
    }

    /** Пользователь согласился в этой сети. О сети, в которой приложение запустилось, система может не сообщить — запоминаем её здесь. */
    fun grant(mobile: Boolean, now: Instant = Instant.now()) {
        lastActive = now
        this.mobile = mobile
        networkChanged = false
    }

    /** Музыка играет. Истёкшее согласие не продлевает: после долгого сна приложения состояние «играет» могло устареть. */
    fun touch(now: Instant = Instant.now()) {
        if (!needed(now)) lastActive = now
    }

    /** Потеря связи — не смена сети: в лифте или метро не переспрашиваем. */
    fun network(connected: Boolean, mobile: Boolean) {
        if (!connected || mobile == this.mobile) return
        if (this.mobile != null && lastActive != null) {
            lastActive = null
            networkChanged = true
        }
        this.mobile = mobile
    }

    companion object {
        val lifetime: Duration = 30.minutes
    }
}
