package app.starfollower.processing

/**
 * Malvar–He–Cutler (2004) gradient-corrected linear demosaicing: 5×5 kernels that add a scaled
 * Laplacian of the known channel to bilinear estimates. Sharp, artefact-light, and linear (so it
 * preserves the photometry astro processing relies on). NaNs are treated as 0.
 */
object Debayer {

    fun mhc(cfa: CfaImage): RgbImage = mhc(cfa, parallel = true)

    /** Single-threaded version for small tiles processed inside parallel workers. */
    fun mhcSerial(cfa: CfaImage): RgbImage = mhc(cfa, parallel = false)

    private fun mhc(cfa: CfaImage, parallel: Boolean): RgbImage {
        val w = cfa.width
        val h = cfa.height
        val d = cfa.data
        val out = RgbImage(w, h)
        if (cfa.cfa == CfaPattern.MONO) {
            for (i in 0 until w * h) { val v = d[i].nanToZero(); out.r[i] = v; out.g[i] = v; out.b[i] = v }
            return out
        }
        fun p(x: Int, y: Int): Float {
            val xx = if (x < 0) -x else if (x >= w) 2 * w - 2 - x else x
            val yy = if (y < 0) -y else if (y >= h) 2 * h - 2 - y else y
            return d[yy * w + xx].nanToZero()
        }
        val body = { y0: Int, y1: Int ->
            for (y in y0 until y1) for (x in 0 until w) {
                val c = p(x, y)
                val color = cfa.cfa.colorAt(x, y)
                // Neighbourhood sums used by the MHC kernels.
                val n4 = p(x - 1, y) + p(x + 1, y) + p(x, y - 1) + p(x, y + 1)        // cross, dist 1
                val diag = p(x - 1, y - 1) + p(x + 1, y - 1) + p(x - 1, y + 1) + p(x + 1, y + 1)
                val far = p(x - 2, y) + p(x + 2, y) + p(x, y - 2) + p(x, y + 2)       // cross, dist 2
                val hz = p(x - 1, y) + p(x + 1, y)
                val vt = p(x, y - 1) + p(x, y + 1)
                val farH = p(x - 2, y) + p(x + 2, y)
                val farV = p(x, y - 2) + p(x, y + 2)
                val i = y * w + x
                var r: Float; var g: Float; var b: Float
                when (color) {
                    1 -> {
                        g = c
                        // Green site: R/B either on this row or this column.
                        val rowIsRed = cfa.cfa.colorAt(x + 1, y) == 0
                        val onRow = (5f * c + 4f * hz - farH - diag + 0.5f * farV) / 8f
                        val onCol = (5f * c + 4f * vt - farV - diag + 0.5f * farH) / 8f
                        if (rowIsRed) { r = onRow; b = onCol } else { b = onRow; r = onCol }
                    }
                    0 -> {
                        r = c
                        g = (4f * c + 2f * n4 - far) / 8f
                        b = (6f * c + 2f * diag - 1.5f * far) / 8f
                    }
                    else -> {
                        b = c
                        g = (4f * c + 2f * n4 - far) / 8f
                        r = (6f * c + 2f * diag - 1.5f * far) / 8f
                    }
                }
                out.r[i] = r; out.g[i] = g; out.b[i] = b
            }
        }
        if (parallel) Parallel.rows(h) { y0, y1 -> body(y0, y1) } else body(0, h)
        return out
    }

    private fun Float.nanToZero() = if (isNaN()) 0f else this
}
