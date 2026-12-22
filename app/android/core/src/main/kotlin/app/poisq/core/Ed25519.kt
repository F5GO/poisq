package app.poisq.core

import java.math.BigInteger
import java.security.MessageDigest

/**
 * Проверка подписи Ed25519 (RFC 8032). Своя, потому что на Android 33 нет гарантированного провайдера
 * `Signature("Ed25519")`, а новых зависимостей у `core` нет. Обрабатываются только открытые данные
 * (ключ, сообщение, подпись), поэтому постоянное время выполнения не нужно. Подписывать этим нельзя.
 */
internal object Ed25519 {
    private val p = BigInteger.ONE.shiftLeft(255) - BigInteger.valueOf(19)
    /** Порядок группы базовой точки. */
    private val l = BigInteger.ONE.shiftLeft(252) + BigInteger("27742317777372353535851937790883648493")
    private val d = BigInteger.valueOf(-121665).mod(p).multiply(BigInteger.valueOf(121666).modInverse(p)).mod(p)
    private val sqrtMinusOne = BigInteger.TWO.modPow((p - BigInteger.ONE).shiftRight(2), p)

    /** Расширенные координаты: x = X/Z, y = Y/Z, xy = T/Z. */
    private class Point(val x: BigInteger, val y: BigInteger, val z: BigInteger, val t: BigInteger)

    private val identity = Point(BigInteger.ZERO, BigInteger.ONE, BigInteger.ONE, BigInteger.ZERO)

    // Базовая точка: y = 4/5, x — чётный.
    private val base = decode(encodedBase())!!

    private fun encodedBase() = ByteArray(32) { 0x66 }.also { it[0] = 0x58 }

    fun verify(publicKey: ByteArray, message: ByteArray, signature: ByteArray): Boolean {
        if (publicKey.size != 32 || signature.size != 64) return false
        val a = decode(publicKey) ?: return false
        val r = signature.copyOfRange(0, 32)
        val s = littleEndian(signature.copyOfRange(32, 64))
        if (s >= l) return false                                  // иначе подпись можно изменить: S + L
        val digest = MessageDigest.getInstance("SHA-512")
        digest.update(r)
        digest.update(publicKey)
        val k = littleEndian(digest.digest(message)).mod(l)
        // [S]B - [k]A должно кодироваться ровно в R: неканоничный R так тоже отвергается.
        val negated = Point(p.subtract(a.x).mod(p), a.y, a.z, p.subtract(a.t).mod(p))
        return encode(add(multiply(base, s), multiply(negated, k))).contentEquals(r)
    }

    private fun littleEndian(bytes: ByteArray) = BigInteger(1, bytes.reversedArray())

    /** Точка из 32 байт или null: y ≥ p, нет корня или знак у нулевого x. */
    private fun decode(bytes: ByteArray): Point? {
        val value = littleEndian(bytes)
        val sign = value.testBit(255)
        val y = value.clearBit(255)
        if (y >= p) return null
        val y2 = y.multiply(y).mod(p)
        val u = (y2 - BigInteger.ONE).mod(p)
        val v = (d.multiply(y2) + BigInteger.ONE).mod(p)
        val x2 = u.multiply(v.modInverse(p)).mod(p)
        var x = x2.modPow((p + BigInteger.valueOf(3)).shiftRight(3), p)
        if (x.multiply(x).mod(p) != x2) x = x.multiply(sqrtMinusOne).mod(p)
        if (x.multiply(x).mod(p) != x2) return null
        if (x.signum() == 0 && sign) return null
        if (x.testBit(0) != sign) x = p - x
        return Point(x, y, BigInteger.ONE, x.multiply(y).mod(p))
    }

    private fun encode(point: Point): ByteArray {
        val inverse = point.z.modInverse(p)
        val x = point.x.multiply(inverse).mod(p)
        var y = point.y.multiply(inverse).mod(p)
        if (x.testBit(0)) y = y.setBit(255)
        val big = y.toByteArray()                                 // big-endian, возможен лишний ведущий ноль
        return ByteArray(32) { if (it < big.size) big[big.size - 1 - it] else 0 }
    }

    /** Единая формула сложения (RFC 8032, 5.1.4): годится и для удвоения. */
    private fun add(a: Point, b: Point): Point {
        val e1 = (a.y - a.x).multiply(b.y - b.x).mod(p)
        val e2 = (a.y + a.x).multiply(b.y + b.x).mod(p)
        val c = a.t.multiply(b.t).multiply(d).shiftLeft(1).mod(p)
        val zz = a.z.multiply(b.z).shiftLeft(1).mod(p)
        val e = e2 - e1
        val f = zz - c
        val g = zz + c
        val h = e2 + e1
        return Point(e.multiply(f).mod(p), g.multiply(h).mod(p), f.multiply(g).mod(p), e.multiply(h).mod(p))
    }

    private fun multiply(point: Point, scalar: BigInteger): Point {
        var result = identity
        for (i in scalar.bitLength() - 1 downTo 0) {
            result = add(result, result)
            if (scalar.testBit(i)) result = add(result, point)
        }
        return result
    }
}
