package app.starfollower.ml

import android.content.Context
import android.util.Log
import app.starfollower.processing.RgbEnhancer
import app.starfollower.processing.RgbImage
import app.starfollower.processing.Stats
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import org.json.JSONObject
import java.io.File
import kotlin.math.asinh
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sinh

/**
 * Description of a side-loaded model (a `.tflite` plus a `.json` sidecar with the same name),
 * placed in `Android/data/app.starfollower/files/models/`.
 *
 * Sidecar fields:
 *   kind:     "denoise" (image → image) | "sky" (image → sky probability)
 *   tile:     input tile size (square), e.g. 256
 *   overlap:  tile overlap in pixels (blended with a feathered window), e.g. 32
 *   domain:   "linear" | "asinh" | "srgb" — the tonal domain the model was trained on
 *   residual: true if the model outputs the noise to subtract instead of the clean image
 *   channels: 3 (RGB) or 1 (luminance only)
 *   skyIndex: for multi-class segmentation outputs, which channel is "sky"
 */
data class ModelSpec(
    val file: File, val name: String, val kind: String, val tile: Int, val overlap: Int,
    val domain: String, val residual: Boolean, val channels: Int, val skyIndex: Int, val notes: String,
) {
    companion object {
        fun read(tflite: File): ModelSpec {
            val side = File(tflite.parentFile, tflite.nameWithoutExtension + ".json")
            val o = if (side.exists()) JSONObject(side.readText()) else JSONObject()
            return ModelSpec(
                tflite, o.optString("name", tflite.nameWithoutExtension), o.optString("kind", "denoise"),
                o.optInt("tile", 256), o.optInt("overlap", 32), o.optString("domain", "asinh"),
                o.optBoolean("residual", false), o.optInt("channels", 3), o.optInt("skyIndex", 0), o.optString("notes", ""),
            )
        }
    }
}

object ModelRegistry {
    fun dir(context: Context) = File(context.getExternalFilesDir(null) ?: context.filesDir, "models").apply { mkdirs() }

    fun list(context: Context): List<ModelSpec> =
        (dir(context).listFiles() ?: emptyArray()).filter { it.extension == "tflite" }.map { ModelSpec.read(it) }.sortedBy { it.name }
}

/**
 * Tiled neural image enhancer on LiteRT, accelerated on the NPU (Hexagon), GPU (Adreno) or CPU,
 * whichever compiles first. Overlapping tiles are blended with a raised-cosine window so tile
 * seams never show.
 */
class NeuralEnhancer private constructor(
    private val env: Environment,
    private val model: CompiledModel,
    val spec: ModelSpec,
    val accelerator: Accelerator,
) : RgbEnhancer, AutoCloseable {

    private val inputs = model.createInputBuffers()
    private val outputs = model.createOutputBuffers()

    override fun enhance(img: RgbImage, progress: (Float) -> Unit): RgbImage {
        val w = img.width; val h = img.height
        val t = spec.tile; val ov = spec.overlap; val stride = t - ov
        // Normalisation so the model sees the range it was trained on.
        val lum = img.luminance()
        val black = Stats.percentile(lum, 0.001)
        val white = max(black + 1e-6f, Stats.percentile(lum, 0.9995))
        val beta = 60f
        fun fwd(v: Float): Float {
            val x = (v - black) / (white - black)
            return when (spec.domain) {
                "linear" -> x
                "srgb" -> if (x <= 0f) 0f else Math.pow(x.toDouble().coerceAtMost(4.0), 1 / 2.2).toFloat()
                else -> asinh(beta * x) / asinh(beta)
            }
        }
        fun inv(y: Float): Float {
            val x = when (spec.domain) {
                "linear" -> y
                "srgb" -> if (y <= 0f) 0f else Math.pow(y.toDouble(), 2.2).toFloat()
                else -> sinh(y * asinh(beta)) / beta
            }
            return x * (white - black) + black
        }
        val out = RgbImage(w, h)
        val wsum = FloatArray(w * h)
        val inBuf = FloatArray(t * t * spec.channels)
        val win = FloatArray(t) { i ->
            val e = min(i, t - 1 - i).toFloat()
            if (e >= ov) 1f else (0.5f - 0.5f * kotlin.math.cos(Math.PI.toFloat() * (e + 0.5f) / ov))
        }
        val xs = tiles(w, t, stride); val ys = tiles(h, t, stride)
        var done = 0
        for (ty in ys) for (tx in xs) {
            for (y in 0 until t) for (x in 0 until t) {
                val sx = min(w - 1, tx + x); val sy = min(h - 1, ty + y)
                val i = sy * w + sx
                val o = (y * t + x) * spec.channels
                if (spec.channels == 1) inBuf[o] = fwd(lum[i])
                else { inBuf[o] = fwd(img.r[i]); inBuf[o + 1] = fwd(img.g[i]); inBuf[o + 2] = fwd(img.b[i]) }
            }
            inputs[0].writeFloat(inBuf)
            model.run(inputs, outputs)
            val res = outputs[0].readFloat()
            for (y in 0 until t) for (x in 0 until t) {
                val sx = tx + x; val sy = ty + y
                if (sx >= w || sy >= h) continue
                val i = sy * w + sx
                val wt = win[x] * win[y]
                val o = (y * t + x) * spec.channels
                if (spec.channels == 1) {
                    val clean = if (spec.residual) inBuf[o] - res[o] else res[o]
                    val k = inv(clean) / max(1e-7f, lum[i])
                    out.r[i] += img.r[i] * k * wt; out.g[i] += img.g[i] * k * wt; out.b[i] += img.b[i] * k * wt
                } else {
                    for (c in 0 until 3) {
                        val v = if (spec.residual) inBuf[o + c] - res[o + c] else res[o + c]
                        out.channels()[c][i] += inv(v) * wt
                    }
                }
                wsum[i] += wt
            }
            done++
            progress(done.toFloat() / (xs.size * ys.size))
        }
        for (i in 0 until w * h) {
            val s = wsum[i]
            if (s > 0) { out.r[i] /= s; out.g[i] /= s; out.b[i] /= s }
            else { out.r[i] = img.r[i]; out.g[i] = img.g[i]; out.b[i] = img.b[i] }
        }
        return out
    }

    private fun tiles(n: Int, t: Int, stride: Int): List<Int> {
        if (n <= t) return listOf(0)
        val list = ArrayList<Int>()
        var p = 0
        while (p + t < n) { list.add(p); p += stride }
        list.add(n - t)
        return list
    }

    override fun close() {
        inputs.forEach { it.close() }; outputs.forEach { it.close() }
        model.close(); env.close()
    }

    companion object {
        private const val TAG = "NeuralEnhancer"

        fun create(context: Context, spec: ModelSpec): NeuralEnhancer? {
            val env = runCatching { Environment.create(emptyMap()) }.onFailure { Log.w(TAG, "env", it) }.getOrNull() ?: return null
            for (acc in listOf(Accelerator.NPU, Accelerator.GPU, Accelerator.CPU)) {
                val m = runCatching { CompiledModel.create(spec.file.absolutePath, CompiledModel.Options(acc), env) }
                    .onFailure { Log.w(TAG, "${spec.name} on $acc failed: ${it.message}") }.getOrNull()
                if (m != null) {
                    Log.i(TAG, "${spec.name} running on $acc")
                    return runCatching { NeuralEnhancer(env, m, spec, acc) }.getOrNull()
                }
            }
            env.close()
            return null
        }
    }
}
