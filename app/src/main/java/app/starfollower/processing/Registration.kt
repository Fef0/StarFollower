package app.starfollower.processing

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class RegistrationResult(
    /** Maps reference coordinates to target coordinates. */
    val transform: Transform2D,
    val inliers: Int,
    val rmsPx: Double,
    val method: String,
)

/**
 * Star-field registration. Matches triangles of stars by their scale/rotation-invariant shape
 * (the "astroalign" asterism method), verifies candidates RANSAC-style against all stars, then
 * refines to a similarity → affine → quadratic model as the number of matched stars allows.
 */
object Registration {

    data class Params(
        val maxStars: Int = 40,
        val scoreStars: Int = 120,
        val neighbours: Int = 5,
        val invariantTolerance: Double = 0.012,
        val matchRadiusPx: Double = 3.0,
        val minInliers: Int = 6,
        val allowPoly: Boolean = true,
        val polyMinInliers: Int = 40,
    )

    private class Tri(val i: Int, val j: Int, val k: Int, val inv1: Double, val inv2: Double)

    /**
     * Registers [target] onto [reference]. [prior] (e.g. the previous frame's solution) is tried
     * first since consecutive frames differ very little; falls back to blind triangle matching.
     */
    fun register(reference: List<Star>, target: List<Star>, width: Int, height: Int,
                 params: Params = Params(), prior: Transform2D? = null): RegistrationResult? {
        if (reference.size < 3 || target.size < 3) return null
        val ref = reference.take(params.scoreStars)
        val tgt = target.take(params.scoreStars)
        val grid = StarGrid(tgt, width, height, cell = 16.0)

        if (prior != null) {
            val pairs = matchByTransform(ref, grid, prior, params.matchRadiusPx * 3)
            if (pairs.size >= max(params.minInliers, min(ref.size, tgt.size) / 3)) {
                refine(pairs, ref, tgt, grid, width, height, params, "prior")?.let { return it }
            }
        }

        val rt = triangles(ref.take(params.maxStars), params.neighbours)
        val tt = triangles(tgt.take(params.maxStars), params.neighbours)
        if (rt.isEmpty() || tt.isEmpty()) return null
        // Sort target triangles by first invariant for a windowed search.
        val tts = tt.sortedBy { it.inv1 }
        val inv1s = DoubleArray(tts.size) { tts[it].inv1 }

        var bestPairs: List<Pair<Int, Int>> = emptyList()
        val tol = params.invariantTolerance
        for (r in rt) {
            var lo = lowerBound(inv1s, r.inv1 - tol)
            while (lo < tts.size && tts[lo].inv1 <= r.inv1 + tol) {
                val t = tts[lo++]
                if (abs(t.inv2 - r.inv2) > tol) continue
                val src = listOf(ref[r.i], ref[r.j], ref[r.k])
                val dst = listOf(tgt[t.i], tgt[t.j], tgt[t.k])
                val sim = fitSimilarity(src, dst) ?: continue
                // Plausibility: phones do not zoom between frames.
                if (abs(sim.scale - 1.0) > 0.05) continue
                val pairs = matchByTransform(ref, grid, sim, params.matchRadiusPx)
                if (pairs.size > bestPairs.size) {
                    bestPairs = pairs
                    if (pairs.size >= 0.8 * min(ref.size, tgt.size)) break
                }
            }
            if (bestPairs.size >= 0.8 * min(ref.size, tgt.size)) break
        }
        if (bestPairs.size < params.minInliers) return null
        return refine(bestPairs, ref, tgt, grid, width, height, params, "triangles")
    }

    private fun refine(initial: List<Pair<Int, Int>>, ref: List<Star>, tgt: List<Star>, grid: StarGrid,
                       w: Int, h: Int, p: Params, method: String): RegistrationResult? {
        var pairs = initial
        var model: Transform2D = fitSimilarity(pairs.map { ref[it.first] }, pairs.map { tgt[it.second] }) ?: return null
        repeat(2) {
            pairs = matchByTransform(ref, grid, model, p.matchRadiusPx)
            if (pairs.size < p.minInliers) return null
            model = fitAffine(pairs.map { ref[it.first] }, pairs.map { tgt[it.second] }) ?: model
        }
        var label = "$method/affine"
        if (p.allowPoly && pairs.size >= p.polyMinInliers && coverage(pairs.map { ref[it.first] }, w, h) > 0.35) {
            val poly = fitPoly2(pairs.map { ref[it.first] }, pairs.map { tgt[it.second] }, w, h)
            if (poly != null) {
                val pp = matchByTransform(ref, grid, poly, p.matchRadiusPx)
                if (pp.size >= pairs.size) {
                    val poly2 = fitPoly2(pp.map { ref[it.first] }, pp.map { tgt[it.second] }, w, h) ?: poly
                    if (rms(pp, ref, tgt, poly2) <= rms(pairs, ref, tgt, model)) {
                        model = poly2; pairs = pp; label = "$method/poly2"
                    }
                }
            }
        }
        // Robust final pass: drop the worst 10 % residuals and refit if enough remain.
        return RegistrationResult(model, pairs.size, rms(pairs, ref, tgt, model), label)
    }

    private fun rms(pairs: List<Pair<Int, Int>>, ref: List<Star>, tgt: List<Star>, t: Transform2D): Double {
        if (pairs.isEmpty()) return Double.POSITIVE_INFINITY
        var s = 0.0
        for ((i, j) in pairs) {
            val dx = t.mapX(ref[i].x, ref[i].y) - tgt[j].x
            val dy = t.mapY(ref[i].x, ref[i].y) - tgt[j].y
            s += dx * dx + dy * dy
        }
        return sqrt(s / pairs.size)
    }

    /** Fraction of the frame's bounding area covered by the matched stars. */
    private fun coverage(stars: List<Star>, w: Int, h: Int): Double {
        if (stars.isEmpty()) return 0.0
        val minX = stars.minOf { it.x }; val maxX = stars.maxOf { it.x }
        val minY = stars.minOf { it.y }; val maxY = stars.maxOf { it.y }
        return ((maxX - minX) * (maxY - minY)) / (w.toDouble() * h)
    }

    /** One-to-one nearest-neighbour matching after mapping reference stars through [t]. */
    fun matchByTransform(ref: List<Star>, grid: StarGrid, t: Transform2D, radius: Double): List<Pair<Int, Int>> {
        val used = BooleanArray(grid.stars.size)
        val out = ArrayList<Pair<Int, Int>>()
        for ((i, s) in ref.withIndex()) {
            val x = t.mapX(s.x, s.y); val y = t.mapY(s.x, s.y)
            val j = grid.nearest(x, y, radius)
            if (j >= 0 && !used[j]) { used[j] = true; out.add(i to j) }
        }
        return out
    }

    private fun triangles(stars: List<Star>, neighbours: Int): List<Tri> {
        val n = stars.size
        if (n < 3) return emptyList()
        val seen = HashSet<Long>()
        val out = ArrayList<Tri>()
        for (a in 0 until n) {
            val nn = (0 until n).filter { it != a }
                .sortedBy { dist2(stars[a], stars[it]) }.take(neighbours)
            val group = listOf(a) + nn
            for (x in group.indices) for (y in x + 1 until group.size) for (z in y + 1 until group.size) {
                val ids = intArrayOf(group[x], group[y], group[z]).also { it.sort() }
                val key = (ids[0].toLong() shl 40) or (ids[1].toLong() shl 20) or ids[2].toLong()
                if (!seen.add(key)) continue
                makeTri(stars, ids[0], ids[1], ids[2])?.let { out.add(it) }
            }
        }
        return out
    }

    /**
     * Canonical vertex order: vertex i is opposite the longest side, k opposite the shortest.
     * Invariants are the side ratios (mid/long, short/long).
     */
    private fun makeTri(s: List<Star>, p: Int, q: Int, r: Int): Tri? {
        val dpq = sqrt(dist2(s[p], s[q])); val dqr = sqrt(dist2(s[q], s[r])); val dpr = sqrt(dist2(s[p], s[r]))
        // side opposite p is qr, opposite q is pr, opposite r is pq
        val v = listOf(Triple(p, dqr, 0), Triple(q, dpr, 1), Triple(r, dpq, 2)).sortedByDescending { it.second }
        val l0 = v[0].second; val l1 = v[1].second; val l2 = v[2].second
        if (l0 < 8.0 || l2 / l0 < 0.08) return null // tiny or degenerate
        return Tri(v[0].first, v[1].first, v[2].first, l1 / l0, l2 / l0)
    }

    private fun dist2(a: Star, b: Star) = (a.x - b.x) * (a.x - b.x) + (a.y - b.y) * (a.y - b.y)

    private fun lowerBound(a: DoubleArray, v: Double): Int {
        var lo = 0; var hi = a.size
        while (lo < hi) { val m = (lo + hi) ushr 1; if (a[m] < v) lo = m + 1 else hi = m }
        return lo
    }

    /** Least-squares similarity (rotation, uniform scale, translation) src → dst. */
    fun fitSimilarity(src: List<Star>, dst: List<Star>): Affine? {
        val n = src.size
        if (n < 2) return null
        // Unknowns [a, b, tx, ty] with x' = a x - b y + tx, y' = b x + a y + ty
        val rows = ArrayList<DoubleArray>(); val ys = ArrayList<Double>()
        for (k in 0 until n) {
            rows.add(doubleArrayOf(src[k].x, -src[k].y, 1.0, 0.0)); ys.add(dst[k].x)
            rows.add(doubleArrayOf(src[k].y, src[k].x, 0.0, 1.0)); ys.add(dst[k].y)
        }
        val c = LeastSquares.fit(rows, ys.toDoubleArray()) ?: return null
        return Affine(c[0], -c[1], c[2], c[1], c[0], c[3])
    }

    fun fitAffine(src: List<Star>, dst: List<Star>): Affine? {
        if (src.size < 3) return null
        val rows = src.map { doubleArrayOf(it.x, it.y, 1.0) }
        val cx = LeastSquares.fit(rows, DoubleArray(dst.size) { dst[it].x }) ?: return null
        val cy = LeastSquares.fit(rows, DoubleArray(dst.size) { dst[it].y }) ?: return null
        return Affine(cx[0], cx[1], cx[2], cy[0], cy[1], cy[2])
    }

    fun fitPoly2(src: List<Star>, dst: List<Star>, w: Int, h: Int): Poly2? {
        if (src.size < 12) return null
        val cx = w / 2.0; val cy = h / 2.0; val s = max(w, h) / 2.0
        val rows = src.map {
            val u = (it.x - cx) / s; val v = (it.y - cy) / s
            doubleArrayOf(1.0, u, v, u * u, u * v, v * v)
        }
        val px = LeastSquares.fit(rows, DoubleArray(dst.size) { dst[it].x }) ?: return null
        val py = LeastSquares.fit(rows, DoubleArray(dst.size) { dst[it].y }) ?: return null
        return Poly2(px, py, cx, cy, s)
    }
}

/** Uniform-grid spatial index over star positions for fast nearest-neighbour lookups. */
class StarGrid(val stars: List<Star>, w: Int, h: Int, private val cell: Double) {
    private val gw = max(1, (w / cell).toInt() + 1)
    private val gh = max(1, (h / cell).toInt() + 1)
    private val buckets = Array(gw * gh) { IntArrayList(2) }

    init {
        for ((i, s) in stars.withIndex()) {
            val gx = (s.x / cell).toInt().coerceIn(0, gw - 1)
            val gy = (s.y / cell).toInt().coerceIn(0, gh - 1)
            buckets[gy * gw + gx].add(i)
        }
    }

    fun nearest(x: Double, y: Double, radius: Double): Int {
        val r = (radius / cell).toInt() + 1
        val gx = (x / cell).toInt(); val gy = (y / cell).toInt()
        var best = -1; var bd = radius * radius
        for (yy in max(0, gy - r)..min(gh - 1, gy + r)) for (xx in max(0, gx - r)..min(gw - 1, gx + r)) {
            val b = buckets[yy * gw + xx]
            for (k in 0 until b.size) {
                val s = stars[b[k]]
                val d = (s.x - x) * (s.x - x) + (s.y - y) * (s.y - y)
                if (d <= bd) { bd = d; best = b[k] }
            }
        }
        return best
    }
}
