package app.starfollower.processing

import kotlin.math.max
import kotlin.math.min

/**
 * Frame calibration: black level, master dark subtraction, hot/warm pixel repair and the
 * lens-shading (vignetting + colour shading) flat derived from the camera's own calibration.
 */
object Calibration {

    /**
     * Converts a RAW_SENSOR buffer to normalised floats: `(raw - black) / (white - black)`, then
     * subtracts [dark] (already normalised) and repairs [hotPixels].
     */
    fun calibrate(
        raw: ShortArray,
        meta: FrameMeta,
        out: FloatArray,
        dark: FloatArray? = null,
        darkScale: Float = 1f,
        hotPixels: IntArray? = null,
    ) {
        val w = meta.width
        val h = meta.height
        val bl = meta.blackLevel
        val inv = FloatArray(4) { 1f / max(1f, meta.whiteLevel - bl[it]) }
        Parallel.rows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val row = y * w
                val t = (y and 1) shl 1
                for (x in 0 until w) {
                    val i = row + x
                    val k = t or (x and 1)
                    var v = ((raw[i].toInt() and 0xFFFF) - bl[k]) * inv[k]
                    if (dark != null) v -= dark[i] * darkScale
                    out[i] = v
                }
            }
        }
        if (hotPixels != null) repairPixels(out, w, h, meta.cfa, hotPixels)
    }

    /** Replaces each listed pixel with the median of its same-colour neighbours. */
    fun repairPixels(data: FloatArray, w: Int, h: Int, cfa: CfaPattern, pixels: IntArray) {
        val nb = FloatArray(8)
        for (i in pixels) {
            val x = i % w
            val y = i / w
            val n = sameColorNeighbours(data, w, h, cfa, x, y, nb)
            if (n > 0) data[i] = Stats.medianInPlace(nb, n)
        }
    }

    /** Collects same-colour neighbours (diagonals for green, ±2 for red/blue). Returns count. */
    fun sameColorNeighbours(data: FloatArray, w: Int, h: Int, cfa: CfaPattern, x: Int, y: Int, out: FloatArray): Int {
        var n = 0
        val green = cfa.colorAt(x, y) == 1 && cfa != CfaPattern.MONO
        if (green) {
            for (dy in intArrayOf(-1, 1)) for (dx in intArrayOf(-1, 1)) {
                val xx = x + dx; val yy = y + dy
                if (xx in 0 until w && yy in 0 until h) out[n++] = data[yy * w + xx]
            }
            // Same-lattice greens too, for a more robust median.
            for ((dx, dy) in arrayOf(-2 to 0, 2 to 0, 0 to -2, 0 to 2)) {
                val xx = x + dx; val yy = y + dy
                if (xx in 0 until w && yy in 0 until h) out[n++] = data[yy * w + xx]
            }
        } else {
            for ((dx, dy) in arrayOf(-2 to 0, 2 to 0, 0 to -2, 0 to 2, -2 to -2, 2 to 2, -2 to 2, 2 to -2)) {
                val xx = x + dx; val yy = y + dy
                if (xx in 0 until w && yy in 0 until h) out[n++] = data[yy * w + xx]
            }
        }
        return n
    }

    /**
     * Hot pixels from a master dark: pixels whose dark current exceeds the global median by more
     * than [sigmas]·σ (robust) and an absolute floor.
     */
    fun hotPixelsFromDark(dark: FloatArray, sigmas: Float = 6f, absFloor: Float = 0.004f): IntArray {
        val (med, sig) = Stats.medianSigma(dark)
        val thr = med + max(sigmas * sig, absFloor)
        val list = IntArrayList()
        for (i in dark.indices) if (dark[i] > thr) list.add(i)
        return list.toArray()
    }

    /**
     * Hot pixels from two (or more) light frames without darks: a pixel is hot when, in every
     * frame, it sticks out from its same-colour neighbours while those neighbours stay at sky
     * level (a star lights its neighbours too). Stars drift between frames, hot pixels do not.
     */
    fun hotPixelsFromLights(frames: List<FloatArray>, w: Int, h: Int, cfa: CfaPattern, sigmas: Float = 8f): IntArray {
        if (frames.isEmpty()) return IntArray(0)
        var candidates: Set<Int>? = null
        for (f in frames) {
            val (_, sig) = Stats.medianSigma(f)
            val thr = max(sigmas * sig, 0.01f)
            val found = HashSet<Int>()
            val nb = FloatArray(8)
            for (y in 2 until h - 2) {
                val row = y * w
                for (x in 2 until w - 2) {
                    val v = f[row + x]
                    val n = sameColorNeighbours(f, w, h, cfa, x, y, nb)
                    var nmax = Float.NEGATIVE_INFINITY
                    for (k in 0 until n) if (nb[k] > nmax) nmax = nb[k]
                    val med = Stats.medianInPlace(nb, n)
                    if (v - med > thr && (nmax - med) < 0.25f * (v - med)) found.add(row + x)
                }
            }
            candidates = candidates?.intersect(found) ?: found
            if (candidates.isEmpty()) break
        }
        return candidates!!.sorted().toIntArray()
    }

    /**
     * Expands Camera2's lens shading gain map (rows × cols × [R, Geven, Godd, B]) to a per-pixel
     * gain for the CFA frame and applies it with [strength] (1 = full flat-field, 0 = none).
     */
    fun applyShadingMap(img: CfaImage, gains: FloatArray, cols: Int, rows: Int, strength: Float = 1f) {
        if (cols < 2 || rows < 2 || strength <= 0f) return
        val w = img.width
        val h = img.height
        val data = img.data
        val sx = (cols - 1).toFloat() / max(1, w - 1)
        val sy = (rows - 1).toFloat() / max(1, h - 1)
        Parallel.rows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val gy = y * sy
                val r0 = min(rows - 2, gy.toInt())
                val fy = gy - r0
                for (x in 0 until w) {
                    val ch = img.cfa.shadingChannelAt(x, y)
                    val gx = x * sx
                    val c0 = min(cols - 2, gx.toInt())
                    val fx = gx - c0
                    val g00 = gains[(r0 * cols + c0) * 4 + ch]
                    val g01 = gains[(r0 * cols + c0 + 1) * 4 + ch]
                    val g10 = gains[((r0 + 1) * cols + c0) * 4 + ch]
                    val g11 = gains[((r0 + 1) * cols + c0 + 1) * 4 + ch]
                    var g = (g00 * (1 - fx) + g01 * fx) * (1 - fy) + (g10 * (1 - fx) + g11 * fx) * fy
                    if (strength != 1f) g = 1f + (g - 1f) * strength
                    data[y * w + x] *= g
                }
            }
        }
    }

    /** 2×2 superpixel luminance (mean of the four CFA sites), size (w/2)×(h/2). */
    fun superpixelLuma(data: FloatArray, w: Int, h: Int, out: FloatArray = FloatArray((w / 2) * (h / 2))): FloatArray {
        val ow = w / 2
        val oh = h / 2
        Parallel.rows(oh) { y0, y1 ->
            for (y in y0 until y1) {
                val r0 = (2 * y) * w
                val r1 = r0 + w
                for (x in 0 until ow) {
                    val c = 2 * x
                    out[y * ow + x] = 0.25f * (data[r0 + c] + data[r0 + c + 1] + data[r1 + c] + data[r1 + c + 1])
                }
            }
        }
        return out
    }

    /** 2×2 superpixel debayer into half-resolution RGB (fast, noise-friendly). */
    fun superpixelRgb(data: FloatArray, w: Int, h: Int, cfa: CfaPattern): RgbImage {
        val ow = w / 2
        val oh = h / 2
        val img = RgbImage(ow, oh)
        Parallel.rows(oh) { y0, y1 ->
            for (y in y0 until y1) {
                for (x in 0 until ow) {
                    var r = 0f; var g = 0f; var b = 0f
                    for (t in 0 until 4) {
                        val xx = 2 * x + (t and 1)
                        val yy = 2 * y + (t shr 1)
                        val v = data[yy * w + xx]
                        when (cfa.colorAt(xx, yy)) { 0 -> r += v; 1 -> g += v; else -> b += v }
                    }
                    val o = y * ow + x
                    if (cfa == CfaPattern.MONO) { val m = g / 4f; img.r[o] = m; img.g[o] = m; img.b[o] = m }
                    else { img.r[o] = r; img.g[o] = g * 0.5f; img.b[o] = b }
                }
            }
        }
        return img
    }
}

/** Minimal growable int list (avoids boxing). */
class IntArrayList(initial: Int = 64) {
    private var a = IntArray(initial)
    var size = 0
        private set
    fun add(v: Int) { if (size == a.size) a = a.copyOf(a.size * 2); a[size++] = v }
    operator fun get(i: Int) = a[i]
    fun toArray(): IntArray = a.copyOf(size)
}
