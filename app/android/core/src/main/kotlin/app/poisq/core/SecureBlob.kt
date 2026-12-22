package app.poisq.core

import kotlinx.serialization.KSerializer
import kotlinx.serialization.Serializable
import kotlinx.serialization.descriptors.PrimitiveKind
import kotlinx.serialization.descriptors.PrimitiveSerialDescriptor
import kotlinx.serialization.encoding.Decoder
import kotlinx.serialization.encoding.Encoder
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.security.GeneralSecurityException
import javax.crypto.Cipher

/** Билет офлайн-загрузки: ссылка без секретов и ключ файла, полученный только внутри канала. */
@Serializable
class SecureDownloadTicket(
    @Serializable(with = HttpUrlSerializer::class) val url: HttpUrl,
    val key: ByteArray,
    val size: Long,
    val chunkSize: Int,
) {
    override fun equals(other: Any?): Boolean = other is SecureDownloadTicket && url == other.url &&
        key.contentEquals(other.key) && size == other.size && chunkSize == other.chunkSize

    override fun hashCode(): Int = url.hashCode()

    // Ни ключ, ни ссылка с токеном файла в журналы не попадают.
    override fun toString(): String = "SecureDownloadTicket(size=$size, chunkSize=$chunkSize)"
}

internal object HttpUrlSerializer : KSerializer<HttpUrl> {
    override val descriptor = PrimitiveSerialDescriptor("HttpUrl", PrimitiveKind.STRING)
    override fun serialize(encoder: Encoder, value: HttpUrl) = encoder.encodeString(value.toString())
    override fun deserialize(decoder: Decoder): HttpUrl = decoder.decodeString().toHttpUrl()
}

sealed class SecureBlobException(message: String) : Exception(message) {
    class Size : SecureBlobException("unexpected blob size")
    class Authentication : SecureBlobException("blob authentication failed")
    class Io : SecureBlobException("blob read or write failed")
}

/**
 * Расшифровка офлайн-загрузки (формат Go `securetransport/blob.go`).
 * Кусок i: nonce [12] · AES-256-GCM (nonce сервер выводит из содержимого), AAD — метка ‖ i ‖ число кусков ‖ признак последнего.
 */
object SecureBlob {
    private val label = "poisq-secure/v2 blob".encodeToByteArray()
    private const val NONCE_SIZE = 12

    /** Nonce [12] и метка подлинности [16] каждого куска. */
    const val chunkOverhead = 28

    fun chunkCount(size: Long, chunkSize: Int): Int = if (size <= 0) 1 else ((size + chunkSize - 1) / chunkSize).toInt()

    fun cipherSize(size: Long, chunkSize: Int): Long = size + chunkOverhead.toLong() * chunkCount(size, chunkSize)

    /** Шифротекст куска [index]: nonce, открытые байты и метка подлинности. */
    fun cipherChunkSize(index: Int, size: Long, chunkSize: Int): Int =
        minOf(chunkSize.toLong(), maxOf(size - index.toLong() * chunkSize, 0)).toInt() + chunkOverhead

    /**
     * Расшифровывает и проверяет один кусок. Номер и число кусков входят в AAD,
     * поэтому чужой, переставленный или обрезанный кусок не проходит проверку.
     */
    fun openChunk(ciphertext: ByteArray, index: Int, size: Long, chunkSize: Int, key: ByteArray): ByteArray {
        if (key.size != 32 || chunkSize <= 0) throw SecureBlobException.Size()
        val total = chunkCount(size, chunkSize)
        if (index !in 0 until total || ciphertext.size != cipherChunkSize(index, size, chunkSize)) throw SecureBlobException.Size()
        val aad = label + SecureChannelWire.bigEndian(index.toLong()) + SecureChannelWire.bigEndian(total.toLong()) +
            byteArrayOf(if (index == total - 1) 1 else 0)
        return try {
            NoiseCipher.cipher(Cipher.DECRYPT_MODE, key, ciphertext.copyOf(NONCE_SIZE), aad)
                .doFinal(ciphertext, NONCE_SIZE, ciphertext.size - NONCE_SIZE)
        } catch (_: GeneralSecurityException) {
            throw SecureBlobException.Authentication()
        }
    }

    /** Расшифровывает [source] в [destination] потоком, кусок за куском; при любой ошибке [destination] удаляется. */
    fun decrypt(source: File, destination: File, key: ByteArray, size: Long, chunkSize: Int) {
        if (key.size != 32 || chunkSize <= 0 || size < 0) throw SecureBlobException.Size()
        if (!source.isFile || source.length() != cipherSize(size, chunkSize)) throw SecureBlobException.Size()
        var created = false
        var done = false
        try {
            DataInputStream(source.inputStream().buffered()).use { input ->
                destination.outputStream().use { output ->
                    created = true
                    var remaining = size
                    for (i in 0 until chunkCount(size, chunkSize)) {
                        val plainLength = minOf(chunkSize.toLong(), remaining).toInt()
                        // Длина файла уже сверена, так что память под кусок ограничена им.
                        val chunk = ByteArray(plainLength + chunkOverhead)
                        input.readFully(chunk)
                        output.write(openChunk(chunk, i, size, chunkSize, key))
                        remaining -= plainLength
                    }
                    if (input.read() != -1) throw SecureBlobException.Size()
                }
            }
            done = true
        } catch (_: EOFException) {
            throw SecureBlobException.Size()
        } catch (e: SecureBlobException) {
            throw e
        } catch (_: Exception) {
            throw SecureBlobException.Io()
        } finally {
            if (!done && created) destination.delete()
        }
    }
}

/** Билет на офлайн-загрузку трека: Navidrome проверяет право пользователя, Studio выдаёт ссылку и ключ. */
suspend fun SecureChannel.downloadTicket(songId: String): SecureDownloadTicket {
    val id = songId.encodeToByteArray()
    if (id.isEmpty() || id.size > 255) throw SecureChannelException.InvalidInput()
    val reply = request(byteArrayOf(0x12, id.size.toByte()) + id, responseLimit = 4096)
    when (reply.firstOrNull()?.toInt()) {
        0x00 -> {}
        0x02 -> throw SecureChannelException.Forbidden()
        0x09 -> throw SecureChannelException.RangeUnsupported()
        0x06 -> throw SecureChannelException.ServerUnavailable()
        else -> throw SecureChannelException.MalformedResponse()
    }
    if (reply.size < 3) throw SecureChannelException.MalformedResponse()
    val n = SecureChannelWire.uint16(reply, 1)
    if (reply.size != 3 + n + 32 + 8 + 4) throw SecureChannelException.MalformedResponse()
    // Не-ASCII байты превращаются в U+FFFD, и проверка символов их отвергает.
    val token = String(reply, 3, n, Charsets.US_ASCII)
    if (!token.all { it.isLetterOrDigit() && it.code < 128 || it == '-' || it == '_' }) throw SecureChannelException.MalformedResponse()
    val rest = 3 + n
    val size = SecureChannelWire.uint(reply, rest + 32, 8)
    val chunk = SecureChannelWire.uint32(reply, rest + 40)
    if (size !in 0 until (1L shl 40) || chunk !in 1L..(1L shl 20)) throw SecureChannelException.MalformedResponse()
    return SecureDownloadTicket(
        url = pairing.origin.newBuilder().addPathSegments(SecureChannelWire.PATH_PREFIX + "blob/" + token).build(),
        key = reply.copyOfRange(rest, rest + 32), size = size, chunkSize = chunk.toInt(),
    )
}
