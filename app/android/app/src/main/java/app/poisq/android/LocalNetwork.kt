package app.poisq.android

import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.HttpUrl
import java.net.Inet4Address
import java.net.InetAddress

/**
 * Доступ к домашней сети. С Android 17 без разрешения система молча не пускает приложение к адресам вроде 192.168.x.x,
 * и сервер кажется выключенным. Спрашиваем, только когда адрес сервера действительно локальный (на iOS вопрос задаёт сама система).
 */
object LocalNetwork {
    const val PERMISSION = "android.permission.ACCESS_LOCAL_NETWORK"

    /** Показывает системный вопрос; ставит [MainActivity], пока она на экране. */
    var ask: (suspend () -> Boolean)? = null

    fun isMissing(context: Context): Boolean =
        Build.VERSION.SDK_INT >= 37 && context.checkSelfPermission(PERMISSION) != PackageManager.PERMISSION_GRANTED

    /** true — к [addresses] можно обращаться: они не в домашней сети или доступ есть. */
    suspend fun prepare(context: Context, addresses: List<HttpUrl>): Boolean {
        if (!isMissing(context) || !reachesLocal(addresses)) return true
        return ask?.invoke() ?: false
    }

    /** Имя вроде music.example.com дома часто ведёт на локальный адрес, поэтому смотрим, куда оно указывает. */
    private suspend fun reachesLocal(addresses: List<HttpUrl>): Boolean = withContext(Dispatchers.IO) {
        addresses.any { url ->
            url.host.endsWith(".local") || '.' !in url.host && ':' !in url.host ||
                withTimeoutOrNull(3000) { runCatching { InetAddress.getAllByName(url.host).any(::isLocal) }.getOrDefault(false) } == true
        }
    }

    fun isLocal(address: InetAddress): Boolean {
        if (address.isLoopbackAddress) return false
        if (address.isSiteLocalAddress || address.isLinkLocalAddress) return true
        val b = address.address
        return if (address is Inet4Address) b[0].toInt() == 100 && (b[1].toInt() and 0xC0) == 64      // 100.64.0.0/10 — сети провайдеров и VPN вроде Tailscale
        else (b[0].toInt() and 0xFE) == 0xFC                                                         // fc00::/7
    }
}
