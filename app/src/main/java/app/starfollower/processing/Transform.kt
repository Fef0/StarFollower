package app.starfollower.processing

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

/**
 * A 2-D geometric mapping from reference-frame coordinates to target-frame coordinates.
 * The warp samples the target at `map(reference pixel)`.
 */
sealed interface Transform2D {
    fun mapX(x: Double, y: Double): Double
    fun mapY(x: Double, y: Double): Double

    /** Serialised as "kind:c0,c1,..." for session files. */
    fun encode(): String

    companion object {
        fun decode(s: String): Transform2D {
            val (kind, rest) = s.split(":", limit = 2)
            val c = rest.split(",").map { it.toDouble() }.toDoubleArray()
            return when (kind) {
                "affine" -> Affine(c[0], c[1], c[2], c[3], c[4], c[5])
                "poly2" -> Poly2(c.copyOfRange(0, 6), c.copyOfRange(6, 12), c[12], c[13], c[14])
                else -> error("Unknown transform $kind")
            }
        }
    }
}

/** x' = a·x + b·y + c,  y' = d·x + e·y + f. Similarity transforms are a special case. */
data class Affine(val a: Double, val b: Double, val c: Double, val d: Double, val e: Double, val f: Double) : Transform2D {
    override fun mapX(x: Double, y: Double) = a * x + b * y + c
    override fun mapY(x: Double, y: Double) = d * x + e * y + f
    override fun encode() = "affine:$a,$b,$c,$d,$e,$f"

    val rotationDeg: Double get() = Math.toDegrees(atan2(d, a))
    val scale: Double get() = sqrt(abs(a * e - b * d))

    fun inverse(): Affine {
        val det = a * e - b * d
        val ia = e / det; val ib = -b / det; val id = -d / det; val ie = a / det
        return Affine(ia, ib, -(ia * c + ib * f), id, ie, -(id * c + ie * f))
    }

    /** (this ∘ other)(p) = this(other(p)). */
    fun compose(other: Affine) = Affine(
        a * other.a + b * other.d, a * other.b + b * other.e, a * other.c + b * other.f + c,
        d * other.a + e * other.d, d * other.b + e * other.e, d * other.c + e * other.f + f,
    )

    /**
     * The same mapping expressed in a smaller coordinate system where `full = s·small + o`
     * (e.g. s = 2, o = 0.5 for 2×2 superpixels): small' = (T(s·small + o) - o) / s.
     */
    fun inScaledCoords(s: Double, o: Double): Affine =
        Affine(a, b, (a * o + b * o + c - o) / s, d, e, (d * o + e * o + f - o) / s)

    /** Inverse of [inScaledCoords]: lifts a small-coordinate mapping to full coordinates. */
    fun fromScaledCoords(s: Double, o: Double): Affine =
        Affine(a, b, s * c + o - a * o - b * o, d, e, s * f + o - d * o - e * o)

    companion object {
        val IDENTITY = Affine(1.0, 0.0, 0.0, 0.0, 1.0, 0.0)
    }
}

/**
 * Second-order polynomial warp in normalised coordinates (u = (x - cx)/s, v = (y - cy)/s):
 * x' = Σ px_i·m_i(u,v), with monomials [1, u, v, u², uv, v²]. Absorbs lens distortion and
 * the perspective of the rotating sky on wide lenses.
 */
data class Poly2(val px: DoubleArray, val py: DoubleArray, val cx: Double, val cy: Double, val s: Double) : Transform2D {
    override fun mapX(x: Double, y: Double): Double {
        val u = (x - cx) / s; val v = (y - cy) / s
        return px[0] + px[1] * u + px[2] * v + px[3] * u * u + px[4] * u * v + px[5] * v * v
    }
    override fun mapY(x: Double, y: Double): Double {
        val u = (x - cx) / s; val v = (y - cy) / s
        return py[0] + py[1] * u + py[2] * v + py[3] * u * u + py[4] * u * v + py[5] * v * v
    }
    override fun encode() = "poly2:" + (px.toList() + py.toList() + listOf(cx, cy, s)).joinToString(",")
    override fun equals(other: Any?) = other is Poly2 && px.contentEquals(other.px) && py.contentEquals(other.py)
    override fun hashCode() = px.contentHashCode() * 31 + py.contentHashCode()
}

/**
 * Expresses [inner] (defined in "full" coordinates) in a smaller grid where
 * `full = s·small + o` — e.g. to drive a quarter-resolution preview with full-resolution solutions.
 */
data class ScaledTransform(val inner: Transform2D, val s: Double, val o: Double) : Transform2D {
    override fun mapX(x: Double, y: Double) = (inner.mapX(s * x + o, s * y + o) - o) / s
    override fun mapY(x: Double, y: Double) = (inner.mapY(s * x + o, s * y + o) - o) / s
    override fun encode() = inner.encode()
}

/** Tiny dense linear least-squares solver (normal equations + Gaussian elimination). */
object LeastSquares {
    /** Solves A·x = b for square [a] (n×n, row-major). Returns null if singular. */
    fun solve(a: Array<DoubleArray>, b: DoubleArray): DoubleArray? {
        val n = b.size
        val m = Array(n) { i -> DoubleArray(n + 1).also { r -> a[i].copyInto(r); r[n] = b[i] } }
        for (col in 0 until n) {
            var piv = col
            for (r in col + 1 until n) if (abs(m[r][col]) > abs(m[piv][col])) piv = r
            if (abs(m[piv][col]) < 1e-12) return null
            val t = m[piv]; m[piv] = m[col]; m[col] = t
            for (r in 0 until n) if (r != col) {
                val fct = m[r][col] / m[col][col]
                if (fct != 0.0) for (k in col..n) m[r][k] -= fct * m[col][k]
            }
        }
        return DoubleArray(n) { m[it][n] / m[it][it] }
    }

    /** Fits y ≈ Σ c_j·basis_j over rows of [design]. */
    fun fit(design: List<DoubleArray>, y: DoubleArray, weights: DoubleArray? = null): DoubleArray? {
        if (design.isEmpty()) return null
        val n = design[0].size
        val ata = Array(n) { DoubleArray(n) }
        val atb = DoubleArray(n)
        for ((r, row) in design.withIndex()) {
            val w = weights?.get(r) ?: 1.0
            for (i in 0 until n) {
                atb[i] += w * row[i] * y[r]
                for (j in 0 until n) ata[i][j] += w * row[i] * row[j]
            }
        }
        return solve(ata, atb)
    }
}
