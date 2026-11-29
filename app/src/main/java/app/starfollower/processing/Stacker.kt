package app.starfollower.processing

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

enum class StackMethod(val label: String) {
    AUTO("Auto"),
    MEAN("Mean"),
    MEDIAN("Median"),
    KAPPA_SIGMA("κ-σ clipping"),
    WINSORIZED("Winsorized σ clipping"),
    MAX("Lighten (max)"),
}

/**
 * Band-wise robust stacker. For each band of rows it loads that band from every frame, then
 * combines each pixel's stack of values with the chosen rejection method. Exact per-pixel
 * statistics with memory bounded by [bandBudgetBytes], whatever the number of frames.
 * Rejection removes satellites, planes, meteors (for a clean sky), cosmic rays and — because
 * the sky drifts across the sensor — residual hot pixels.
 */
class Stacker(
    private val method: StackMethod = StackMethod.AUTO,
    private val kappaLow: Float = 3f,
    private val kappaHigh: Float = 2.5f,
    private val bandBudgetBytes: Long = 96L * 1024 * 1024,
) {
    /** Combines [sources] (all same size). [weights] (optional) favour better frames in means. */
    fun stack(sources: List<FrameSource>, weights: FloatArray? = null, progress: (Float) -> Unit = {}): FloatArray {
        require(sources.isNotEmpty())
        val w = sources[0].width
        val h = sources[0].height
        val n = sources.size
        val out = FloatArray(w * h)
        val m = resolve(n)
        val bandRows = max(1, min(h, (bandBudgetBytes / (n.toLong() * w * 4)).toInt()))
        val band = Array(n) { FloatArray(bandRows * w) }
        var y0 = 0
        while (y0 < h) {
            val y1 = min(h, y0 + bandRows)
            Parallel.forEach(n) { f -> sources[f].readRows(y0, y1, band[f]) }
            val len = (y1 - y0) * w
            val off = y0 * w
            Parallel.rows(y1 - y0) { r0, r1 ->
                val vals = FloatArray(n)
                val wts = FloatArray(n)
                val scratch = Scratch(n)
                for (i in r0 * w until r1 * w) {
                    var k = 0
                    for (f in 0 until n) {
                        val v = band[f][i]
                        if (!v.isNaN()) { vals[k] = v; wts[k] = weights?.get(f) ?: 1f; k++ }
                    }
                    out[off + i] = combine(m, vals, wts, k, scratch)
                }
            }
            if (len == 0) break
            y0 = y1
            progress(y0.toFloat() / h)
        }
        return out
    }

    private fun resolve(n: Int): StackMethod = when (method) {
        StackMethod.AUTO -> when {
            n >= 12 -> StackMethod.WINSORIZED
            n >= 5 -> StackMethod.KAPPA_SIGMA
            n >= 3 -> StackMethod.MEDIAN
            else -> StackMethod.MEAN
        }
        else -> method
    }

    /** Per-thread scratch buffers so the per-pixel combine never allocates. */
    class Scratch(n: Int) {
        val a = FloatArray(n)
        val b = FloatArray(n)
        val keep = BooleanArray(n)
    }

    fun combine(m: StackMethod, v: FloatArray, wt: FloatArray, n: Int, s: Scratch = Scratch(n)): Float {
        if (n == 0) return Float.NaN
        if (n == 1) return v[0]
        return when (m) {
            StackMethod.MEAN, StackMethod.AUTO -> weightedMean(v, wt, n)
            StackMethod.MEDIAN -> { v.copyInto(s.a, 0, 0, n); Stats.medianInPlace(s.a, n) }
            StackMethod.MAX -> { var mx = v[0]; for (i in 1 until n) if (v[i] > mx) mx = v[i]; mx }
            StackMethod.KAPPA_SIGMA -> kappaSigma(v, wt, n, s)
            StackMethod.WINSORIZED -> winsorized(v, wt, n, s)
        }
    }

    private fun weightedMean(v: FloatArray, wt: FloatArray, n: Int): Float {
        var s = 0.0; var ws = 0.0
        for (i in 0 until n) { s += v[i] * wt[i]; ws += wt[i] }
        return (s / ws).toFloat()
    }

    /** Iterative κ-σ clipping around the median (robust to the outliers it is rejecting). */
    private fun kappaSigma(v: FloatArray, wt: FloatArray, n0: Int, s0: Scratch): Float {
        val tmp = s0.a
        val keep = s0.keep
        for (i in 0 until n0) keep[i] = true
        repeat(4) {
            var c = 0
            for (i in 0 until n0) if (keep[i]) tmp[c++] = v[i]
            if (c < 3) return@repeat
            val med = Stats.medianInPlace(tmp, c)
            var s2 = 0.0
            for (i in 0 until n0) if (keep[i]) s2 += (v[i] - med).toDouble() * (v[i] - med)
            val sd = sqrt(s2 / (c - 1)).toFloat()
            if (sd <= 0f) return@repeat
            var changed = false
            for (i in 0 until n0) if (keep[i] && (v[i] < med - kappaLow * sd || v[i] > med + kappaHigh * sd)) {
                keep[i] = false; changed = true
            }
            if (!changed) return@repeat
        }
        var s = 0.0; var ws = 0.0
        for (i in 0 until n0) if (keep[i]) { s += v[i] * wt[i]; ws += wt[i] }
        if (ws > 0) return (s / ws).toFloat()
        v.copyInto(tmp, 0, 0, n0)
        return Stats.medianInPlace(tmp, n0)
    }

    /**
     * Winsorized σ clipping (as in Siril/PixInsight): σ is estimated on a winsorized copy (values
     * beyond median ± 1.5σ pulled in), which is far more robust than plain σ when bright
     * outliers inflate the spread. Then values beyond κ·σ are rejected and the rest averaged.
     */
    private fun winsorized(v: FloatArray, wt: FloatArray, n: Int, s0: Scratch): Float {
        val tmp = s0.a
        val win = s0.b
        v.copyInto(tmp, 0, 0, n)
        val med = Stats.medianInPlace(tmp, n)
        var sd = stdDev(v, n, med)
        for (iter in 0 until 5) {
            val lo = med - 1.5f * sd; val hi = med + 1.5f * sd
            for (i in 0 until n) win[i] = v[i].coerceIn(lo, hi)
            // The median is unchanged by symmetric winsorizing, so reuse it.
            val nsd = 1.134f * stdDev(win, n, med)
            if (abs(nsd - sd) < 5e-4f * max(sd, 1e-9f)) { sd = nsd; break }
            sd = nsd
        }
        if (sd <= 0f) return weightedMean(v, wt, n)
        var s = 0.0; var ws = 0.0
        for (i in 0 until n) {
            if (v[i] >= med - kappaLow * sd && v[i] <= med + kappaHigh * sd) { s += v[i] * wt[i]; ws += wt[i] }
        }
        return if (ws > 0) (s / ws).toFloat() else med
    }

    private fun stdDev(v: FloatArray, n: Int, center: Float): Float {
        var s = 0.0
        for (i in 0 until n) { val d = v[i] - center; s += d.toDouble() * d }
        return sqrt(s / max(1, n - 1)).toFloat()
    }
}

/** Running mean accumulator (live preview stacking, low-resolution). */
class RunningMean(val size: Int) {
    val sum = FloatArray(size)
    val count = FloatArray(size)
    var frames = 0
        private set

    fun add(data: FloatArray, weight: Float = 1f) {
        for (i in 0 until size) { val v = data[i]; if (!v.isNaN()) { sum[i] += v * weight; count[i] += weight } }
        frames++
    }

    fun mean(out: FloatArray = FloatArray(size)): FloatArray {
        for (i in 0 until size) out[i] = if (count[i] > 0) sum[i] / count[i] else 0f
        return out
    }
}

/** Running max accumulator (star trails). Optionally fades old trails for a "comet" look. */
class RunningMax(val size: Int, private val fade: Float = 1f) {
    val data = FloatArray(size) { Float.NEGATIVE_INFINITY }
    var frames = 0
        private set

    fun add(f: FloatArray) {
        for (i in 0 until size) {
            val v = f[i]
            if (v.isNaN()) continue
            val cur = if (fade < 1f && data[i] != Float.NEGATIVE_INFINITY) data[i] * fade else data[i]
            data[i] = if (v > cur) v else cur
        }
        frames++
    }
}
