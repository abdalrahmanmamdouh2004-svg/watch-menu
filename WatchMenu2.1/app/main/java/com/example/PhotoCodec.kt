package com.example

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Compresses a cover for the watch to under a kilobyte, as a real picture: 8 x 8 cosine-transform blocks of Y, Cb, Cr
 * (colour at half size) and an adaptive binary range coder. First all block averages, then the detail group by group.
 * The watch app's photo.rs unpacks it and mirrors this file exactly: a change here needs the same change there.
 */
object PhotoCodec {
    /** The longest picture the watch accepts. Seven messages, one fewer than the old block pictures took. */
    const val MAX_BYTES = 833
    private const val Q_MIN = 6
    private const val Q_MAX = 2048
    private const val LEVEL_MAX = 2047

    class Packed(val q: Int, val data: ByteArray)

    private val basis = Array(8) { u ->
        DoubleArray(8) { x -> (if (u == 0) sqrt(0.5) else 1.0) * 0.5 * cos((2 * x + 1) * u * Math.PI / 16) }
    }
    private val zigzag = intArrayOf(
        0, 1, 8, 16, 9, 2, 3, 10, 17, 24, 32, 25, 18, 11, 4, 5, 12, 19, 26, 33, 40, 48, 41, 34, 27, 20, 13, 6, 7, 14,
        21, 28, 35, 42, 49, 56, 57, 50, 43, 36, 29, 22, 15, 23, 30, 37, 44, 51, 58, 59, 52, 45, 38, 31, 39, 46, 53,
        60, 61, 54, 47, 55, 62, 63
    )

    private fun band(p: Int) = when {
        p <= 2 -> 0
        p <= 5 -> 1
        p <= 9 -> 2
        p <= 14 -> 3
        p <= 21 -> 4
        p <= 35 -> 5
        else -> 6
    }

    private fun step(q: Int, chroma: Boolean, f: Int): Int {
        val w = if (f == 0) (if (chroma) 12 else 10) else if (chroma) 14 + 4 * f else 16 + 3 * f
        return maxOf(1, (q * w + 8) / 16)
    }

    /** One transformed block: its plane (0 Y, 1 Cb, 2 Cr), place, and coefficients row by row. */
    private class Block(val plane: Int, val x: Int, val y: Int, val f: DoubleArray)

    /** [argb] is a [width] x [height] picture, row by row. The finest quality that fits [limit] bytes. */
    fun pack(argb: IntArray, width: Int, height: Int, limit: Int = MAX_BYTES): Packed? {
        require(argb.size >= width * height)
        val blocks = transform(argb, width, height)
        var low = Q_MIN
        var high = Q_MAX
        var best: Packed? = null
        while (low <= high) {
            val q = (low + high) / 2
            val data = encode(blocks, (width + 15) / 16, (height + 15) / 16, q)
            if (data.size <= limit) {
                best = Packed(q, data)
                high = q - 1
            } else {
                low = q + 1
            }
        }
        return best
    }

    /**
     * A sender's picture for Watch Replies. Its decoder (avatar.rs) differs from the cover art one: each block is
     * sent whole (average, then detail) before the next, and its coefficients are column by column.
     */
    fun packAvatar(argb: IntArray, side: Int, limit: Int): Packed? {
        val blocks = transform(argb, side, side).map { b ->
            Block(b.plane, b.x, b.y, DoubleArray(64) { b.f[(it % 8) * 8 + it / 8] })
        }
        var low = Q_MIN
        var high = Q_MAX
        var best: Packed? = null
        while (low <= high) {
            val q = (low + high) / 2
            val data = encode(blocks, side / 16, side / 16, q, interleaved = true)
            if (data.size <= limit) {
                best = Packed(q, data)
                high = q - 1
            } else {
                low = q + 1
            }
        }
        return best
    }

    private fun transform(argb: IntArray, width: Int, height: Int): List<Block> {
        val w = (width + 15) / 16 * 16
        val h = (height + 15) / 16 * 16
        val luma = DoubleArray(w * h)
        val cbFull = DoubleArray(w * h)
        val crFull = DoubleArray(w * h)
        for (y in 0 until h) for (x in 0 until w) {
            // beyond the picture the edge pixels repeat
            val c = argb[minOf(y, height - 1) * width + minOf(x, width - 1)]
            val r = (c shr 16) and 255
            val g = (c shr 8) and 255
            val b = c and 255
            val i = y * w + x
            luma[i] = 0.299 * r + 0.587 * g + 0.114 * b
            cbFull[i] = -0.168736 * r - 0.331264 * g + 0.5 * b + 128
            crFull[i] = 0.5 * r - 0.418688 * g - 0.081312 * b + 128
        }
        fun half(c: DoubleArray) = DoubleArray(w * h / 4) {
            val x = it % (w / 2) * 2
            val y = it / (w / 2) * 2
            (c[y * w + x] + c[y * w + x + 1] + c[(y + 1) * w + x] + c[(y + 1) * w + x + 1]) / 4
        }
        val planes = arrayOf(luma, half(cbFull), half(crFull))
        val temp = DoubleArray(64)
        fun block(p: Int, bx: Int, by: Int): Block {
            val src = planes[p]
            val across = if (p == 0) w else w / 2
            for (u in 0 until 8) for (x in 0 until 8) {
                var sum = 0.0
                for (y in 0 until 8) sum += basis[u][y] * (src[(by * 8 + y) * across + bx * 8 + x] - 128)
                temp[u * 8 + x] = sum
            }
            val f = DoubleArray(64)
            for (u in 0 until 8) for (v in 0 until 8) {
                var sum = 0.0
                for (x in 0 until 8) sum += temp[u * 8 + x] * basis[v][x]
                f[u * 8 + v] = sum
            }
            return Block(p, bx, by, f)
        }
        val list = ArrayList<Block>()
        for (gy in 0 until h / 16) for (gx in 0 until w / 16) {
            for (k in 0 until 4) list.add(block(0, gx * 2 + (k and 1), gy * 2 + (k shr 1)))
            list.add(block(1, gx, gy))
            list.add(block(2, gx, gy))
        }
        return list
    }

    private class Coder {
        private var low = 0L
        private var range = 0xFFFFFFFFL
        private var cache = 0
        private var waiting = 1
        private val out = java.io.ByteArrayOutputStream(1024)

        private fun shift() {
            if (low < 0xFF000000L || low >= 0x100000000L) {
                val carry = (low shr 32).toInt()
                var next = cache
                do {
                    out.write((next + carry) and 255)
                    next = 255
                } while (--waiting != 0)
                cache = ((low shr 24) and 255).toInt()
            }
            waiting++
            low = (low and 0xFFFFFFL) shl 8
        }

        private fun refill() {
            while (range < (1L shl 24)) {
                range = range shl 8
                shift()
            }
        }

        fun bit(p: IntArray, i: Int, one: Boolean) {
            val bound = (range shr 11) * p[i]
            if (!one) {
                range = bound
                p[i] += (2048 - p[i]) shr 4
            } else {
                low += bound
                range -= bound
                p[i] -= p[i] shr 4
            }
            refill()
        }

        fun flat(one: Boolean) {
            range = range shr 1
            if (one) low += range
            refill()
        }

        /** A number from 0 up: its length in ones (with odds), then its bits. */
        fun number(p: IntArray, base: Int, value: Int) {
            val v = value + 1
            val n = 31 - Integer.numberOfLeadingZeros(v)
            for (k in 0 until n) bit(p, base + minOf(k, 11), true)
            if (n < 12) bit(p, base + minOf(n, 11), false)
            for (k in n - 1 downTo 0) flat((v shr k) and 1 == 1)
        }

        /** The stream, without the first byte (it is always 0). */
        fun finish(): ByteArray {
            repeat(5) { shift() }
            val all = out.toByteArray()
            return all.copyOfRange(1, all.size)
        }
    }

    private fun encode(blocks: List<Block>, groupsX: Int, groupsY: Int, q: Int, interleaved: Boolean = false): ByteArray {
        fun odds(n: Int) = IntArray(n) { 1024 }
        val dcZero = odds(2)
        val dcMag = odds(24)
        val more = odds(128)
        val nonzero = odds(128)
        val one = odds(14)
        val mag = odds(24)
        val coder = Coder()
        // the averages of every block, each against what its neighbours suggest
        val dc = arrayOf(
            IntArray(4 * groupsX * groupsY), IntArray(groupsX * groupsY), IntArray(groupsX * groupsY)
        )
        fun average(b: Block) {
            val k = if (b.plane > 0) 1 else 0
            val across = if (b.plane == 0) 2 * groupsX else groupsX
            val plane = dc[b.plane]
            val at = b.y * across + b.x
            val exact = b.f[0] / step(q, b.plane > 0, 0)
            val level = ((abs(exact) + 0.5).toInt() * (if (exact < 0) -1 else 1)).coerceIn(-LEVEL_MAX, LEVEL_MAX)
            plane[at] = level
            val left = if (b.x > 0) plane[at - 1] else null
            val top = if (b.y > 0) plane[at - across] else null
            val guess = when {
                left == null && top == null -> 0
                top == null -> left!!
                left == null -> top
                else -> {
                    val corner = plane[at - across - 1]
                    val high = maxOf(left, top)
                    val low = minOf(left, top)
                    if (corner >= high) low else if (corner <= low) high else left + top - corner
                }
            }
            val diff = level - guess
            coder.bit(dcZero, k, diff != 0)
            if (diff != 0) {
                coder.flat(diff < 0)
                coder.number(dcMag, k * 12, abs(diff) - 1)
            }
        }
        val levels = IntArray(64)
        fun detail(b: Block) {
            val k = if (b.plane > 0) 1 else 0
            var last = 0
            for (i in 1 until 64) {
                val z = zigzag[i]
                val exact = b.f[z] / step(q, b.plane > 0, z / 8 + z % 8)
                // small values lean towards zero: a little less exact, far fewer bytes
                val size = minOf((abs(exact) + 0.38).toInt(), LEVEL_MAX)
                levels[i] = if (exact < 0) -size else size
                if (size != 0) last = i
            }
            var i = 1
            var ask = true
            while (i < 64) {
                if (ask) {
                    coder.bit(more, k * 64 + i, i <= last)
                    if (i > last) break
                }
                val v = levels[i]
                if (i < 63) {
                    coder.bit(nonzero, k * 64 + i, v != 0)
                    if (v == 0) {
                        i++
                        ask = false
                        continue
                    }
                }
                coder.flat(v < 0)
                coder.bit(one, k * 7 + band(i), abs(v) > 1)
                if (abs(v) > 1) coder.number(mag, k * 12, abs(v) - 2)
                i++
                ask = true
            }
        }
        if (interleaved) {
            for (b in blocks) { average(b); detail(b) }
        } else {
            for (b in blocks) average(b)
            for (b in blocks) detail(b)
        }
        return coder.finish()
    }
}
