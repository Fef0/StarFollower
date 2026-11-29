package app.starfollower.processing

/**
 * Bayer colour-filter-array layout of a RAW_SENSOR frame. Colour indices are 0 = R, 1 = G, 2 = B.
 * The 2×2 tile is indexed row-major: `(y and 1) * 2 + (x and 1)`.
 */
enum class CfaPattern(private val tile: IntArray) {
    RGGB(intArrayOf(0, 1, 1, 2)),
    GRBG(intArrayOf(1, 0, 2, 1)),
    GBRG(intArrayOf(1, 2, 0, 1)),
    BGGR(intArrayOf(2, 1, 1, 0)),
    MONO(intArrayOf(1, 1, 1, 1));

    fun colorAt(x: Int, y: Int): Int = tile[((y and 1) shl 1) or (x and 1)]

    fun colorAtTile(tileIndex: Int): Int = tile[tileIndex]

    /** Camera2 lens-shading channel (0 = R, 1 = G on even rows, 2 = G on odd rows, 3 = B). */
    fun shadingChannelAt(x: Int, y: Int): Int = when (colorAt(x, y)) {
        0 -> 0
        2 -> 3
        else -> if ((y and 1) == 0) 1 else 2
    }

    /** Offset (dx, dy) inside the 2×2 tile of the first site with the given colour. */
    fun firstOffset(color: Int): Pair<Int, Int> {
        for (i in 0 until 4) if (tile[i] == color) return Pair(i and 1, i shr 1)
        return Pair(0, 0)
    }

    companion object {
        /** Maps Camera2's SENSOR_INFO_COLOR_FILTER_ARRANGEMENT values. */
        fun fromCamera2(value: Int?): CfaPattern = when (value) {
            0 -> RGGB
            1 -> GRBG
            2 -> GBRG
            3 -> BGGR
            5, 6 -> MONO // MONO / NIR
            else -> RGGB
        }
    }
}

/** Per-frame sensor metadata needed to calibrate a RAW frame. Pure data, no Android types. */
data class FrameMeta(
    val width: Int,
    val height: Int,
    val cfa: CfaPattern,
    /** Black level per 2×2 tile position (row-major), in raw DN. */
    val blackLevel: FloatArray,
    val whiteLevel: Float,
    val exposureNs: Long,
    val iso: Int,
    val timestampNs: Long,
    /** As-shot neutral in camera RGB (Camera2 SENSOR_NEUTRAL_COLOR_POINT), null if unknown. */
    val neutral: FloatArray? = null,
    /** Camera2 SENSOR_NOISE_PROFILE as (S, O) pairs per CFA channel, normalised to [0,1] signal. */
    val noiseProfile: DoubleArray? = null,
    val focusDistanceDiopters: Float = 0f,
    val batteryTempC: Float = Float.NaN,
) {
    fun blackAt(x: Int, y: Int): Float = blackLevel[((y and 1) shl 1) or (x and 1)]
}

/** A frame of calibrated, black-subtracted, normalised CFA data (0 = black, 1 = white level). */
class CfaImage(val width: Int, val height: Int, val cfa: CfaPattern, val data: FloatArray = FloatArray(width * height)) {
    init { require(data.size == width * height) }
    operator fun get(x: Int, y: Int): Float = data[y * width + x]
}

/** Planar linear RGB image. */
class RgbImage(val width: Int, val height: Int,
               val r: FloatArray = FloatArray(width * height),
               val g: FloatArray = FloatArray(width * height),
               val b: FloatArray = FloatArray(width * height)) {
    val size get() = width * height
    fun channels() = arrayOf(r, g, b)
    fun copy() = RgbImage(width, height, r.copyOf(), g.copyOf(), b.copyOf())

    fun luminance(out: FloatArray = FloatArray(size)): FloatArray {
        for (i in 0 until size) out[i] = 0.2126f * r[i] + 0.7152f * g[i] + 0.0722f * b[i]
        return out
    }
}
