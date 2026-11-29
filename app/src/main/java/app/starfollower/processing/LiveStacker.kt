package app.starfollower.processing

import kotlin.math.max

enum class LiveMode { STACK, TRAILS, SINGLE }

data class LiveFrameStats(
    val index: Int,
    val stars: Int,
    val fwhmPx: Double,
    val background: Float,
    val noise: Float,
    val inliers: Int,
    val registered: Boolean,
    val rotationDeg: Double,
    val shiftPx: Double,
    /** Detected stars in full-resolution coordinates (kept for the final pipeline). */
    val starList: List<Star>,
    val transform: Transform2D?,
)

/**
 * Live preview stacking during capture (the "watch invisible stars appear" view). Works at
 * quarter resolution: each RAW frame is superpixel-debayered, binned 2×2, registered on its stars
 * against the first frame and averaged (or max-combined for trails), then auto-stretched.
 */
class LiveStacker(
    private val width: Int,
    private val height: Int,
    private val cfa: CfaPattern,
    private val colorMatrix: FloatArray,
    private val mode: LiveMode,
) {
    val qw = width / 4
    val qh = height / 4
    private val n = qw * qh
    private val mean = Array(3) { RunningMean(n) }
    private val maxAcc = Array(3) { RunningMax(n) }
    private var refStars: List<Star>? = null
    private var prior: Transform2D? = null
    private var frames = 0
    private val halfLuma = FloatArray((width / 2) * (height / 2))
    private val cal = FloatArray(width * height)

    /** Adds a RAW frame; returns its stats. */
    fun add(raw: ShortArray, meta: FrameMeta, hotPixels: IntArray? = null): LiveFrameStats {
        Calibration.calibrate(raw, meta, cal, hotPixels = hotPixels)
        val hw = width / 2; val hh = height / 2
        Calibration.superpixelLuma(cal, width, height, halfLuma)
        val bg = BackgroundMap.estimate(halfLuma, hw, hh, cell = 64)
        val stars = StarDetector.detect(halfLuma, hw, hh, StarDetector.Params(maxStars = 200), bg)
            .map { it.copy(x = it.x * 2 + 0.5, y = it.y * 2 + 0.5, fwhm = it.fwhm * 2) }
        val fwhm = StarDetector.medianFwhm(stars)
        // Quarter-resolution RGB of this frame.
        val q = quarterRgb(cal)
        var t: Transform2D? = null
        var inliers = 0
        val ref = refStars
        if (mode == LiveMode.STACK) {
            if (ref == null) {
                if (stars.size >= 3) refStars = stars
                t = Affine.IDENTITY
            } else {
                val r = Registration.register(ref, stars, width, height, Registration.Params(allowPoly = false), prior)
                if (r != null) { t = r.transform; inliers = r.inliers; prior = r.transform }
            }
        }
        when (mode) {
            LiveMode.STACK -> if (t != null) {
                val qt = ScaledTransform(t, 4.0, 1.5)
                val tmp = FloatArray(n)
                for (c in 0 until 3) { Warp.warpPlane(q[c], qw, qh, qt, tmp); mean[c].add(tmp) }
            } else if (refStars == null) {
                for (c in 0 until 3) mean[c].add(q[c])
            }
            LiveMode.TRAILS -> for (c in 0 until 3) maxAcc[c].add(q[c])
            LiveMode.SINGLE -> { for (c in 0 until 3) { mean[c] = RunningMean(n); mean[c].add(q[c]) } }
        }
        frames++
        val aff = t as? Affine
        return LiveFrameStats(
            index = frames - 1, stars = stars.size, fwhmPx = fwhm,
            background = bg.globalLevel, noise = bg.globalSigma, inliers = inliers,
            registered = t != null, rotationDeg = aff?.rotationDeg ?: 0.0,
            shiftPx = aff?.let { kotlin.math.hypot(it.c, it.f) } ?: 0.0,
            starList = stars, transform = t,
        )
    }

    private fun quarterRgb(cal: FloatArray): Array<FloatArray> {
        val out = Array(3) { FloatArray(n) }
        Parallel.rows(qh) { y0, y1 ->
            for (y in y0 until y1) for (x in 0 until qw) {
                var r = 0f; var g = 0f; var b = 0f; var nr = 0; var ng = 0; var nb = 0
                for (dy in 0 until 4) for (dx in 0 until 4) {
                    val xx = 4 * x + dx; val yy = 4 * y + dy
                    val v = cal[yy * width + xx]
                    when (cfa.colorAt(xx, yy)) { 0 -> { r += v; nr++ }; 1 -> { g += v; ng++ }; else -> { b += v; nb++ } }
                }
                val i = y * qw + x
                if (cfa == CfaPattern.MONO) { val m = g / ng; out[0][i] = m; out[1][i] = m; out[2][i] = m }
                else { out[0][i] = r / max(1, nr); out[1][i] = g / max(1, ng); out[2][i] = b / max(1, nb) }
            }
        }
        return out
    }

    /** Renders the current live result to ARGB (sensor orientation), auto-stretched. */
    fun render(stretchTarget: Float = 0.16f, saturation: Float = 1.3f): IntArray {
        val img = RgbImage(qw, qh)
        when (mode) {
            LiveMode.TRAILS -> for (c in 0 until 3) {
                val d = maxAcc[c].data; val o = img.channels()[c]
                for (i in 0 until n) o[i] = if (d[i] == Float.NEGATIVE_INFINITY) 0f else d[i]
            }
            else -> for (c in 0 until 3) mean[c].mean(img.channels()[c])
        }
        ColorPipeline.apply(img, colorMatrix)
        BackgroundExtraction.neutralize(img)
        Stretch.apply(img, Stretch.Params(targetBackground = stretchTarget, saturation = saturation))
        return Stretch.toArgb(img)
    }

    val frameCount get() = frames
}

/** Rotates ARGB pixels clockwise by 0/90/180/270 degrees. Returns (pixels, newW, newH). */
fun rotateArgb(src: IntArray, w: Int, h: Int, degrees: Int): Triple<IntArray, Int, Int> {
    return when (((degrees % 360) + 360) % 360) {
        90 -> { val o = IntArray(w * h); for (y in 0 until h) for (x in 0 until w) o[x * h + (h - 1 - y)] = src[y * w + x]; Triple(o, h, w) }
        180 -> { val o = IntArray(w * h); for (i in 0 until w * h) o[w * h - 1 - i] = src[i]; Triple(o, w, h) }
        270 -> { val o = IntArray(w * h); for (y in 0 until h) for (x in 0 until w) o[(w - 1 - x) * h + y] = src[y * w + x]; Triple(o, h, w) }
        else -> Triple(src, w, h)
    }
}
