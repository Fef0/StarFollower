package app.starfollower.processing

import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min

/**
 * Data-driven sky / foreground segmentation, no neural network needed.
 *
 * Every frame is measured twice on a coarse grid of cells: once after star alignment and once
 * as captured. Where the content is sky, the aligned version is temporally stable while the raw
 * version changes as stars drift through the cell; where it is ground (trees, mountains,
 * buildings) it is the other way round. Comparing the two temporal variances per cell gives a
 * per-cell "ground-ness" score. Featureless regions score ~0, and there either stack is fine.
 *
 * An optional prior (e.g. a neural sky-segmentation mask) can be blended in.
 */
class SkySegmenter(val width: Int, val height: Int, val cell: Int = 32) {
    val gw = max(1, width / cell)
    val gh = max(1, height / cell)
    private val n = gw * gh
    private val meanA = DoubleArray(n); private val m2A = DoubleArray(n)
    private val meanU = DoubleArray(n); private val m2U = DoubleArray(n)
    private var frames = 0

    /** Block means of a CFA or luminance frame on this segmenter's grid (NaN-aware). */
    fun blockMeans(data: FloatArray): FloatArray {
        val out = FloatArray(n)
        Parallel.forEach(n) { g ->
            val bx = g % gw; val by = g / gw
            var s = 0.0; var c = 0
            for (y in by * cell until min(height, (by + 1) * cell)) {
                val row = y * width
                for (x in bx * cell until min(width, (bx + 1) * cell)) {
                    val v = data[row + x]; if (!v.isNaN()) { s += v; c++ }
                }
            }
            out[g] = if (c > cell * cell / 2) (s / c).toFloat() else Float.NaN
        }
        return out
    }

    fun addFrame(alignedBlocks: FloatArray, unalignedBlocks: FloatArray) {
        frames++
        for (i in 0 until n) {
            val a = alignedBlocks[i]; val u = unalignedBlocks[i]
            if (a.isNaN() || u.isNaN()) continue
            val da = a - meanA[i]; meanA[i] += da / frames; m2A[i] += da * (a - meanA[i])
            val du = u - meanU[i]; meanU[i] += du / frames; m2U[i] += du * (u - meanU[i])
        }
    }

    /**
     * Returns per-cell sky weight in [0,1] (1 = sky). [prior] optionally supplies a per-cell sky
     * probability from another source (ML model, horizon line) blended with weight [priorWeight].
     */
    fun skyWeightCells(prior: FloatArray? = null, priorWeight: Float = 0.5f): FloatArray {
        val score = FloatArray(n)
        for (i in 0 until n) {
            val va = m2A[i]; val vu = m2U[i]
            val s = if (va + vu <= 0.0) 0.0 else (va - vu) / (va + vu)
            score[i] = s.toFloat()
        }
        // Ground where the aligned stack varies clearly more than the unaligned one.
        val ground = FloatArray(n) { smoothstep(0.15f, 0.45f, score[it]) }
        var g = median(ground, 2)
        g = fillHolesBelowHorizon(g)
        g = blur(g, 1.2f)
        val sky = FloatArray(n) { 1f - g[it] }
        if (prior != null) for (i in 0 until n) sky[i] = sky[i] * (1 - priorWeight) + prior[i] * priorWeight
        return sky
    }

    /**
     * Ground usually lies below the sky: once a column turns to ground, cells below it that are
     * merely ambiguous are treated as ground too. Removes "sky holes" in dark, uniform ground.
     */
    private fun fillHolesBelowHorizon(g: FloatArray): FloatArray {
        val out = g.copyOf()
        // Image rows increase downwards in sensor coordinates; the phone may be in any
        // orientation, so do this along the direction with the most ground at the far edge.
        val edges = listOf(
            (0 until gw).map { out[(gh - 1) * gw + it] }.average(), // bottom
            (0 until gw).map { out[it] }.average(),                 // top
            (0 until gh).map { out[it * gw] }.average(),            // left
            (0 until gh).map { out[it * gw + gw - 1] }.average(),   // right
        )
        val dir = edges.indices.maxBy { edges[it] }
        if (edges[dir] < 0.3) return out
        when (dir) {
            0 -> for (x in 0 until gw) { var on = false; for (y in 0 until gh) { val i = y * gw + x; if (out[i] > 0.7f) on = true else if (on && out[i] > 0.2f) out[i] = 1f } }
            1 -> for (x in 0 until gw) { var on = false; for (y in gh - 1 downTo 0) { val i = y * gw + x; if (out[i] > 0.7f) on = true else if (on && out[i] > 0.2f) out[i] = 1f } }
            2 -> for (y in 0 until gh) { var on = false; for (x in gw - 1 downTo 0) { val i = y * gw + x; if (out[i] > 0.7f) on = true else if (on && out[i] > 0.2f) out[i] = 1f } }
            else -> for (y in 0 until gh) { var on = false; for (x in 0 until gw) { val i = y * gw + x; if (out[i] > 0.7f) on = true else if (on && out[i] > 0.2f) out[i] = 1f } }
        }
        return out
    }

    /** Upsamples per-cell weights to a per-pixel map for an image of [w]×[h] (any scale). */
    fun upsample(cells: FloatArray, w: Int, h: Int): FloatArray {
        val out = FloatArray(w * h)
        val sx = gw.toFloat() / w; val sy = gh.toFloat() / h
        Parallel.rows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val gy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (gh - 1).toFloat())
                val j0 = min(gh - 2, gy.toInt()).coerceAtLeast(0); val fy = if (gh > 1) gy - j0 else 0f
                for (x in 0 until w) {
                    val gx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (gw - 1).toFloat())
                    val i0 = min(gw - 2, gx.toInt()).coerceAtLeast(0); val fx = if (gw > 1) gx - i0 else 0f
                    out[y * w + x] = if (gw < 2 || gh < 2) cells[0] else
                        (cells[j0 * gw + i0] * (1 - fx) + cells[j0 * gw + i0 + 1] * fx) * (1 - fy) +
                            (cells[(j0 + 1) * gw + i0] * (1 - fx) + cells[(j0 + 1) * gw + i0 + 1] * fx) * fy
                }
            }
        }
        return out
    }

    private fun smoothstep(a: Float, b: Float, x: Float): Float {
        val t = ((x - a) / (b - a)).coerceIn(0f, 1f)
        return t * t * (3 - 2 * t)
    }

    private fun median(g: FloatArray, r: Int): FloatArray {
        val out = FloatArray(n)
        val buf = FloatArray((2 * r + 1) * (2 * r + 1))
        for (y in 0 until gh) for (x in 0 until gw) {
            var c = 0
            for (dy in -r..r) for (dx in -r..r) {
                val xx = x + dx; val yy = y + dy
                if (xx in 0 until gw && yy in 0 until gh) buf[c++] = g[yy * gw + xx]
            }
            out[y * gw + x] = Stats.medianInPlace(buf, c)
        }
        return out
    }

    private fun blur(g: FloatArray, sigma: Float): FloatArray {
        val r = max(1, (sigma * 3).toInt())
        val k = FloatArray(2 * r + 1) { exp(-((it - r) * (it - r)) / (2 * sigma * sigma)) }
        val ks = k.sum(); for (i in k.indices) k[i] /= ks
        val t = FloatArray(n); val out = FloatArray(n)
        for (y in 0 until gh) for (x in 0 until gw) {
            var s = 0f; for (d in -r..r) s += g[y * gw + (x + d).coerceIn(0, gw - 1)] * k[d + r]; t[y * gw + x] = s
        }
        for (y in 0 until gh) for (x in 0 until gw) {
            var s = 0f; for (d in -r..r) s += t[(y + d).coerceIn(0, gh - 1) * gw + x] * k[d + r]; out[y * gw + x] = s
        }
        return out
    }

    /** In place: sky[i] = a·sky + (1 - a)·ground with a = upsampled sky weight (NaN-aware). */
    fun blendInto(cells: FloatArray, sky: FloatArray, ground: FloatArray) {
        val w = width; val h = height
        val sx = gw.toFloat() / w; val sy = gh.toFloat() / h
        Parallel.rows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val gy = ((y + 0.5f) * sy - 0.5f).coerceIn(0f, (gh - 1).toFloat())
                val j0 = min(gh - 2, gy.toInt()).coerceAtLeast(0); val fy = if (gh > 1) gy - j0 else 0f
                for (x in 0 until w) {
                    val gx = ((x + 0.5f) * sx - 0.5f).coerceIn(0f, (gw - 1).toFloat())
                    val i0 = min(gw - 2, gx.toInt()).coerceAtLeast(0); val fx = if (gw > 1) gx - i0 else 0f
                    val a = if (gw < 2 || gh < 2) cells[0] else
                        (cells[j0 * gw + i0] * (1 - fx) + cells[j0 * gw + i0 + 1] * fx) * (1 - fy) +
                            (cells[(j0 + 1) * gw + i0] * (1 - fx) + cells[(j0 + 1) * gw + i0 + 1] * fx) * fy
                    val i = y * w + x
                    val s = sky[i]; val g = ground[i]
                    sky[i] = when { s.isNaN() -> g; g.isNaN() -> s; else -> a * s + (1 - a) * g }
                }
            }
        }
    }
}
