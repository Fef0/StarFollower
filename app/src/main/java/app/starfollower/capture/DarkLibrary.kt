package app.starfollower.capture

import android.content.Context
import app.starfollower.processing.FloatFile
import org.json.JSONObject
import java.io.File
import kotlin.math.abs

/**
 * Library of master darks keyed by lens, exposure and ISO. Dark current depends strongly on
 * temperature, so entries record the battery temperature (the best proxy available to apps for
 * sensor temperature) and only match within a tolerance.
 */
class DarkLibrary(context: Context) {
    private val root = File(context.filesDir, "darks").apply { mkdirs() }

    data class Entry(val dir: File, val lens: String, val exposureNs: Long, val iso: Int, val tempC: Float, val created: Long,
                     val width: Int, val height: Int, val frames: Int)

    fun list(): List<Entry> = (root.listFiles() ?: emptyArray()).mapNotNull { d ->
        runCatching {
            val o = JSONObject(File(d, "info.json").readText())
            Entry(d, o.getString("lens"), o.getLong("exp"), o.getInt("iso"), o.optDouble("temp", Double.NaN).toFloat(),
                o.getLong("created"), o.getInt("w"), o.getInt("h"), o.optInt("frames"))
        }.getOrNull()
    }.sortedByDescending { it.created }

    fun find(lens: String, exposureNs: Long, iso: Int, tempC: Float, w: Int, h: Int, maxAgeDays: Int = 60, tempTol: Float = 4f): Entry? =
        list().filter {
            it.lens == lens && it.iso == iso && it.width == w && it.height == h &&
                abs(it.exposureNs - exposureNs) <= exposureNs / 20 &&
                System.currentTimeMillis() - it.created < maxAgeDays * 86_400_000L &&
                (tempC.isNaN() || it.tempC.isNaN() || abs(it.tempC - tempC) <= tempTol)
        }.minByOrNull { if (tempC.isNaN() || it.tempC.isNaN()) 0f else abs(it.tempC - tempC) }

    fun load(e: Entry): FloatArray = FloatFile.read(File(e.dir, "master.f32"))

    fun store(lens: String, exposureNs: Long, iso: Int, tempC: Float, w: Int, h: Int, frames: Int, master: FloatArray) {
        val d = File(root, "${lens.replace('/', '_')}_${exposureNs / 1_000_000}ms_iso${iso}_${System.currentTimeMillis()}").apply { mkdirs() }
        FloatFile.write(File(d, "master.f32"), master)
        File(d, "info.json").writeText(JSONObject().apply {
            put("lens", lens); put("exp", exposureNs); put("iso", iso); put("temp", tempC.toDouble())
            put("created", System.currentTimeMillis()); put("w", w); put("h", h); put("frames", frames)
        }.toString())
    }

    fun delete(e: Entry) { e.dir.deleteRecursively() }
}
