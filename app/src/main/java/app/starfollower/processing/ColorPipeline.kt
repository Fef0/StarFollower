package app.starfollower.processing

import kotlin.math.max
import kotlin.math.pow

/**
 * Sensor colour calibration as reported by Camera2 (same semantics as DNG tags):
 * colorMatrix = XYZ → camera (COLOR_TRANSFORM), forwardMatrix = white-balanced camera → XYZ(D50).
 * Matrices are row-major 3×3.
 */
data class ColorCalibration(
    val colorMatrix1: FloatArray? = null,
    val colorMatrix2: FloatArray? = null,
    val forwardMatrix1: FloatArray? = null,
    val forwardMatrix2: FloatArray? = null,
    /** Camera2 reference illuminant codes (EXIF LightSource): 17 = std A, 21 = D65, ... */
    val illuminant1: Int = 17,
    val illuminant2: Int = 21,
) {
    /** Prefer the daylight-ish matrix (D65/D55/D50) since stars are roughly daylight-balanced. */
    fun daylightColorMatrix(): FloatArray? = when {
        isDaylight(illuminant2) && colorMatrix2 != null -> colorMatrix2
        isDaylight(illuminant1) && colorMatrix1 != null -> colorMatrix1
        else -> colorMatrix2 ?: colorMatrix1
    }

    fun daylightForwardMatrix(): FloatArray? = when {
        isDaylight(illuminant2) && forwardMatrix2 != null -> forwardMatrix2
        isDaylight(illuminant1) && forwardMatrix1 != null -> forwardMatrix1
        else -> forwardMatrix2 ?: forwardMatrix1
    }

    private fun isDaylight(code: Int) = code in setOf(1, 9, 20, 21, 22, 23)
}

enum class WhiteBalanceMode(val label: String) { DAYLIGHT("Daylight"), AS_SHOT("As shot"), KELVIN("Kelvin"), CUSTOM("Custom gains") }

object ColorPipeline {

    private val XYZ_D50_TO_SRGB = floatArrayOf(
        3.1338561f, -1.6168667f, -0.4906146f,
        -0.9787684f, 1.9161415f, 0.0334540f,
        0.0719453f, -0.2289914f, 1.4052427f,
    )

    /** Camera-space neutral (G = 1) for a given white point XYZ, using the XYZ→camera matrix. */
    fun neutralFor(cm: FloatArray, xyz: FloatArray): FloatArray {
        val n = mul(cm, xyz)
        val g = max(1e-6f, n[1])
        return floatArrayOf(n[0] / g, 1f, n[2] / g)
    }

    fun daylightNeutral(cal: ColorCalibration): FloatArray? =
        cal.daylightColorMatrix()?.let { neutralFor(it, floatArrayOf(0.95047f, 1f, 1.08883f)) }

    /** Blackbody/daylight-locus white point (CIE xy → XYZ) for a colour temperature. */
    fun kelvinToXyz(k: Float): FloatArray {
        val t = k.coerceIn(2000f, 12000f).toDouble()
        // Kim et al. cubic spline approximation of the Planckian locus.
        val x = when {
            t <= 4000 -> -0.2661239e9 / (t * t * t) - 0.2343589e6 / (t * t) + 0.8776956e3 / t + 0.179910
            else -> -3.0258469e9 / (t * t * t) + 2.1070379e6 / (t * t) + 0.2226347e3 / t + 0.240390
        }
        val y = when {
            t <= 2222 -> -1.1063814 * x.pow(3) - 1.34811020 * x * x + 2.18555832 * x - 0.20219683
            t <= 4000 -> -0.9549476 * x.pow(3) - 1.37418593 * x * x + 2.09137015 * x - 0.16748867
            else -> 3.0817580 * x.pow(3) - 5.87338670 * x * x + 3.75112997 * x - 0.37001483
        }
        return floatArrayOf((x / y).toFloat(), 1f, ((1 - x - y) / y).toFloat())
    }

    /**
     * Builds the 3×3 matrix taking raw camera RGB to linear sRGB, white-balanced with [neutral]
     * (camera RGB of a white object). Falls back to plain white balance when the camera
     * publishes no forward matrix.
     */
    fun cameraToSrgb(cal: ColorCalibration, neutral: FloatArray): FloatArray {
        val wb = floatArrayOf(1f / max(1e-6f, neutral[0]), 1f / max(1e-6f, neutral[1]), 1f / max(1e-6f, neutral[2]))
        val wbm = floatArrayOf(wb[0], 0f, 0f, 0f, wb[1], 0f, 0f, 0f, wb[2])
        val fm = cal.daylightForwardMatrix()
        if (fm != null) return mul3(XYZ_D50_TO_SRGB, mul3(fm, wbm))
        val cm = cal.daylightColorMatrix()
        if (cm != null) {
            // camera → XYZ ≈ inverse(CM), rescaled so the neutral maps to D65 white; then to sRGB (D65).
            val inv = invert3(cm) ?: return wbm
            val xyzToSrgbD65 = floatArrayOf(
                3.2404542f, -1.5371385f, -0.4985314f,
                -0.9692660f, 1.8760108f, 0.0415560f,
                0.0556434f, -0.2040259f, 1.0572252f,
            )
            val m = mul3(xyzToSrgbD65, inv)
            // Normalise rows so that the neutral maps to (1,1,1).
            val nn = mul(m, neutral)
            return FloatArray(9) { m[it] / max(1e-6f, nn[it / 3]) }
        }
        return wbm
    }

    fun apply(img: RgbImage, m: FloatArray) {
        Parallel.rows(img.height) { y0, y1 ->
            for (i in y0 * img.width until y1 * img.width) {
                val r = img.r[i]; val g = img.g[i]; val b = img.b[i]
                img.r[i] = m[0] * r + m[1] * g + m[2] * b
                img.g[i] = m[3] * r + m[4] * g + m[5] * b
                img.b[i] = m[6] * r + m[7] * g + m[8] * b
            }
        }
    }

    fun mul(m: FloatArray, v: FloatArray) = floatArrayOf(
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2],
    )

    fun mul3(a: FloatArray, b: FloatArray) = FloatArray(9) { k ->
        val r = k / 3; val c = k % 3
        a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
    }

    fun invert3(m: FloatArray): FloatArray? {
        val det = m[0] * (m[4] * m[8] - m[5] * m[7]) - m[1] * (m[3] * m[8] - m[5] * m[6]) + m[2] * (m[3] * m[7] - m[4] * m[6])
        if (kotlin.math.abs(det) < 1e-12f) return null
        val id = 1f / det
        return floatArrayOf(
            (m[4] * m[8] - m[5] * m[7]) * id, (m[2] * m[7] - m[1] * m[8]) * id, (m[1] * m[5] - m[2] * m[4]) * id,
            (m[5] * m[6] - m[3] * m[8]) * id, (m[0] * m[8] - m[2] * m[6]) * id, (m[2] * m[3] - m[0] * m[5]) * id,
            (m[3] * m[7] - m[4] * m[6]) * id, (m[1] * m[6] - m[0] * m[7]) * id, (m[0] * m[4] - m[1] * m[3]) * id,
        )
    }
}
