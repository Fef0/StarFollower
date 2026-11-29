package app.starfollower.processing

import kotlin.math.max
import kotlin.math.min

/** Pluggable enhancer stage (e.g. a neural denoiser) operating on linear RGB. */
fun interface RgbEnhancer {
    fun enhance(img: RgbImage, progress: (Float) -> Unit): RgbImage
}

data class DevelopParams(
    val halfResolution: Boolean = false,
    val whiteBalance: WhiteBalanceMode = WhiteBalanceMode.DAYLIGHT,
    val kelvin: Float = 5500f,
    val customGains: FloatArray = floatArrayOf(1f, 1f, 1f),
    val gradientRemoval: Boolean = true,
    val gradientDegree: Int = 2,
    val neutralizeBackground: Boolean = true,
    val denoise: Denoise.Params = Denoise.Params(),
    val useMlEnhancer: Boolean = true,
    val stretch: Stretch.Params = Stretch.Params(),
    /** 0..1 morphological star-size reduction (makes nebulosity / Milky Way stand out). */
    val starReduction: Float = 0f,
    /** Wavelet sharpening of fine/medium detail (moon, planets), 0 = off. */
    val sharpen: Float = 0f,
    /** Skip astro stretch and use sRGB tone curve (moon, landscapes at dusk). */
    val photographicTone: Boolean = false,
    val exposureStops: Float = 0f,
)

class DevelopResult(val display: RgbImage, val linear: RgbImage?, val skyWeight: FloatArray?, val log: List<String>)

/** Turns a stacked CFA master into the final picture. Re-runnable for the re-process editor. */
object Develop {
    /** Normalised level above which a RAW channel is considered clipped. */
    private const val CLIP = 0.985f

    fun run(
        master: CfaImage,
        cal: ColorCalibration,
        asShotNeutral: FloatArray?,
        skyCells: FloatArray?, cellsW: Int, cellsH: Int,
        p: DevelopParams,
        enhancer: RgbEnhancer? = null,
        keepLinear: Boolean = false,
        /** Receives the linear, gradient-corrected image before denoise (write it out immediately). */
        onLinear: ((RgbImage) -> Unit)? = null,
        progress: (String, Float) -> Unit = { _, _ -> },
    ): DevelopResult {
        val log = ArrayList<String>()
        progress("Demosaicing", 0f)
        val img = if (p.halfResolution) Calibration.superpixelRgb(master.data, master.width, master.height, master.cfa)
        else Debayer.mhc(master)

        // Colour: white balance + camera → sRGB.
        val neutral = when (p.whiteBalance) {
            WhiteBalanceMode.AS_SHOT -> asShotNeutral ?: ColorPipeline.daylightNeutral(cal)
            WhiteBalanceMode.DAYLIGHT -> ColorPipeline.daylightNeutral(cal) ?: asShotNeutral
            WhiteBalanceMode.KELVIN -> cal.daylightColorMatrix()?.let { ColorPipeline.neutralFor(it, ColorPipeline.kelvinToXyz(p.kelvin)) } ?: asShotNeutral
            WhiteBalanceMode.CUSTOM -> floatArrayOf(1f / p.customGains[0], 1f / p.customGains[1], 1f / p.customGains[2])
        } ?: floatArrayOf(1f, 1f, 1f)
        // Clipped highlights (star cores, lights): any channel at the sensor's white level means
        // the true colour is unknown, so render them neutral instead of the magenta/cyan casts
        // white balance would otherwise create.
        val clipped = java.util.BitSet(img.size)
        for (i in 0 until img.size) if (img.r[i] >= CLIP || img.g[i] >= CLIP || img.b[i] >= CLIP) clipped.set(i)
        val m = ColorPipeline.cameraToSrgb(cal, neutral)
        ColorPipeline.apply(img, m)
        var nClipped = 0
        var i0 = clipped.nextSetBit(0)
        while (i0 >= 0) {
            val v = max(img.r[i0], max(img.g[i0], img.b[i0]))
            img.r[i0] = v; img.g[i0] = v; img.b[i0] = v
            nClipped++
            i0 = clipped.nextSetBit(i0 + 1)
        }
        if (nClipped > 0) log.add("$nClipped clipped pixels neutralised")
        if (p.exposureStops != 0f) {
            val g = Math.pow(2.0, p.exposureStops.toDouble()).toFloat()
            for (c in img.channels()) for (i in c.indices) c[i] *= g
        }
        log.add("Neutral %.3f/%.3f/%.3f".format(neutral[0], neutral[1], neutral[2]))

        val skyWeight = if (skyCells != null && cellsW > 0) upsampleCells(skyCells, cellsW, cellsH, img.width, img.height) else null

        if (!p.photographicTone) {
            if (p.gradientRemoval) {
                progress("Removing light pollution", 0.2f)
                val model = BackgroundExtraction.subtract(img, skyWeight, BackgroundExtraction.Params(degree = p.gradientDegree))
                log.add(if (model != null) "Gradient model degree ${p.gradientDegree} on ${model.samples} samples" else "Gradient removal skipped (not enough sky)")
            }
            if (p.neutralizeBackground) BackgroundExtraction.neutralize(img, skyWeight)
        }
        val linear = if (keepLinear) img.copy() else null
        onLinear?.invoke(img)

        progress("Denoising", 0.4f)
        var work = img
        if (p.useMlEnhancer && enhancer != null) {
            work = runCatching { enhancer.enhance(work) { progress("Neural enhance", 0.4f + 0.2f * it) } }
                .onFailure { log.add("ML enhancer failed: ${it.message}") }.getOrDefault(work)
        } else {
            Denoise.apply(work, p.denoise)
        }
        if (p.sharpen > 0f) sharpen(work, p.sharpen)

        progress("Stretching", 0.7f)
        if (p.photographicTone) {
            // Plain photographic rendering: scale so the 99.9th percentile is white, sRGB gamma.
            val lum = work.luminance()
            val top = max(1e-6f, Stats.percentile(lum, 0.999))
            for (c in work.channels()) for (i in c.indices) c[i] = Stretch.srgbGamma((c[i] / top).coerceIn(0f, 1f))
        } else {
            Stretch.apply(work, p.stretch, skyWeight)
        }
        if (p.starReduction > 0f) reduceStars(work, p.starReduction)
        progress("Done", 1f)
        return DevelopResult(work, linear, skyWeight, log)
    }

    fun upsampleCells(cells: FloatArray, gw: Int, gh: Int, w: Int, h: Int): FloatArray {
        val seg = SkySegmenter(gw, gh, 1) // a 1-pixel-cell segmenter just to reuse its upsampler
        return seg.upsample(cells, w, h)
    }

    /** Boosts starlet detail layers 1–3 (unsharp masking done right for point sources). */
    fun sharpen(img: RgbImage, amount: Float) {
        val lum = FloatArray(img.size) { (img.r[it] + img.g[it] + img.b[it]) / 3f }
        val smooth = lum.copyOf()
        // Two B3 passes approximate the scale-3 residual; detail = lum - smooth.
        blurBox(smooth, img.width, img.height, 2)
        blurBox(smooth, img.width, img.height, 2)
        for (i in 0 until img.size) {
            val d = (lum[i] - smooth[i]) * amount
            img.r[i] += d; img.g[i] += d; img.b[i] += d
        }
    }

    /**
     * Star reduction on a stretched image: a 3×3 minimum filter shrinks stars; blending it back
     * only where the image is star-like (bright compact excess over a median) preserves
     * nebulosity and the Milky Way.
     */
    fun reduceStars(img: RgbImage, amount: Float) {
        val w = img.width; val h = img.height
        val lum = img.luminance()
        val med = lum.copyOf(); medianFilter3(med, w, h); medianFilter3(med, w, h)
        for (ch in img.channels()) {
            val mn = FloatArray(w * h)
            Parallel.rows(h) { y0, y1 ->
                for (y in y0 until y1) for (x in 0 until w) {
                    var m = ch[y * w + x]
                    for (dy in -1..1) for (dx in -1..1) {
                        val xx = (x + dx).coerceIn(0, w - 1); val yy = (y + dy).coerceIn(0, h - 1)
                        m = min(m, ch[yy * w + xx])
                    }
                    mn[y * w + x] = m
                }
            }
            for (i in 0 until w * h) {
                val starness = ((lum[i] - med[i]) * 6f).coerceIn(0f, 1f) * amount
                ch[i] = ch[i] * (1 - starness) + mn[i] * starness
            }
        }
    }

    private fun medianFilter3(d: FloatArray, w: Int, h: Int) {
        val src = d.copyOf()
        Parallel.rows(h) { y0, y1 ->
            val buf = FloatArray(9)
            for (y in y0 until y1) for (x in 0 until w) {
                var n = 0
                for (dy in -1..1) for (dx in -1..1) buf[n++] = src[(y + dy).coerceIn(0, h - 1) * w + (x + dx).coerceIn(0, w - 1)]
                d[y * w + x] = Stats.medianInPlace(buf, 9)
            }
        }
    }

    private fun blurBox(d: FloatArray, w: Int, h: Int, r: Int) {
        val t = FloatArray(w * h)
        Parallel.rows(h) { y0, y1 ->
            for (y in y0 until y1) for (x in 0 until w) {
                var s = 0f; for (k in -r..r) s += d[y * w + (x + k).coerceIn(0, w - 1)]; t[y * w + x] = s / (2 * r + 1)
            }
        }
        Parallel.rows(h) { y0, y1 ->
            for (y in y0 until y1) for (x in 0 until w) {
                var s = 0f; for (k in -r..r) s += t[(y + k).coerceIn(0, h - 1) * w + x]; d[y * w + x] = s / (2 * r + 1)
            }
        }
    }
}
