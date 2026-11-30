package app.starfollower.processing

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Light-pollution / sky-glow gradient removal (an automatic "ABE"/"DBE"): samples the sky
 * background on a grid, rejecting stars, nebulosity and the Milky Way iteratively, fits a smooth
 * 2-D polynomial per channel and subtracts it. Fitting per channel also neutralises the
 * background colour (orange sodium glow becomes neutral dark grey).
 */
object BackgroundExtraction {

    data class Params(
        val degree: Int = 2,
        val gridX: Int = 24,
        val iterations: Int = 5,
        val rejectHighSigma: Float = 1.5f,
        val rejectLowSigma: Float = 3f,
    )

    class Model(val coeffs: Array<DoubleArray>, val degree: Int, val w: Int, val h: Int, val samples: Int) {
        fun eval(c: Int, x: Float, y: Float): Float {
            val u = (2.0 * x / w - 1.0); val v = (2.0 * y / h - 1.0)
            val t = terms(u, v, degree)
            var s = 0.0
            for (k in t.indices) s += coeffs[c][k] * t[k]
            return s.toFloat()
        }
    }

    fun terms(u: Double, v: Double, degree: Int): DoubleArray {
        val out = ArrayList<Double>()
        for (d in 0..degree) for (i in 0..d) {
            val j = d - i
            out.add(Math.pow(u, i.toDouble()) * Math.pow(v, j.toDouble()))
        }
        return out.toDoubleArray()
    }

    /**
     * Fits the model on [img] where [skyWeight] (0..1 per pixel, null = all sky) is > 0.5, and
     * subtracts it. Ground pixels get the median sky-glow level removed instead of the
     * extrapolated polynomial (which is unconstrained there). Returns the fitted model.
     */
    fun subtract(img: RgbImage, skyWeight: FloatArray? = null, p: Params = Params()): Model? {
        val model = fit(img, skyWeight, p) ?: return null
        applyModel(img, model, groundOffsets(model), skyWeight)
        return model
    }

    /** Ground offset per channel: the median model value across the frame. */
    fun groundOffsets(model: Model): FloatArray = FloatArray(3) { c ->
        val vals = FloatArray(64); var n = 0
        for (gy in 0 until 8) for (gx in 0 until 8) vals[n++] = model.eval(c, (gx + 0.5f) * model.w / 8, (gy + 0.5f) * model.h / 8)
        Stats.medianInPlace(vals, n)
    }

    /**
     * Subtracts [model] from [img]. [img] may be a band of a larger image at [scale]× the model's
     * resolution whose first row is row [rowOffset] of that image.
     */
    fun applyModel(img: RgbImage, model: Model, groundOffset: FloatArray, skyWeight: FloatArray?, scale: Float = 1f, rowOffset: Int = 0) {
        val w = img.width; val h = img.height
        val chans = img.channels()
        // Evaluate on a coarse grid and interpolate (the model is smooth) to stay fast.
        val step = 16
        val gw = w / step + 2; val gh = h / step + 2
        fun mx(x: Int) = ((x + 0.5f) / scale - 0.5f)
        fun my(y: Int) = ((y + rowOffset + 0.5f) / scale - 0.5f)
        for (c in 0 until 3) {
            val grid = FloatArray(gw * gh)
            for (gy in 0 until gh) for (gx in 0 until gw) grid[gy * gw + gx] = model.eval(c, mx(gx * step), my(gy * step))
            val ch = chans[c]
            Parallel.rows(h) { y0, y1 ->
                for (y in y0 until y1) {
                    val gy = y / step; val fy = (y % step) / step.toFloat()
                    for (x in 0 until w) {
                        val gx = x / step; val fx = (x % step) / step.toFloat()
                        val o = gy * gw + gx
                        val m = (grid[o] * (1 - fx) + grid[o + 1] * fx) * (1 - fy) + (grid[o + gw] * (1 - fx) + grid[o + gw + 1] * fx) * fy
                        val i = y * w + x
                        val s = skyWeight?.get(i) ?: 1f
                        ch[i] -= s * m + (1 - s) * groundOffset[c]
                    }
                }
            }
        }
    }

    fun fit(img: RgbImage, skyWeight: FloatArray?, p: Params): Model? {
        val w = img.width; val h = img.height
        val gx = p.gridX
        val gy = max(2, (gx * h / w.toFloat()).toInt())
        val cw = w / gx; val chh = h / gy
        val sx = ArrayList<Double>(); val sy = ArrayList<Double>()
        val sv = Array(3) { ArrayList<Double>() }
        val chans = img.channels()
        val buf = FloatArray(cw * chh)
        for (j in 0 until gy) for (i in 0 until gx) {
            val x0 = i * cw; val y0 = j * chh
            var ok = true
            val med = FloatArray(3)
            for (c in 0 until 3) {
                var n = 0
                var y = y0
                while (y < y0 + chh) {
                    var x = x0
                    while (x < x0 + cw) {
                        val idx = y * w + x
                        val v = chans[c][idx]
                        if (!v.isNaN() && (skyWeight == null || skyWeight[idx] > 0.5f)) buf[n++] = v
                        x += 2
                    }
                    y += 2
                }
                if (n < (cw * chh / 4) * 0.5) { ok = false; break }
                // Median of the lower 70 % excludes stars inside the cell.
                val k = (n * 0.35).toInt()
                med[c] = Stats.select(buf, n, k)
            }
            if (!ok) continue
            sx.add((x0 + cw / 2.0)); sy.add((y0 + chh / 2.0))
            for (c in 0 until 3) sv[c].add(med[c].toDouble())
        }
        val nTerms = terms(0.0, 0.0, p.degree).size
        if (sx.size < nTerms * 2) return null
        val keep = BooleanArray(sx.size) { true }
        var coeffs = Array(3) { DoubleArray(nTerms) }
        for (iter in 0 until p.iterations) {
            val rows = ArrayList<DoubleArray>()
            val idx = ArrayList<Int>()
            for (k in sx.indices) if (keep[k]) {
                rows.add(terms(2 * sx[k] / w - 1, 2 * sy[k] / h - 1, p.degree)); idx.add(k)
            }
            if (rows.size < nTerms + 2) break
            coeffs = Array(3) { c -> LeastSquares.fit(rows, DoubleArray(idx.size) { sv[c][idx[it]] }) ?: return null }
            // Residuals on luminance-like sum.
            val res = DoubleArray(sx.size)
            var s2 = 0.0; var cnt = 0
            for (k in sx.indices) {
                val t = terms(2 * sx[k] / w - 1, 2 * sy[k] / h - 1, p.degree)
                var r = 0.0
                for (c in 0 until 3) { var m = 0.0; for (q in t.indices) m += coeffs[c][q] * t[q]; r += sv[c][k] - m }
                res[k] = r
                if (keep[k]) { s2 += r * r; cnt++ }
            }
            val sd = sqrt(s2 / max(1, cnt - 1))
            var changed = false
            for (k in sx.indices) {
                val nk = res[k] < p.rejectHighSigma * sd && res[k] > -p.rejectLowSigma * sd
                if (nk != keep[k]) { keep[k] = nk; changed = true }
            }
            if (!changed) break
        }
        return Model(coeffs, p.degree, w, h, keep.count { it })
    }

    /** Subtracts per-channel sky medians so the background is neutral and sits at ~0. */
    fun neutralize(img: RgbImage, skyWeight: FloatArray? = null): FloatArray {
        val chans = img.channels()
        val meds = FloatArray(3) { c ->
            Stats.medianSigma(chans[c], mask = skyWeight?.let { sw -> { i: Int -> sw[i] > 0.5f } }).first
        }
        subtractOffsets(img, meds)
        return meds
    }

    fun subtractOffsets(img: RgbImage, offsets: FloatArray) {
        val chans = img.channels()
        for (c in 0 until 3) { val ch = chans[c]; val m = offsets[c]; for (i in ch.indices) ch[i] -= m }
    }

    @Suppress("unused")
    private fun clamp(v: Int, lo: Int, hi: Int) = min(hi, max(lo, v))
}
