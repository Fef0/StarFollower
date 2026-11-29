package app.starfollower.processing

import java.util.stream.IntStream
import kotlin.math.max
import kotlin.math.min

/** Small CPU-parallel helpers. All heavy loops of the pipeline go through here. */
object Parallel {
    val threads: Int = max(1, Runtime.getRuntime().availableProcessors())

    /** Runs [body] over row ranges [y0, y1) covering 0 until [height], on all cores. */
    inline fun rows(height: Int, crossinline body: (y0: Int, y1: Int) -> Unit) {
        if (height <= 0) return
        val chunks = min(height, threads * 4)
        val step = (height + chunks - 1) / chunks
        IntStream.range(0, chunks).parallel().forEach { c ->
            val y0 = c * step
            val y1 = min(height, y0 + step)
            if (y0 < y1) body(y0, y1)
        }
    }

    /** Runs [body] for each index in 0 until [n] in parallel. */
    inline fun forEach(n: Int, crossinline body: (i: Int) -> Unit) {
        IntStream.range(0, n).parallel().forEach { body(it) }
    }
}

/** Robust statistics used throughout (median, MAD, percentiles). */
object Stats {
    /** In-place quickselect; returns the k-th smallest of a[0 until n]. Reorders [a]. */
    fun select(a: FloatArray, n: Int, k: Int): Float {
        var lo = 0
        var hi = n - 1
        while (hi > lo) {
            val pivot = a[(lo + hi) ushr 1]
            var i = lo
            var j = hi
            while (i <= j) {
                while (a[i] < pivot) i++
                while (a[j] > pivot) j--
                if (i <= j) { val t = a[i]; a[i] = a[j]; a[j] = t; i++; j-- }
            }
            if (k <= j) hi = j else if (k >= i) lo = i else return a[k]
        }
        return a[k]
    }

    /** Median of a[0 until n]; reorders [a]. */
    fun medianInPlace(a: FloatArray, n: Int = a.size): Float {
        if (n == 0) return 0f
        val m = select(a, n, n / 2)
        if (n % 2 == 1) return m
        // Even: average with the max of the lower half.
        var lowMax = Float.NEGATIVE_INFINITY
        for (i in 0 until n / 2) if (a[i] > lowMax) lowMax = a[i]
        return 0.5f * (m + lowMax)
    }

    /** Median and MAD-based sigma (1.4826·MAD) of a subsample of [data] (stride sampling). */
    fun medianSigma(data: FloatArray, maxSamples: Int = 200_000, mask: ((Int) -> Boolean)? = null): Pair<Float, Float> {
        val stride = max(1, data.size / maxSamples)
        val buf = FloatArray(data.size / stride + 1)
        var n = 0
        var i = 0
        while (i < data.size) {
            val v = data[i]
            if (!v.isNaN() && (mask == null || mask(i))) buf[n++] = v
            i += stride
        }
        if (n == 0) return Pair(0f, 0f)
        val med = medianInPlace(buf, n)
        for (k in 0 until n) buf[k] = kotlin.math.abs(buf[k] - med)
        val mad = medianInPlace(buf, n)
        return Pair(med, 1.4826f * mad)
    }

    fun percentile(data: FloatArray, p: Double, maxSamples: Int = 200_000): Float {
        val stride = max(1, data.size / maxSamples)
        val buf = FloatArray(data.size / stride + 1)
        var n = 0
        var i = 0
        while (i < data.size) { val v = data[i]; if (!v.isNaN()) buf[n++] = v; i += stride }
        if (n == 0) return 0f
        val k = ((n - 1) * p).toInt().coerceIn(0, n - 1)
        return select(buf, n, k)
    }
}
