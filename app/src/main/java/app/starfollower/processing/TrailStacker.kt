package app.starfollower.processing

import java.io.File

/**
 * Star trails: sequential lighten (max) combination of calibrated frames at full resolution,
 * with optional "comet" fading of older trails. Also composites meteor streaks onto a stack.
 */
object TrailStacker {

    fun stack(frames: List<FrameRecord>, dark: FloatArray?, hot: IntArray?, fade: Float, progress: (Float) -> Unit): CfaImage {
        val m0 = frames.first().meta
        val w = m0.width; val h = m0.height
        val acc = FloatArray(w * h) { Float.NEGATIVE_INFINITY }
        val raw = ShortArray(w * h)
        val cal = FloatArray(w * h)
        for ((k, f) in frames.withIndex()) {
            RawFile.read(f.rawFile, w * h, raw)
            Calibration.calibrate(raw, f.meta, cal, dark, 1f, hot)
            Parallel.rows(h) { y0, y1 ->
                for (i in y0 * w until y1 * w) {
                    val prev = acc[i]
                    val p = if (fade < 1f && prev != Float.NEGATIVE_INFINITY) prev * fade else prev
                    val v = cal[i]
                    acc[i] = if (v > p) v else p
                }
            }
            progress((k + 1f) / frames.size)
        }
        for (i in acc.indices) if (acc[i] == Float.NEGATIVE_INFINITY) acc[i] = 0f
        return CfaImage(w, h, m0.cfa, acc)
    }

    /**
     * Composites meteor streaks onto [master] (reference coordinates): for each detection the
     * aligned frame's pixels along the streak (± [halfWidth]) replace the stack where brighter.
     */
    fun compositeStreaks(master: CfaImage, detections: List<Pair<File, List<Streak>>>, halfWidth: Double = 10.0) {
        val w = master.width; val h = master.height
        for ((file, streaks) in detections) {
            if (!file.exists()) continue
            val frame = EncodedFrameFile(file, w, h).readAll()
            for (s in streaks) {
                // Streak coordinates are half-resolution luma pixels.
                val x0 = s.x0 * 2 + 0.5; val y0 = s.y0 * 2 + 0.5; val x1 = s.x1 * 2 + 0.5; val y1 = s.y1 * 2 + 0.5
                val dx = x1 - x0; val dy = y1 - y0
                val len2 = dx * dx + dy * dy
                if (len2 < 1) continue
                val bx0 = (minOf(x0, x1) - halfWidth).toInt().coerceAtLeast(0)
                val bx1 = (maxOf(x0, x1) + halfWidth).toInt().coerceAtMost(w - 1)
                val by0 = (minOf(y0, y1) - halfWidth).toInt().coerceAtLeast(0)
                val by1 = (maxOf(y0, y1) + halfWidth).toInt().coerceAtMost(h - 1)
                for (y in by0..by1) for (x in bx0..bx1) {
                    val t = (((x - x0) * dx + (y - y0) * dy) / len2).coerceIn(0.0, 1.0)
                    val px = x0 + t * dx; val py = y0 + t * dy
                    val d2 = (x - px) * (x - px) + (y - py) * (y - py)
                    if (d2 > halfWidth * halfWidth) continue
                    val i = y * w + x
                    val v = frame[i]
                    if (!v.isNaN() && v > master.data[i]) {
                        // Feather the edge of the streak mask.
                        val a = (1.0 - kotlin.math.sqrt(d2) / halfWidth).coerceIn(0.0, 1.0).toFloat()
                        master.data[i] = master.data[i] * (1 - a) + v * a
                    }
                }
            }
        }
    }
}
