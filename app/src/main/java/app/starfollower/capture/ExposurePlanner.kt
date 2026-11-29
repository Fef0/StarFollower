package app.starfollower.capture

import app.starfollower.astro.NpfRule
import app.starfollower.device.CameraLens
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

data class ExposurePlan(
    val exposureNs: Long,
    val iso: Int,
    val npfSec: Double,
    val hardwareMaxSec: Double,
    val frames: Int,
    val limitedByHardware: Boolean,
    val notes: List<String>,
)

/** Chooses per-frame exposure and ISO for a profile on a given lens. */
object ExposurePlanner {

    fun plan(p: CaptureProfile, lens: CameraLens, declinationDeg: Double = 0.0): ExposurePlan {
        val notes = ArrayList<String>()
        val npf = NpfRule.maxExposureSec(lens.fNumber, lens.focalMm, lens.rawPixelUm, declinationDeg)
        val hwMax = lens.maxExposureNs / 1e9
        var exp = when (p.exposurePolicy) {
            ExposurePolicy.AUTO_NPF -> npf * p.npfFactor
            ExposurePolicy.FIXED -> p.exposureSec
        }
        exp = min(exp, p.maxExposureSec)
        var limited = false
        if (exp > hwMax) {
            notes.add("Camera2 caps exposures at %.1f s on this lens; taking more, shorter frames instead.".format(hwMax))
            exp = hwMax; limited = true
        }
        val minExp = (lens.exposureRangeNs?.lower ?: 100_000L) / 1e9
        exp = max(exp, minExp)

        val range = lens.isoRange
        val isoMin = range?.lower ?: 50; val isoMax = range?.upper ?: 6400
        var iso = if (p.iso > 0) p.iso else (lens.spec?.defaultAstroIso ?: 1600)
        // Above the max analog gain, RAW only gets digital gain: no SNR benefit, less headroom.
        lens.maxAnalogIso?.let { analog -> if (p.iso == 0 && iso > analog) { iso = analog; notes.add("ISO limited to analog max $analog") } }
        iso = iso.coerceIn(isoMin, isoMax)

        // When the per-frame time had to shrink, keep total integration by adding frames.
        var frames = p.frames
        if (p.integrationMinutes > 0) {
            frames = framesFor(p, (exp * 1e9).toLong())
            if (limited) notes.add("$frames frames to reach %.0f min of exposure.".format(p.integrationMinutes))
        } else if (frames > 0 && limited && p.exposurePolicy == ExposurePolicy.AUTO_NPF) {
            val wanted = min(npf * p.npfFactor, p.maxExposureSec)
            frames = (frames * wanted / exp).roundToInt().coerceAtMost(500)
            notes.add("Frames raised to $frames to keep the planned integration time.")
        }
        notes.add("NPF limit %.1f s (f/%.1f, %.2f mm, %.2f µm, δ=%.0f°)".format(npf, lens.fNumber, lens.focalMm, lens.rawPixelUm, declinationDeg))
        return ExposurePlan((exp * 1e9).toLong(), iso, npf, hwMax, frames, limited, notes)
    }

    /** Upper bound for derived frame counts (12 MP RAW ≈ 24 MB each). */
    const val MAX_FRAMES = 300

    /** Frames needed to reach the profile's total integration time at [exposureNs] per frame. */
    fun framesFor(p: CaptureProfile, exposureNs: Long): Int {
        if (p.integrationMinutes <= 0) return p.frames
        return kotlin.math.ceil(p.integrationMinutes * 60e9 / exposureNs.coerceAtLeast(1)).toInt().coerceIn(2, MAX_FRAMES)
    }

    /**
     * ETTR for the night sky: given the measured sky background (normalised 0..1) of a test
     * frame, returns adjusted (exposureNs, iso). Aims the background at ~10 % of full scale —
     * far above read noise, with headroom for stars.
     */
    fun calibrate(expNs: Long, iso: Int, background: Float, lens: CameraLens, maxExpNs: Long): Pair<Long, Int> {
        val target = 0.10f
        if (background <= 0f) return Pair(expNs, iso)
        val ratio = (target / background).coerceIn(1f / 8f, 8f)
        if (ratio in 0.6f..1.8f) return Pair(expNs, iso)
        val isoMax = minOf(lens.isoRange?.upper ?: 6400, lens.maxAnalogIso ?: Int.MAX_VALUE)
        val isoMin = lens.isoRange?.lower ?: 50
        return if (ratio > 1f) {
            // Too dark: raise ISO first (exposure is already at the trailing limit).
            val newIso = (iso * ratio).roundToInt().coerceIn(isoMin, max(isoMin, isoMax))
            Pair(expNs, newIso)
        } else {
            // Too bright (light pollution / Moon / twilight): lower ISO towards the sensor's
            // base first (keeps the long exposure that collects faint stars), then shorten.
            val newIso = max(isoMin, (iso * ratio).roundToInt())
            val isoGot = newIso.toFloat() / iso
            val rest = ratio / isoGot
            val newExp = if (rest < 0.95f) max(lens.exposureRangeNs?.lower ?: 100_000L, (expNs * rest).toLong()).coerceAtMost(maxExpNs) else expNs
            Pair(newExp, newIso.coerceIn(isoMin, max(isoMin, isoMax)))
        }
    }

    /** Moon/planets: aim the disk's 99.9th percentile at ~70 % of full scale. */
    fun calibrateBright(expNs: Long, iso: Int, highlight: Float, lens: CameraLens): Pair<Long, Int> {
        if (highlight <= 0f) return Pair(expNs, iso)
        val ratio = 0.7f / highlight
        if (ratio in 0.8f..1.25f) return Pair(expNs, iso)
        val newExp = (expNs * ratio).toLong().coerceIn(lens.exposureRangeNs?.lower ?: 10_000L, 50_000_000L)
        val rest = ratio / (newExp.toFloat() / expNs)
        val newIso = (iso * rest).roundToInt().coerceIn(lens.isoRange?.lower ?: 50, lens.isoRange?.upper ?: 3200)
        return Pair(newExp, newIso)
    }
}
