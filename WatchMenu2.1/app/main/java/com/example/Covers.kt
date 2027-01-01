package com.example

import android.content.Context
import java.io.File
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.security.MessageDigest
import kotlin.math.hypot
import kotlin.math.sqrt

/**
 * Turns a cover into a short list of rectangles for the watch, which draws each one as a coloured box and has room for
 * only so many. The rectangles are painted in order, each over the ones before it, so a thin line (a clock's ring, an
 * outline) can lie on a big flat area instead of cutting it into pieces. Each step adds the rectangle that makes the
 * picture look most like the cover, counting edges and fine contrast for more than flat colour.
 */
object CoverFit {
    /**
     * `x, y, width, height` (grid squares) and the RGB565 colour of each rectangle, in painting order; null on a
     * failure. [px] is an [n] wide, [rows] tall picture, row by row. [fine] (podcasts) spends a little longer to
     * get more detail out of the same number of rectangles.
     */
    fun rects(px: IntArray, n: Int, rows: Int, budget: Int, fine: Boolean = false): List<IntArray>? = try {
        build(px, n, rows, budget, fine)
    } catch (e: Exception) {
        AppLogger.logError("Covers", "fit", e)
        null
    }

    private fun build(px: IntArray, n: Int, rows: Int, budget: Int, fine: Boolean): List<IntArray> {
        val size = n * rows
        val m = n + 1
        val cells = m * (rows + 1)
        // the colours, with the channels weighted like the eye sees them
        val cw0 = 1.0
        val cw1 = 1.4
        val cw2 = 0.8
        val t0 = DoubleArray(size)
        val t1 = DoubleArray(size)
        val t2 = DoubleArray(size)
        for (i in 0 until size) {
            val c = px[i]
            t0[i] = ((c shr 11) and 31) * 255 / 31 * cw0
            t1[i] = ((c shr 5) and 63) * 255 / 63 * cw1
            t2[i] = (c and 31) * 255 / 31 * cw2
        }
        val lum = DoubleArray(size) { t0[it] + t1[it] + t2[it] }

        // how much each pixel counts: more on edges and on fine contrast
        val grad = DoubleArray(size)
        var gradMax = 0.0
        for (y in 0 until rows) for (x in 0 until n) {
            val gx = when (x) {
                0 -> lum[y * n + 1] - lum[y * n]
                n - 1 -> lum[y * n + n - 1] - lum[y * n + n - 2]
                else -> (lum[y * n + x + 1] - lum[y * n + x - 1]) / 2
            }
            val gy = when (y) {
                0 -> lum[n + x] - lum[x]
                rows - 1 -> lum[(rows - 1) * n + x] - lum[(rows - 2) * n + x]
                else -> (lum[(y + 1) * n + x] - lum[(y - 1) * n + x]) / 2
            }
            grad[y * n + x] = hypot(gx, gy)
            if (grad[y * n + x] > gradMax) gradMax = grad[y * n + x]
        }
        val high = DoubleArray(size)
        var highMax = 0.0
        for (y in 0 until rows) for (x in 0 until n) {
            var sum = 0.0
            for (dy in -2..2) for (dx in -2..2) {
                var yy = y + dy
                var xx = x + dx
                if (yy < 0) yy = -yy - 1
                if (yy >= rows) yy = 2 * rows - yy - 1
                if (xx < 0) xx = -xx - 1
                if (xx >= n) xx = 2 * n - xx - 1
                sum += lum[yy * n + xx]
            }
            high[y * n + x] = kotlin.math.abs(lum[y * n + x] - sum / 25)
            if (high[y * n + x] > highMax) highMax = high[y * n + x]
        }
        val weight = DoubleArray(size)
        for (y in 0 until rows) for (x in 0 until n) {
            var near = 0.0
            for (dy in -1..1) for (dx in -1..1) {
                val yy = (y + dy).coerceIn(0, rows - 1)
                val xx = (x + dx).coerceIn(0, n - 1)
                if (grad[yy * n + xx] > near) near = grad[yy * n + xx]
            }
            val a = near / (gradMax + 1e-9)
            val b = high[y * n + x] / (highMax + 1e-9)
            weight[y * n + x] = 1.0 + 100.0 * sqrt(maxOf(a, b))
        }

        // running sums over any rectangle: weights, weighted colours, weighted squares
        val wi = DoubleArray(cells)
        val i0 = DoubleArray(cells)
        val i1 = DoubleArray(cells)
        val i2 = DoubleArray(cells)
        val sq = DoubleArray(cells)
        fun integral(out: DoubleArray, value: (Int) -> Double) {
            for (y in 0 until rows) for (x in 0 until n) {
                out[(y + 1) * m + x + 1] = value(y * n + x) + out[(y + 1) * m + x] + out[y * m + x + 1] - out[y * m + x]
            }
        }
        integral(wi) { weight[it] }
        integral(i0) { weight[it] * t0[it] }
        integral(i1) { weight[it] * t1[it] }
        integral(i2) { weight[it] * t2[it] }
        integral(sq) { weight[it] * (t0[it] * t0[it] + t1[it] * t1[it] + t2[it] * t2[it]) }
        fun sum(a: DoubleArray, x0: Int, y0: Int, x1: Int, y1: Int) =
            a[y1 * m + x1] - a[y0 * m + x1] - a[y1 * m + x0] + a[y0 * m + x0]

        // the rectangles tried: every small one anywhere, and bigger ones on even lines (keeps the search quick)
        fun spans(length: Int): Pair<IntArray, IntArray> {
            val from = ArrayList<Int>()
            val to = ArrayList<Int>()
            for (a in 0 until length) for (b in a + 1..length) {
                if (b - a <= 6 || (a % 2 == 0 && b % 2 == 0)) { from.add(a); to.add(b) }
            }
            return from.toIntArray() to to.toIntArray()
        }
        val (lo, hi) = spans(n)      // across
        val (top, bottom) = spans(rows) // down
        val k = lo.size
        val kv = top.size
        // the error left inside each candidate once it is painted in its own average colour
        val base = DoubleArray(kv * k)
        for (j in 0 until kv) for (i in 0 until k) {
            val w = sum(wi, lo[i], top[j], hi[i], bottom[j])
            val r = sum(i0, lo[i], top[j], hi[i], bottom[j])
            val g = sum(i1, lo[i], top[j], hi[i], bottom[j])
            val b = sum(i2, lo[i], top[j], hi[i], bottom[j])
            base[j * k + i] = sum(sq, lo[i], top[j], hi[i], bottom[j]) - (r * r + g * g + b * b) / w
        }

        val c0 = DoubleArray(size)
        val c1 = DoubleArray(size)
        val c2 = DoubleArray(size)
        val ei = DoubleArray(cells)
        /** The rectangle (left, top, right, bottom) that would improve the canvas most, painted on top; null if none. */
        fun best(): IntArray? {
            // the error the picture has right now, as running sums
            for (y in 0 until rows) for (x in 0 until n) {
                val d0 = t0[y * n + x] - c0[y * n + x]
                val d1 = t1[y * n + x] - c1[y * n + x]
                val d2 = t2[y * n + x] - c2[y * n + x]
                ei[(y + 1) * m + x + 1] = weight[y * n + x] * (d0 * d0 + d1 * d1 + d2 * d2) +
                    ei[(y + 1) * m + x] + ei[y * m + x + 1] - ei[y * m + x]
            }
            var most = 1e-6
            var bj = -1
            var bi = -1
            for (j in 0 until kv) {
                val r0 = top[j] * m
                val r1 = bottom[j] * m
                for (i in 0 until k) {
                    val x0 = lo[i]
                    val x1 = hi[i]
                    val gain = ei[r1 + x1] - ei[r0 + x1] - ei[r1 + x0] + ei[r0 + x0] - base[j * k + i]
                    if (gain > most) { most = gain; bj = j; bi = i }
                }
            }
            return if (bj < 0) null else intArrayOf(lo[bi], top[bj], hi[bi], bottom[bj])
        }
        fun colour565(a0: Double, a1: Double, a2: Double): Int {
            val r = Math.round((a0 / cw0).coerceIn(0.0, 255.0) * 31 / 255).toInt()
            val g = Math.round((a1 / cw1).coerceIn(0.0, 255.0) * 63 / 255).toInt()
            val b = Math.round((a2 / cw2).coerceIn(0.0, 255.0) * 31 / 255).toInt()
            return (r shl 11) or (g shl 5) or b
        }

        var result = ArrayList<IntArray>()
        for (step in 0 until budget) {
            // a fine picture starts with one rectangle over everything, so no square can be left empty
            val q = (if (fine && step == 0) intArrayOf(0, 0, n, rows) else best()) ?: break
            val (x0, y0, x1, y1) = q
            val w = sum(wi, x0, y0, x1, y1)
            val a0 = sum(i0, x0, y0, x1, y1) / w
            val a1 = sum(i1, x0, y0, x1, y1) / w
            val a2 = sum(i2, x0, y0, x1, y1) / w
            for (y in y0 until y1) for (x in x0 until x1) {
                c0[y * n + x] = a0; c1[y * n + x] = a1; c2[y * n + x] = a2
            }
            result.add(intArrayOf(x0, y0, x1 - x0, y1 - y0, colour565(a0, a1, a2)))
        }
        if (!fine || result.isEmpty()) return result

        // ---- more detail from the same number of rectangles ----
        // 1) a rectangle's best colour is the average of only the squares still visible after the later ones;
        // 2) the rectangle that matters least is taken out and a better one put on top, as long as that helps.
        val owner = IntArray(size)
        val under = IntArray(size)
        fun distance(p: Int, a0: Double, a1: Double, a2: Double): Double {
            val d0 = t0[p] - a0
            val d1 = t1[p] - a1
            val d2 = t2[p] - a2
            return weight[p] * (d0 * d0 + d1 * d1 + d2 * d2)
        }
        /** [error] is what is left; [cost] how much worse it gets without each rectangle. */
        class Solved(val list: ArrayList<IntArray>, val error: Double, val cost: DoubleArray)
        val bare = 1e12 // a square nothing covers must never happen
        /** Colours [shapes] by what stays visible, drops the hidden ones, and leaves the picture on the canvas. */
        fun solve(shapes: List<IntArray>): Solved {
            owner.fill(-1)
            under.fill(-1)
            shapes.forEachIndexed { index, r ->
                for (y in r[1] until r[1] + r[3]) for (x in r[0] until r[0] + r[2]) {
                    under[y * n + x] = owner[y * n + x]
                    owner[y * n + x] = index
                }
            }
            val count = shapes.size
            val sw = DoubleArray(count)
            val s0 = DoubleArray(count)
            val s1 = DoubleArray(count)
            val s2 = DoubleArray(count)
            for (p in 0 until size) {
                val o = owner[p]
                if (o < 0) continue
                sw[o] += weight[p]; s0[o] += weight[p] * t0[p]; s1[o] += weight[p] * t1[p]; s2[o] += weight[p] * t2[p]
            }
            val q0 = DoubleArray(count)
            val q1 = DoubleArray(count)
            val q2 = DoubleArray(count)
            val colours = IntArray(count)
            for (i in 0 until count) {
                // a hidden rectangle keeps its old colour (it may show again when another one is taken out)
                val c = if (sw[i] > 0) colour565(s0[i] / sw[i], s1[i] / sw[i], s2[i] / sw[i]) else shapes[i][4]
                colours[i] = c
                q0[i] = ((c shr 11) and 31) * 255 / 31 * cw0
                q1[i] = ((c shr 5) and 63) * 255 / 63 * cw1
                q2[i] = (c and 31) * 255 / 31 * cw2
            }
            var error = 0.0
            val cost = DoubleArray(count)
            for (p in 0 until size) {
                val o = owner[p]
                c0[p] = if (o < 0) 0.0 else q0[o]
                c1[p] = if (o < 0) 0.0 else q1[o]
                c2[p] = if (o < 0) 0.0 else q2[o]
                if (o < 0) { error += bare; continue }
                val now = distance(p, c0[p], c1[p], c2[p])
                error += now
                val u = under[p]
                cost[o] += if (u < 0) bare else distance(p, q0[u], q1[u], q2[u]) - now
            }
            val kept = ArrayList<IntArray>()
            val keptCost = ArrayList<Double>()
            for (i in 0 until count) {
                if (sw[i] <= 0) continue
                val r = shapes[i]
                kept.add(intArrayOf(r[0], r[1], r[2], r[3], colours[i]))
                keptCost.add(cost[i])
            }
            return Solved(kept, error, keptCost.toDoubleArray())
        }

        var current = solve(result)
        val tried = HashSet<List<Int>>()
        val stopAt = System.nanoTime() + 600_000_000L
        var failed = 0
        for (round in 0 until 200) {
            if (failed >= 24 || System.nanoTime() > stopAt) break
            var victim = -1
            if (current.list.size >= budget) {
                for (i in current.list.indices) {
                    val r = current.list[i]
                    val background = r[0] == 0 && r[1] == 0 && r[2] == n && r[3] == rows
                    if (background || r.take(4) in tried) continue
                    if (victim < 0 || current.cost[i] < current.cost[victim]) victim = i
                }
                if (victim < 0) break
            }
            val shapes = current.list.filterIndexed { i, _ -> i != victim }
            solve(shapes) // leaves the picture without the victim on the canvas
            val q = best()
            val next = q?.let { solve(shapes + listOf(intArrayOf(it[0], it[1], it[2] - it[0], it[3] - it[1], 0))) }
            if (next != null && next.error < current.error * (1 - 1e-7)) {
                current = next
                tried.clear()
                failed = 0
            } else {
                if (victim < 0) break
                tried.add(current.list[victim].take(4))
                failed++
            }
        }
        result = current.list
        return result
    }
}

/** Prepared covers (full detail, RGB565), kept on the phone so one is ready the moment the watch asks for it. */
object CoverStore {
    /** The size the watch asks for; the phone screen checks for covers saved at this size. */
    const val WATCH_EDGE = 44
    /** The grid of a 16:9 podcast cover; the watch app uses the same numbers. */
    const val WIDE_W = 64
    const val WIDE_H = 36

    /** Goes up every time a cover is saved or deleted, so screens can show which covers are ready. */
    private val _version = MutableStateFlow(0)
    val version: StateFlow<Int> = _version

    private fun file(c: Context, song: String, kind: String): File {
        val name = MessageDigest.getInstance("SHA-256").digest(song.toByteArray()).joinToString("") { "%02x".format(it) }
        return File(File(c.filesDir, "covers"), "$name-$kind")
    }

    fun has(c: Context, song: String, edge: Int): Boolean = file(c, song, "$edge").length() == edge * edge * 2L

    fun load(c: Context, song: String, edge: Int): IntArray? = read(c, song, "$edge", edge * edge)

    fun loadWide(c: Context, song: String): IntArray? = read(c, song, "wide", WIDE_W * WIDE_H)

    /** True when the cover's picture is 16:9, false when it is shown square, null when not looked at yet. */
    fun isWide(c: Context, song: String): Boolean? = try {
        file(c, song, "shape").takeIf { it.exists() }?.readText()?.let { it == "wide" }
    } catch (e: Exception) {
        AppLogger.logError("Covers", "shape", e)
        null
    }

    fun saveShape(c: Context, song: String, wide: Boolean) {
        try {
            val f = file(c, song, "shape")
            f.parentFile?.mkdirs()
            f.writeText(if (wide) "wide" else "square")
        } catch (e: Exception) {
            AppLogger.logError("Covers", "save shape", e)
        }
    }

    private fun read(c: Context, song: String, kind: String, pixels: Int): IntArray? = try {
        val f = file(c, song, kind)
        if (f.length() != pixels * 2L) null else {
            val b = f.readBytes()
            IntArray(pixels) { (b[2 * it].toInt() and 0xFF) or ((b[2 * it + 1].toInt() and 0xFF) shl 8) }
        }
    } catch (e: Exception) {
        AppLogger.logError("Covers", "load", e)
        null
    }

    /**
     * Deletes the saved covers of songs and podcasts that are no longer saved (every file whose song is not in
     * [keep]), and any half-written leftovers. Returns how many files were deleted.
     */
    fun prune(c: Context, keep: Collection<String>): Int {
        val dir = File(c.filesDir, "covers")
        val files = dir.listFiles() ?: return 0
        val wanted = keep.mapTo(HashSet()) { song ->
            MessageDigest.getInstance("SHA-256").digest(song.toByteArray()).joinToString("") { "%02x".format(it) }
        }
        var n = 0
        for (f in files) {
            val hash = f.name.substringBefore('-')
            // "cover...tmp" files are half-written saves from an interrupted write
            val stale = f.name.startsWith("cover") || hash !in wanted
            if (stale && f.delete()) n++
        }
        if (n > 0) _version.value += 1
        return n
    }

    /** A cover compressed for the watch as a real picture, kept as the quantiser (2 bytes) and the stream. */
    fun loadPhoto(c: Context, song: String, wide: Boolean): PhotoCodec.Packed? = try {
        val f = file(c, song, photoKind(wide))
        if (f.length() !in 3..(PhotoCodec.MAX_BYTES + 2).toLong()) null else {
            val b = f.readBytes()
            PhotoCodec.Packed((b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8), b.copyOfRange(2, b.size))
        }
    } catch (e: Exception) {
        AppLogger.logError("Covers", "load photo", e)
        null
    }

    fun savePhoto(c: Context, song: String, wide: Boolean, p: PhotoCodec.Packed) {
        try {
            val f = file(c, song, photoKind(wide))
            f.parentFile?.mkdirs()
            val part = File.createTempFile("cover", null, f.parentFile)
            part.writeBytes(byteArrayOf(p.q.toByte(), (p.q shr 8).toByte()) + p.data)
            if (!part.renameTo(f)) part.delete()
        } catch (e: Exception) {
            AppLogger.logError("Covers", "save photo", e)
        }
    }

    /**
     * The player's big cover, kept like the others: the quantiser, then the stream. [kind] is the watch's picture kind:
     * 2 square (112 x 112), 3 16:9 (144 x 80), 4 9:16 (64 x 112). A watch app that knows the shapes ([shapes]) has its
     * own files, so a square made for an older watch app (always cut square) is never shown for a wide cover.
     */
    private fun artFile(c: Context, song: String, kind: Int, shapes: Boolean): File = file(
        c, song,
        if (!shapes) "photo1.art112" else when (kind) { 3 -> "photo2.art144x80"; 4 -> "photo2.art64x112"; else -> "photo2.art112" }
    )

    fun loadArt(c: Context, song: String, kind: Int = 2, shapes: Boolean = false): PhotoCodec.Packed? = try {
        val f = artFile(c, song, kind, shapes)
        if (f.length() !in 3..1102L) null else {
            val b = f.readBytes()
            PhotoCodec.Packed((b[0].toInt() and 0xFF) or ((b[1].toInt() and 0xFF) shl 8), b.copyOfRange(2, b.size))
        }
    } catch (e: Exception) {
        AppLogger.logError("Covers", "load art", e)
        null
    }

    /** The saved big cover in whatever shape it was made: (kind, picture), or null when none is saved. */
    fun loadArtAny(c: Context, song: String, shapes: Boolean): Pair<Int, PhotoCodec.Packed>? {
        for (kind in if (shapes) intArrayOf(3, 4, 2) else intArrayOf(2)) {
            loadArt(c, song, kind, shapes)?.let { return kind to it }
        }
        return null
    }

    fun saveArt(c: Context, song: String, p: PhotoCodec.Packed, kind: Int = 2, shapes: Boolean = false) {
        try {
            val f = artFile(c, song, kind, shapes)
            f.parentFile?.mkdirs()
            val part = File.createTempFile("cover", null, f.parentFile)
            part.writeBytes(byteArrayOf(p.q.toByte(), (p.q shr 8).toByte()) + p.data)
            if (!part.renameTo(f)) part.delete()
        } catch (e: Exception) {
            AppLogger.logError("Covers", "save art", e)
        }
    }

    /** The number is the stream's format: a changed format must not read old files. */
    private fun photoKind(wide: Boolean) = if (wide) "photo1.wide" else "photo1.square"

    /**
     * A cover already worked out into the watch's rectangles. [kind] names the exact picture and rectangle limit.
     * Six bytes each: x, y, width, height, colour (little endian), the same as on the way to the watch.
     */
    fun loadFit(c: Context, song: String, kind: String): List<IntArray>? = try {
        val f = file(c, song, "fit.$kind")
        val length = f.length()
        if (length == 0L || length % 6 != 0L) null else {
            val b = f.readBytes()
            fun at(i: Int) = b[i].toInt() and 0xFF
            List(b.size / 6) { val o = 6 * it; intArrayOf(at(o), at(o + 1), at(o + 2), at(o + 3), at(o + 4) or (at(o + 5) shl 8)) }
        }
    } catch (e: Exception) {
        AppLogger.logError("Covers", "load fit", e)
        null
    }

    fun saveFit(c: Context, song: String, kind: String, rects: List<IntArray>) {
        try {
            val f = file(c, song, "fit.$kind")
            f.parentFile?.mkdirs()
            val b = ByteArray(6 * rects.size)
            rects.forEachIndexed { i, r ->
                for (k in 0 until 4) b[6 * i + k] = r[k].toByte()
                b[6 * i + 4] = (r[4] and 0xFF).toByte()
                b[6 * i + 5] = ((r[4] shr 8) and 0xFF).toByte()
            }
            val part = File.createTempFile("cover", null, f.parentFile)
            part.writeBytes(b)
            if (!part.renameTo(f)) part.delete()
        } catch (e: Exception) {
            AppLogger.logError("Covers", "save fit", e)
        }
    }

    fun save(c: Context, song: String, edge: Int, px: IntArray) = write(c, song, "$edge", px)

    fun saveWide(c: Context, song: String, px: IntArray) = write(c, song, "wide", px)

    private fun write(c: Context, song: String, kind: String, px: IntArray) {
        try {
            val f = file(c, song, kind)
            f.parentFile?.mkdirs()
            val b = ByteArray(px.size * 2)
            for (i in px.indices) {
                b[2 * i] = (px[i] and 0xFF).toByte()
                b[2 * i + 1] = ((px[i] shr 8) and 0xFF).toByte()
            }
            // written aside first, so a half-written file is never read
            val part = File.createTempFile("cover", null, f.parentFile)
            part.writeBytes(b)
            if (!part.renameTo(f)) part.delete() else _version.value += 1
        } catch (e: Exception) {
            AppLogger.logError("Covers", "save", e)
        }
    }
}
