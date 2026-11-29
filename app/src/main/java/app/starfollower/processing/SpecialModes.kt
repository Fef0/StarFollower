package app.starfollower.processing

import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** Lucky imaging helpers for the Moon and bright planets. */
object LuckyImaging {
    /**
     * Centroid of the bright disk (pixels above half of the 99.9th percentile above background)
     * and a sharpness score (mean squared Laplacian inside the disk, normalised by brightness).
     */
    fun centroidAndSharpness(img: FloatArray, w: Int, h: Int, background: Float): Triple<Double, Double, Double> {
        val top = Stats.percentile(img, 0.999)
        val thr = background + 0.5f * (top - background)
        var sx = 0.0; var sy = 0.0; var sw = 0.0
        var lap = 0.0; var n = 0; var level = 0.0
        for (y in 1 until h - 1) for (x in 1 until w - 1) {
            val v = img[y * w + x]
            if (v <= thr) continue
            val q = (v - background).toDouble()
            sx += q * x; sy += q * y; sw += q
            val l = 4 * v - img[y * w + x - 1] - img[y * w + x + 1] - img[(y - 1) * w + x] - img[(y + 1) * w + x]
            lap += l.toDouble() * l; n++; level += q
        }
        if (sw <= 0 || n == 0) return Triple(w / 2.0, h / 2.0, 0.0)
        val mean = level / n
        return Triple(sx / sw, sy / sw, (lap / n) / max(1e-12, mean * mean))
    }
}

data class Streak(val x0: Double, val y0: Double, val x1: Double, val y1: Double, val length: Double, val brightness: Float)

/**
 * Meteor (and satellite/plane) streak detector. Compares each frame with the previous one, keeps
 * the positive difference above k·σ, groups connected pixels and keeps long, thin components
 * (principal-axis ratio test). Works on a half-resolution luminance image.
 */
class MeteorDetector(private val w: Int, private val h: Int, sensitivity: Float = 1f) {
    private var previous: FloatArray? = null
    private val k = 5f / sensitivity.coerceIn(0.3f, 3f)
    var minLength = max(25.0, min(w, h) * 0.04)

    fun process(luma: FloatArray): List<Streak> {
        val prev = previous
        previous = luma.copyOf()
        if (prev == null) return emptyList()
        val diff = FloatArray(w * h) { luma[it] - prev[it] }
        val (_, sig) = Stats.medianSigma(diff)
        val thr = k * max(sig, 1e-6f)
        val mask = BooleanArray(w * h) { diff[it] > thr }
        val seen = BooleanArray(w * h)
        val out = ArrayList<Streak>()
        for (start in 0 until w * h) {
            if (!mask[start] || seen[start]) continue
            // Flood fill with 8-connectivity and a 1-pixel gap tolerance (dashes of blinking planes).
            var sx = 0.0; var sy = 0.0; var sxx = 0.0; var syy = 0.0; var sxy = 0.0; var n = 0; var bright = 0f
            seen[start] = true
            val buf = IntArrayList(256); buf.add(start)
            var head = 0
            while (head < buf.size) {
                val p = buf[head++]
                val x = p % w; val y = p / w
                sx += x; sy += y; sxx += x.toDouble() * x; syy += y.toDouble() * y; sxy += x.toDouble() * y; n++
                bright += diff[p]
                for (dy in -2..2) for (dx in -2..2) {
                    val xx = x + dx; val yy = y + dy
                    if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue
                    val q = yy * w + xx
                    if (mask[q] && !seen[q]) { seen[q] = true; buf.add(q) }
                }
                if (buf.size > 200_000) break
            }

            if (n < 15) continue
            val mx = sx / n; val my = sy / n
            val cxx = sxx / n - mx * mx; val cyy = syy / n - my * my; val cxy = sxy / n - mx * my
            val tr = cxx + cyy; val det = cxx * cyy - cxy * cxy
            val disc = sqrt(max(0.0, tr * tr / 4 - det))
            val l1 = tr / 2 + disc; val l2 = max(1e-6, tr / 2 - disc)
            val length = sqrt(12 * l1)
            if (length < minLength || l1 / l2 < 40) continue
            // Endpoints along the principal axis.
            val ang = 0.5 * kotlin.math.atan2(2 * cxy, cxx - cyy)
            val dx = kotlin.math.cos(ang) * length / 2; val dy = kotlin.math.sin(ang) * length / 2
            out.add(Streak(mx - dx, my - dy, mx + dx, my + dy, length, bright / n))
        }
        return out
    }
}
