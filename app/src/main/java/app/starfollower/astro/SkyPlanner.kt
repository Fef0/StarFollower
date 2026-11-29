package app.starfollower.astro

import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max

/** One point of an altitude curve. */
data class AltSample(val epochMs: Long, val sunAlt: Double, val moonAlt: Double, val coreAlt: Double)

data class NightPlan(
    val samples: List<AltSample>,
    val sunset: Long?, val sunrise: Long?,
    val astroDusk: Long?, val astroDawn: Long?,
    val moonrise: Long?, val moonset: Long?,
    val moonIllumination: Double, val moonWaxing: Boolean,
    /** Best window for the Milky Way core: astronomical night, core > 10°, Moon down or thin. */
    val coreWindowStart: Long?, val coreWindowEnd: Long?,
    val coreMaxAlt: Double, val coreMaxAltTime: Long?,
    /** Fully dark time (astronomical night with the Moon below the horizon), in hours. */
    val darkHours: Double,
)

/** Shoot planning: twilight, Moon, Milky Way core, from 12:00 today to 12:00 tomorrow. */
object SkyPlanner {

    fun plan(nowMs: Long, latDeg: Double, lonDeg: Double, stepMin: Int = 5): NightPlan {
        // Start at local solar noon-ish before the coming night.
        val dayMs = 86_400_000L
        val solarOffsetMs = (lonDeg / 360.0 * dayMs).toLong()
        var start = ((nowMs + solarOffsetMs) / dayMs) * dayMs + dayMs / 2 - solarOffsetMs
        if (start > nowMs) start -= dayMs
        // If it is already morning past sunrise, look at the next night.
        val samples = ArrayList<AltSample>()
        val step = stepMin * 60_000L
        var t = start
        while (t <= start + dayMs) {
            samples.add(AltSample(
                t,
                Ephemeris.altAz(Ephemeris.sun(t), t, latDeg, lonDeg).altDeg,
                Ephemeris.altAz(Ephemeris.moon(t), t, latDeg, lonDeg).altDeg,
                Ephemeris.altAz(Ephemeris.GALACTIC_CENTER, t, latDeg, lonDeg).altDeg,
            ))
            t += step
        }
        fun crossing(sel: (AltSample) -> Double, level: Double, rising: Boolean): Long? {
            for (i in 1 until samples.size) {
                val a = sel(samples[i - 1]); val b = sel(samples[i])
                val ok = if (rising) a < level && b >= level else a > level && b <= level
                if (ok) {
                    val f = (level - a) / (b - a)
                    return samples[i - 1].epochMs + (f * step).toLong()
                }
            }
            return null
        }
        val sunset = crossing({ it.sunAlt }, -0.833, false)
        val sunrise = crossing({ it.sunAlt }, -0.833, true)
        val dusk = crossing({ it.sunAlt }, -18.0, false)
        val dawn = crossing({ it.sunAlt }, -18.0, true)
        val moonrise = crossing({ it.moonAlt }, 0.125, true)
        val moonset = crossing({ it.moonAlt }, 0.125, false)
        val mid = samples.minBy { it.sunAlt }.epochMs
        val (illum, waxing) = Ephemeris.moonPhase(mid)

        var ws: Long? = null; var we: Long? = null
        var maxAlt = -90.0; var maxT: Long? = null
        var dark = 0.0
        for (s in samples) {
            val night = s.sunAlt < -18
            val moonOk = s.moonAlt < 0 || illum < 0.25
            if (night && s.moonAlt < 0) dark += stepMin / 60.0
            if (night && moonOk && s.coreAlt > 10) {
                if (ws == null) ws = s.epochMs
                we = s.epochMs
                if (s.coreAlt > maxAlt) { maxAlt = s.coreAlt; maxT = s.epochMs }
            }
        }
        return NightPlan(samples, sunset, sunrise, dusk, dawn, moonrise, moonset, illum, waxing, ws, we,
            max(maxAlt, -90.0), maxT, dark)
    }
}

/**
 * The NPF rule (Frédéric Michaud, Société d'Astronomie Populaire) — maximum exposure before
 * stars visibly trail, accounting for pixel pitch and aperture, unlike the "500 rule" which is
 * wildly optimistic for tiny phone pixels.
 *
 *   t = (16.856·N + 0.0997·f + 13.713·p) / (f · cos δ)
 *
 * N = f-number, f = real focal length (mm), p = pixel pitch (µm), δ = declination aimed at.
 */
object NpfRule {
    fun maxExposureSec(fNumber: Double, focalMm: Double, pixelPitchUm: Double, declinationDeg: Double = 0.0): Double {
        val cosd = max(0.05, cos(Math.toRadians(abs(declinationDeg))))
        return (16.856 * fNumber + 0.0997 * focalMm + 13.713 * pixelPitchUm) / (focalMm * cosd)
    }

    /** Classic "500 rule" with the 35 mm-equivalent focal length, shown for comparison only. */
    fun rule500(equivFocalMm: Double) = 500.0 / equivFocalMm

    /** Sky drift in pixels during [seconds] at declination [decDeg] (the trailing this limits). */
    fun driftPixels(seconds: Double, focalMm: Double, pixelPitchUm: Double, decDeg: Double = 0.0): Double {
        val arcsecPerPx = 206.265 * pixelPitchUm / focalMm
        return 15.041 * seconds * cos(Math.toRadians(decDeg)) / arcsecPerPx
    }
}
