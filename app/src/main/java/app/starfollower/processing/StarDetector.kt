package app.starfollower.processing

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class Star(
    val x: Double,
    val y: Double,
    val flux: Double,
    val peak: Float,
    /** Full width at half maximum, in the pixels of the image it was measured on. */
    val fwhm: Double,
    /** Signal-to-noise ratio of the peak. */
    val snr: Float,
)

/** Smoothly-varying background level and noise map, evaluated by bilinear interpolation. */
class BackgroundMap(
    val width: Int, val height: Int, val cell: Int,
    val gw: Int, val gh: Int,
    val level: FloatArray, val sigma: FloatArray,
) {
    fun levelAt(x: Int, y: Int): Float = interp(level, x, y)
    fun sigmaAt(x: Int, y: Int): Float = interp(sigma, x, y)

    private fun interp(grid: FloatArray, x: Int, y: Int): Float {
        val gx = ((x + 0.5f) / cell - 0.5f).coerceIn(0f, (gw - 1).toFloat())
        val gy = ((y + 0.5f) / cell - 0.5f).coerceIn(0f, (gh - 1).toFloat())
        val x0 = min(gw - 2, gx.toInt()).coerceAtLeast(0)
        val y0 = min(gh - 2, gy.toInt()).coerceAtLeast(0)
        if (gw < 2 || gh < 2) return grid[0]
        val fx = gx - x0
        val fy = gy - y0
        val a = grid[y0 * gw + x0]; val b = grid[y0 * gw + x0 + 1]
        val c = grid[(y0 + 1) * gw + x0]; val d = grid[(y0 + 1) * gw + x0 + 1]
        return (a * (1 - fx) + b * fx) * (1 - fy) + (c * (1 - fx) + d * fx) * fy
    }

    val globalSigma: Float get() { val s = sigma.copyOf(); return Stats.medianInPlace(s) }
    val globalLevel: Float get() { val s = level.copyOf(); return Stats.medianInPlace(s) }

    companion object {
        /** Mesh background: per-cell median and MAD-sigma, then a 3×3 median filter of the grid. */
        fun estimate(img: FloatArray, w: Int, h: Int, cell: Int = 64): BackgroundMap {
            val gw = max(1, (w + cell - 1) / cell)
            val gh = max(1, (h + cell - 1) / cell)
            val level = FloatArray(gw * gh)
            val sigma = FloatArray(gw * gh)
            Parallel.forEach(gw * gh) { gi ->
                val cx = gi % gw
                val cy = gi / gw
                val x0 = cx * cell; val x1 = min(w, x0 + cell)
                val y0 = cy * cell; val y1 = min(h, y0 + cell)
                val step = if ((x1 - x0) * (y1 - y0) > 4096) 2 else 1
                val buf = FloatArray(((x1 - x0) / step + 1) * ((y1 - y0) / step + 1))
                var n = 0
                var y = y0
                while (y < y1) {
                    var x = x0
                    while (x < x1) { val v = img[y * w + x]; if (!v.isNaN()) buf[n++] = v; x += step }
                    y += step
                }
                if (n == 0) { level[gi] = 0f; sigma[gi] = 0f; return@forEach }
                // Two-step: median, then clip the bright tail (stars) and re-estimate.
                var med = Stats.medianInPlace(buf, n)
                for (k in 0 until n) buf[k] = kotlin.math.abs(buf[k] - med)
                // buf now holds deviations; recompute from scratch for the clipped median.
                var sig = 1.4826f * Stats.medianInPlace(buf, n)
                var m = 0
                y = y0
                while (y < y1) {
                    var x = x0
                    while (x < x1) {
                        val v = img[y * w + x]
                        if (!v.isNaN() && v < med + 3 * sig + 1e-9f) buf[m++] = v
                        x += step
                    }
                    y += step
                }
                if (m > 8) {
                    med = Stats.medianInPlace(buf, m)
                    for (k in 0 until m) buf[k] = kotlin.math.abs(buf[k] - med)
                    sig = 1.4826f * Stats.medianInPlace(buf, m)
                }
                level[gi] = med
                sigma[gi] = max(sig, 1e-6f)
            }
            return BackgroundMap(w, h, cell, gw, gh, median3x3(level, gw, gh), median3x3(sigma, gw, gh))
        }

        private fun median3x3(g: FloatArray, gw: Int, gh: Int): FloatArray {
            if (gw < 3 || gh < 3) return g
            val out = FloatArray(g.size)
            val nb = FloatArray(9)
            for (y in 0 until gh) for (x in 0 until gw) {
                var n = 0
                for (dy in -1..1) for (dx in -1..1) {
                    val xx = x + dx; val yy = y + dy
                    if (xx in 0 until gw && yy in 0 until gh) nb[n++] = g[yy * gw + xx]
                }
                out[y * gw + x] = Stats.medianInPlace(nb, n)
            }
            return out
        }
    }
}

/**
 * Star detector: background-subtracted local maxima above k·σ, rejected when they look like
 * single-pixel defects (no lit neighbours), measured by intensity-weighted centroid and second
 * moments (FWHM).
 */
object StarDetector {

    data class Params(
        val sigmaThreshold: Float = 5f,
        val maxStars: Int = 300,
        val border: Int = 6,
        val window: Int = 3, // half-size of the centroid window
        val saturation: Float = 0.95f,
        val minFwhm: Double = 0.7,
        val maxFwhm: Double = 20.0,
    )

    fun detect(img: FloatArray, w: Int, h: Int, params: Params = Params(), bg: BackgroundMap? = null,
               mask: ((Int, Int) -> Boolean)? = null): List<Star> {
        val back = bg ?: BackgroundMap.estimate(img, w, h, cell = max(32, min(w, h) / 16))
        val k = params.sigmaThreshold
        val b = max(params.border, params.window + 1)
        val found = java.util.Collections.synchronizedList(ArrayList<Star>())
        Parallel.rows(h) { ya, yb ->
            val local = ArrayList<Star>()
            for (y in max(b, ya) until min(h - b, yb)) {
                for (x in b until w - b) {
                    val i = y * w + x
                    val v = img[i]
                    if (v.isNaN()) continue
                    val bgl = back.levelAt(x, y)
                    val sg = back.sigmaAt(x, y)
                    val s = v - bgl
                    if (s <= k * sg) continue
                    // Strict local maximum in 3×3 (ties broken towards the first pixel).
                    var isMax = true
                    var lit = 0
                    loop@ for (dy in -1..1) for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nv = img[i + dy * w + dx]
                        if (nv > v || (nv == v && (dy < 0 || (dy == 0 && dx < 0)))) { isMax = false; break@loop }
                        if (nv - bgl > 2f * sg) lit++
                    }
                    if (!isMax || lit < 2) continue
                    if (mask != null && !mask(x, y)) continue
                    val star = measure(img, w, x, y, bgl, sg, params.window) ?: continue
                    if (star.fwhm < params.minFwhm || star.fwhm > params.maxFwhm) continue
                    local.add(star.copy(snr = s / sg, peak = v))
                }
            }
            found.addAll(local)
        }
        val list = ArrayList(found)
        list.sortByDescending { it.flux }
        // Remove duplicates closer than 2 px (keeps the brightest).
        val out = ArrayList<Star>()
        for (s in list) {
            if (out.size >= params.maxStars) break
            if (out.none { (it.x - s.x) * (it.x - s.x) + (it.y - s.y) * (it.y - s.y) < 4.0 }) out.add(s)
        }
        return out
    }

    /**
     * Centroid from pixels above 1σ (noise-free weighting), flux from all positive pixels and
     * FWHM from the area above half maximum (robust: noise does not inflate it the way it
     * inflates second moments of faint stars).
     */
    private fun measure(img: FloatArray, w: Int, cx: Int, cy: Int, bg: Float, sigma: Float, r: Int): Star? {
        val peak = img[cy * w + cx] - bg
        if (peak <= 0) return null
        var sum = 0.0; var wsum = 0.0; var sx = 0.0; var sy = 0.0
        var halfArea = 0
        var borderHalf = 0
        val half = peak * 0.5f
        for (dy in -r..r) for (dx in -r..r) {
            val v = img[(cy + dy) * w + cx + dx] - bg
            if (v.isNaN()) continue
            if (v > 0) sum += v
            if (v > sigma) { val q = (v - sigma).toDouble(); wsum += q; sx += q * dx; sy += q * dy }
            if (v >= half) {
                halfArea++
                if (dx == -r || dx == r || dy == -r || dy == r) borderHalf++
            }
        }
        // Extended objects (lit buildings, ground texture, the Moon, clouds) reach the window
        // border above half maximum; stars do not.
        if (wsum <= 0 || borderHalf > 1) return null
        val mx = sx / wsum
        val my = sy / wsum
        // Area above half max of a Gaussian = π·(FWHM/2)²; the +0.5 corrects pixel quantisation.
        val fwhm = 2.0 * sqrt(max(0.5, halfArea - 0.5) / Math.PI) + 0.5
        return Star(cx + mx, cy + my, sum, 0f, fwhm, 0f)
    }

    /** Median FWHM of the brightest unsaturated stars — the focus / seeing metric. */
    fun medianFwhm(stars: List<Star>, saturation: Float = 0.95f, take: Int = 50): Double {
        val f = stars.filter { it.peak < saturation }.take(take).map { it.fwhm }.sorted()
        return if (f.isEmpty()) Double.NaN else f[f.size / 2]
    }

    /** Half-flux radius of a star, a focus metric that is robust to noise. */
    fun halfFluxRadius(img: FloatArray, w: Int, h: Int, star: Star, bg: Float, radius: Int = 8): Double {
        val cx = star.x; val cy = star.y
        val x0 = max(0, (cx - radius).toInt()); val x1 = min(w - 1, (cx + radius).toInt())
        val y0 = max(0, (cy - radius).toInt()); val y1 = min(h - 1, (cy + radius).toInt())
        var total = 0.0; var weighted = 0.0
        for (y in y0..y1) for (x in x0..x1) {
            val v = (img[y * w + x] - bg).toDouble()
            if (v <= 0) continue
            val d = sqrt((x - cx) * (x - cx) + (y - cy) * (y - cy))
            if (d > radius) continue
            total += v; weighted += v * d
        }
        return if (total > 0) weighted / total else Double.NaN
    }
}
