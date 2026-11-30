package app.starfollower.processing

import kotlin.math.asinh
import kotlin.math.max
import kotlin.math.min

enum class StretchMode(val label: String) { AUTO_STF("Auto (STF)"), ARCSINH("Arcsinh"), LINEAR("Linear") }

/**
 * Non-linear stretch of linear data for display. All modes are colour-preserving: they compute
 * the stretch on luminance and scale R, G, B by the same factor, so star colours survive
 * (per-channel stretches wash stars out to white).
 */
object Stretch {

    data class Params(
        val mode: StretchMode = StretchMode.AUTO_STF,
        /** Target display level of the sky background (0.08 dark … 0.25 bright). */
        val targetBackground: Float = 0.14f,
        /** Black point, in background σ below the median. */
        val shadowClipSigma: Float = 2.8f,
        /** Arcsinh stretch factor (higher = stronger), used by ARCSINH. */
        val asinhBeta: Float = 80f,
        val saturation: Float = 1.25f,
        /** 0..1: rolls highlights off smoothly instead of clipping (keeps star cores coloured). */
        val highlightProtection: Float = 0.6f,
        /** Extra brightness for the foreground (ground) region, in stops. */
        val foregroundBoostStops: Float = 0f,
    )

    /** Midtones transfer function (PixInsight STF): MTF(m, x). */
    fun mtf(m: Float, x: Float): Float {
        if (x <= 0f) return 0f
        if (x >= 1f) return 1f
        return ((m - 1f) * x) / ((2f * m - 1f) * x - m)
    }

    /** Midtones balance that maps [x] to [y]. */
    fun midtoneFor(x: Float, y: Float): Float {
        val d = 2f * x * y - x - y
        if (kotlin.math.abs(d) < 1e-9f) return 0.5f
        return (x * (y - 1f) / d).coerceIn(1e-5f, 0.99999f)
    }

    /** Global stretch parameters measured on a whole image, re-usable on bands of a larger one. */
    class Plan(val mode: StretchMode, val c0: Float, val range: Float, val mb: Float, val beta: Float, val gain: Float) {
        private val norm = asinh(beta)
        fun pre(x: Float): Float = when (mode) {
            StretchMode.AUTO_STF -> mtf(mb, x)
            StretchMode.ARCSINH -> mtf(mb, asinh(beta * x) / norm)
            StretchMode.LINEAR -> x * gain
        }
    }

    /** Measures black point, range and midtones on [img] ([skyWeight] limits statistics to the sky). */
    fun plan(img: RgbImage, p: Params, skyWeight: FloatArray? = null): Plan {
        val lum = img.luminance()
        val (med, sig) = Stats.medianSigma(lum, mask = skyWeight?.let { sw -> { i: Int -> sw[i] > 0.5f } })
        val c0 = med - p.shadowClipSigma * max(sig, 1e-6f)
        val top = max(Stats.percentile(lum, 0.9995), med + 1e-4f)
        // Normalise so that the brightest 0.05 % map to ~1 before the transfer curve.
        val range = max(1e-6f, top - c0)
        val m0 = ((med - c0) / range).coerceIn(1e-6f, 0.5f)
        val target = p.targetBackground
        return when (p.mode) {
            StretchMode.AUTO_STF -> Plan(p.mode, c0, range, midtoneFor(m0, target), 1f, 1f)
            StretchMode.ARCSINH -> {
                val beta = p.asinhBeta
                val am0 = asinh(beta * m0) / asinh(beta)
                Plan(p.mode, c0, range, midtoneFor(am0.coerceIn(1e-6f, 0.9f), target), beta, 1f)
            }
            StretchMode.LINEAR -> Plan(p.mode, c0, range, 0.5f, 1f, target / m0)
        }
    }

    /** Stretches [img] in place to display-referred [0,1]. [skyWeight] limits statistics to the sky. */
    fun apply(img: RgbImage, p: Params, skyWeight: FloatArray? = null) = apply(img, p, plan(img, p, skyWeight), skyWeight)

    /** Applies a previously measured [plan] (for bands of a drizzled image). */
    fun apply(img: RgbImage, p: Params, plan: Plan, skyWeight: FloatArray?) {
        val c0 = plan.c0; val range = plan.range
        val sat = p.saturation
        val hp = p.highlightProtection
        val boost = Math.pow(2.0, p.foregroundBoostStops.toDouble()).toFloat()
        Parallel.rows(img.height) { y0, y1 ->
            for (i in y0 * img.width until y1 * img.width) {
                var r = img.r[i]; var g = img.g[i]; var b = img.b[i]
                if (skyWeight != null && boost != 1f) {
                    val f = 1f + (boost - 1f) * (1f - skyWeight[i]); r *= f; g *= f; b *= f
                }
                val l = 0.2126f * r + 0.7152f * g + 0.0722f * b
                val x = ((l - c0) / range)
                val ls = plan.pre(x.coerceIn(0f, 1f))
                // Colour ratios relative to the black point, bounded so background noise
                // cannot explode into coloured speckles.
                val lin = max(1e-7f, l - c0)
                var rr = ls * ((r - c0) / lin).coerceIn(0f, 4f)
                var gg = ls * ((g - c0) / lin).coerceIn(0f, 4f)
                var bb = ls * ((b - c0) / lin).coerceIn(0f, 4f)
                // Saturation around the stretched luminance.
                rr = ls + (rr - ls) * sat; gg = ls + (gg - ls) * sat; bb = ls + (bb - ls) * sat
                // Highlight roll-off: blend towards white when a channel would clip.
                val mx = max(rr, max(gg, bb))
                if (mx > 1f) {
                    val t = ((mx - 1f) / mx).coerceIn(0f, 1f) * hp
                    rr = (rr / mx) * (1 - t) + t; gg = (gg / mx) * (1 - t) + t; bb = (bb / mx) * (1 - t) + t
                }
                img.r[i] = min(1f, max(0f, rr)); img.g[i] = min(1f, max(0f, gg)); img.b[i] = min(1f, max(0f, bb))
            }
        }

    }

    /** sRGB transfer (for linear sources that were not astro-stretched, e.g. the moon). */
    fun srgbGamma(v: Float): Float =
        if (v <= 0.0031308f) 12.92f * v else (1.055f * Math.pow(v.toDouble(), 1 / 2.4) - 0.055).toFloat()

    /** Packs a display-referred image into ARGB_8888 pixels with ordered dithering. */
    fun toArgb(img: RgbImage, out: IntArray = IntArray(img.size)): IntArray {
        val w = img.width
        Parallel.rows(img.height) { y0, y1 ->
            for (y in y0 until y1) for (x in 0 until w) {
                val i = y * w + x
                val d = BAYER4[(y and 3) * 4 + (x and 3)]
                val r = (img.r[i] * 255f + d).toInt().coerceIn(0, 255)
                val g = (img.g[i] * 255f + d).toInt().coerceIn(0, 255)
                val b = (img.b[i] * 255f + d).toInt().coerceIn(0, 255)
                out[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return out
    }

    private val BAYER4 = floatArrayOf(0f, 8f, 2f, 10f, 12f, 4f, 14f, 6f, 3f, 11f, 1f, 9f, 15f, 7f, 13f, 5f)
        .map { (it + 0.5f) / 16f }.toFloatArray()
}
