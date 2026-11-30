package app.starfollower.capture

import android.content.Context
import app.starfollower.camera.AstroCamera
import app.starfollower.camera.FocusSetting
import app.starfollower.camera.ShotSettings
import app.starfollower.device.CameraLens
import app.starfollower.processing.FloatFile
import app.starfollower.processing.FrameMeta
import app.starfollower.processing.RawDarkSource
import app.starfollower.processing.RawFile
import app.starfollower.processing.StackMethod
import app.starfollower.processing.Stacker
import app.starfollower.sensors.ThermalMonitor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.pow

/**
 * Library of master darks keyed by lens, exposure and ISO. Dark current depends strongly on
 * temperature, so entries record the battery temperature (the best proxy available to apps for
 * sensor temperature).
 *
 * A dark does not have to match exactly: thermal signal grows linearly with exposure time and
 * with gain (ISO), and roughly doubles every ~6 °C, so the closest entry is scaled to the shot.
 * Within a factor of ~2 this removes hot pixels and amp glow almost as well as a matched dark.
 */
class DarkLibrary(context: Context) {
    private val root = File(context.filesDir, "darks").apply { mkdirs() }

    data class Entry(val dir: File, val lens: String, val exposureNs: Long, val iso: Int, val tempC: Float, val created: Long,
                     val width: Int, val height: Int, val frames: Int)

    /** A library entry and the factor that scales it to the requested shot. */
    data class Match(val entry: Entry, val scale: Float, val exact: Boolean) {
        val description: String get() = if (exact) "matching library dark" else "library dark scaled ×%.2f".format(scale)
    }

    fun list(): List<Entry> = (root.listFiles() ?: emptyArray()).mapNotNull { d ->
        runCatching {
            val o = JSONObject(File(d, "info.json").readText())
            Entry(d, o.getString("lens"), o.getLong("exp"), o.getInt("iso"), o.optDouble("temp", Double.NaN).toFloat(),
                o.getLong("created"), o.getInt("w"), o.getInt("h"), o.optInt("frames"))
        }.getOrNull()
    }.sortedByDescending { it.created }

    /** Exact match only (same ISO, exposure within 5 %, temperature within [tempTol]). */
    fun find(lens: String, exposureNs: Long, iso: Int, tempC: Float, w: Int, h: Int, maxAgeDays: Int = 120, tempTol: Float = 4f): Entry? =
        best(lens, exposureNs, iso, tempC, w, h, maxAgeDays)?.takeIf { it.exact && (tempC.isNaN() || it.entry.tempC.isNaN() || abs(it.entry.tempC - tempC) <= tempTol) }?.entry

    /** Closest usable entry (scale between 1/3 and 3), preferring small scale factors and recent darks. */
    fun best(lens: String, exposureNs: Long, iso: Int, tempC: Float, w: Int, h: Int, maxAgeDays: Int = 120): Match? {
        val now = System.currentTimeMillis()
        return list().asSequence()
            .filter { it.lens == lens && it.width == w && it.height == h && now - it.created < maxAgeDays * 86_400_000L }
            .map { e -> Match(e, scaleFor(e, exposureNs, iso, tempC), abs(e.exposureNs - exposureNs) <= exposureNs / 20 && e.iso == iso) }
            .filter { it.scale in (1f / 3f)..3f }
            .minByOrNull { abs(ln(it.scale.toDouble())) + (now - it.entry.created) / (86_400_000.0 * 365) }
    }

    fun scaleFor(e: Entry, exposureNs: Long, iso: Int, tempC: Float): Float {
        val t = exposureNs.toDouble() / e.exposureNs
        val g = iso.toDouble() / e.iso
        val th = if (tempC.isNaN() || e.tempC.isNaN()) 1.0 else 2.0.pow(((tempC - e.tempC) / 6.3).coerceIn(-2.0, 2.0))
        return (t * g * th).toFloat()
    }

    fun load(e: Entry): FloatArray = FloatFile.read(File(e.dir, "master.f32"))

    fun load(m: Match): FloatArray = load(m.entry).also { d -> if (m.scale != 1f) for (i in d.indices) d[i] *= m.scale }

    fun store(lens: String, exposureNs: Long, iso: Int, tempC: Float, w: Int, h: Int, frames: Int, master: FloatArray) {
        val d = File(root, "${lens.replace('/', '_').replace(':', '_')}_${exposureNs / 1_000_000}ms_iso${iso}_${System.currentTimeMillis()}").apply { mkdirs() }
        FloatFile.write(File(d, "master.f32"), master)
        File(d, "info.json").writeText(JSONObject().apply {
            put("lens", lens); put("exp", exposureNs); put("iso", iso); put("temp", tempC.toDouble())
            put("created", System.currentTimeMillis()); put("w", w); put("h", h); put("frames", frames)
        }.toString())
    }

    fun delete(e: Entry) { e.dir.deleteRecursively() }
}

data class DarkCaptureState(val message: String, val progress: Float, val finished: Boolean, val error: String? = null)

/**
 * Builds dark-library entries on demand: with the lens covered, shoots [frames] RAW darks for
 * each (exposure, ISO) pair, median-combines them and stores the master.
 */
class DarkCaptureRunner(
    private val context: Context,
    private val camera: AstroCamera,
    private val lens: CameraLens,
    private val jobs: List<Pair<Long, Int>>,
    private val frames: Int,
    private val scope: CoroutineScope,
) {
    private val _state = MutableStateFlow(DarkCaptureState("Cover the lens…", 0f, false))
    val state: StateFlow<DarkCaptureState> = _state
    private var job: Job? = null
    private val lib = DarkLibrary(context)
    private val thermal = ThermalMonitor(context)

    val totalSec: Double get() = jobs.sumOf { it.first / 1e9 } * frames

    fun start() {
        job = scope.launch(Dispatchers.Default) {
            val tmp = File(context.cacheDir, "darkcap").apply { deleteRecursively(); mkdirs() }
            try {
                camera.stopPreview()
                delay(2000)  // time to put the phone down after tapping
                val total = jobs.size * frames
                var done = 0
                for ((exp, iso) in jobs) {
                    val files = ArrayList<Pair<File, FrameMeta>>()
                    var temps = 0.0; var nTemps = 0
                    for (k in 0 until frames) {
                        _state.value = DarkCaptureState("%s ISO %d · dark %d/%d".format(fmt(exp), iso, k + 1, frames), done.toFloat() / total, false)
                        val t = thermal.read().batteryTempC
                        if (!t.isNaN()) { temps += t; nTemps++ }
                        val cf = camera.captureRaw(ShotSettings(exp, iso, FocusSetting.Infinity, ois = false, lensShadingMap = false))
                        val f = File(tmp, "d_$k.raw16")
                        withContext(Dispatchers.IO) { RawFile.write(f, cf.data) }
                        files.add(f to cf.meta)
                        done++
                    }
                    _state.value = DarkCaptureState("Combining ${files.size} darks…", done.toFloat() / total, false)
                    val meta = files[0].second
                    val master = Stacker(if (files.size >= 3) StackMethod.MEDIAN else StackMethod.MEAN)
                        .stack(files.map { RawDarkSource(it.first, it.second) })
                    lib.store(lens.target.toString(), meta.exposureNs, meta.iso, if (nTemps > 0) (temps / nTemps).toFloat() else Float.NaN,
                        meta.width, meta.height, files.size, master)
                    files.forEach { it.first.delete() }
                }
                _state.value = DarkCaptureState("Dark library updated (${jobs.size} master${if (jobs.size > 1) "s" else ""})", 1f, true)
            } catch (c: kotlinx.coroutines.CancellationException) {
                _state.value = DarkCaptureState("Cancelled", 0f, true); throw c
            } catch (t: Throwable) {
                _state.value = DarkCaptureState("Failed: ${t.message}", 0f, true, t.message)
            } finally {
                tmp.deleteRecursively()
            }
        }
    }

    fun cancel() { job?.cancel() }

    private fun fmt(ns: Long) = if (ns >= 1_000_000_000L) "%.1f s".format(ns / 1e9) else "1/%d s".format((1e9 / ns).toInt())
}
