package app.poisq.core

import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import java.security.MessageDigest
import java.util.Base64

/** Открытые данные привязки из доверенного QR-кода poisq Studio. */
class SecureServerPairing private constructor(
    val installationId: String,
    /** Корневой ключ Ed25519 установки: подписывает сертификаты рабочих ключей и закреплён QR-кодом. */
    val rootPublicKey: ByteArray,
    val origin: HttpUrl,
    /** Канонический текст QR, хранится с профилем. */
    val code: String,
) {
    /** 16 байт идентификатора установки. */
    val installationIdBytes: ByteArray
        get() = ByteArray(installationId.length / 2) { installationId.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** Короткий отпечаток корневого ключа для сверки с poisq Studio: первые 10 байт SHA-256 группами по четыре hex-цифры. */
    val fingerprint: String
        get() = MessageDigest.getInstance("SHA-256").digest(rootPublicKey).take(10)
            .joinToString("") { "%02x".format(it) }.chunked(4).joinToString(" ")

    override fun equals(other: Any?): Boolean = other is SecureServerPairing && code == other.code
    override fun hashCode(): Int = code.hashCode()

    companion object {
        private val ORIGIN = Regex("https://([a-z0-9.-]+)(?::([1-9][0-9]{0,4}))?")

        operator fun invoke(code: String): SecureServerPairing? {
            if (code.encodeToByteArray().size > 512) return null

            val fields = code.trim().split(":")
            if (fields.size != 5 || fields[0] != "poisq-secure" || fields[1] != "v1") return null

            val id = fields[2]
            if (id.length != 32 || !id.all { it in '0'..'9' || it in 'a'..'f' } || id.all { it == '0' }) return null
            val key = decodeBase64Url(fields[3]) ?: return null
            if (key.size != 32 || key.all { it == 0.toByte() }) return null
            val address = decodeBase64Url(fields[4]) ?: return null
            val origin = parseOrigin(address.decodeToString()) ?: return null

            return SecureServerPairing(id, key, origin, fields.joinToString(":"))
        }

        /** Только канонический base64url без дополнения. Невалидный UTF-8 адреса отсеет [parseOrigin]. */
        private fun decodeBase64Url(text: String): ByteArray? {
            val bytes = try {
                Base64.getUrlDecoder().decode(text)
            } catch (_: IllegalArgumentException) {
                return null
            }
            return bytes.takeIf { Base64.getUrlEncoder().withoutPadding().encodeToString(it) == text }
        }

        private fun parseOrigin(text: String): HttpUrl? {
            val match = ORIGIN.matchEntire(text) ?: return null
            val (host, port) = match.destructured
            if (!validHostname(host)) return null
            if (port.isNotEmpty() && (port.toInt() > 65535 || port.toInt() == 443)) return null
            // OkHttp не должен переписать хост (например, особую запись IPv4): иначе адрес не канонический.
            return text.toHttpUrlOrNull()?.takeIf { it.host == host }
        }

        private fun validHostname(host: String): Boolean = host.length in 1..253 &&
            host.split('.').all { it.length in 1..63 && !it.startsWith('-') && !it.endsWith('-') }
    }
}
