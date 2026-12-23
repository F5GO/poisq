package app.poisq.core

import kotlin.math.abs

/**
 * QR-код из текста (ISO/IEC 18004: байтовый режим, уровень коррекции M, версии 1–20, до 666 байт).
 * На iOS это делает CoreImage; в Android системного средства нет, а сканер Google коды только читает.
 */
class QRCode private constructor(private val version: Int) {
    /** Сторона в модулях, без обязательного белого поля в 4 модуля вокруг. */
    val size = 17 + 4 * version
    private val dark = Array(size) { BooleanArray(size) }
    /** Служебные модули: данные их обходят, маска не трогает. */
    private val reserved = Array(size) { BooleanArray(size) }

    /** Тёмный ли модуль. */
    operator fun get(x: Int, y: Int): Boolean = dark[y][x]

    private fun reserve(x: Int, y: Int, value: Boolean) {
        if (x !in 0 until size || y !in 0 until size) return
        dark[y][x] = value
        reserved[y][x] = true
    }

    private fun drawPatterns() {
        for (i in 0 until size) { reserve(6, i, i % 2 == 0); reserve(i, 6, i % 2 == 0) }
        for ((cx, cy) in listOf(3 to 3, size - 4 to 3, 3 to size - 4)) {
            for (dy in -4..4) for (dx in -4..4) maxOf(abs(dx), abs(dy)).let { reserve(cx + dx, cy + dy, it != 2 && it != 4) }
        }
        val centers = alignment(version)
        for (cy in centers) for (cx in centers) {
            val corner = cx == 6 && cy == 6 || cx == 6 && cy == size - 7 || cx == size - 7 && cy == 6
            if (!corner) for (dy in -2..2) for (dx in -2..2) reserve(cx + dx, cy + dy, maxOf(abs(dx), abs(dy)) != 1)
        }
        if (version >= 7) {
            val bits = version shl 12 or remainder(version shl 12, 0x1F25)
            for (i in 0 until 18) {
                val a = size - 11 + i % 3
                val b = i / 3
                reserve(a, b, bits shr i and 1 == 1)
                reserve(b, a, bits shr i and 1 == 1)
            }
        }
        drawFormat(0)
    }

    /** Уровень M (биты 00) и номер маски, две копии. */
    private fun drawFormat(mask: Int) {
        val bits = (mask shl 10 or remainder(mask shl 10, 0x537)) xor 0x5412
        fun bit(i: Int) = bits shr i and 1 == 1
        for (i in 0..5) reserve(8, i, bit(i))
        reserve(8, 7, bit(6)); reserve(8, 8, bit(7)); reserve(7, 8, bit(8))
        for (i in 9..14) reserve(14 - i, 8, bit(i))
        for (i in 0..7) reserve(size - 1 - i, 8, bit(i))
        for (i in 8..14) reserve(8, size - 15 + i, bit(i))
        reserve(8, size - 8, true)
    }

    /** Биты идут змейкой по парам столбцов справа налево. */
    private fun drawData(data: ByteArray) {
        var i = 0
        var right = size - 1
        var up = true
        while (right > 0) {
            if (right == 6) right--
            for (step in 0 until size) for (x in right downTo right - 1) {
                val y = if (up) size - 1 - step else step
                if (reserved[y][x]) continue
                dark[y][x] = i < data.size * 8 && data[i shr 3].toInt() shr (7 - (i and 7)) and 1 == 1
                i++
            }
            up = !up
            right -= 2
        }
    }

    private fun applyMask(mask: Int) {
        for (y in 0 until size) for (x in 0 until size) if (!reserved[y][x]) {
            val invert = when (mask) {
                0 -> (x + y) % 2
                1 -> y % 2
                2 -> x % 3
                3 -> (x + y) % 3
                4 -> (x / 3 + y / 2) % 2
                5 -> x * y % 2 + x * y % 3
                6 -> (x * y % 2 + x * y % 3) % 2
                else -> ((x + y) % 2 + x * y % 3) % 2
            } == 0
            if (invert) dark[y][x] = !dark[y][x]
        }
    }

    /** Штраф маски: чем меньше, тем легче камере. */
    private fun penalty(): Int {
        var score = 0
        for (vertical in listOf(false, true)) for (a in 0 until size) {
            val line = BooleanArray(size) { b -> if (vertical) dark[b][a] else dark[a][b] }
            var run = 1
            for (b in 1..size) {
                if (b < size && line[b] == line[b - 1]) { run++; continue }
                if (run >= 5) score += run - 2
                run = 1
            }
            for (b in 0..size - 11) if (FINDER.indices.all { line[b + it] == FINDER[it] } || FINDER.indices.all { line[b + it] == FINDER[10 - it] }) score += 40
        }
        for (y in 1 until size) for (x in 1 until size) if (dark[y][x] == dark[y - 1][x] && dark[y][x] == dark[y][x - 1] && dark[y][x] == dark[y - 1][x - 1]) score += 3
        val share = dark.sumOf { row -> row.count { it } } * 100 / (size * size)
        return score + abs(share - 50) / 5 * 10
    }

    companion object {
        /** Байты коррекции на блок и число блоков для уровня M, версии 1–20. */
        private val CORRECTION = intArrayOf(10, 16, 26, 18, 24, 16, 18, 22, 22, 26, 30, 22, 22, 24, 24, 28, 28, 26, 26, 26)
        private val BLOCKS = intArrayOf(1, 1, 1, 2, 2, 4, 4, 4, 5, 5, 5, 8, 9, 9, 10, 10, 11, 13, 14, 16)
        private val FINDER = "10111010000".map { it == '1' }.toBooleanArray()

        /** null, если текст не помещается. */
        fun make(text: String): QRCode? {
            val bytes = text.encodeToByteArray()
            val version = (1..CORRECTION.size).firstOrNull { bytes.size <= dataSize(it) - if (it < 10) 2 else 3 } ?: return null
            val code = QRCode(version)
            code.drawPatterns()
            code.drawData(codewords(bytes, version))
            val best = (0..7).minBy { code.applyMask(it); code.drawFormat(it); val score = code.penalty(); code.applyMask(it); score }
            code.applyMask(best)
            code.drawFormat(best)
            return code
        }

        private fun alignment(version: Int): List<Int> {
            if (version == 1) return emptyList()
            val count = version / 7 + 2
            val last = 4 * version + 10
            val step = (last - 6 + (count - 1) * 2 - 1) / ((count - 1) * 2) * 2
            return listOf(6) + (count - 2 downTo 0).map { last - it * step }
        }

        /** Байт в коде вместе с коррекцией. */
        private fun capacity(version: Int): Int {
            val size = 17 + 4 * version
            val count = if (version == 1) 0 else version / 7 + 2
            val alignment = if (count == 0) 0 else (count * count - 3) * 25 - (count - 2) * 10
            return (size * size - 3 * 64 - 31 - 2 * (size - 16) - alignment - if (version >= 7) 36 else 0) / 8
        }

        private fun dataSize(version: Int) = capacity(version) - CORRECTION[version - 1] * BLOCKS[version - 1]

        private fun codewords(bytes: ByteArray, version: Int): ByteArray {
            val bits = StringBuilder("0100").append(bytes.size.toString(2).padStart(if (version < 10) 8 else 16, '0'))
            for (b in bytes) bits.append((b.toInt() and 0xff).toString(2).padStart(8, '0'))
            bits.append("0000")                                       // после байтового режима конец всегда на границе байта
            val data = ByteArray(dataSize(version)) { i ->
                if (i * 8 < bits.length) bits.substring(i * 8, i * 8 + 8).toInt(2).toByte() else if ((i - bits.length / 8) % 2 == 0) 0xEC.toByte() else 0x11
            }

            val blocks = BLOCKS[version - 1]
            val short = data.size / blocks
            val shortBlocks = blocks - data.size % blocks
            var offset = 0
            val parts = List(blocks) { i ->
                val length = if (i < shortBlocks) short else short + 1
                data.copyOfRange(offset, offset + length).also { offset += length }
            }
            val correction = parts.map { ReedSolomon.correction(it, CORRECTION[version - 1]) }
            val out = ArrayList<Byte>(capacity(version))
            for (i in 0..short) for (p in parts) if (i < p.size) out += p[i]
            for (i in 0 until CORRECTION[version - 1]) for (c in correction) out += c[i]
            return out.toByteArray()
        }

        /** Остаток от деления двоичных многочленов. */
        private fun remainder(value: Int, generator: Int): Int {
            var rest = value
            val degree = 31 - generator.countLeadingZeroBits()
            for (i in 31 - degree downTo 0) if (rest shr (i + degree) and 1 == 1) rest = rest xor (generator shl i)
            return rest
        }
    }
}

/** Коррекция ошибок Рида — Соломона над GF(2^8), многочлен 0x11D. */
private object ReedSolomon {
    private val exp = IntArray(510)
    private val log = IntArray(256)

    init {
        var x = 1
        for (i in 0 until 255) {
            exp[i] = x
            exp[i + 255] = x
            log[x] = i
            x = x shl 1
            if (x > 255) x = x xor 0x11D
        }
    }

    private fun multiply(a: Int, b: Int) = if (a == 0 || b == 0) 0 else exp[log[a] + log[b]]

    fun correction(data: ByteArray, count: Int): ByteArray {
        var generator = intArrayOf(1)
        for (i in 0 until count) {
            val next = IntArray(generator.size + 1)
            for (j in generator.indices) {
                next[j] = next[j] xor generator[j]
                next[j + 1] = next[j + 1] xor multiply(generator[j], exp[i])
            }
            generator = next
        }
        val rest = IntArray(count)
        for (b in data) {
            val factor = (b.toInt() and 0xff) xor rest[0]
            for (i in 0 until count) rest[i] = (if (i + 1 < count) rest[i + 1] else 0) xor multiply(generator[i + 1], factor)
        }
        return ByteArray(count) { rest[it].toByte() }
    }
}
