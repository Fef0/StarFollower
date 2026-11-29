package app.starfollower.processing

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Multiscale wavelet denoising with the isotropic undecimated "starlet" (à trous B3-spline)
 * transform — the standard in astronomical image processing because stars are isotropic and
 * compact. Noise is measured locally (it is not uniform after vignetting correction, sky/ground
 * blending and frame-count variations at the edges), and coefficients are shrunk with the
 * non-negative garrote, which keeps faint stars much better than soft thresholding.
 *
 * Luminance and chrominance are processed separately: chroma noise is removed aggressively,
 * luminance gently.
 */
object Denoise {

    data class Params(
        /** 0 = off, 1 = normal, 2 = strong. */
        val luminanceStrength: Float = 0.8f,
        val chromaStrength: Float = 1.4f,
        val scales: Int = 5,
        /** Keep this fraction of the removed noise (avoids a plastic look). */
        val grain: Float = 0.08f,
    )

    /** σ of starlet coefficients at scales 1..6 for unit white Gaussian noise. */
    private val NOISE_SCALE = floatArrayOf(0.889f, 0.200f, 0.086f, 0.041f, 0.020f, 0.010f)

    fun apply(img: RgbImage, p: Params = Params()) {
        if (p.luminanceStrength <= 0f && p.chromaStrength <= 0f) return
        val n = img.size
        // In place: r ← Y = (R+G+B)/3, g ← C1 = R − G, b ← C2 = B − G (cheap invertible decorrelation).
        val y = img.r; val c1 = img.g; val c2 = img.b
        for (i in 0 until n) {
            val r = img.r[i].let { if (it.isNaN()) 0f else it }
            val g = img.g[i].let { if (it.isNaN()) 0f else it }
            val b = img.b[i].let { if (it.isNaN()) 0f else it }
            y[i] = (r + g + b) / 3f; c1[i] = r - g; c2[i] = b - g
        }
        // Three shared scratch planes for all channels (memory: 12 MP ⇒ 144 MB, not 400+).
        val s = Scratch(n)
        if (p.luminanceStrength > 0f) denoisePlane(y, img.width, img.height, p.scales, p.luminanceStrength, p.grain, s)
        if (p.chromaStrength > 0f) {
            denoisePlane(c1, img.width, img.height, p.scales, p.chromaStrength, 0f, s)
            denoisePlane(c2, img.width, img.height, p.scales, p.chromaStrength, 0f, s)
        }
        for (i in 0 until n) {
            val yy = y[i]; val a = c1[i]; val b = c2[i]
            val g = yy - (a + b) / 3f
            img.g[i] = g; img.r[i] = g + a; img.b[i] = g + b
        }
    }

    class Scratch(n: Int) { val a = FloatArray(n); val b = FloatArray(n); val t = FloatArray(n) }

    /** Denoises [data] in place. Only three extra planes are used (from [s]). */
    fun denoisePlane(data: FloatArray, w: Int, h: Int, scales: Int, strength: Float, grain: Float, s: Scratch = Scratch(w * h)) {
        val n = w * h
        var current = s.a
        var next = s.b
        val tmp = s.t
        data.copyInto(current)
        // data becomes the accumulator of the denoised detail layers.
        java.util.Arrays.fill(data, 0f)
        var grid: NoiseGrid? = null
        val k = 3f * strength
        for (j in 0 until min(scales, NOISE_SCALE.size)) {
            smooth(current, next, tmp, w, h, 1 shl j)
            for (i in 0 until n) tmp[i] = current[i] - next[i]
            if (j == 0) grid = NoiseGrid.measure(tmp, w, h, block = 48)
            val g = grid!!
            val f = NOISE_SCALE[j] / NOISE_SCALE[0]
            Parallel.rows(h) { y0, y1 ->
                for (y in y0 until y1) for (x in 0 until w) {
                    val i = y * w + x
                    val t = k * g.at(x, y) * f
                    val c = tmp[i]
                    // Non-negative garrote shrinkage.
                    val shrunk = if (abs(c) <= t) 0f else c - t * t / c
                    data[i] += shrunk + grain * (c - shrunk)
                }
            }
            val swap = current; current = next; next = swap
        }
        for (i in 0 until n) data[i] += current[i]
    }

    /** Coarse grid of local noise σ (block MAD of the finest starlet scale), bilinear lookup. */
    class NoiseGrid(private val grid: FloatArray, private val gw: Int, private val gh: Int, private val block: Int) {
        fun at(x: Int, y: Int): Float {
            if (gw < 2 || gh < 2) return grid[0]
            val gx = ((x + 0.5f) / block - 0.5f).coerceIn(0f, (gw - 1).toFloat())
            val gy = ((y + 0.5f) / block - 0.5f).coerceIn(0f, (gh - 1).toFloat())
            val i0 = min(gw - 2, gx.toInt()); val j0 = min(gh - 2, gy.toInt())
            val fx = gx - i0; val fy = gy - j0
            return (grid[j0 * gw + i0] * (1 - fx) + grid[j0 * gw + i0 + 1] * fx) * (1 - fy) +
                (grid[(j0 + 1) * gw + i0] * (1 - fx) + grid[(j0 + 1) * gw + i0 + 1] * fx) * fy
        }

        companion object {
            fun measure(w1: FloatArray, w: Int, h: Int, block: Int): NoiseGrid {
                val gw = max(1, (w + block - 1) / block); val gh = max(1, (h + block - 1) / block)
                val grid = FloatArray(gw * gh)
                Parallel.forEach(gw * gh) { g ->
                    val bx = g % gw; val by = g / gw
                    val buf = FloatArray(block * block)
                    var n = 0
                    for (y in by * block until min(h, (by + 1) * block)) for (x in bx * block until min(w, (bx + 1) * block)) buf[n++] = abs(w1[y * w + x])
                    grid[g] = if (n > 0) Stats.medianInPlace(buf, n) / 0.6745f / NOISE_SCALE[0] else 0f
                }
                return NoiseGrid(grid, gw, gh, block)
            }
        }
    }
    /** Separable B3-spline [1,4,6,4,1]/16 smoothing with holes of size [step]. */
    private fun smooth(src: FloatArray, dst: FloatArray, tmp: FloatArray, w: Int, h: Int, step: Int) {
        Parallel.rows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val row = y * w
                for (x in 0 until w) {
                    tmp[row + x] = (src[row + mirror(x - 2 * step, w)] + src[row + mirror(x + 2 * step, w)]) * 0.0625f +
                        (src[row + mirror(x - step, w)] + src[row + mirror(x + step, w)]) * 0.25f + src[row + x] * 0.375f
                }
            }
        }
        Parallel.rows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val ym2 = mirror(y - 2 * step, h) * w; val yp2 = mirror(y + 2 * step, h) * w
                val ym1 = mirror(y - step, h) * w; val yp1 = mirror(y + step, h) * w
                val row = y * w
                for (x in 0 until w) {
                    dst[row + x] = (tmp[ym2 + x] + tmp[yp2 + x]) * 0.0625f + (tmp[ym1 + x] + tmp[yp1 + x]) * 0.25f + tmp[row + x] * 0.375f
                }
            }
        }
    }

    private fun mirror(i: Int, n: Int): Int {
        var v = i
        if (v < 0) v = -v
        if (v >= n) v = 2 * n - 2 - v
        return v.coerceIn(0, n - 1)
    }
}
