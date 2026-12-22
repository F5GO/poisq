package app.poisq.core

import java.security.GeneralSecurityException
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.SecureRandom
import java.security.spec.PKCS8EncodedKeySpec
import java.security.spec.X509EncodedKeySpec
import javax.crypto.Cipher
import javax.crypto.KeyAgreement
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

sealed class NoiseNKException(message: String) : Exception(message) {
    class InvalidKey : NoiseNKException("invalid key")
    class DecryptFailed : NoiseNKException("decryption failed")
}

/**
 * X25519 через JCA «XDH». Ключи передаются только в DER: на Android провайдер — Conscrypt, на JVM — SunEC,
 * и общий у них именно этот формат.
 */
internal object X25519 {
    const val KEY_SIZE = 32
    private val PRIVATE_PREFIX = byteArrayOf(0x30, 0x2e, 0x02, 0x01, 0x00, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x04, 0x22, 0x04, 0x20)
    private val PUBLIC_PREFIX = byteArrayOf(0x30, 0x2a, 0x30, 0x05, 0x06, 0x03, 0x2b, 0x65, 0x6e, 0x03, 0x21, 0x00)
    private val BASE_POINT = ByteArray(KEY_SIZE).also { it[0] = 9 }
    private val random = SecureRandom()

    fun generatePrivateKey(): ByteArray = ByteArray(KEY_SIZE).also(random::nextBytes)

    fun publicKey(privateKey: ByteArray): ByteArray = dh(privateKey, BASE_POINT)

    /** Общий секрет с явной проверкой точек малого порядка: нулевой результат отвергается. */
    fun dh(privateKey: ByteArray, publicKey: ByteArray): ByteArray {
        if (privateKey.size != KEY_SIZE || publicKey.size != KEY_SIZE) throw NoiseNKException.InvalidKey()
        val secret = try {
            val factory = KeyFactory.getInstance("XDH")
            val agreement = KeyAgreement.getInstance("XDH")
            agreement.init(factory.generatePrivate(PKCS8EncodedKeySpec(PRIVATE_PREFIX + privateKey)))
            agreement.doPhase(factory.generatePublic(X509EncodedKeySpec(PUBLIC_PREFIX + publicKey)), true)
            agreement.generateSecret()
        } catch (_: GeneralSecurityException) {
            throw NoiseNKException.InvalidKey()
        } catch (_: IllegalStateException) {
            throw NoiseNKException.InvalidKey()
        }
        if (secret.all { it == 0.toByte() }) throw NoiseNKException.InvalidKey()
        return secret
    }
}

/**
 * Сторона инициатора `Noise_NK_25519_AESGCM_SHA256` (Noise rev. 34), как Go `securetransport/noise.go`:
 *
 *     <- s
 *     ...
 *     -> e, es
 *     <- e, ee
 *
 * Проверено по официальному вектору Cacophony. [ephemeral] — 32 байта закрытого ключа.
 */
internal class NoiseNKInitiator(prologue: ByteArray, remoteStatic: ByteArray, private val ephemeral: ByteArray, payload: ByteArray) {
    class Result(
        val payload: ByteArray,
        val initiatorToResponder: ByteArray,
        val responderToInitiator: ByteArray,
        val handshakeHash: ByteArray,
    )

    private val state = NoiseSymmetricState(prologue)

    /** Первое сообщение handshake. */
    val message1: ByteArray

    init {
        state.mixHash(remoteStatic)
        val e = X25519.publicKey(ephemeral)
        state.mixHash(e)
        state.mixKey(X25519.dh(ephemeral, remoteStatic))
        message1 = e + state.encryptAndHash(payload)
    }

    fun readMessage2(message: ByteArray): Result {
        if (message.size < 32 + 16) throw NoiseNKException.DecryptFailed()
        val re = message.copyOfRange(0, 32)
        state.mixHash(re)
        state.mixKey(X25519.dh(ephemeral, re))
        val payload = state.decryptAndHash(message.copyOfRange(32, message.size))
        val (c2s, s2c) = state.split()
        return Result(payload, c2s, s2c, state.h)
    }
}

internal class NoiseSymmetricState(prologue: ByteArray) {
    // Имя протокола короче HASHLEN, поэтому дополняется нулями, а не хешируется.
    var h: ByteArray = PROTOCOL_NAME.copyOf(32)
        private set
    private var ck = h
    private var k: ByteArray? = null
    private var n = 0L

    init {
        mixHash(prologue)
    }

    fun mixHash(data: ByteArray) {
        val digest = MessageDigest.getInstance("SHA-256")
        digest.update(h)
        h = digest.digest(data)
    }

    fun mixKey(ikm: ByteArray) {
        val (chainingKey, key) = hkdf(ck, ikm)
        ck = chainingKey
        k = key
        n = 0
    }

    fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val key = k ?: return plaintext.also(::mixHash)
        val c = NoiseCipher.seal(key, n, h, plaintext)
        n++
        mixHash(c)
        return c
    }

    fun decryptAndHash(ciphertext: ByteArray): ByteArray {
        val key = k ?: return ciphertext.also(::mixHash)
        val p = NoiseCipher.open(key, n, h, ciphertext)
        n++
        mixHash(ciphertext)
        return p
    }

    fun split(): Pair<ByteArray, ByteArray> = hkdf(ck, ByteArray(0))

    companion object {
        private val PROTOCOL_NAME = "Noise_NK_25519_AESGCM_SHA256".encodeToByteArray()

        fun hkdf(chainingKey: ByteArray, ikm: ByteArray): Pair<ByteArray, ByteArray> {
            val temp = hmac(chainingKey, ikm)
            val out1 = hmac(temp, byteArrayOf(1))
            val out2 = hmac(temp, out1 + 2.toByte())
            return out1 to out2
        }

        fun hmac(key: ByteArray, data: ByteArray): ByteArray {
            val mac = Mac.getInstance("HmacSHA256")
            mac.init(SecretKeySpec(key, "HmacSHA256"))
            return mac.doFinal(data)
        }
    }
}

/** AES-256-GCM с nonce по Noise: 32 нулевых бита и 64-битный счётчик big-endian. */
internal object NoiseCipher {
    fun nonce(n: Long): ByteArray = ByteArray(4) + SecureChannelWire.bigEndian(n)

    fun seal(key: ByteArray, nonce: Long, ad: ByteArray, plaintext: ByteArray): ByteArray =
        cipher(Cipher.ENCRYPT_MODE, key, nonce(nonce), ad).doFinal(plaintext)

    fun open(key: ByteArray, nonce: Long, ad: ByteArray, ciphertext: ByteArray): ByteArray {
        if (ciphertext.size < 16) throw NoiseNKException.DecryptFailed()
        return try {
            cipher(Cipher.DECRYPT_MODE, key, nonce(nonce), ad).doFinal(ciphertext)
        } catch (_: GeneralSecurityException) {
            throw NoiseNKException.DecryptFailed()
        }
    }

    /** AES/GCM с меткой 128 бит; метка идёт сразу за шифротекстом. */
    fun cipher(mode: Int, key: ByteArray, iv: ByteArray, ad: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply {
            init(mode, SecretKeySpec(key, "AES"), GCMParameterSpec(128, iv))
            updateAAD(ad)
        }
}
