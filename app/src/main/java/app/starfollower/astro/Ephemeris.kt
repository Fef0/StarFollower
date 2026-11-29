package app.starfollower.astro

import kotlin.math.PI
import kotlin.math.acos
import kotlin.math.asin
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin
import kotlin.math.sqrt

/** Equatorial coordinates in degrees. */
data class RaDec(val raDeg: Double, val decDeg: Double)

/** Horizontal coordinates in degrees (azimuth from north through east). */
data class AltAz(val altDeg: Double, val azDeg: Double)

/**
 * Low-precision ephemerides (Astronomical Almanac / Meeus approximations, ~0.01° for the Sun,
 * ~0.3° for the Moon) — plenty for planning a shoot and for sky overlays.
 */
object Ephemeris {
    private const val D2R = PI / 180.0
    private const val R2D = 180.0 / PI

    fun julianDay(epochMs: Long): Double = epochMs / 86_400_000.0 + 2_440_587.5

    /** Days since J2000.0. */
    fun d(epochMs: Long) = julianDay(epochMs) - 2_451_545.0

    /** Greenwich mean sidereal time in degrees. */
    fun gmstDeg(epochMs: Long): Double = norm360(280.46061837 + 360.98564736629 * d(epochMs))

    fun lstDeg(epochMs: Long, lonDeg: Double) = norm360(gmstDeg(epochMs) + lonDeg)

    fun sun(epochMs: Long): RaDec {
        val n = d(epochMs)
        val l = norm360(280.460 + 0.9856474 * n)
        val g = norm360(357.528 + 0.9856003 * n) * D2R
        val lambda = (l + 1.915 * sin(g) + 0.020 * sin(2 * g)) * D2R
        val eps = (23.439 - 0.0000004 * n) * D2R
        val ra = atan2(cos(eps) * sin(lambda), cos(lambda)) * R2D
        val dec = asin(sin(eps) * sin(lambda)) * R2D
        return RaDec(norm360(ra), dec)
    }

    /** Geocentric Moon (main periodic terms of the ELP theory, Meeus ch. 47 abridged). */
    fun moon(epochMs: Long): RaDec {
        val t = d(epochMs) / 36525.0
        val lp = norm360(218.3164477 + 481267.88123421 * t)
        val dd = norm360(297.8501921 + 445267.1114034 * t) * D2R
        val m = norm360(357.5291092 + 35999.0502909 * t) * D2R
        val mp = norm360(134.9633964 + 477198.8675055 * t) * D2R
        val f = norm360(93.2720950 + 483202.0175233 * t) * D2R
        val lon = lp + 6.288774 * sin(mp) + 1.274027 * sin(2 * dd - mp) + 0.658314 * sin(2 * dd) +
            0.213618 * sin(2 * mp) - 0.185116 * sin(m) - 0.114332 * sin(2 * f) +
            0.058793 * sin(2 * dd - 2 * mp) + 0.057066 * sin(2 * dd - m - mp) + 0.053322 * sin(2 * dd + mp) +
            0.045758 * sin(2 * dd - m) - 0.040923 * sin(m - mp) - 0.034720 * sin(dd) - 0.030383 * sin(m + mp)
        val lat = 5.128122 * sin(f) + 0.280602 * sin(mp + f) + 0.277693 * sin(mp - f) + 0.173237 * sin(2 * dd - f) +
            0.055413 * sin(2 * dd - mp + f) + 0.046271 * sin(2 * dd - mp - f)
        val eps = (23.439291 - 0.0130042 * t) * D2R
        val l = lon * D2R; val b = lat * D2R
        val ra = atan2(sin(l) * cos(eps) - (sin(b) / cos(b)) * sin(eps), cos(l)) * R2D
        val dec = asin(sin(b) * cos(eps) + cos(b) * sin(eps) * sin(l)) * R2D
        return RaDec(norm360(ra), dec)
    }

    /** Illuminated fraction of the Moon (0 new … 1 full) and whether it is waxing. */
    fun moonPhase(epochMs: Long): Pair<Double, Boolean> {
        val s = sun(epochMs); val m = moon(epochMs)
        val elong = angularDistance(s, m)
        val illum = (1 - cos(elong * D2R)) / 2
        // Waxing when the Moon is east of the Sun (RA ahead, modulo 360).
        val waxing = norm360(m.raDeg - s.raDeg) < 180
        return Pair(illum, waxing)
    }

    fun angularDistance(a: RaDec, b: RaDec): Double {
        val c = sin(a.decDeg * D2R) * sin(b.decDeg * D2R) + cos(a.decDeg * D2R) * cos(b.decDeg * D2R) * cos((a.raDeg - b.raDeg) * D2R)
        return acos(c.coerceIn(-1.0, 1.0)) * R2D
    }

    fun altAz(eq: RaDec, epochMs: Long, latDeg: Double, lonDeg: Double): AltAz {
        val ha = (lstDeg(epochMs, lonDeg) - eq.raDeg) * D2R
        val dec = eq.decDeg * D2R; val lat = latDeg * D2R
        val sinAlt = sin(dec) * sin(lat) + cos(dec) * cos(lat) * cos(ha)
        val alt = asin(sinAlt.coerceIn(-1.0, 1.0))
        val az = atan2(-sin(ha) * cos(dec), sin(dec) * cos(lat) - cos(dec) * sin(lat) * cos(ha))
        return AltAz(alt * R2D, norm360(az * R2D))
    }

    /** Inverse of [altAz]: which sky position is at the given horizontal direction now. */
    fun raDec(h: AltAz, epochMs: Long, latDeg: Double, lonDeg: Double): RaDec {
        val alt = h.altDeg * D2R; val az = h.azDeg * D2R; val lat = latDeg * D2R
        val sinDec = sin(alt) * sin(lat) + cos(alt) * cos(lat) * cos(az)
        val dec = asin(sinDec.coerceIn(-1.0, 1.0))
        val ha = atan2(-sin(az) * cos(alt), sin(alt) * cos(lat) - cos(alt) * sin(lat) * cos(az))
        return RaDec(norm360(lstDeg(epochMs, lonDeg) - ha * R2D), dec * R2D)
    }

    /** Galactic centre (Sgr A*), the bright core of the Milky Way. */
    val GALACTIC_CENTER = RaDec(266.405, -28.936)
    val NORTH_CELESTIAL_POLE = RaDec(0.0, 90.0)

    fun norm360(a: Double): Double { val r = a % 360.0; return if (r < 0) r + 360.0 else r }

    /** Simple atmospheric refraction (Bennett), degrees to add to the true altitude. */
    fun refraction(altDeg: Double): Double {
        if (altDeg < -1) return 0.0
        return 1.02 / (60.0 * kotlin.math.tan((altDeg + 10.3 / (altDeg + 5.11)) * D2R))
    }

    @Suppress("unused")
    private fun fracDay(x: Double) = x - floor(x)

    @Suppress("unused")
    private fun hyp(a: Double, b: Double) = sqrt(a * a + b * b)
}
