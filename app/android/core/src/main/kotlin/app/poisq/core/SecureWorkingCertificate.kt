package app.poisq.core

import java.time.Duration
import java.time.Instant

/**
 * Сертификат рабочего ключа v1, подписанный корневым ключом установки (общий формат с Go `securetransport.WorkingCertificate`):
 *
 *     version u8 | installation_id [16] | epoch u32 BE | not_before i64 BE | not_after i64 BE |
 *     working_key [32] (X25519) | next_root_digest [32] (SHA-256) | signature [64]
 *
 * Подпись покрывает `context || всё до подписи`.
 */
class SecureWorkingCertificate private constructor(
    val epoch: Long,
    val notBefore: Instant,
    val notAfter: Instant,
    /** Статический ключ X25519 Studio на эту эпоху. */
    val workingKey: ByteArray,
    /** SHA-256 — обязательство на следующий корневой ключ. */
    val nextRootDigest: ByteArray,
    /** Байты ровно как получены; кешируются и проверяются заново при загрузке. */
    val rawValue: ByteArray,
) {
    /** Действует ли сертификат в момент [at] с допуском [clockSkew] на часы телефона. */
    fun isValid(at: Instant): Boolean = at.plus(clockSkew) >= notBefore && at.minus(clockSkew) < notAfter

    /** Принимает сертификат, только если он действует и не старше высшей эпохи, уже принятой профилем. */
    fun isAcceptable(afterAcceptedEpoch: Long?, at: Instant): Boolean = epoch >= (afterAcceptedEpoch ?: 0) && isValid(at)

    override fun equals(other: Any?): Boolean = other is SecureWorkingCertificate && rawValue.contentEquals(other.rawValue)
    override fun hashCode(): Int = rawValue.contentHashCode()

    companion object {
        const val SIZE = 165
        /** Ограничивает вред от ошибочно выпущенного или украденного рабочего ключа. */
        val maxLifetime: Duration = Duration.ofDays(8)
        /** Допуск на часы телефона при проверке сроков. */
        val clockSkew: Duration = Duration.ofHours(1)

        private const val BODY_SIZE = 101
        private val CONTEXT = "poisq-secure/v1 working-key certificate".encodeToByteArray()
        /** Дальше Instant не вмещает дату; настоящие сроки меньше на много порядков. */
        private const val MAX_TIMESTAMP = 1L shl 50

        /** Проверяет структуру, установку и подпись корневым ключом из [pairing]. Сроки проверяет [isAcceptable]. */
        operator fun invoke(data: ByteArray, pairing: SecureServerPairing): SecureWorkingCertificate? {
            if (data.size != SIZE || data[0] != 1.toByte()) return null
            val bytes = data.copyOf()
            if (!Ed25519.verify(pairing.rootPublicKey, CONTEXT + bytes.copyOfRange(0, BODY_SIZE), bytes.copyOfRange(BODY_SIZE, SIZE)) ||
                !bytes.copyOfRange(1, 17).contentEquals(pairing.installationIdBytes)
            ) return null

            val epoch = SecureChannelWire.uint32(bytes, 17)
            val notBefore = SecureChannelWire.uint(bytes, 21, 8)
            val notAfter = SecureChannelWire.uint(bytes, 29, 8)
            val workingKey = bytes.copyOfRange(37, 69)
            val nextRootDigest = bytes.copyOfRange(69, 101)
            if (epoch == 0L || notBefore <= 0 || notAfter <= notBefore || notAfter > MAX_TIMESTAMP ||
                notAfter - notBefore > maxLifetime.seconds ||
                workingKey.all { it == 0.toByte() } || nextRootDigest.all { it == 0.toByte() }
            ) return null

            return SecureWorkingCertificate(
                epoch, Instant.ofEpochSecond(notBefore), Instant.ofEpochSecond(notAfter), workingKey, nextRootDigest, bytes,
            )
        }
    }
}
