package app.starfollower.processing

import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.sin
import kotlin.random.Random

/** Generates synthetic RAW star fields for tests. */
class SyntheticSky(val w: Int, val h: Int, nStars: Int = 300, seed: Int = 7) {
    private val rnd = Random(seed)
    // Star positions in "sky" coordinates == reference frame coordinates.
    val stars = List(nStars) {
        Triple(rnd.nextDouble(-0.1, 1.1) * w, rnd.nextDouble(-0.1, 1.1) * h, 0.02 + 0.6 * rnd.nextDouble().let { it * it * it })
    }
    val cfa = CfaPattern.RGGB
    val meta = FrameMeta(w, h, cfa, floatArrayOf(64f, 64f, 64f, 64f), 1023f, 10_000_000_000L, 1600, 0L)

    /**
     * Renders a frame where sky point P appears at T(P) (T = rotation [rotDeg] about the centre
     * + shift). Optional fixed "ground" rectangle (bottom 25 %) that does not move.
     */
    fun render(rotDeg: Double, dx: Double, dy: Double, noise: Double = 0.004, sigmaPx: Double = 1.3,
               ground: Boolean = false, hotPixels: List<Int> = emptyList(), frameSeed: Int = 1): ShortArray {
        val r = Random(frameSeed)
        val img = DoubleArray(w * h) { 0.03 + 0.02 * (it % w) / w } // sky glow gradient
        val a = Math.toRadians(rotDeg); val cx = w / 2.0; val cy = h / 2.0
        for ((sx, sy, f) in stars) {
            val x = cos(a) * (sx - cx) - sin(a) * (sy - cy) + cx + dx
            val y = sin(a) * (sx - cx) + cos(a) * (sy - cy) + cy + dy
            val x0 = (x - 6).toInt().coerceAtLeast(0); val x1 = (x + 6).toInt().coerceAtMost(w - 1)
            val y0 = (y - 6).toInt().coerceAtLeast(0); val y1 = (y + 6).toInt().coerceAtMost(h - 1)
            for (yy in y0..y1) for (xx in x0..x1) {
                val d2 = (xx - x) * (xx - x) + (yy - y) * (yy - y)
                img[yy * w + xx] += f * exp(-d2 / (2 * sigmaPx * sigmaPx))
            }
        }
        if (ground) {
            for (y in (h * 3 / 4) until h) for (x in 0 until w) {
                // Textured ground: a fixed pattern of bright blocks.
                img[y * w + x] = 0.05 + if (((x / 16) + (y / 16)) % 3 == 0) 0.15 else 0.0
            }
        }
        for (p in hotPixels) img[p] += 0.5
        return ShortArray(w * h) {
            val v = img[it] + r.nextGaussian() * noise
            (64 + (v * (1023 - 64))).toInt().coerceIn(0, 1023).toShort()
        }
    }

    private fun Random.nextGaussian(): Double {
        var u: Double; var v: Double; var s: Double
        do { u = nextDouble(-1.0, 1.0); v = nextDouble(-1.0, 1.0); s = u * u + v * v } while (s >= 1 || s == 0.0)
        return u * kotlin.math.sqrt(-2 * kotlin.math.ln(s) / s)
    }
}
