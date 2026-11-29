package app.starfollower.camera

import android.graphics.Bitmap
import android.media.Image
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Night-vision viewfinder: converts YUV preview frames to an upright bitmap with a software gain
 * and a temporal running average (like averaging several short exposures), so stars and the
 * horizon are visible for framing even at 1/4 s preview exposures.
 */
class PreviewRenderer {
    private var gain = 4f
    private var alpha = 0.25f
    private var accY: FloatArray? = null
    private var accU: FloatArray? = null
    private var accV: FloatArray? = null
    private var focusAcc: FloatArray? = null
    private var ow = 0; private var oh = 0
    private val bitmaps = arrayOfNulls<Bitmap>(3)
    private var next = 0
    private var pixels: IntArray? = null

    fun setGain(g: Float) { gain = g.coerceIn(1f, 64f) }

    fun configure(boostStops: Float, temporalFrames: Int) {
        gain = 2f.pow(boostStops)
        alpha = 1f / max(1, temporalFrames)
    }

    fun render(img: Image, sensorOrientation: Int, exposureNs: Long, iso: Int): PreviewFrame {
        val w = img.width; val h = img.height
        // Downsample so the long side is ~800 px.
        val step = max(1, max(w, h) / 800)
        val sw = w / step; val sh = h / step
        if (sw != ow || sh != oh) {
            ow = sw; oh = sh
            accY = FloatArray(sw * sh); accU = FloatArray(sw * sh); accV = FloatArray(sw * sh)
            for (i in bitmaps.indices) bitmaps[i] = null
            focusAcc = null
        }
        val ay = accY!!; val au = accU!!; val av = accV!!
        val yp = img.planes[0]; val up = img.planes[1]; val vp = img.planes[2]
        val yb = yp.buffer; val ub = up.buffer; val vb = vp.buffer
        val yrs = yp.rowStride; val yps = yp.pixelStride
        val urs = up.rowStride; val ups = up.pixelStride
        val vrs = vp.rowStride; val vps = vp.pixelStride
        val a = alpha
        var sum = 0.0
        for (y in 0 until sh) {
            val sy = y * step
            for (x in 0 until sw) {
                val sx = x * step
                val yv = (yb.get(sy * yrs + sx * yps).toInt() and 0xFF).toFloat()
                val cx = sx / 2; val cy = sy / 2
                val uv = (ub.get(cy * urs + cx * ups).toInt() and 0xFF) - 128f
                val vv = (vb.get(cy * vrs + cx * vps).toInt() and 0xFF) - 128f
                val i = y * sw + x
                ay[i] += (yv - ay[i]) * a; au[i] += (uv - au[i]) * a; av[i] += (vv - av[i]) * a
                sum += yv
            }
        }
        // Focus crop: centre 256×256 at full resolution.
        val cs = min(256, min(w, h))
        val fa = focusAcc ?: FloatArray(cs * cs).also { focusAcc = it }
        val x0 = (w - cs) / 2; val y0 = (h - cs) / 2
        for (y in 0 until cs) for (x in 0 until cs) {
            val v = (yb.get((y0 + y) * yrs + (x0 + x) * yps).toInt() and 0xFF) / 255f
            val i = y * cs + x
            fa[i] += (v - fa[i]) * 0.5f
        }

        // Rotate to upright and pack.
        val rot = ((sensorOrientation % 360) + 360) % 360
        val bw = if (rot == 90 || rot == 270) sh else sw
        val bh = if (rot == 90 || rot == 270) sw else sh
        val px = pixels?.takeIf { it.size == bw * bh } ?: IntArray(bw * bh).also { pixels = it }
        val g = gain
        val chromaGain = min(g, 2.5f)
        for (y in 0 until sh) for (x in 0 until sw) {
            val i = y * sw + x
            val yy = min(255f, ay[i] * g)
            val u = au[i] * chromaGain; val v = av[i] * chromaGain
            val r = (yy + 1.402f * v).toInt().coerceIn(0, 255)
            val gg = (yy - 0.344f * u - 0.714f * v).toInt().coerceIn(0, 255)
            val b = (yy + 1.772f * u).toInt().coerceIn(0, 255)
            val o = when (rot) {
                90 -> x * sh + (sh - 1 - y)
                180 -> (sh - 1 - y) * sw + (sw - 1 - x)
                270 -> (sw - 1 - x) * sh + y
                else -> i
            }
            px[o] = (0xFF shl 24) or (r shl 16) or (gg shl 8) or b
        }
        val bmp = bitmaps[next]?.takeIf { it.width == bw && it.height == bh }
            ?: Bitmap.createBitmap(bw, bh, Bitmap.Config.ARGB_8888).also { bitmaps[next] = it }
        next = (next + 1) % bitmaps.size
        bmp.setPixels(px, 0, bw, 0, 0, bw, bh)
        return PreviewFrame(bmp, fa.copyOf(), cs, img.timestamp, exposureNs, iso, (sum / (sw * sh) / 255.0).toFloat())
    }
}
