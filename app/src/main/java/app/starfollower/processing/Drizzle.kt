package app.starfollower.processing

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

/** One aligned light frame as the drizzle sees it. */
class DrizzleInput(
    /** Calibrated CFA rows (black, dark, hot pixels already handled). */
    val source: FrameSource,
    /** Reference → frame mapping (null = identity). */
    val transform: Transform2D?,
    val weight: Float,
    /** Background σ of the frame's 2×2 superpixel luminance. */
    val noise: Float,
)

/** Drizzled camera-RGB image stored as three 16-bit planes on disk. */
class DrizzleResult(val width: Int, val height: Int, val scale: Float, val r: EncodedFrameFile, val g: EncodedFrameFile, val b: EncodedFrameFile,
                    val pixfrac: Float) {
    fun readBand(y0: Int, y1: Int): RgbImage {
        val n = (y1 - y0) * width
        val img = RgbImage(width, y1 - y0)
        val buf = FloatArray(n)
        r.readRows(y0, y1, buf); buf.copyInto(img.r)
        g.readRows(y0, y1, buf); buf.copyInto(img.g)
        b.readRows(y0, y1, buf); buf.copyInto(img.b)
        return img
    }
    fun delete() { r.file.delete(); g.file.delete(); b.file.delete() }
}

/**
 * Bayer drizzle (Fruchter & Hook 2002, applied to colour-filter-array data as in DeepSkyStacker /
 * Siril): every RAW pixel is "dropped" as a small square (side = pixfrac) onto a finer output grid,
 * into its own colour channel only. Because the sky drifts by fractions of a pixel between frames
 * (the Earth turns), the drops land at different sub-pixel phases and together sample the sky more
 * finely than one frame can — more resolution, and full colour at every output pixel without any
 * demosaicing.
 *
 * Implemented in "pull" form (each output pixel gathers the drops overlapping it; turbo kernel),
 * band by band, so memory stays bounded and all cores work without locking. Outliers (satellites,
 * planes, cosmic rays) are rejected against the robust stack ([reference]); sparsely covered
 * output pixels fall back smoothly to the demosaiced robust stack.
 */
class Drizzle(
    val scale: Float = 2f,
    val pixfrac: Float = 0.8f,
    /** Rejection threshold in σ of per-pixel noise. */
    val kappa: Float = 4f,
    /** Extra tolerance relative to the reference (stars vary with seeing between frames). */
    val relativeTolerance: Float = 0.35f,
    /** Output rows per band; 0 = automatic (bounded memory). */
    val bandRows: Int = 0,
) {
    companion object {
        private const val CLIP = 0.985f


        /** Drop size from the number of frames: few frames need bigger drops to cover every output pixel. */
        fun pixfracFor(frames: Int): Float = (0.5f + 2f / sqrt(max(1, frames).toFloat())).coerceIn(0.6f, 1f)

        /**
         * The best [max] frames by weight (resolution gain levels off after a few dozen frames, while
         * the cost grows linearly), kept in time order.
         */
        fun select(inputs: List<DrizzleInput>, max: Int): List<DrizzleInput> =
            if (inputs.size <= max) inputs
            else inputs.withIndex().sortedByDescending { it.value.weight }.take(max).sortedBy { it.index }.map { it.value }

        /** Scale that keeps the output within [maxPixels]. */
        fun fitScale(w: Int, h: Int, wanted: Float, maxPixels: Long): Float {
            val maxScale = sqrt(maxPixels.toDouble() / (w.toLong() * h)).toFloat()
            return min(wanted, maxScale).coerceAtLeast(1f)
        }
    }

    /**
     * @param reference the robust (rejection) stack, same CFA geometry as the inputs, with the lens
     *   shading flat already applied (so [shading] must match what was applied to it).
     * @param skyCells / cellsW / cellsH segmentation: where it is ground, frames are drizzled unaligned.
     */
    fun run(
        inputs: List<DrizzleInput>,
        reference: CfaImage,
        shading: ShadingMap?,
        shadingStrength: Float,
        skyCells: FloatArray?, cellsW: Int, cellsH: Int,
        workDir: File,
        progress: (Float) -> Unit = {},
    ): DrizzleResult {
        require(inputs.isNotEmpty())
        workDir.mkdirs()
        val w = reference.width; val h = reference.height; val cfa = reference.cfa
        val ow = (w * scale).toInt(); val oh = (h * scale).toInt()
        val sx = ow.toDouble() / w; val sy = oh.toDouble() / h
        val files = arrayOf(File(workDir, "drz_r.e16"), File(workDir, "drz_g.e16"), File(workDir, "drz_b.e16"))
        val rafs = files.map { RandomAccessFile(it, "rw").apply { setLength(0) } }
        val ground = skyCells != null && cellsW > 1 && cellsH > 1 && skyCells.any { it < 0.95f }
        val shadingGain = shading?.let { ShadingLookup(it, w, h, cfa, shadingStrength) }

        // Output footprint and drop half-sizes, in input pixels.
        val halfOut = 0.5 / sx
        val halfDrop = pixfrac / 2.0
        val reach = halfOut + halfDrop
        val meanW = inputs.map { it.weight }.average().toFloat()
        // Expected weight per frame for the sparsest channel (R/B: one site per 2×2), used to blend in
        // the robust stack where coverage is poor.
        val holeW = 0.3f * (pixfrac * pixfrac / 4f) / (sx * sy).toFloat() * meanW

        // Each thread drizzles whole bands (all frames), so there is one parallel dispatch per batch of
        // bands instead of one per frame. Bands are thin enough that a batch fits in ~100 MB.
        val planes = 6 + (if (ground) 6 else 0) + 3 + 3
        val rowsPerBand = if (bandRows > 0) bandRows else (12_000_000 / (ow.toLong() * planes * 4)).toInt().coerceIn(8, 128)
        val bands = (oh + rowsPerBand - 1) / rowsPerBand
        val hOut = halfOut.toFloat(); val hDrop = halfDrop.toFloat(); val rch = reach.toFloat()
        val relTol = relativeTolerance
        val sxf = sx.toFloat()

        fun processBand(band: Int): Array<FloatArray> {
            val oy0 = band * rowsPerBand; val oy1 = min(oh, oy0 + rowsPerBand)
            val rows = oy1 - oy0
            val n = rows * ow
            // Interleaved per pixel: [sumR, wR, sumG, wG, sumB, wB].
            val acc = FloatArray(n * 6)
            val gAcc = if (ground) FloatArray(n * 6) else null
            val clipped = java.util.BitSet(n)

            // Per output pixel, once per band: the robust stack (demosaiced; for rejection and hole
            // filling) and the sky weight. Reused by every frame.
            val ry0 = (oy0 + 0.5) / sy - 0.5; val ry1 = (oy1 - 0.5) / sy - 0.5
            val mr0 = (floor(ry0).toInt() - 4).coerceAtLeast(0) and 1.inv()
            val mr1 = min(h, ceil(ry1).toInt() + 5)
            val refBand = Debayer.mhcSerial(CfaImage(w, mr1 - mr0, cfa, reference.data.copyOfRange(mr0 * w, mr1 * w)))
            val refCh = refBand.channels()
            val refRows = mr1 - mr0
            val ref = FloatArray(n * 3)
            val skyW = if (ground) FloatArray(n) else null
            for (orow in 0 until rows) {
                val ry = (oy0 + orow + 0.5) / sy - 0.5
                val fy = (ry - mr0).coerceIn(0.0, (refRows - 1).toDouble())
                val y0 = min(refRows - 2, fy.toInt()).coerceAtLeast(0); val ay = (fy - y0).toFloat()
                for (ox in 0 until ow) {
                    val rx = (ox + 0.5) / sx - 0.5
                    val fx = rx.coerceIn(0.0, (w - 1).toDouble())
                    val x0 = min(w - 2, fx.toInt()).coerceAtLeast(0); val ax = (fx - x0).toFloat()
                    val o = orow * ow + ox; val q = y0 * w + x0
                    for (c in 0 until 3) {
                        val ch = refCh[c]
                        ref[o * 3 + c] = if (refRows < 2) ch[q] else
                            (ch[q] * (1 - ax) + ch[q + 1] * ax) * (1 - ay) + (ch[q + w] * (1 - ax) + ch[q + w + 1] * ax) * ay
                    }
                    if (skyW != null) skyW[o] = cellWeight(skyCells!!, cellsW, cellsH, w, h, rx, ry)
                }
            }
            val anySky = skyW == null || skyW.any { it > 0.001f }
            val anyGround = skyW != null && skyW.any { it < 0.999f }

            val step = 8
            val nodes = ow / step + 2
            val nx = IntArray(nodes) { min(ow - 1, it * step) }
            val inv = FloatArray(nodes) { j -> if (j + 1 < nodes && nx[j + 1] > nx[j]) 1f / (nx[j + 1] - nx[j]) else 0f }
            val qxN = FloatArray(nodes); val qyN = FloatArray(nodes)
            var buf = FloatArray(0)
            for (inp in inputs) {
                val t = inp.transform ?: Affine.IDENTITY
                // Frame rows that can reach this band (aligned and, for ground, unaligned).
                var fy0 = Double.MAX_VALUE; var fy1 = -Double.MAX_VALUE
                if (anySky) for (i in 0..16) {
                    val x = i * (w - 1) / 16.0
                    for (y in doubleArrayOf(ry0, ry1, (ry0 + ry1) / 2)) {
                        val fy = t.mapY(x, y); fy0 = min(fy0, fy); fy1 = max(fy1, fy)
                    }
                }
                if (anyGround) { fy0 = min(fy0, ry0); fy1 = max(fy1, ry1) }
                if (fy0 > fy1) continue
                val a = (floor(fy0 - reach).toInt() - 1).coerceAtLeast(0)
                val b = min(h, ceil(fy1 + reach).toInt() + 2)
                if (a >= b) continue
                val need = (b - a) * w
                if (buf.size < need) buf = FloatArray(need)
                inp.source.readRows(a, b, buf)
                // Mark clipped sites before the flat-field gain changes their level (∞ survives it).
                for (i in 0 until need) if (buf[i] >= CLIP) buf[i] = Float.POSITIVE_INFINITY
                shadingGain?.applyRows(buf, a, b)
                val wf = inp.weight
                val tol = kappa * 2f * inp.noise   // per-CFA-pixel noise ≈ 2 × superpixel noise

                for (orow in 0 until rows) {
                    val ry = (oy0 + orow + 0.5) / sy - 0.5
                    if (anySky) for (j in 0 until nodes) {
                        val rx = (nx[j] + 0.5) / sx - 0.5
                        qxN[j] = t.mapX(rx, ry).toFloat(); qyN[j] = t.mapY(rx, ry).toFloat()
                    }
                    val ryf = ry.toFloat()
                    val base = orow * ow
                    for (ox in 0 until ow) {
                        val o = base + ox
                        val sw = if (skyW == null) 1f else skyW[o]
                        if (sw > 0.001f) {
                            val j = ox shr 3
                            val f = (ox - nx[j]) * inv[j]
                            val qx = qxN[j] + (qxN[j + 1] - qxN[j]) * f
                            val qy = qyN[j] + (qyN[j + 1] - qyN[j]) * f
                            gather(buf, a, b, w, cfa, qx, qy, hOut, hDrop, rch, wf, tol, relTol, o, ref, acc, clipped)
                        }
                        if (gAcc != null && sw < 0.999f) {
                            val rxf = (ox + 0.5f) / sxf - 0.5f
                            gather(buf, a, b, w, cfa, rxf, ryf, hOut, hDrop, rch, wf, tol, relTol, o, ref, gAcc, clipped)
                        }
                    }
                }
            }

            // Normalise, blend sky (aligned) with ground (unaligned), fill holes from the reference.
            val out = Array(3) { FloatArray(n) }
            for (o in 0 until n) {
                if (clipped.get(o)) { out[0][o] = 1f; out[1][o] = 1f; out[2][o] = 1f; continue }
                val sw = skyW?.get(o) ?: 1f
                for (c in 0 until 3) {
                    val rv = ref[o * 3 + c]
                    val sv = (acc[o * 6 + 2 * c] + holeW * rv) / (acc[o * 6 + 2 * c + 1] + holeW)
                    out[c][o] = if (gAcc != null && sw < 0.999f) {
                        val gv = (gAcc[o * 6 + 2 * c] + holeW * rv) / (gAcc[o * 6 + 2 * c + 1] + holeW)
                        sw * sv + (1 - sw) * gv
                    } else sv
                }
            }
            return out
        }

        try {
            var band = 0
            val batchSize = max(1, Parallel.threads)
            while (band < bands) {
                val batch = min(batchSize, bands - band)
                val results = arrayOfNulls<Array<FloatArray>>(batch)
                val first = band
                Parallel.forEach(batch) { i -> results[i] = processBand(first + i) }
                for (i in 0 until batch) for (c in 0 until 3) appendEncoded(rafs[c], results[i]!![c])
                band += batch
                progress(band.toFloat() / bands)
            }
        } finally {
            rafs.forEach { it.close() }
        }
        progress(1f)
        return DrizzleResult(ow, oh, scale, EncodedFrameFile(files[0], ow, oh), EncodedFrameFile(files[1], ow, oh),
            EncodedFrameFile(files[2], ow, oh), pixfrac)
    }

    @Suppress("NOTHING_TO_INLINE")
    private inline fun gather(
        buf: FloatArray, a: Int, b: Int, w: Int, cfa: CfaPattern,
        qx: Float, qy: Float, halfOut: Float, halfDrop: Float, reach: Float,
        wf: Float, tol: Float, relTol: Float, o: Int, ref: FloatArray, acc: FloatArray,
        clipped: java.util.BitSet,
    ) {
        // floor via truncation of a value shifted to be positive (anything below -8 is clamped away anyway).
        val lx = qx - reach; val ly = qy - reach
        var jx0 = (lx + 8f).toInt() - 8; if (jx0 < lx) jx0++; if (jx0 < 0) jx0 = 0
        var jx1 = (qx + reach + 8f).toInt() - 8; if (jx1 > w - 1) jx1 = w - 1
        var jy0 = (ly + 8f).toInt() - 8; if (jy0 < ly) jy0++; if (jy0 < a) jy0 = a
        var jy1 = (qy + reach + 8f).toInt() - 8; if (jy1 > b - 1) jy1 = b - 1
        if (jx0 > jx1 || jy0 > jy1) return
        var jy = jy0
        while (jy <= jy1) {
            val ya = qy + halfOut; val yb = jy + halfDrop; val yc = qy - halfOut; val yd = jy - halfDrop
            val oyv = (if (ya < yb) ya else yb) - (if (yc > yd) yc else yd)
            if (oyv > 0f) {
                val row = (jy - a) * w
                var jx = jx0
                while (jx <= jx1) {
                    val xa = qx + halfOut; val xb = jx + halfDrop; val xc = qx - halfOut; val xd = jx - halfDrop
                    val oxv = (if (xa < xb) xa else xb) - (if (xc > xd) xc else xd)
                    if (oxv > 0f) {
                        val v = buf[row + jx]
                        if (v == Float.POSITIVE_INFINITY) {
                            synchronized(clipped) { clipped.set(o) }
                        } else if (!v.isNaN()) {
                            val c = cfa.colorAt(jx, jy)
                            val rv = ref[o * 3 + c]
                            val dev = v - rv
                            val lim = tol + relTol * (if (rv < 0f) -rv else rv)
                            if (dev <= lim && dev >= -lim) {
                                val aw = oxv * oyv * wf
                                val k = o * 6 + 2 * c
                                acc[k] += v * aw
                                acc[k + 1] += aw
                            }
                        }
                    }
                    jx++
                }
            }
            jy++
        }
    }

    private fun cellWeight(cells: FloatArray, gw: Int, gh: Int, w: Int, h: Int, x: Double, y: Double): Float {
        val gx = ((x + 0.5) * gw / w - 0.5).coerceIn(0.0, (gw - 1).toDouble())
        val gy = ((y + 0.5) * gh / h - 0.5).coerceIn(0.0, (gh - 1).toDouble())
        val i0 = min(gw - 2, gx.toInt()); val j0 = min(gh - 2, gy.toInt())
        val fx = (gx - i0).toFloat(); val fy = (gy - j0).toFloat()
        return (cells[j0 * gw + i0] * (1 - fx) + cells[j0 * gw + i0 + 1] * fx) * (1 - fy) +
            (cells[(j0 + 1) * gw + i0] * (1 - fx) + cells[(j0 + 1) * gw + i0 + 1] * fx) * fy
    }

    private fun appendEncoded(raf: RandomAccessFile, data: FloatArray) {
        val bb = ByteBuffer.allocate(data.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        val sb = bb.asShortBuffer()
        for (v in data) sb.put(EncodedFrameFile.encode(v))
        raf.seek(raf.length())
        raf.write(bb.array())
    }

    /** Lens-shading flat applied per input pixel (same model as [Calibration.applyShadingMap]). */
    private class ShadingLookup(private val m: ShadingMap, private val w: Int, private val h: Int, private val cfa: CfaPattern, private val strength: Float) {
        fun applyRows(buf: FloatArray, a: Int, b: Int) {
            if (m.cols < 2 || m.rows < 2 || strength <= 0f) return
            val sxs = (m.cols - 1).toFloat() / max(1, w - 1)
            val sys = (m.rows - 1).toFloat() / max(1, h - 1)
            run {
                for (r in 0 until b - a) {
                    val y = a + r
                    val gy = y * sys
                    val q0 = min(m.rows - 2, gy.toInt()); val fy = gy - q0
                    for (x in 0 until w) {
                        val ch = cfa.shadingChannelAt(x, y)
                        val gx = x * sxs
                        val c0 = min(m.cols - 2, gx.toInt()); val fx = gx - c0
                        val gn = m.gains
                        var g = (gn[(q0 * m.cols + c0) * 4 + ch] * (1 - fx) + gn[(q0 * m.cols + c0 + 1) * 4 + ch] * fx) * (1 - fy) +
                            (gn[((q0 + 1) * m.cols + c0) * 4 + ch] * (1 - fx) + gn[((q0 + 1) * m.cols + c0 + 1) * 4 + ch] * fx) * fy
                        if (strength != 1f) g = 1f + (g - 1f) * strength
                        buf[r * w + x] *= g
                    }
                }
            }
        }
    }
}

/**
 * Develops a drizzled image in bands (with overlap for the multiscale denoiser), using the
 * measurements of the normal-resolution development so both look the same. Each finished band is
 * delivered as ARGB rows; nothing the size of the full image is ever held in the Java heap.
 */
object DrizzleDevelop {
    fun run(
        dz: DrizzleResult,
        globals: DevelopGlobals,
        p: DevelopParams,
        skyCells: FloatArray?, cellsW: Int, cellsH: Int,
        enhancer: RgbEnhancer? = null,
        /** Scale of the drizzle relative to the image [globals] were measured on. */
        modelScale: Float = dz.scale,
        bandRows: Int = 256,
        margin: Int = 64,
        progress: (Float) -> Unit = {},
        onBand: (y0: Int, rows: Int, argb: IntArray) -> Unit,
    ) {
        val w = dz.width; val h = dz.height
        var y0 = 0
        while (y0 < h) {
            progress(y0.toFloat() / h)
            val y1 = min(h, y0 + bandRows)
            val a = max(0, y0 - margin); val b = min(h, y1 + margin)
            val band = dz.readBand(a, b)
            val sky = if (skyCells != null && cellsW > 1 && cellsH > 1) {
                val baseW = w / dz.scale; val baseH = h / dz.scale
                FloatArray(band.size) { i ->
                    val x = i % w; val y = a + i / w
                    val rx = (x + 0.5f) / dz.scale - 0.5f; val ry = (y + 0.5f) / dz.scale - 0.5f
                    val gx = ((rx + 0.5f) * cellsW / baseW - 0.5f).coerceIn(0f, (cellsW - 1).toFloat())
                    val gy = ((ry + 0.5f) * cellsH / baseH - 0.5f).coerceIn(0f, (cellsH - 1).toFloat())
                    val i0 = min(cellsW - 2, gx.toInt()); val j0 = min(cellsH - 2, gy.toInt())
                    val fx = gx - i0; val fy = gy - j0
                    (skyCells[j0 * cellsW + i0] * (1 - fx) + skyCells[j0 * cellsW + i0 + 1] * fx) * (1 - fy) +
                        (skyCells[(j0 + 1) * cellsW + i0] * (1 - fx) + skyCells[(j0 + 1) * cellsW + i0 + 1] * fx) * fy
                }
            } else null
            val dev = Develop.runBand(band, sky, globals, p, modelScale, a, enhancer)
            val core = RgbImage(w, y1 - y0,
                dev.r.copyOfRange((y0 - a) * w, (y1 - a) * w), dev.g.copyOfRange((y0 - a) * w, (y1 - a) * w), dev.b.copyOfRange((y0 - a) * w, (y1 - a) * w))
            onBand(y0, y1 - y0, Stretch.toArgb(core))
            y0 = y1
        }
        progress(1f)
    }
}
