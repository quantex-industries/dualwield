package dev.dualwield.emu

import kotlin.math.abs
import kotlin.math.min

/**
 * A small QR code maker for short links: bytes, error correction level M, versions 1 to 10 (at most 213 bytes).
 * Follows ISO/IEC 18004. [dark] says which modules are black; [size] is the number of them on one side.
 */
class Qr private constructor(private val version: Int, data: ByteArray) {
    val size = version * 4 + 17
    private var on = Array(size) { BooleanArray(size) }
    /** Modules that belong to the pattern itself and are never masked. */
    private val fixed = Array(size) { BooleanArray(size) }

    fun dark(x: Int, y: Int) = x in 0 until size && y in 0 until size && on[y][x]

    init {
        patterns()
        place(blocks(data))
        val plain = on
        var best = Int.MAX_VALUE
        var result = plain
        for (mask in 0..7) {
            on = Array(size) { plain[it].copyOf() }
            for (y in 0 until size) for (x in 0 until size) if (!fixed[y][x] && hit(mask, x, y)) on[y][x] = !on[y][x]
            format(mask)
            val p = penalty()
            if (p < best) { best = p; result = on }
        }
        on = result
    }

    private fun set(x: Int, y: Int, v: Boolean) { on[y][x] = v; fixed[y][x] = true }

    private fun patterns() {
        for (i in 0 until size) { set(6, i, i % 2 == 0); set(i, 6, i % 2 == 0) }
        for ((cx, cy) in listOf(3 to 3, size - 4 to 3, 3 to size - 4)) for (dy in -4..4) for (dx in -4..4) {
            val far = maxOf(abs(dx), abs(dy))
            if (cx + dx in 0 until size && cy + dy in 0 until size) set(cx + dx, cy + dy, far != 2 && far != 4)
        }
        val at = ALIGN[version]
        for (i in at.indices) for (j in at.indices) {
            // Not where the three large squares are.
            if ((i == 0 && j == 0) || (i == 0 && j == at.size - 1) || (i == at.size - 1 && j == 0)) continue
            for (dy in -2..2) for (dx in -2..2) set(at[i] + dx, at[j] + dy, maxOf(abs(dx), abs(dy)) != 1)
        }
        format(0)
        if (version >= 7) {
            var rem = version
            repeat(12) { rem = (rem shl 1) xor ((rem ushr 11) * 0x1F25) }
            val bits = (version shl 12) or rem
            for (i in 0 until 18) {
                val v = bits ushr i and 1 != 0
                val a = size - 11 + i % 3; val b = i / 3
                set(a, b, v); set(b, a, v)
            }
        }
    }

    private fun format(mask: Int) {
        // Level M is 0 in the two upper bits.
        var rem = mask
        repeat(10) { rem = (rem shl 1) xor ((rem ushr 9) * 0x537) }
        val bits = ((mask shl 10) or rem) xor 0x5412
        fun bit(i: Int) = bits ushr i and 1 != 0
        for (i in 0..5) set(8, i, bit(i))
        set(8, 7, bit(6)); set(8, 8, bit(7)); set(7, 8, bit(8))
        for (i in 9..14) set(14 - i, 8, bit(i))
        for (i in 0..7) set(size - 1 - i, 8, bit(i))
        for (i in 8..14) set(8, size - 15 + i, bit(i))
        set(8, size - 8, true)
    }

    /** The data with its error correction, in the order in which it is drawn. */
    private fun blocks(data: ByteArray): ByteArray {
        val total = modules(version) / 8
        val n = BLOCKS[version]; val ecc = ECC[version]
        val short = n - total % n
        val length = total / n
        val divisor = divisor(ecc)
        var k = 0
        val parts = (0 until n).map { i ->
            val own = data.copyOfRange(k, k + length - ecc + if (i < short) 0 else 1)
            k += own.size
            own to remainder(own, divisor)
        }
        val out = ArrayList<Byte>(total)
        for (i in 0..length - ecc) for ((own, _) in parts) if (i < own.size) out += own[i]
        for (i in 0 until ecc) for ((_, extra) in parts) out += extra[i]
        return out.toByteArray()
    }

    private fun place(all: ByteArray) {
        var i = 0
        var right = size - 1
        while (right >= 1) {
            if (right == 6) right = 5
            for (v in 0 until size) for (j in 0..1) {
                val x = right - j
                val y = if ((right + 1) and 2 == 0) size - 1 - v else v
                if (!fixed[y][x] && i < all.size * 8) { on[y][x] = all[i ushr 3].toInt() ushr (7 - (i and 7)) and 1 != 0; i++ }
            }
            right -= 2
        }
    }

    private fun hit(mask: Int, x: Int, y: Int) = when (mask) {
        0 -> (x + y) % 2; 1 -> y % 2; 2 -> x % 3; 3 -> (x + y) % 3
        4 -> (x / 3 + y / 2) % 2; 5 -> x * y % 2 + x * y % 3
        6 -> (x * y % 2 + x * y % 3) % 2; else -> ((x + y) % 2 + x * y % 3) % 2
    } == 0

    /** How hard the picture is to read. The mask with the lowest number wins. */
    private fun penalty(): Int {
        var sum = 0
        for (turned in listOf(false, true)) for (a in 0 until size) {
            fun at(b: Int) = if (turned) on[b][a] else on[a][b]
            var run = 1
            for (b in 1..size) {
                if (b < size && at(b) == at(b - 1)) run++ else { if (run >= 5) sum += run - 2; run = 1 }
            }
            for (b in 0..size - 11) if (LOOKALIKE.any { p -> (0..10).all { at(b + it) == p[it] } }) sum += 40
        }
        for (y in 0 until size - 1) for (x in 0 until size - 1)
            if (on[y][x] == on[y][x + 1] && on[y][x] == on[y + 1][x] && on[y][x] == on[y + 1][x + 1]) sum += 3
        val black = on.sumOf { r -> r.count { it } }
        return sum + abs(black * 20 - size * size * 10) / (size * size) * 10
    }

    companion object {
        private val ECC = intArrayOf(0, 10, 16, 26, 18, 24, 16, 18, 22, 22, 26)
        private val BLOCKS = intArrayOf(0, 1, 1, 1, 2, 2, 4, 4, 4, 5, 5)
        private val ALIGN = arrayOf(intArrayOf(), intArrayOf(), intArrayOf(6, 18), intArrayOf(6, 22), intArrayOf(6, 26), intArrayOf(6, 30),
            intArrayOf(6, 34), intArrayOf(6, 22, 38), intArrayOf(6, 24, 42), intArrayOf(6, 26, 46), intArrayOf(6, 28, 50))
        private val LOOKALIKE = listOf("10111010000", "00001011101").map { p -> BooleanArray(11) { p[it] == '1' } }

        private fun modules(v: Int): Int {
            var n = (16 * v + 128) * v + 64
            if (v >= 2) { val a = v / 7 + 2; n -= (25 * a - 10) * a - 55; if (v >= 7) n -= 36 }
            return n
        }

        /** Null if [text] is too long. */
        fun of(text: String): Qr? {
            val bytes = text.toByteArray()
            val v = (1..10).firstOrNull { 4 + (if (it < 10) 8 else 16) + bytes.size * 8 <= room(it) * 8 } ?: return null
            val bits = ArrayList<Boolean>()
            fun put(value: Int, n: Int) { for (i in n - 1 downTo 0) bits += value ushr i and 1 != 0 }
            put(4, 4)
            put(bytes.size, if (v < 10) 8 else 16)
            for (b in bytes) put(b.toInt() and 255, 8)
            put(0, min(4, room(v) * 8 - bits.size))
            while (bits.size % 8 != 0) bits += false
            val data = ByteArray(room(v)) { if ((it - bits.size / 8) % 2 == 0) 0xEC.toByte() else 0x11 }
            for (i in 0 until bits.size / 8) data[i] = (0..7).fold(0) { a, k -> a * 2 + if (bits[i * 8 + k]) 1 else 0 }.toByte()
            return Qr(v, data)
        }

        private fun room(v: Int) = modules(v) / 8 - ECC[v] * BLOCKS[v]

        // Reed-Solomon over GF(256) with 0x11D.
        private fun times(x: Int, y: Int): Int {
            var z = 0
            for (i in 7 downTo 0) { z = (z shl 1) xor ((z ushr 7) * 0x11D); z = z xor ((y ushr i and 1) * x) }
            return z
        }

        private fun divisor(n: Int): IntArray {
            val r = IntArray(n).also { it[n - 1] = 1 }
            var root = 1
            repeat(n) {
                for (j in 0 until n) { r[j] = times(r[j], root); if (j + 1 < n) r[j] = r[j] xor r[j + 1] }
                root = times(root, 2)
            }
            return r
        }

        private fun remainder(data: ByteArray, divisor: IntArray): ByteArray {
            val r = IntArray(divisor.size)
            for (b in data) {
                val f = (b.toInt() and 255) xor r[0]
                r.copyInto(r, 0, 1); r[r.size - 1] = 0
                for (i in r.indices) r[i] = r[i] xor times(divisor[i], f)
            }
            return ByteArray(r.size) { r[it].toByte() }
        }
    }
}
