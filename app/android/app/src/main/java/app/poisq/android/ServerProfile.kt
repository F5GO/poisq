package app.poisq.android

import app.poisq.core.SecureServerPairing
import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encodeToString
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.util.UUID

object HttpUrlSerializer : KSerializer<HttpUrl> {
    override val descriptor = PrimitiveSerialDescriptor("HttpUrl", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: HttpUrl) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): HttpUrl = decoder.decodeString().toHttpUrl()
}

object UuidSerializer : KSerializer<UUID> {
    override val descriptor = PrimitiveSerialDescriptor("UUID", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: UUID) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): UUID = UUID.fromString(decoder.decodeString())
}

/** Сохранённый сервер. Пароль и значения заголовков здесь не хранятся — они в [Keystore] под ключом [id]. */
@Serializable
data class ServerProfile(
    @Serializable(UuidSerializer::class) val id: UUID = UUID.randomUUID(),
    val name: String,
    @Serializable(HttpUrlSerializer::class) val url: HttpUrl,
    val username: String,
    /** Выбранная медиатека на этом сервере; null — все. */
    val libraryId: String? = null,
    /** Собственные имена медиатек (только в приложении): id медиатеки → имя. */
    val aliases: Map<String, String> = emptyMap(),
    /** Запасные адреса того же сервера (домашний и внешний, VPN): пробуем по порядку, когда основной не отвечает. */
    val alternateUrls: List<@Serializable(HttpUrlSerializer::class) HttpUrl> = emptyList(),
    /** Имена своих HTTP-заголовков (значения — в Keystore); нужны, чтобы показать список без чтения секретов. */
    val headerNames: List<String> = emptyList(),
    /** Защищённый профиль: QR сопряжения и проверенный сертификат. null — обычный Subsonic-профиль. */
    val secure: SecurePairingRecord? = null,
) {
    /** Профиль шифрует весь трафик до poisq Studio; запасные адреса и свои заголовки ему не нужны. */
    val isSecure: Boolean get() = secure != null
}

/** Данные защищённого профиля. Всё публичное: секрет (токен устройства) лежит только в Keystore. */
@Serializable
data class SecurePairingRecord(
    /** Текст QR: идентификатор установки, корневой ключ и внешний адрес. */
    val code: String,
    /** Последний проверенный сертификат рабочего ключа (hex) и наибольшая принятая эпоха (защита от отката). */
    val certificate: String? = null,
    val acceptedEpoch: Long? = null,
) {
    val pairing: SecureServerPairing? get() = SecureServerPairing(code)
}

/** Свои HTTP-заголовки сервера. Значения часто секретные (токены Cloudflare Access), поэтому только Keystore. */
object ServerHeaders {
    fun load(id: UUID): Map<String, String> =
        Keystore.load("$id.headers")?.let { runCatching { AppFiles.json.decodeFromString<Map<String, String>>(it) }.getOrNull() }.orEmpty()

    fun save(headers: Map<String, String>, id: UUID) {
        if (headers.isEmpty()) Keystore.delete("$id.headers") else Keystore.save(AppFiles.json.encodeToString(headers), "$id.headers")
    }
}
