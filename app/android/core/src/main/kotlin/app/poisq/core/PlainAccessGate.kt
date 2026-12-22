package app.poisq.core

import okhttp3.HttpUrl

/**
 * Где обычный вход запрещён: имя, токен и пароль на такой адрес не уходят ни одним запросом приложения.
 * Отказ сервера запоминается (переживает перезапуск) по паре «пользователь + адрес»: домашний адрес того же сервера
 * продолжает работать. Хосты защищённых профилей закрыты для обычных целиком.
 *
 * [load] и [save] — постоянное хранилище списка отказов (DataStore в приложении, память в тестах).
 */
class PlainAccessGate(load: () -> List<String> = { emptyList() }, private val save: (List<String>) -> Unit = {}) {
    private val lock = Any()
    private var refused: List<String> = load()
    private var secureHosts: Set<String> = emptySet()

    fun isBlocked(url: HttpUrl, user: String): Boolean = synchronized(lock) {
        ServerUrl.canonicalHost(url.host) in secureHosts || id(url, user) in refused
    }

    fun setSecureHosts(hosts: List<String>) {
        val set = hosts.map(ServerUrl::canonicalHost).toSet()
        synchronized(lock) { secureHosts = set }
    }

    internal fun record(url: HttpUrl, user: String, refused: Boolean) {
        val id = id(url, user)
        val list = synchronized(lock) {
            if ((id in this.refused) == refused) return
            val rest = this.refused - id
            this.refused = if (refused) rest.takeLast(LIMIT - 1) + id else rest
            this.refused
        }
        save(list)
    }

    private companion object {
        const val LIMIT = 64

        /** Стандартный порт схемы не пишем: `https://host` и `https://host:443` — один и тот же адрес. */
        fun id(url: HttpUrl, user: String): String {
            val port = if (url.port != HttpUrl.defaultPort(url.scheme)) ":${url.port}" else ""
            return user.lowercase() + " " + url.scheme + "://" + ServerUrl.canonicalHost(url.host) + port
        }
    }
}

/** Ответ сервера на вопрос, принимает ли он обычный вход. */
enum class PlainSignInPolicy { Allowed, SecureRequired, Unknown }
