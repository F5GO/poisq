package app.poisq.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.decodeFromJsonElement
import java.time.Instant

/** Чем делятся. */
@Serializable
enum class ShareKind {
    @SerialName("track") Track,
    @SerialName("album") Album,
    @SerialName("playlist") Playlist,
}

/** Время в ответах сервера — секунды Unix. */
internal object UnixSeconds : KSerializer<Instant> {
    override val descriptor = PrimitiveSerialDescriptor("UnixSeconds", PrimitiveKind.LONG)
    override fun deserialize(decoder: Decoder): Instant = Instant.ofEpochSecond(decoder.decodeLong())
    override fun serialize(encoder: Encoder, value: Instant) = encoder.encodeLong(value.epochSecond)
}

/** Может ли пользователь отправлять музыку и чего для этого не хватает. Состояние готовит сервер, приложение его не вычисляет. */
@Serializable
data class SharingStatus(
    val send: Boolean,
    val admin: Boolean,
    /** "ready", "none" или "unreachable"; пусто, если отправка выключена. */
    val address: String,
    /** Запросы получателей, ждущие решения этого пользователя. */
    val pending: Int,
    /** Приём чужой музыки включён. */
    val receive: Boolean,
    /** Запросы на добавление музыки, ждущие администратора; остальным всегда 0. */
    val imports: Int,
) {
    val waiting: Int get() = pending + imports
}

/** Раздача: неизменный список файлов для одного получателя. */
@Serializable
data class MusicShare(
    val id: String,
    val mine: Boolean,
    val owner: String,
    val kind: String,
    val title: String,
    val count: Int,
    val size: Long,
    /** "open", "done", "closed" или "expired". */
    val state: String,
    @Serializable(UnixSeconds::class) val createdAt: Instant,
    val invites: List<Invite>? = null,
    val grants: List<Grant>? = null,
) {
    @Serializable
    data class Invite(val qr: Boolean, @Serializable(UnixSeconds::class) val expiresAt: Instant)

    @Serializable
    data class Grant(
        val id: Long,
        val emoji: String,
        /** Имя, которым назвался сервер получателя: чужая строка, доверять ей нельзя. */
        val peer: String,
        val state: String,
        @Serializable(UnixSeconds::class) val createdAt: Instant,
        val sent: Long,
    ) {
        val isPending: Boolean get() = state == "pending"
        val isAccepted: Boolean get() = state == "approved" || state == "done"
    }

    val isOpen: Boolean get() = state == "open"
    val pending: List<Grant> get() = if (isOpen) grants.orEmpty().filter { it.isPending } else emptyList()
    val recipient: Grant? get() = grants?.firstOrNull { it.isAccepted }
    /** Доля отправленного: повторная докачка может дать больше размера. */
    val progress: Double get() = if (size > 0) minOf(1.0, (recipient?.sent ?: 0).toDouble() / size) else 0.0
}

@Serializable
data class CreatedShare(
    val share: String,
    val title: String,
    val count: Int,
    val size: Long,
    /** Недоступные отправителю или пропавшие треки: в раздачу не вошли. */
    val skipped: Int,
)

@Serializable
data class ShareInvitation(val invite: String, @Serializable(UnixSeconds::class) val expiresAt: Instant)

/** Приглашение внутри произвольного текста: сообщение вставляют целиком. */
object MusicInvitation {
    const val PREFIX = "poisq://share#"

    fun find(text: String): String? {
        val start = text.indexOf(PREFIX)
        if (start < 0) return null
        val code = text.substring(start + PREFIX.length).takeWhile { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
        return if (code.isEmpty() || code.length > 512) null else PREFIX + code
    }
}

@Serializable
data class MusicLibrary(val id: Long, val name: String, val free: Long)

@Serializable
data class OfferedSong(
    val title: String,
    val artist: String,
    val duration: Int,
    /** Такой трек уже есть. */
    val have: Boolean? = null,
)

/** Чужая раздача до согласия. Названия и имена пришли с чужого сервера: доверять им нельзя. */
@Serializable
data class MusicOffer(
    val owner: String,
    val host: String,
    val qr: Boolean,
    val kind: String,
    val title: String,
    val count: Int,
    val size: Long,
    val have: Int,
    /** Отпечаток списка: согласие относится только к нему. */
    val digest: String,
    /** Сколько раз уже принимали от этого сервера. */
    val known: Int,
    /** Ключ сервера сменился с прошлого раза. */
    val changed: Boolean,
    val admin: Boolean,
    val libraries: List<MusicLibrary>? = null,
    val items: List<OfferedSong>,
)

/** Приём музыки: идёт на сервере, приложение можно закрыть. */
@Serializable
data class MusicImport(
    val id: String,
    val mine: Boolean,
    val user: String,
    val owner: String,
    val host: String,
    val kind: String,
    val title: String,
    val count: Int,
    val size: Long,
    val digest: String,
    /** "pending", "accepted", "publishing", "indexing", "done", "failed", "declined" или "cancelled". */
    val state: String,
    /** Согласие отправителя: пусто — ещё не спросили, "sent" — ждём, "granted" — получено. */
    val claim: String,
    /** Почему стоит или чем закончилось. */
    val note: String,
    val emoji: String,
    val received: Long,
    val total: Long,
    val have: Int,
    val skipped: Int,
    val known: Int,
    val changed: Boolean,
    /** Библиотеки, которые видит просивший. */
    val visible: List<Long>? = null,
    @Serializable(UnixSeconds::class) val createdAt: Instant,
) {
    val isActive: Boolean get() = state in setOf("pending", "accepted", "publishing", "indexing")
    val isPending: Boolean get() = state == "pending"
    val canCancel: Boolean get() = state == "pending" || state == "accepted"
    /** Отправитель ещё не решил: эмодзи нужны, чтобы он узнал получателя. */
    val awaitsSender: Boolean get() = canCancel && claim != "granted"
    val isDownloading: Boolean get() = state == "accepted" && claim == "granted"
    val progress: Double get() = if (total > 0) minOf(1.0, received.toDouble() / total) else 0.0
}

@Serializable
data class MusicImports(
    val imports: List<MusicImport>,
    /** Куда можно добавить; приходит администратору вместе с ожидающими запросами. */
    val libraries: List<MusicLibrary>? = null,
)

/** Отказ сервера; [Code.raw] — код из ответа. */
class SharingException(val code: Code) : Exception(code.raw) {
    enum class Code(val raw: String) {
        Disabled("disabled"), Unreachable("unreachable"), Taken("taken"), Unavailable("unavailable"),
        NoAddress("no_address"),
        DownloadsForbidden("downloads_forbidden"),
        NotFound("not_found"),
        TooLarge("too_large"),
        TooMany("too_many"),
        BadRequest("bad_request"),
        RateLimited("rate_limited"),
        ReceiveDisabled("receive_disabled"),
        Invite("invite"), Own("own"), Peer("peer"), Changed("changed"),
        NoSpace("no_space"),
        NotAdmin("not_admin"),
        /** На сервере версия poisq без обмена. */
        Unsupported("unsupported"),
    }
}

/** Действие с раздачами. Имени пользователя в нём нет: сервер берёт его из защищённого входа. */
@Serializable
internal data class ShareAction(
    val action: String,
    val kind: ShareKind? = null,
    val id: String? = null,
    val share: String? = null,
    val qr: Boolean? = null,
    val hours: Int? = null,
    val grant: Long? = null,
    val allow: Boolean? = null,
    val invite: String? = null,
    val digest: String? = null,
    val import: String? = null,
    val library: Long? = null,
) {
    fun request(): ByteArray = byteArrayOf(OPERATION) + json.encodeToString(this).encodeToByteArray()

    companion object {
        const val OPERATION: Byte = 0x13
        /** Повтор этих действий ничего не меняет, их можно отправить снова после обрыва сессии. */
        private val repeatable = setOf("status", "list", "hideQR", "close", "preview", "request", "imports", "importItems", "cancelImport")

        val json = Json { ignoreUnknownKeys = true; explicitNulls = false }

        fun isRepeatable(request: ByteArray): Boolean = try {
            val fields = json.parseToJsonElement(request.decodeToString(1)) as? JsonObject
            (fields?.get("action") as? JsonPrimitive)?.contentOrNull in repeatable
        } catch (_: IllegalArgumentException) {
            false
        }

        inline fun <reified T> decode(reply: ByteArray): T {
            when (reply.firstOrNull()?.toInt()) {
                0x00 -> {}
                0x01 -> throw SharingException(SharingException.Code.Unsupported)
                0x02 -> throw SecureChannelException.Forbidden()
                0x05 -> throw SharingException(SharingException.Code.RateLimited)
                0x06 -> throw SharingException(SharingException.Code.Unavailable)
                else -> throw SecureChannelException.MalformedResponse()
            }
            return try {
                val body = json.parseToJsonElement(reply.decodeToString(1))
                val refusal = ((body as? JsonObject)?.get("error") as? JsonPrimitive)?.contentOrNull
                if (refusal != null) throw SharingException(SharingException.Code.entries.firstOrNull { it.raw == refusal } ?: SharingException.Code.Unavailable)
                json.decodeFromJsonElement<T>(body)
            } catch (_: IllegalArgumentException) {
                throw SecureChannelException.MalformedResponse()
            }
        }
    }
}

// Управление раздачами. Работает только в защищённом профиле.

private const val RESPONSE_LIMIT = 1 shl 20

private suspend inline fun <reified T> SecureChannel.perform(action: ShareAction): T =
    ShareAction.decode(request(action.request(), RESPONSE_LIMIT))

@Serializable private class ShareList(val shares: List<MusicShare>)
@Serializable private class SongItems(val items: List<OfferedSong>)
@Serializable private class CreatedImport(val import: String)
@Serializable private class Done(val ok: Boolean)

private suspend fun SecureChannel.run(action: ShareAction) { perform<Done>(action) }

suspend fun SecureChannel.sharingStatus(): SharingStatus = perform(ShareAction("status"))

suspend fun SecureChannel.shares(): List<MusicShare> = perform<ShareList>(ShareAction("list")).shares

suspend fun SecureChannel.createShare(kind: ShareKind, id: String): CreatedShare = perform(ShareAction("create", kind = kind, id = id))

/** QR живёт 10 минут и впускает первого, кто его отсканировал. Новый гасит прежний. */
suspend fun SecureChannel.shareQR(share: String): ShareInvitation = perform(ShareAction("invite", share = share, qr = true))

/** Приглашение для сообщения: получателя потом нужно разрешить. */
suspend fun SecureChannel.shareInvitation(share: String, hours: Int): ShareInvitation = perform(ShareAction("invite", share = share, hours = hours))

suspend fun SecureChannel.hideShareQR(share: String) = run(ShareAction("hideQR", share = share))
suspend fun SecureChannel.closeShare(share: String) = run(ShareAction("close", share = share))

suspend fun SecureChannel.decideShare(share: String, grant: Long, allow: Boolean) =
    run(ShareAction("decide", share = share, grant = grant, allow = allow))

// Приём

suspend fun SecureChannel.previewMusic(invitation: String): MusicOffer = perform(ShareAction("preview", invite = invitation))

/** Повтор той же просьбы возвращает уже созданный приём. [library] выбирает только администратор. */
suspend fun SecureChannel.requestMusic(invitation: String, digest: String, library: Long?): String =
    perform<CreatedImport>(ShareAction("request", invite = invitation, digest = digest, library = library)).import

suspend fun SecureChannel.musicImports(): MusicImports = perform(ShareAction("imports"))

suspend fun SecureChannel.musicImportSongs(id: String): List<OfferedSong> = perform<SongItems>(ShareAction("importItems", import = id)).items

suspend fun SecureChannel.decideMusicImport(item: MusicImport, allow: Boolean, library: Long? = null) =
    run(ShareAction("decideImport", allow = allow, digest = item.digest, import = item.id, library = library))

suspend fun SecureChannel.cancelMusicImport(id: String) = run(ShareAction("cancelImport", import = id))
