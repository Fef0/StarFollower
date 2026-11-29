package app.starfollower.processing

import kotlin.math.floor

/**
 * Geometric resampling. CFA warps keep the data as a Bayer mosaic: every output site of colour c
 * is interpolated from the same-colour sub-lattice of the source (each of the two green
 * lattices separately), so stacking happens on true RAW data and can be saved as a stacked DNG.
 * Pixels mapped outside the source become NaN (no data) and are ignored by the stacker.
 */
object Warp {

    enum class Kernel { BILINEAR, BICUBIC }

    fun warpCfa(src: FloatArray, w: Int, h: Int, t: Transform2D, dst: FloatArray, kernel: Kernel = Kernel.BICUBIC) {
        val lw = (w + 1) / 2
        val lh = (h + 1) / 2
        Parallel.rows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val oy = y and 1
                for (x in 0 until w) {
                    val ox = x and 1
                    val sx = t.mapX(x.toDouble(), y.toDouble())
                    val sy = t.mapY(x.toDouble(), y.toDouble())
                    // Coordinates on the sub-lattice with origin (ox, oy) and step 2.
                    val u = (sx - ox) / 2.0
                    val v = (sy - oy) / 2.0
                    dst[y * w + x] = when (kernel) {
                        Kernel.BILINEAR -> sampleBilinear(src, w, h, ox, oy, lw, lh, u, v)
                        Kernel.BICUBIC -> sampleBicubic(src, w, h, ox, oy, lw, lh, u, v)
                    }
                }
            }
        }
    }

    private fun lattice(src: FloatArray, w: Int, h: Int, ox: Int, oy: Int, i: Int, j: Int): Float {
        val x = ox + 2 * i
        val y = oy + 2 * j
        return if (x < 0 || y < 0 || x >= w || y >= h) Float.NaN else src[y * w + x]
    }

    private fun sampleBilinear(src: FloatArray, w: Int, h: Int, ox: Int, oy: Int, lw: Int, lh: Int, u: Double, v: Double): Float {
        val i0 = floor(u).toInt(); val j0 = floor(v).toInt()
        if (i0 < 0 || j0 < 0 || i0 + 1 >= lw || j0 + 1 >= lh) return Float.NaN
        val fx = (u - i0).toFloat(); val fy = (v - j0).toFloat()
        val a = lattice(src, w, h, ox, oy, i0, j0); val b = lattice(src, w, h, ox, oy, i0 + 1, j0)
        val c = lattice(src, w, h, ox, oy, i0, j0 + 1); val d = lattice(src, w, h, ox, oy, i0 + 1, j0 + 1)
        return (a * (1 - fx) + b * fx) * (1 - fy) + (c * (1 - fx) + d * fx) * fy
    }

    /** Catmull-Rom bicubic on the sub-lattice; falls back to bilinear near borders. */
    private fun sampleBicubic(src: FloatArray, w: Int, h: Int, ox: Int, oy: Int, lw: Int, lh: Int, u: Double, v: Double): Float {
        val i0 = floor(u).toInt(); val j0 = floor(v).toInt()
        if (i0 < 1 || j0 < 1 || i0 + 2 >= lw || j0 + 2 >= lh) return sampleBilinear(src, w, h, ox, oy, lw, lh, u, v)
        val fx = (u - i0).toFloat(); val fy = (v - j0).toFloat()
        val wx0 = cr0(fx); val wx1 = cr1(fx); val wx2 = cr1(1 - fx); val wx3 = cr0(1 - fx)
        val wy0 = cr0(fy); val wy1 = cr1(fy); val wy2 = cr1(1 - fy); val wy3 = cr0(1 - fy)
        var acc = 0f
        for (jj in 0 until 4) {
            val yy = oy + 2 * (j0 - 1 + jj)
            val row = yy * w
            val x0 = ox + 2 * (i0 - 1)
            val r = src[row + x0] * wx0 + src[row + x0 + 2] * wx1 + src[row + x0 + 4] * wx2 + src[row + x0 + 6] * wx3
            acc += r * when (jj) { 0 -> wy0; 1 -> wy1; 2 -> wy2; else -> wy3 }
        }
        return acc
    }

    // Catmull-Rom weights: w(t) for |t| in [1,2) and [0,1).
    private fun cr0(f: Float): Float { val t = 1 + f; return -0.5f * t * t * t + 2.5f * t * t - 4f * t + 2f }
    private fun cr1(f: Float): Float = 1.5f * f * f * f - 2.5f * f * f + 1f

    /** Bilinear warp of a planar single-channel image (used for low-res live stacking & masks). */
    fun warpPlane(src: FloatArray, w: Int, h: Int, t: Transform2D, dst: FloatArray) {
        Parallel.rows(h) { y0, y1 ->
            for (y in y0 until y1) for (x in 0 until w) {
                val sx = t.mapX(x.toDouble(), y.toDouble())
                val sy = t.mapY(x.toDouble(), y.toDouble())
                val i0 = floor(sx).toInt(); val j0 = floor(sy).toInt()
                dst[y * w + x] = if (i0 < 0 || j0 < 0 || i0 + 1 >= w || j0 + 1 >= h) Float.NaN else {
                    val fx = (sx - i0).toFloat(); val fy = (sy - j0).toFloat()
                    val o = j0 * w + i0
                    (src[o] * (1 - fx) + src[o + 1] * fx) * (1 - fy) + (src[o + w] * (1 - fx) + src[o + w + 1] * fx) * fy
                }
            }
        }
    }
}
