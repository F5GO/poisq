package app.poisq.core

/**
 * Формат защищённого канала poisq v1, байт в байт как Go `securetransport/channel.go`.
 *
 *     hello:  version u8 | epoch u32 | noise message 1                      (53 байта)
 *     reply:  noise message 2 с session_id [16] | ttl u32 | maxRequest u32 | maxRecord u32
 *     call:   version u8 | session_id [16] | counter u64 | AES-GCM(request)
 *     reply:  записи: frame u32 (младшие 31 бит — длина шифротекста, старший — последняя) | AES-GCM(chunk)
 */
internal object SecureChannelWire {
    class MalformedException : Exception("malformed secure channel data")

    const val VERSION: Byte = 1
    const val PATH_PREFIX = "poisq-secure/v1/"
    const val HELLO_SIZE = 53
    const val CALL_HEADER_SIZE = 25
    const val FINAL_BIT = 0x8000_0000L

    class SessionParameters(val id: ByteArray, val ttl: Long, val maxRequest: Int, val maxRecord: Int) {
        override fun equals(other: Any?): Boolean = other is SessionParameters && id.contentEquals(other.id) &&
            ttl == other.ttl && maxRequest == other.maxRequest && maxRecord == other.maxRecord

        override fun hashCode(): Int = id.contentHashCode()
    }

    fun prologue(installationId: ByteArray, epoch: Long): ByteArray =
        "poisq-secure/v1".encodeToByteArray() + installationId + uint32Bytes(epoch)

    fun helloBody(epoch: Long, message1: ByteArray): ByteArray = byteArrayOf(VERSION) + uint32Bytes(epoch) + message1

    fun parseHelloPayload(payload: ByteArray): SessionParameters {
        if (payload.size != 28) throw MalformedException()
        val ttl = uint32(payload, 16)
        val maxRequest = uint32(payload, 20)
        val maxRecord = uint32(payload, 24)
        // Границы защищают клиента от неисправного сервера; настоящие значения намного меньше.
        if (ttl < 10 || maxRequest !in 1L..(1L shl 20) || maxRecord !in 1L..(1L shl 20)) throw MalformedException()
        return SessionParameters(payload.copyOfRange(0, 16), ttl, maxRequest.toInt(), maxRecord.toInt())
    }

    fun deriveKey(root: ByteArray, label: String, counter: Long): ByteArray =
        NoiseSymmetricState.hmac(root, label.encodeToByteArray() + bigEndian(counter))

    fun callHeader(sessionId: ByteArray, counter: Long): ByteArray = byteArrayOf(VERSION) + sessionId + bigEndian(counter)

    fun recordAAD(header: ByteArray, index: Long, final: Boolean): ByteArray =
        header + bigEndian(index) + byteArrayOf(if (final) 1 else 0)

    fun sealCall(sessionId: ByteArray, c2s: ByteArray, counter: Long, request: ByteArray): ByteArray {
        val header = callHeader(sessionId, counter)
        val key = deriveKey(c2s, "poisq-secure/v1 request", counter)
        return header + NoiseCipher.seal(key, 0, recordAAD(header, 0, final = true), request)
    }

    /** Наибольший размер ответа с [limit] открытых байт: все записи, кроме последней, полные. */
    fun recordsSize(limit: Long, maxRecord: Int): Long = limit + (limit / maxOf(maxRecord, 1) + 2) * 20

    /** Расшифровывает ответ целиком, проверяя порядок и размер записей, последнюю запись и общий [limit]. */
    fun openRecords(data: ByteArray, s2c: ByteArray, header: ByteArray, counter: Long, maxRecord: Int, limit: Int): ByteArray {
        val key = deriveKey(s2c, "poisq-secure/v1 response", counter)
        var offset = 0
        val chunks = mutableListOf<ByteArray>()
        var total = 0
        var index = 0L
        while (true) {
            if (data.size - offset < 4) throw MalformedException()
            val frame = uint32(data, offset)
            val final = frame and FINAL_BIT != 0L
            val length = (frame and FINAL_BIT.inv()).toInt()
            offset += 4
            if (length < 16 || length > maxRecord + 16 || data.size - offset < length) throw MalformedException()
            val chunk = NoiseCipher.open(key, index, recordAAD(header, index, final), data.copyOfRange(offset, offset + length))
            offset += length
            if (chunk.size > limit - total) throw MalformedException()
            chunks += chunk
            total += chunk.size
            if (final) {
                if (offset != data.size) throw MalformedException()
                val out = ByteArray(total)
                var at = 0
                for (c in chunks) {
                    c.copyInto(out, at)
                    at += c.size
                }
                return out
            }
            index++
        }
    }

    fun bigEndian(value: Long): ByteArray = ByteArray(8) { (value ushr (56 - 8 * it)).toByte() }

    fun uint32Bytes(value: Long): ByteArray = ByteArray(4) { (value ushr (24 - 8 * it)).toByte() }

    fun uint16Bytes(value: Int): ByteArray = byteArrayOf((value ushr 8).toByte(), value.toByte())

    fun uint16(data: ByteArray, at: Int): Int = (data[at].toInt() and 0xff shl 8) or (data[at + 1].toInt() and 0xff)

    fun uint32(data: ByteArray, at: Int): Long = uint(data, at, 4)

    /** Big-endian число из [count] байт; для 8 байт старший бит даёт отрицательное значение. */
    fun uint(data: ByteArray, at: Int, count: Int): Long {
        var value = 0L
        for (i in at until at + count) value = (value shl 8) or (data[i].toLong() and 0xff)
        return value
    }
}
