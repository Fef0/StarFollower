package app.starfollower.astro

import java.io.InputStream
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Bright-star catalogue (to magnitude 5.5), constellation stick figures and names, and the Milky
 * Way outline, for the sky map. Data derived from d3-celestial (© Olaf Frohn, BSD-3-Clause),
 * which compiles the Hipparcos catalogue and IAU constellation figures.
 */
class SkyCatalog(
    val stars: List<CatalogStar>,
    val lines: List<ConstellationLine>,
    val labels: List<ConstellationLabel>,
    val milkyWay: List<List<RaDec>>,
) {
    data class CatalogStar(val pos: RaDec, val mag: Float, val bv: Float, val name: String)
    data class ConstellationLine(val id: String, val points: List<RaDec>)
    data class ConstellationLabel(val id: String, val pos: RaDec, val rank: Int, val name: String)

    companion object {
        fun parse(input: InputStream): SkyCatalog {
            val stars = ArrayList<CatalogStar>(3000)
            val lines = ArrayList<ConstellationLine>()
            val labels = ArrayList<ConstellationLabel>()
            val mw = ArrayList<List<RaDec>>()
            fun pts(t: List<String>, from: Int) = (from until t.size - 1 step 2).map { RaDec(t[it].toDouble(), t[it + 1].toDouble()) }
            input.bufferedReader().useLines { seq ->
                for (line in seq) {
                    if (line.isEmpty() || line[0] == '#') continue
                    val t = line.split(' ')
                    when (t[0]) {
                        "S" -> stars.add(CatalogStar(RaDec(t[1].toDouble(), t[2].toDouble()), t[3].toFloat(), t[4].toFloat(),
                            if (t.size > 5) t[5].replace('_', ' ') else ""))
                        "L" -> lines.add(ConstellationLine(t[1], pts(t, 2)))
                        "C" -> labels.add(ConstellationLabel(t[1], RaDec(t[2].toDouble(), t[3].toDouble()), t[4].toInt(), t[5].replace('_', ' ')))
                        "M" -> mw.add(pts(t, 1))
                    }
                }
            }
            return SkyCatalog(stars, lines, labels, mw)
        }
    }
}

/** Heliocentric planets from JPL's approximate Keplerian elements (Standish, valid 1800–2050, ~arcminutes). */
object Planets {
    private const val D2R = PI / 180.0

    enum class Planet(
        val label: String,
        val a: Double, val aR: Double, val e: Double, val eR: Double, val i: Double, val iR: Double,
        val l: Double, val lR: Double, val peri: Double, val periR: Double, val node: Double, val nodeR: Double,
        /** Rough visual magnitude at a typical opposition (for drawing size only). */
        val typicalMag: Float,
    ) {
        MERCURY("Mercury", 0.38709927, 0.00000037, 0.20563593, 0.00001906, 7.00497902, -0.00594749,
            252.25032350, 149472.67411175, 77.45779628, 0.16047689, 48.33076593, -0.12534081, -0.5f),
        VENUS("Venus", 0.72333566, 0.00000390, 0.00677672, -0.00004107, 3.39467605, -0.00078890,
            181.97909950, 58517.81538729, 131.60246718, 0.00268329, 76.67984255, -0.27769418, -4.2f),
        EARTH("Earth", 1.00000261, 0.00000562, 0.01671123, -0.00004392, -0.00001531, -0.01294668,
            100.46457166, 35999.37244981, 102.93768193, 0.32327364, 0.0, 0.0, 0f),
        MARS("Mars", 1.52371034, 0.00001847, 0.09339410, 0.00007882, 1.84969142, -0.00813131,
            -4.55343205, 19140.30268499, -23.94362959, 0.44441088, 49.55953891, -0.29257343, 0.5f),
        JUPITER("Jupiter", 5.20288700, -0.00011607, 0.04838624, -0.00013253, 1.30439695, -0.00183714,
            34.39644051, 3034.74612775, 14.72847983, 0.21252668, 100.47390909, 0.20469106, -2.5f),
        SATURN("Saturn", 9.53667594, -0.00125060, 0.05386179, -0.00050991, 2.48599187, 0.00193609,
            49.95424423, 1222.49362201, 92.59887831, -0.41897216, 113.66242448, -0.28867794, 0.5f),
        URANUS("Uranus", 19.18916464, -0.00196176, 0.04725744, -0.00004397, 0.77263783, -0.00242939,
            313.23810451, 428.48202785, 170.95427630, 0.40805281, 74.01692503, 0.04240589, 5.7f),
        NEPTUNE("Neptune", 30.06992276, 0.00026291, 0.00859048, 0.00005105, 1.77004347, 0.00035372,
            -55.12002969, 218.45945325, 44.96476227, -0.32241464, 131.78422574, -0.00508664, 7.8f),
    }

    /** Heliocentric ecliptic (J2000) position in AU. */
    fun heliocentric(p: Planet, epochMs: Long): DoubleArray {
        val t = Ephemeris.d(epochMs) / 36525.0
        val a = p.a + p.aR * t
        val e = p.e + p.eR * t
        val inc = (p.i + p.iR * t) * D2R
        val l = p.l + p.lR * t
        val peri = p.peri + p.periR * t
        val node = p.node + p.nodeR * t
        val w = (peri - node) * D2R
        var m = Ephemeris.norm360(l - peri)
        if (m > 180) m -= 360
        val mr = m * D2R
        var ea = mr + e * sin(mr)
        repeat(8) { ea -= (ea - e * sin(ea) - mr) / (1 - e * cos(ea)) }
        val xp = a * (cos(ea) - e)
        val yp = a * sqrt(1 - e * e) * sin(ea)
        val om = node * D2R
        val x = (cos(w) * cos(om) - sin(w) * sin(om) * cos(inc)) * xp + (-sin(w) * cos(om) - cos(w) * sin(om) * cos(inc)) * yp
        val y = (cos(w) * sin(om) + sin(w) * cos(om) * cos(inc)) * xp + (-sin(w) * sin(om) + cos(w) * cos(om) * cos(inc)) * yp
        val z = (sin(w) * sin(inc)) * xp + (cos(w) * sin(inc)) * yp
        return doubleArrayOf(x, y, z)
    }

    /** Geocentric equatorial position (J2000, no light-time correction). */
    fun position(p: Planet, epochMs: Long): RaDec {
        val pl = heliocentric(p, epochMs); val ea = heliocentric(Planet.EARTH, epochMs)
        val x = pl[0] - ea[0]; val y = pl[1] - ea[1]; val z = pl[2] - ea[2]
        val eps = 23.43928 * D2R
        val ye = y * cos(eps) - z * sin(eps)
        val ze = y * sin(eps) + z * cos(eps)
        val ra = Ephemeris.norm360(atan2(ye, x) / D2R)
        val dec = atan2(ze, sqrt(x * x + ye * ye)) / D2R
        return RaDec(ra, dec)
    }

    val VISIBLE = listOf(Planet.MERCURY, Planet.VENUS, Planet.MARS, Planet.JUPITER, Planet.SATURN, Planet.URANUS, Planet.NEPTUNE)
}

/**
 * Projects sky directions into the viewfinder from the phone's orientation. The rotation-vector
 * sensor gives device → world (east, magnetic north, up); the rear camera looks along device −Z
 * with image right = device +X and image up = device +Y (portrait).
 */
class SkyProjector(
    /** Row-major 3×3 rotation matrix from [android.hardware.SensorManager.getRotationMatrixFromVector]. */
    private val r: FloatArray,
    /** Magnetic declination + user correction, degrees (true azimuth = magnetic + this). */
    private val azimuthCorrectionDeg: Double,
    /** Horizontal field of view across the view width, degrees. */
    hFovDeg: Double,
    private val viewW: Float,
    private val viewH: Float,
) {
    private val f = (viewW / 2) / kotlin.math.tan(Math.toRadians(hFovDeg / 2)).toFloat()

    private val cc = cos(Math.toRadians(azimuthCorrectionDeg)).toFloat()
    private val sc = sin(Math.toRadians(azimuthCorrectionDeg)).toFloat()

    /** Unit vector in the true-north ENU frame for a horizontal position. */
    fun enu(h: AltAz): FloatArray {
        val alt = Math.toRadians(h.altDeg)
        val az = Math.toRadians(h.azDeg)
        return floatArrayOf((cos(alt) * sin(az)).toFloat(), (cos(alt) * cos(az)).toFloat(), sin(alt).toFloat())
    }

    /** Screen position (px) of a true-north ENU direction; false when behind the camera. */
    fun project(v: FloatArray, out: FloatArray): Boolean {
        // True → magnetic frame of the sensor (azimuth − correction), then device = Rᵀ · world.
        val wx = v[0] * cc - v[1] * sc
        val wy = v[1] * cc + v[0] * sc
        val wz = v[2]
        val dx = r[0] * wx + r[3] * wy + r[6] * wz
        val dy = r[1] * wx + r[4] * wy + r[7] * wz
        val dz = r[2] * wx + r[5] * wy + r[8] * wz
        val depth = -dz
        if (depth <= 0.05f) return false
        out[0] = viewW / 2 + f * dx / depth
        out[1] = viewH / 2 - f * dy / depth
        return true
    }
}
