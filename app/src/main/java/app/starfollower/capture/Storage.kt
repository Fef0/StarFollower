package app.starfollower.capture

import android.content.Context
import app.starfollower.processing.CfaPattern
import app.starfollower.processing.ColorCalibration
import app.starfollower.processing.FloatFile
import app.starfollower.processing.FrameMeta
import app.starfollower.processing.ShadingMap
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Built-in + user profiles, persisted as JSON in app storage. */
class ProfileStore(context: Context) {
    private val file = File(context.filesDir, "profiles.json")
    private val orderFile = File(context.filesDir, "profile_order.json")

    /** Profiles in the user's order (Settings → Camera modes); new ones go at the end. */
    fun load(): List<CaptureProfile> {
        val all = loadUnordered()
        val order = runCatching { JSONArray(orderFile.readText()).let { a -> (0 until a.length()).map { a.getString(it) } } }.getOrDefault(emptyList())
        if (order.isEmpty()) return all
        val pos = order.withIndex().associate { it.value to it.index }
        return all.withIndex().sortedBy { (i, p) -> pos[p.id] ?: (order.size + i) }.map { it.value }
    }

    fun saveOrder(ids: List<String>) { orderFile.writeText(JSONArray(ids).toString()) }

    /** Moves profile [id] by [delta] places. Returns the new list. */
    fun move(id: String, delta: Int): List<CaptureProfile> {
        val ids = load().map { it.id }.toMutableList()
        val i = ids.indexOf(id)
        if (i < 0) return load()
        val j = (i + delta).coerceIn(0, ids.size - 1)
        ids.removeAt(i); ids.add(j, id)
        saveOrder(ids)
        return load()
    }

    private fun loadUnordered(): List<CaptureProfile> {
        val custom = runCatching {
            if (!file.exists()) emptyList() else {
                val arr = JSONArray(file.readText())
                (0 until arr.length()).map { CaptureProfile.fromJson(arr.getJSONObject(it)).copy(builtIn = false) }
            }
        }.getOrDefault(emptyList())
        // A custom profile with a built-in id overrides it (edited built-in).
        val overridden = custom.map { it.id }.toSet()
        return CaptureProfile.BUILT_IN.filter { it.id !in overridden } + custom
    }

    fun saveCustom(profiles: List<CaptureProfile>) {
        val arr = JSONArray()
        profiles.filter { !it.builtIn }.forEach { arr.put(it.toJson()) }
        file.writeText(arr.toString(2))
    }

    fun upsert(p: CaptureProfile): List<CaptureProfile> {
        val all = loadUnordered().filter { !it.builtIn && it.id != p.id } + p.copy(builtIn = false)
        saveCustom(all)
        return load()
    }

    fun delete(id: String): List<CaptureProfile> {
        saveCustom(loadUnordered().filter { !it.builtIn && it.id != id })
        return load()
    }
}

/** Simple key/value app settings. */
class AppSettings(context: Context) {
    private val prefs = context.getSharedPreferences("settings", Context.MODE_PRIVATE)
    var profileId: String
        get() = prefs.getString("profile", "astro") ?: "astro"
        set(v) = prefs.edit().putString("profile", v).apply()
    var lensTarget: String?
        get() = prefs.getString("lens", null)
        set(v) = prefs.edit().putString("lens", v).apply()
    var redMode: Boolean
        get() = prefs.getBoolean("red", false)
        set(v) = prefs.edit().putBoolean("red", v).apply()
    /** Hide the status and navigation bars (swipe from an edge to show them briefly). */
    var fullscreen: Boolean
        get() = prefs.getBoolean("fullscreen", true)
        set(v) = prefs.edit().putBoolean("fullscreen", v).apply()
    var dimDuringCapture: Boolean
        get() = prefs.getBoolean("dim", true)
        set(v) = prefs.edit().putBoolean("dim", v).apply()
    var showOverlay: Boolean
        get() = prefs.getBoolean("overlay", true)
        set(v) = prefs.edit().putBoolean("overlay", v).apply()
    var gridOverlay: Boolean
        get() = prefs.getBoolean("grid", false)
        set(v) = prefs.edit().putBoolean("grid", v).apply()
    /** Viewfinder brightness offset in EV relative to the auto-exposed preview. */
    var previewBoost: Float
        get() = prefs.getFloat("previewEv", 0f)
        set(v) = prefs.edit().putFloat("previewEv", v).apply()
    var manualLat: Float
        get() = prefs.getFloat("lat", Float.NaN)
        set(v) = prefs.edit().putFloat("lat", v).apply()
    var manualLon: Float
        get() = prefs.getFloat("lon", Float.NaN)
        set(v) = prefs.edit().putFloat("lon", v).apply()
    var addLocationToExif: Boolean
        get() = prefs.getBoolean("exifgps", false)
        set(v) = prefs.edit().putBoolean("exifgps", v).apply()
    var focusDiopters: Float
        get() = prefs.getFloat("focus", 0f)
        set(v) = prefs.edit().putFloat("focus", v).apply()
    /** Drizzle scale for an extra high-resolution result (1 = off). */
    var drizzleScale: Float
        get() = prefs.getFloat("drizzle", 1f)
        set(v) = prefs.edit().putFloat("drizzle", v).apply()
    var cooldownBeforeStart: Boolean
        get() = prefs.getBoolean("cooldown", true)
        set(v) = prefs.edit().putBoolean("cooldown", v).apply()
    /** Battery temperature to wait for before the first frame. */
    var cooldownTargetC: Float
        get() = prefs.getFloat("cooldownTarget", 34f)
        set(v) = prefs.edit().putFloat("cooldownTarget", v).apply()
    var cooldownMaxMinutes: Int
        get() = prefs.getInt("cooldownMax", 10)
        set(v) = prefs.edit().putInt("cooldownMax", v).apply()
    /** Pause capturing above this battery temperature (0 = only on Android's thermal warnings). */
    var maxCaptureTempC: Float
        get() = prefs.getFloat("maxCaptureTemp", 42f)
        set(v) = prefs.edit().putFloat("maxCaptureTemp", v).apply()
    /** Night-vision viewfinder all the time (otherwise only while the focus panel is open). */
    var nightViewfinder: Boolean
        get() = prefs.getBoolean("nightvf", false)
        set(v) = prefs.edit().putBoolean("nightvf", v).apply()
    var skyMap: Boolean
        get() = prefs.getBoolean("skymap", true)
        set(v) = prefs.edit().putBoolean("skymap", v).apply()
    /** Manual compass correction for the sky map, degrees (added to magnetic declination). */
    var skyMapAzOffset: Float
        get() = prefs.getFloat("skymapAz", 0f)
        set(v) = prefs.edit().putFloat("skymapAz", v).apply()
    var vibrateOnDone: Boolean
        get() = prefs.getBoolean("vibrate", true)
        set(v) = prefs.edit().putBoolean("vibrate", v).apply()
}

/**
 * Session folder layout (in app-specific external storage so it is reachable over USB):
 *   sessions/<timestamp>_<profile>/
 *     session.json        profile, lens, frames metadata, results
 *     frames/raw_NNNN.raw16, darks/dark_NNNN.raw16
 *     shading.f32         lens shading gain map
 *     master_cfa.f32      stacked CFA master (for re-processing)
 *     sky_cells.f32       sky/foreground weights
 *     *.jpg / *.dng / *.tif  outputs (also exported to the gallery)
 */
class SessionStore(context: Context) {
    val root: File = File(context.getExternalFilesDir(null) ?: context.filesDir, "sessions").apply { mkdirs() }

    fun newSession(profile: CaptureProfile): File {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        return File(root, "${ts}_${profile.id}").apply { mkdirs(); File(this, "frames").mkdirs(); File(this, "darks").mkdirs() }
    }

    fun list(): List<SessionInfo> = (root.listFiles() ?: emptyArray())
        .filter { it.isDirectory && File(it, "session.json").exists() }
        .sortedByDescending { it.name }
        .mapNotNull { runCatching { SessionInfo.read(it) }.getOrNull() }

    fun delete(dir: File) { dir.deleteRecursively() }

    fun freeBytes(): Long = root.usableSpace
}

/** What is persisted per session. */
class SessionInfo(
    val dir: File,
    val json: JSONObject,
) {
    val profile: CaptureProfile get() = CaptureProfile.fromJson(json.getJSONObject("profile"))
    val title: String get() = json.optString("title", dir.name)
    val createdMs: Long get() = json.optLong("created", dir.lastModified())
    val frameCount: Int get() = json.optJSONArray("frames")?.length() ?: 0
    val usedFrames: Int get() = json.optInt("usedFrames", 0)
    val totalExposureSec: Double get() = json.optDouble("totalExposureSec", 0.0)
    val previewFile: File get() = File(dir, "result.jpg")
    val hasMaster: Boolean get() = File(dir, "master_cfa.f32").exists()
    val width: Int get() = json.optInt("width")
    val height: Int get() = json.optInt("height")
    val cfa: CfaPattern get() = CfaPattern.entries.firstOrNull { it.name == json.optString("cfa") } ?: CfaPattern.RGGB
    val lensName: String get() = json.optString("lensName")
    val log: List<String> get() = json.optJSONArray("log")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()

    val colorCalibration: ColorCalibration get() {
        val c = json.optJSONObject("color") ?: return ColorCalibration()
        fun m(k: String) = c.optJSONArray(k)?.let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }
        return ColorCalibration(m("cm1"), m("cm2"), m("fm1"), m("fm2"), c.optInt("ill1", 17), c.optInt("ill2", 21))
    }
    val asShotNeutral: FloatArray? get() = json.optJSONArray("neutral")?.let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } }
    val cellsW: Int get() = json.optInt("cellsW", 0)
    val cellsH: Int get() = json.optInt("cellsH", 0)
    fun skyCells(): FloatArray? = File(dir, "sky_cells.f32").takeIf { it.exists() }?.let { FloatFile.read(it) }

    fun save() { File(dir, "session.json").writeText(json.toString(1)) }

    companion object {
        fun read(dir: File) = SessionInfo(dir, JSONObject(File(dir, "session.json").readText()))

        fun metaToJson(m: FrameMeta) = JSONObject().apply {
            put("w", m.width); put("h", m.height); put("cfa", m.cfa.name)
            put("black", JSONArray(m.blackLevel.map { it.toDouble() })); put("white", m.whiteLevel.toDouble())
            put("exp", m.exposureNs); put("iso", m.iso); put("ts", m.timestampNs)
            m.neutral?.let { put("neutral", JSONArray(it.map { v -> v.toDouble() })) }
            m.noiseProfile?.let { put("noise", JSONArray(it.toList())) }
            put("focus", m.focusDistanceDiopters.toDouble())
            if (!m.batteryTempC.isNaN()) put("tempC", m.batteryTempC.toDouble())
        }

        fun metaFromJson(o: JSONObject): FrameMeta {
            val b = o.getJSONArray("black")
            return FrameMeta(
                width = o.getInt("w"), height = o.getInt("h"),
                cfa = CfaPattern.entries.firstOrNull { it.name == o.optString("cfa") } ?: CfaPattern.RGGB,
                blackLevel = FloatArray(4) { b.getDouble(it).toFloat() }, whiteLevel = o.getDouble("white").toFloat(),
                exposureNs = o.getLong("exp"), iso = o.getInt("iso"), timestampNs = o.optLong("ts"),
                neutral = o.optJSONArray("neutral")?.let { a -> FloatArray(a.length()) { a.getDouble(it).toFloat() } },
                noiseProfile = o.optJSONArray("noise")?.let { a -> DoubleArray(a.length()) { a.getDouble(it) } },
                focusDistanceDiopters = o.optDouble("focus", 0.0).toFloat(),
                batteryTempC = o.optDouble("tempC", Double.NaN).toFloat(),
            )
        }

        fun colorToJson(c: ColorCalibration) = JSONObject().apply {
            c.colorMatrix1?.let { put("cm1", JSONArray(it.map { v -> v.toDouble() })) }
            c.colorMatrix2?.let { put("cm2", JSONArray(it.map { v -> v.toDouble() })) }
            c.forwardMatrix1?.let { put("fm1", JSONArray(it.map { v -> v.toDouble() })) }
            c.forwardMatrix2?.let { put("fm2", JSONArray(it.map { v -> v.toDouble() })) }
            put("ill1", c.illuminant1); put("ill2", c.illuminant2)
        }

        fun saveShading(dir: File, s: ShadingMap) {
            FloatFile.write(File(dir, "shading.f32"), s.gains)
            File(dir, "shading.txt").writeText("${s.cols} ${s.rows}")
        }

        fun loadShading(dir: File): ShadingMap? = runCatching {
            val (c, r) = File(dir, "shading.txt").readText().trim().split(" ").map { it.toInt() }
            ShadingMap(c, r, FloatFile.read(File(dir, "shading.f32")))
        }.getOrNull()
    }
}
