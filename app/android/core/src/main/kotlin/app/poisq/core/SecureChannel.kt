package app.poisq.core

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import okhttp3.Call
import okhttp3.Callback
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.Response
import okio.BufferedSink
import java.io.IOException
import java.security.SecureRandom
import java.time.Instant
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/** HTTP-обмен защищённого канала; в тестах подменяется. */
internal interface SecureChannelTransport {
    /** [limit] ограничивает тело: посредник не должен исчерпать память до проверки подлинности. Возвращает тело и статус. */
    suspend fun send(request: Request, limit: Long): Pair<ByteArray, Int>
}

/** Учётные данные устройства, выданные Studio после входа. Токен меняется при каждом возобновлении — сохранять до использования. */
@Serializable
class SecureDeviceCredential(val deviceId: ByteArray, val token: ByteArray) {
    override fun equals(other: Any?): Boolean =
        other is SecureDeviceCredential && deviceId.contentEquals(other.deviceId) && token.contentEquals(other.token)

    override fun hashCode(): Int = token.contentHashCode()
    override fun toString(): String = "SecureDeviceCredential(redacted)"
}

/** Хранилище учётных данных устройства для профиля (Keystore в приложении, память в тестах). */
interface SecureCredentialStore {
    fun loadCredential(): SecureDeviceCredential?
    fun saveCredential(credential: SecureDeviceCredential)
    fun deleteCredential()
}

sealed class SecureChannelException(message: String) : Exception(message) {
    /** Сертификат рабочего ключа не проходит проверку закреплённым корневым ключом или откатывает эпоху. */
    class UntrustedCertificate : SecureChannelException("untrusted certificate")
    class HandshakeFailed : SecureChannelException("handshake failed")
    /** Secure Transport выключен в Studio. */
    class Disabled : SecureChannelException("secure transport disabled")
    class RateLimited : SecureChannelException("rate limited")
    class RequestTooLarge : SecureChannelException("request too large")
    class MalformedResponse : SecureChannelException("malformed response")
    class Http(val status: Int) : SecureChannelException("HTTP $status")
    /** Нет учётных данных устройства: пользователю нужно войти. */
    class NotSignedIn : SecureChannelException("not signed in")
    class WrongCredentials : SecureChannelException("wrong credentials")
    /** Navidrome или вход временно недоступны; учётные данные сохраняются. */
    class ServerUnavailable : SecureChannelException("server unavailable")
    class TooManyDevices : SecureChannelException("too many devices")
    /** Устройство отозвано в Studio, сменой пароля или как украденный токен: учётные данные удаляются. */
    class Revoked : SecureChannelException("device revoked")
    class InvalidInput : SecureChannelException("invalid input")
    class Forbidden : SecureChannelException("forbidden")
    /** Сервер не может читать этот файл с произвольного места. */
    class RangeUnsupported : SecureChannelException("range unsupported")
}

/**
 * Зашифрованный канал к одной установке poisq Studio, закреплённой QR-кодом.
 *
 * Один handshake Noise NK на сессию, дальше каждый запрос шифруется своим ключом и может идти параллельно.
 * Сессия живёт только в памяти: после перезапуска идёт новый handshake, и пара ключ/nonce не повторяется.
 *
 * Изменяемое состояние защищено [lock] и не держится через приостановку. Общие handshake и возобновление входа
 * идут в собственной области канала: отмена одного ожидающего не отменяет и не портит их для остальных.
 */
class SecureChannel internal constructor(
    val pairing: SecureServerPairing,
    certificate: ByteArray?,
    acceptedEpoch: Long?,
    private val credentials: SecureCredentialStore? = null,
    private val transport: SecureChannelTransport,
    private val now: () -> Instant,
    private val makeEphemeral: () -> ByteArray,
) {
    constructor(
        pairing: SecureServerPairing,
        credentials: SecureCredentialStore?,
        certificate: ByteArray? = null,
        acceptedEpoch: Long? = null,
    ) : this(pairing, certificate, acceptedEpoch, credentials, OkHttpSecureTransport(), Instant::now, X25519::generatePrivateKey)

    private class Session(
        val id: ByteArray,
        val c2s: ByteArray,
        val s2c: ByteArray,
        var expires: Instant,
        val maxRequest: Int,
        val maxRecord: Int,
    ) {
        var counter = 0L
        var signedIn = false
    }

    /** Ответ Subsonic, полученный через канал. */
    class SubsonicResponse(val httpStatus: Int, val contentType: String, val body: ByteArray)

    /** Диапазон исходного аудио: статус HTTP, полный размер (null — неизвестен) и байты. */
    class MediaResponse(val httpStatus: Int, val total: Long?, val body: ByteArray)

    private val lock = Any()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var session: Session? = null
    private var handshakeTask: Deferred<Unit>? = null
    private var signInTask: Deferred<Unit>? = null

    /** Проверенный сертификат текущего рабочего ключа; сохраняется вместе с [acceptedEpoch] в профиле. */
    @Volatile var certificate: SecureWorkingCertificate? = certificate
        ?.let { SecureWorkingCertificate(it, pairing) }?.takeIf { it.isAcceptable(acceptedEpoch, now()) }
        private set

    /** Высшая принятая эпоха: меньшая отвергается как откат. */
    @Volatile var acceptedEpoch: Long? = acceptedEpoch
        private set

    /**
     * Время последнего ответа, прошедшего расшифровку и проверку подлинности ключами сессии.
     * Это доказательство, что шифрование работает: ключи получены handshake с ключом, закреплённым по QR.
     */
    @Volatile var lastVerified: Instant? = null
        private set

    /** Отправляет запрос приложения от имени вошедшего пользователя; при необходимости возобновляет вход по токену устройства. */
    suspend fun request(request: ByteArray, responseLimit: Int = DEFAULT_LIMIT): ByteArray =
        exchange(request, requireSignIn = true, responseLimit).first

    /** Метод Subsonic через канал. Авторизацию пользователя добавляет Studio; учётные данные устройство не покидают. */
    suspend fun subsonic(method: String, query: List<Pair<String, String>>, responseLimit: Int = DEFAULT_LIMIT): SubsonicResponse {
        val reply = request(subsonicBody(0x10, method, query), responseLimit)
        val status = reply.firstOrNull()?.toInt() ?: throw SecureChannelException.MalformedResponse()
        if (status != 0) throw if (status == 0x02) SecureChannelException.Forbidden() else SecureChannelException.MalformedResponse()
        if (reply.size < 4 || reply.size < 4 + (reply[3].toInt() and 0xff)) throw SecureChannelException.MalformedResponse()
        val n = reply[3].toInt() and 0xff
        return SubsonicResponse(
            httpStatus = SecureChannelWire.uint16(reply, 1),
            contentType = reply.decodeToString(4, 4 + n),
            body = reply.copyOfRange(4 + n, reply.size),
        )
    }

    /** Диапазон байт исходного аудио. */
    suspend fun media(method: String, query: List<Pair<String, String>>, offset: Long, length: Int): MediaResponse {
        if (offset < 0 || length !in 1..(8 shl 20)) throw SecureChannelException.InvalidInput()
        val body = subsonicBody(0x11, method, query) + SecureChannelWire.bigEndian(offset) + SecureChannelWire.uint32Bytes(length.toLong())
        val reply = request(body, responseLimit = length + 64)
        when (reply.firstOrNull()?.toInt()) {
            0x00 -> {}
            0x02 -> throw SecureChannelException.Forbidden()
            0x09 -> throw SecureChannelException.RangeUnsupported()
            else -> throw SecureChannelException.MalformedResponse()
        }
        if (reply.size < 11) throw SecureChannelException.MalformedResponse()
        val total = SecureChannelWire.uint(reply, 3, 8)
        if (total < 0) throw SecureChannelException.MalformedResponse()
        return MediaResponse(SecureChannelWire.uint16(reply, 1), total.takeIf { it != 0L }, reply.copyOfRange(11, reply.size))
    }

    private fun subsonicBody(operation: Byte, method: String, query: List<Pair<String, String>>): ByteArray {
        val m = method.encodeToByteArray()
        if (m.isEmpty() || m.size > 64) throw SecureChannelException.InvalidInput()
        val q = percentEncodedQuery(query).encodeToByteArray()
        return byteArrayOf(operation, m.size.toByte()) + m + SecureChannelWire.uint32Bytes(q.size.toLong()) + q
    }

    /** Запрос без входа (контрольный обмен и операции входа). */
    internal suspend fun call(request: ByteArray, responseLimit: Int = DEFAULT_LIMIT): ByteArray =
        exchange(request, requireSignIn = false, responseLimit).first

    /**
     * Отправляет один запрос и возвращает расшифрованный ответ вместе с идентификатором сессии.
     * 410 не заверен: посредник может доставить запрос и всё равно ответить 410. Повторяются только запросы,
     * повтор которых ничего не меняет; для остальных сессия сбрасывается, а решает вызывающий.
     */
    private suspend fun exchange(request: ByteArray, requireSignIn: Boolean, responseLimit: Int): Pair<ByteArray, ByteArray> {
        for (attempt in 0 until 2) {
            ensureSession()
            if (requireSignIn) ensureSignedIn()
            val (current, counter) = nextCounter() ?: continue
            if (request.size > current.maxRequest) throw SecureChannelException.RequestTooLarge()
            val body = SecureChannelWire.sealCall(current.id, current.c2s, counter, request)
            val (data, status) = transport.send(post("call", body), SecureChannelWire.recordsSize(responseLimit.toLong(), current.maxRecord))
            when (status) {
                200 -> {
                    val response = try {
                        SecureChannelWire.openRecords(
                            data, current.s2c, body.copyOf(SecureChannelWire.CALL_HEADER_SIZE), counter, current.maxRecord, responseLimit,
                        )
                    } catch (_: Exception) {
                        throw SecureChannelException.MalformedResponse()
                    }
                    lastVerified = now()
                    return response to current.id
                }
                410 -> {
                    synchronized(lock) { if (session?.id.contentEquals(current.id)) session = null }
                    if (attempt == 0 && isRepeatable(request)) continue
                    throw SecureChannelException.Http(status)
                }
                else -> throw failure(status)
            }
        }
        throw SecureChannelException.HandshakeFailed()
    }

    /** Контрольный обмен: подтверждает, что канал профиля работает насквозь, до отправки любых учётных данных. */
    suspend fun verify() {
        val nonce = ByteArray(16).also(SecureRandom()::nextBytes)
        val response = call(byteArrayOf(0x01) + nonce)
        if (!response.contentEquals(byteArrayOf(0x00) + nonce)) throw SecureChannelException.MalformedResponse()
    }

    /**
     * Вход учётной записью Navidrome по подтверждённому каналу с сохранением учётных данных устройства.
     * Пароль идёт только внутри канала и только один раз; следующие сессии возобновляются токеном устройства.
     */
    suspend fun signIn(username: String, password: String, deviceName: String) {
        val store = credentials ?: throw SecureChannelException.NotSignedIn()
        val user = username.encodeToByteArray()
        val pass = password.encodeToByteArray()
        val name = deviceName.substring(0, deviceName.offsetByCodePoints(0, minOf(deviceName.codePointCount(0, deviceName.length), 64)))
        val device = name.encodeToByteArray().let { it.copyOf(minOf(it.size, 255)) }
        if (username.isBlank() || user.size > 128 || pass.isEmpty() || pass.size > 1024) throw SecureChannelException.InvalidInput()
        ensureSession()
        synchronized(lock) { if (session?.signedIn == true) session = null }   // другому аккаунту нужна новая сессия
        var body = byteArrayOf(0x02, user.size.toByte()) + user
        body += SecureChannelWire.uint16Bytes(pass.size) + pass
        body += byteArrayOf(device.size.toByte()) + device
        authenticate(body, store)
    }

    /**
     * Вход или возобновление. Если ответ потерян, сервер может уже считать сессию вошедшей и отказать в повторе,
     * поэтому любая неудача сбрасывает сессию: следующая попытка начнёт с нового handshake.
     */
    private suspend fun authenticate(body: ByteArray, store: SecureCredentialStore) {
        try {
            val (response, sessionId) = exchange(body, requireSignIn = false, responseLimit = 1024)
            applyCredential(response, sessionId, store)
        } catch (e: SecureChannelException.WrongCredentials) {
            throw e   // определённый ответ: сессия годится для следующей попытки
        } catch (e: Throwable) {
            reset()
            throw e
        }
    }

    /** Отзывает это устройство в Studio (по возможности) и забывает учётные данные и сессию. */
    suspend fun signOut() {
        // Отмена не должна прервать выход на полпути: идущее возобновление иначе сохранило бы токен после удаления.
        withContext(NonCancellable) {
            if (credentials?.loadCredential() != null) {
                try {
                    exchange(byteArrayOf(0x04), requireSignIn = true, responseLimit = 16)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                }
            }
            credentials?.deleteCredential()
            reset()
        }
    }

    /** Сохранены ли учётные данные устройства для профиля. */
    val isSignedIn: Boolean get() = credentials?.loadCredential() != null

    /** Не больше одного возобновления входа одновременно. */
    private suspend fun ensureSignedIn() {
        val task = synchronized(lock) {
            if (session?.signedIn == true) return
            signInTask ?: scope.async {
                try {
                    resumeWithStoredCredential()
                } finally {
                    synchronized(lock) { signInTask = null }
                }
            }.also { signInTask = it }
        }
        task.await()
    }

    private suspend fun resumeWithStoredCredential() {
        val store = credentials
        val credential = store?.loadCredential() ?: throw SecureChannelException.NotSignedIn()
        authenticate(byteArrayOf(0x03) + credential.token, store)
    }

    /** Ответ с учётными данными: status · token [32] · device ID [16] · TTL сессии u32. Новый токен сохраняется до использования. */
    private fun applyCredential(response: ByteArray, sessionId: ByteArray, store: SecureCredentialStore) {
        val status = response.firstOrNull()?.toInt() ?: throw SecureChannelException.MalformedResponse()
        if (status != 0) {
            if (status == 0x08) store.deleteCredential()
            throw signInFailure(status)
        }
        if (response.size != 53) throw SecureChannelException.MalformedResponse()
        store.saveCredential(SecureDeviceCredential(deviceId = response.copyOfRange(33, 49), token = response.copyOfRange(1, 33)))
        val ttl = SecureChannelWire.uint32(response, 49)
        synchronized(lock) {
            val current = session
            if (current != null && current.id.contentEquals(sessionId)) {
                current.signedIn = true
                current.expires = now().plusSeconds(maxOf(10, ttl - 30))
            }
        }
    }

    /** Есть ли сейчас подтверждённая сессия, без обращения к сети. */
    val hasValidSession: Boolean get() = synchronized(lock) { session?.let { now() < it.expires } ?: false }

    /** Забывает сессию, например после смены сети или выхода. */
    fun reset() {
        synchronized(lock) { session = null }
    }

    /** Счётчик берётся под замком: параллельные запросы никогда не получают один и тот же. */
    private fun nextCounter(): Pair<Session, Long>? = synchronized(lock) {
        val current = session?.takeIf { now() < it.expires } ?: return null
        current to ++current.counter
    }

    /** Не больше одного handshake одновременно; он сам сохраняет сессию для всех ожидающих. */
    private suspend fun ensureSession() {
        val task = synchronized(lock) {
            session?.let { if (now() < it.expires) return }
            handshakeTask ?: scope.async {
                try {
                    val fresh = performHandshake()
                    synchronized(lock) { session = fresh }
                } finally {
                    synchronized(lock) { handshakeTask = null }
                }
            }.also { handshakeTask = it }
        }
        task.await()
    }

    private suspend fun performHandshake(): Session {
        var cert = currentCertificate()
        repeat(2) {
            val started = now()
            val initiator = NoiseNKInitiator(
                prologue = SecureChannelWire.prologue(pairing.installationIdBytes, cert.epoch),
                remoteStatic = cert.workingKey, ephemeral = makeEphemeral(), payload = ByteArray(0),
            )
            val (data, status) = transport.send(post("hello", SecureChannelWire.helloBody(cert.epoch, initiator.message1)), 4096)
            when (status) {
                200 -> {
                    try {
                        val result = initiator.readMessage2(data)
                        val parameters = SecureChannelWire.parseHelloPayload(result.payload)
                        return Session(
                            id = parameters.id, c2s = result.initiatorToResponder, s2c = result.responderToInitiator,
                            expires = started.plusSeconds(parameters.ttl - 5),
                            maxRequest = parameters.maxRequest, maxRecord = parameters.maxRecord,
                        )
                    } catch (_: Exception) {
                        throw SecureChannelException.HandshakeFailed()
                    }
                }
                // Сервер сменил рабочий ключ: в теле — текущий сертификат, проверяется как любой другой.
                409 -> cert = accept(data)
                else -> throw failure(status)
            }
        }
        throw SecureChannelException.HandshakeFailed()
    }

    private suspend fun currentCertificate(): SecureWorkingCertificate {
        certificate?.let { if (it.isValid(now())) return it }
        val (data, status) = transport.send(Request.Builder().url(endpoint("certificate")).build(), 4096)
        if (status != 200) throw failure(status)
        return accept(data)
    }

    private fun accept(data: ByteArray): SecureWorkingCertificate {
        // Запись другой длины — не сертификат: вместо Studio ответила чужая страница. Подменой ключа это не называем.
        if (data.size != SecureWorkingCertificate.SIZE) throw SecureChannelException.MalformedResponse()
        val cert = SecureWorkingCertificate(data, pairing) ?: throw SecureChannelException.UntrustedCertificate()
        synchronized(lock) {
            if (!cert.isAcceptable(acceptedEpoch, now())) throw SecureChannelException.UntrustedCertificate()
            certificate = cert
            acceptedEpoch = maxOf(acceptedEpoch ?: 0, cert.epoch)
        }
        return cert
    }

    private fun endpoint(name: String): HttpUrl =
        pairing.origin.newBuilder().addPathSegments(SecureChannelWire.PATH_PREFIX + name).build()

    private fun post(name: String, body: ByteArray): Request =
        Request.Builder().url(endpoint(name)).post(OneShotBody(body)).build()

    /** OkHttp сам не повторяет одноразовое тело: повтор вызова со старым счётчиком сервер всё равно отвергнет. */
    private class OneShotBody(private val bytes: ByteArray) : RequestBody() {
        override fun contentType() = OCTET_STREAM
        override fun contentLength() = bytes.size.toLong()
        override fun isOneShot() = true
        override fun writeTo(sink: BufferedSink) {
            sink.write(bytes)
        }
    }

    companion object {
        private const val DEFAULT_LIMIT = 64 shl 20
        private val OCTET_STREAM = "application/octet-stream".toMediaType()

        /** Методы Subsonic, которые что-то меняют, но при повторе дают тот же результат. */
        private val idempotentMethods = setOf(
            "ping", "stream", "download", "search2", "search3", "star", "unstar", "setRating", "savePlayQueue",
            "createBookmark", "deleteBookmark", "deletePlaylist", "poisqCastZones", "poisqCastStatus",
        )

        internal fun isRepeatable(request: ByteArray): Boolean = when (request.firstOrNull()?.toInt()) {
            0x01, 0x03, 0x11, 0x12 -> true
            0x10 -> {
                val n = if (request.size >= 2) request[1].toInt() and 0xff else -1
                // Как в Swift, имя метода смотрим только в первых 66 байтах.
                if (n < 0 || minOf(request.size, 66) < 2 + n) {
                    false
                } else {
                    val method = request.decodeToString(2, 2 + n)
                    method.startsWith("get") || method in idempotentMethods
                }
            }
            0x13 -> ShareAction.isRepeatable(request)
            else -> false
        }

        private fun signInFailure(status: Int): SecureChannelException = when (status) {
            0x02 -> SecureChannelException.Forbidden()
            0x04 -> SecureChannelException.WrongCredentials()
            0x05 -> SecureChannelException.RateLimited()
            0x06 -> SecureChannelException.ServerUnavailable()
            0x07 -> SecureChannelException.TooManyDevices()
            0x08 -> SecureChannelException.Revoked()
            else -> SecureChannelException.MalformedResponse()
        }

        private fun failure(status: Int): SecureChannelException = when (status) {
            404 -> SecureChannelException.Disabled()
            429 -> SecureChannelException.RateLimited()
            413 -> SecureChannelException.RequestTooLarge()
            else -> SecureChannelException.Http(status)
        }

        /**
         * Работает ли по этому адресу poisq с Secure Transport? Только подсказка для формы входа: без QR-кода ничего
         * не проверено, поэтому по ответу можно лишь предложить QR-код, но не доверять серверу. Имя, пароль и токен не уходят.
         */
        suspend fun isOffered(url: HttpUrl, headers: Map<String, String> = emptyMap()): Boolean =
            isOffered(url, headers, OkHttpSecureTransport())

        internal suspend fun isOffered(url: HttpUrl, headers: Map<String, String>, transport: SecureChannelTransport): Boolean {
            // Защищённый вход бывает только по https на корне адреса; домашний http-адрес не трогаем.
            if (!url.isHttps || url.encodedPath != "/") return false
            return try {
                val request = Request.Builder().url(url.newBuilder().addPathSegments(SecureChannelWire.PATH_PREFIX + "certificate").build())
                headers.forEach { (k, v) -> request.header(k, v) }
                val (data, status) = withTimeoutOrNull(6000) { transport.send(request.build(), 4096) } ?: return false
                status == 200 && data.size == SecureWorkingCertificate.SIZE && data[0] == 1.toByte()
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
        }
    }
}

private const val QUERY_UNESCAPED = "-._~!$'()*,:@/?"

/**
 * Query ровно как `URLComponents.setQuery` в Swift: тот же набор незакодированных символов.
 * `+` и `;` кодируются: сервер читает `+` как пробел и отвергает `;`.
 */
internal fun percentEncodedQuery(query: List<Pair<String, String>>): String {
    fun StringBuilder.encode(text: String) {
        for (b in text.encodeToByteArray()) {
            val c = (b.toInt() and 0xff).toChar()
            if (c in 'a'..'z' || c in 'A'..'Z' || c in '0'..'9' || c in QUERY_UNESCAPED) {
                append(c)
            } else {
                append('%').append("0123456789ABCDEF"[c.code shr 4]).append("0123456789ABCDEF"[c.code and 15])
            }
        }
    }
    return buildString {
        for ((name, value) in query) {
            if (isNotEmpty()) append('&')
            encode(name)
            append('=')
            encode(value)
        }
    }
}

/**
 * OkHttp без cookie, кеша и перенаправлений: перенаправление возвращается как ошибка и не выполняется.
 * Тело читается до [send] limit; более длинное отменяет запрос.
 */
internal class OkHttpSecureTransport(client: OkHttpClient = PoisqHttp.client) : SecureChannelTransport {
    private val client = client.newBuilder()
        .followRedirects(false).followSslRedirects(false)
        .cache(null).cookieJar(CookieJar.NO_COOKIES)
        .build()

    override suspend fun send(request: Request, limit: Long): Pair<ByteArray, Int> = suspendCancellableCoroutine { continuation ->
        val call = client.newCall(request)
        // Отмена корутины отменяет вызов, в том числе посреди чтения тела.
        continuation.invokeOnCancellation { call.cancel() }
        call.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) = continuation.resumeWithException(e)

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                        val source = it.body.source()
                        if (source.request(limit + 1)) {
                            call.cancel()
                            continuation.resumeWithException(SecureChannelException.MalformedResponse())
                        } else {
                            continuation.resume(source.buffer.readByteArray() to it.code)
                        }
                    }
                } catch (e: Exception) {
                    continuation.resumeWithException(e)
                }
            }
        })
    }
}
