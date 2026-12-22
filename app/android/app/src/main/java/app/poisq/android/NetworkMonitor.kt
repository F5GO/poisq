package app.poisq.android

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue

/** Состояние сети устройства: есть ли соединение и не мобильная ли это (платная) сеть. */
class NetworkMonitor(context: Context) {
    var isConnected by mutableStateOf(true)
        private set
    /** Мобильная или лимитная сеть, экономия трафика — тяжёлые фоновые закачки лучше не начинать. */
    var isExpensive by mutableStateOf(false)
        private set
    /** Экономия трафика включена для приложения: пользователь просит не качать лишнего. */
    var isConstrained by mutableStateOf(false)
        private set
    /** Мобильная сеть. Лимитный домашний Wi-Fi сюда не входит. */
    var isMobile by mutableStateOf(false)
        private set
    /** Вызывается при любом изменении состояния сети. */
    var onChange: (() -> Unit)? = null

    private val manager = context.getSystemService(ConnectivityManager::class.java)

    init {
        update(manager.activeNetwork?.let(manager::getNetworkCapabilities))
        manager.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
            override fun onCapabilitiesChanged(network: Network, capabilities: NetworkCapabilities) = update(capabilities)
            override fun onLost(network: Network) = update(null)
        }, Handler(Looper.getMainLooper()))
    }

    private fun update(caps: NetworkCapabilities?) {
        // Без проверки VALIDATED: домашний сервер доступен и в сети без интернета.
        val connected = caps != null
        val mobile = caps?.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) == true
        val metered = caps != null && !caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
        val constrained = metered && manager.restrictBackgroundStatus == ConnectivityManager.RESTRICT_BACKGROUND_STATUS_ENABLED
        val expensive = metered || constrained
        val changed = isConnected != connected || isExpensive != expensive || isConstrained != constrained || isMobile != mobile
        isMobile = mobile
        isConnected = connected
        isExpensive = expensive
        isConstrained = constrained
        if (changed) onChange?.invoke()
    }
}
