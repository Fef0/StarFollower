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
        // Y = (R+G+B)/3, C1 = R - G, C2 = B - G (an invertible, cheap decorrelation).
        val y = FloatArray(n); val c1 = FloatArray(n); val c2 = FloatArray(n)
        for (i in 0 until n) {
            val r = img.r[i]; val g = img.g[i]; val b = img.b[i]
            y[i] = (r + g + b) / 3f; c1[i] = r - g; c2[i] = b - g
        }
        if (p.luminanceStrength > 0f) denoisePlane(y, img.width, img.height, p.scales, p.luminanceStrength, p.grain)
        if (p.chromaStrength > 0f) {
            denoisePlane(c1, img.width, img.height, p.scales, p.chromaStrength, 0f)
            denoisePlane(c2, img.width, img.height, p.scales, p.chromaStrength, 0f)
        }
        for (i in 0 until n) {
            // Invert: R = Y + (2·C1 - C2)/3, G = Y - (C1 + C2)/3, B = Y + (2·C2 - C1)/3
            val g = y[i] - (c1[i] + c2[i]) / 3f
            img.g[i] = g; img.r[i] = g + c1[i]; img.b[i] = g + c2[i]
        }
    }

    fun denoisePlane(data: FloatArray, w: Int, h: Int, scales: Int, strength: Float, grain: Float) {
        val n = w * h
        var current = data.copyOf()
        for (i in 0 until n) if (current[i].isNaN()) current[i] = 0f
        val result = FloatArray(n)
        var next = FloatArray(n)
        val tmp = FloatArray(n)
        var noiseMap: FloatArray? = null
        val k = 3f * strength
        for (j in 0 until min(scales, NOISE_SCALE.size)) {
            smooth(current, next, tmp, w, h, 1 shl j)
            // Detail coefficients w_j = c_j - c_{j+1}, written into tmp.
            for (i in 0 until n) tmp[i] = current[i] - next[i]
            if (j == 0) noiseMap = localNoise(tmp, w, h, block = 48)
            val nm = noiseMap!!
            val f = NOISE_SCALE[j] / NOISE_SCALE[0]
            Parallel.rows(h) { y0, y1 ->
                for (i in y0 * w until y1 * w) {
                    val t = k * nm[i] * f
                    val c = tmp[i]
                    val a = abs(c)
                    // Non-negative garrote shrinkage.
                    val shrunk = if (a <= t) 0f else c - t * t / c
                    result[i] += shrunk + grain * (c - shrunk)
                }
            }
            val swap = current; current = next; next = swap
        }
        for (i in 0 until n) data[i] = if (data[i].isNaN()) Float.NaN else result[i] + current[i]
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

    /** Per-pixel noise σ of the image, from block MADs of the finest-scale coefficients. */
    fun localNoise(w1: FloatArray, w: Int, h: Int, block: Int): FloatArray {
        val gw = max(1, (w + block - 1) / block); val gh = max(1, (h + block - 1) / block)
        val grid = FloatArray(gw * gh)
        Parallel.forEach(gw * gh) { g ->
            val bx = g % gw; val by = g / gw
            val buf = FloatArray(block * block)
            var n = 0
            for (y in by * block until min(h, (by + 1) * block)) for (x in bx * block until min(w, (bx + 1) * block)) buf[n++] = abs(w1[y * w + x])
            grid[g] = if (n > 0) Stats.medianInPlace(buf, n) / 0.6745f / NOISE_SCALE[0] else 0f
        }
        val out = FloatArray(w * h)
        Parallel.rows(h) { y0, y1 ->
            for (y in y0 until y1) {
                val gy = ((y + 0.5f) / block - 0.5f).coerceIn(0f, (gh - 1).toFloat())
                val j0 = min(gh - 2, gy.toInt()).coerceAtLeast(0); val fy = if (gh > 1) gy - j0 else 0f
                for (x in 0 until w) {
                    val gx = ((x + 0.5f) / block - 0.5f).coerceIn(0f, (gw - 1).toFloat())
                    val i0 = min(gw - 2, gx.toInt()).coerceAtLeast(0); val fx = if (gw > 1) gx - i0 else 0f
                    out[y * w + x] = if (gw < 2 || gh < 2) grid[0] else
                        (grid[j0 * gw + i0] * (1 - fx) + grid[j0 * gw + i0 + 1] * fx) * (1 - fy) +
                            (grid[(j0 + 1) * gw + i0] * (1 - fx) + grid[(j0 + 1) * gw + i0 + 1] * fx) * fy
                }
            }
        }
        return out
    }
}
