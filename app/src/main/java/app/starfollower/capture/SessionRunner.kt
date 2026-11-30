package app.starfollower.capture

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.SystemClock
import android.util.Log
import app.starfollower.camera.AstroCamera
import app.starfollower.camera.CapturedFrame
import app.starfollower.camera.FocusSetting
import app.starfollower.camera.ShotSettings
import app.starfollower.device.CameraLens
import app.starfollower.ml.ModelRegistry
import app.starfollower.ml.NeuralEnhancer
import app.starfollower.processing.Affine
import app.starfollower.processing.AlignMode
import app.starfollower.processing.Calibration
import app.starfollower.processing.CfaImage
import app.starfollower.processing.ColorPipeline
import app.starfollower.processing.Develop
import app.starfollower.processing.DevelopParams
import app.starfollower.processing.Denoise
import app.starfollower.processing.FloatFile
import app.starfollower.processing.FrameMeta
import app.starfollower.processing.FrameRecord
import app.starfollower.processing.LiveFrameStats
import app.starfollower.processing.LiveMode
import app.starfollower.processing.LiveStacker
import app.starfollower.processing.MeteorDetector
import app.starfollower.processing.RawFile
import app.starfollower.processing.ShadingMap
import app.starfollower.processing.StackConfig
import app.starfollower.processing.StackMethod
import app.starfollower.processing.StackPipeline
import app.starfollower.processing.Stats
import app.starfollower.processing.Streak
import app.starfollower.processing.Stretch
import app.starfollower.processing.TiffWriter
import app.starfollower.processing.TrailStacker
import app.starfollower.processing.rotateArgb
import app.starfollower.sensors.DeviceSensors
import app.starfollower.sensors.ThermalMonitor
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import kotlin.math.max

sealed interface Phase {
    data object Idle : Phase
    /** Waiting for the phone to cool before the first frame (warm sensor = more noise and hot pixels). */
    data class CoolingDown(val tempC: Float, val targetC: Float, val waitedSec: Int, val maxSec: Int) : Phase
    data object WaitingSteady : Phase
    data class Countdown(val seconds: Int) : Phase
    data object Calibrating : Phase
    data object Capturing : Phase
    data object ThermalPause : Phase
    data object DarkPrompt : Phase
    data object CapturingDarks : Phase
    data class Processing(val stage: String, val fraction: Float) : Phase
    data class Done(val sessionDir: File, val uri: Uri?) : Phase
    data class Failed(val message: String) : Phase
}

data class SessionUi(
    val phase: Phase = Phase.Idle,
    val frame: Int = 0,
    val plannedFrames: Int = 0,
    val darkFrame: Int = 0,
    val plannedDarks: Int = 0,
    val exposureNs: Long = 0,
    val iso: Int = 0,
    val exposureStartedMs: Long = 0,
    val startedMs: Long = 0,
    val integratedSec: Double = 0.0,
    val live: Bitmap? = null,
    val last: LiveFrameStats? = null,
    val history: List<LiveFrameStats> = emptyList(),
    val meteors: Int = 0,
    val messages: List<String> = emptyList(),
    val batteryTempC: Float = Float.NaN,
    val result: Bitmap? = null,
    val sessionDir: File? = null,
    /** The run has finished (normally, by failure, or stopped before the first frame). */
    val ended: Boolean = false,
    /** A higher-resolution drizzled version was saved too. */
    val drizzleNote: String? = null,
)

/**
 * Runs one complete shoot: plan → wait for tripod → countdown → (calibration frame) → light
 * frames with live stacking → darks → stacking → development → export.
 */
class SessionRunner(
    private val context: Context,
    private val camera: AstroCamera,
    private val lens: CameraLens,
    private val profile: CaptureProfile,
    private val sensors: DeviceSensors,
    private val settings: AppSettings,
    private val scope: CoroutineScope,
    private val declinationDeg: Double = 0.0,
    private val focus: FocusSetting = FocusSetting.Infinity,
    private val location: Pair<Double, Double>? = null,
) {
    private val _ui = MutableStateFlow(SessionUi())
    val ui: StateFlow<SessionUi> = _ui
    private val thermal = ThermalMonitor(context)
    private val store = SessionStore(context)
    private val darkLib = DarkLibrary(context)

    @Volatile private var stopRequested = false
    private var darkDecision: CompletableDeferred<Boolean>? = null
    private var job: Job? = null

    fun start(): Job = scope.launch(Dispatchers.Default) {
        try { run() } catch (c: kotlinx.coroutines.CancellationException) {
            throw c
        } catch (t: Throwable) {
            Log.e(TAG, "session failed", t)
            update { it.copy(phase = Phase.Failed(if (t is OutOfMemoryError) "Out of memory while processing" else t.message ?: t.javaClass.simpleName)) }
        } finally {
            update { it.copy(ended = true) }
        }
    }.also { job = it }

    /** Stop shooting light frames and continue with darks/processing. */
    fun stopCapturing() { stopRequested = true }

    /** Abort everything (no processing). */
    fun cancel() { stopRequested = true; job?.cancel(); darkDecision?.cancel() }

    @Volatile private var skipCooldown = false
    /** Start shooting without waiting for the phone to cool further. */
    fun skipCooldown() { skipCooldown = true }

    /** User covered the lens (true) or chose to skip darks (false). */
    fun answerDarks(capture: Boolean) { darkDecision?.complete(capture) }

    private inline fun update(f: (SessionUi) -> SessionUi) { _ui.value = f(_ui.value) }
    private fun msg(s: String) { Log.i(TAG, s); update { it.copy(messages = (it.messages + s).takeLast(30)) } }

    private suspend fun run() {
        val dir = store.newSession(profile)
        update { it.copy(sessionDir = dir) }
        val plan = ExposurePlanner.plan(profile, lens, declinationDeg)
        plan.notes.forEach { msg(it) }
        var expNs = plan.exposureNs
        var iso = plan.iso
        var planned = plan.frames
        update { it.copy(plannedFrames = planned, exposureNs = expNs, iso = iso) }

        // 0. Cool down: a warm sensor means more thermal noise and hot pixels. The preview is
        // stopped meanwhile (it keeps the sensor and ISP busy and warm).
        if (settings.cooldownBeforeStart && profile.mode != ShootMode.MOON) {
            val target = settings.cooldownTargetC
            val maxSec = settings.cooldownMaxMinutes * 60
            var t = thermal.read().batteryTempC
            if (!t.isNaN() && t > target) {
                camera.stopPreview()
                msg("Phone at %.0f°C — cooling to %.0f°C before shooting".format(t, target))
                val t0 = SystemClock.elapsedRealtime()
                while (!stopRequested && !skipCooldown) {
                    t = thermal.read().batteryTempC
                    val waited = ((SystemClock.elapsedRealtime() - t0) / 1000).toInt()
                    update { it.copy(phase = Phase.CoolingDown(t, target, waited, maxSec), batteryTempC = t) }
                    if (t.isNaN() || t <= target || waited >= maxSec) break
                    delay(2000)
                }
                msg("Starting at %.0f°C".format(t))
            }
        }
        if (stopRequested) { update { it.copy(phase = Phase.Idle) }; return }

        // 1. Wait for the tripod.
        if (profile.waitForSteady) {
            update { it.copy(phase = Phase.WaitingSteady) }
            val t0 = SystemClock.elapsedRealtime()
            while (!stopRequested && SystemClock.elapsedRealtime() - t0 < 30_000) {
                if (sensors.stability.value.steadyForSec >= 1.0f) break
                delay(100)
            }
            if (!sensors.stability.value.steady) msg("Phone not perfectly still — use a tripod for best results")
        }
        // 2. Countdown (lets vibrations from touching the screen die down).
        for (s in profile.startDelaySec downTo 1) {
            if (stopRequested) break
            update { it.copy(phase = Phase.Countdown(s)) }
            delay(1000)
        }
        if (stopRequested) { update { it.copy(phase = Phase.Idle) }; return }

        val shot = { e: Long, i: Int -> ShotSettings(e, i, focus, ois = !(profile.waitForSteady), lensShadingMap = true) }
        val meta0Holder = arrayOfNulls<FrameMeta>(1)
        var shading: ShadingMap? = null

        // 3. Calibration frame (ETTR).
        if (profile.autoCalibrate && profile.iso == 0 || profile.mode == ShootMode.MOON && profile.autoCalibrate) {
            update { it.copy(phase = Phase.Calibrating) }
            // Iterate: a clipped probe says nothing about how much too bright it is.
            for (attempt in 0 until 4) {
                if (stopRequested) break
                val probeExp = if (profile.mode == ShootMode.MOON) expNs else minOf(expNs, 4_000_000_000L)
                val f = camera.captureRaw(shot(probeExp, iso))
                val cal = FloatArray(f.meta.width * f.meta.height)
                Calibration.calibrate(f.data, f.meta, cal)
                val luma = Calibration.superpixelLuma(cal, f.meta.width, f.meta.height)
                val (e2, i2) = if (profile.mode == ShootMode.MOON) {
                    val actual = f.meta.exposureNs.toDouble().coerceAtLeast(1.0) * f.meta.iso.coerceAtLeast(1)
                    ExposurePlanner.calibrateBright(expNs, iso, (Stats.percentile(luma, 0.999) * (expNs.toDouble() * iso / actual)).toFloat(), lens)
                } else {
                    // Normalise by what the sensor really used (HALs may apply new settings a
                    // frame late), then predict the background at the planned exposure/ISO.
                    val raw = Stats.medianSigma(luma).first
                    val actual = f.meta.exposureNs.toDouble().coerceAtLeast(1.0) * f.meta.iso.coerceAtLeast(1)
                    val bg = if (raw > 0.9f) 8f else (raw * (expNs.toDouble() * iso / actual)).toFloat()
                    ExposurePlanner.calibrate(expNs, iso, bg, lens, lens.maxExposureNs).also { (e, i) ->
                        if (e != expNs || i != iso) msg("Sky background %.1f%% → ISO %d, %s".format(raw * 100, i, formatExp(e)))
                    }
                }
                val converged = e2 == expNs && i2 == iso
                expNs = e2; iso = i2
                if (converged) break
            }
            planned = ExposurePlanner.framesFor(profile, expNs).let { if (profile.integrationMinutes > 0) it else planned }
            update { it.copy(exposureNs = expNs, iso = iso, plannedFrames = planned) }
        }

        // 4. Light frames.
        val frames = ArrayList<FrameRecord>()
        val meteorHits = ArrayList<Pair<Int, List<Streak>>>()
        val colorMatrix = ColorPipeline.cameraToSrgb(lens.colorCalibration,
            ColorPipeline.daylightNeutral(lens.colorCalibration) ?: floatArrayOf(1f, 1f, 1f))
        val liveMode = when (profile.mode) { ShootMode.TRAILS -> LiveMode.TRAILS; ShootMode.MOON -> LiveMode.STACK; else -> LiveMode.STACK }
        var live: LiveStacker? = null
        var meteor: MeteorDetector? = null
        val channel = Channel<Pair<Int, CapturedFrame>>(capacity = 2)
        val timelapseDir = File(dir, "timelapse").also { if (profile.saveTimelapseFrames) it.mkdirs() }
        val rotation = jpegRotation()

        val consumer = scope.launch(Dispatchers.Default) {
            for ((index, cf) in channel) {
                val rawFile = File(dir, "frames/raw_%04d.raw16".format(index))
                withContext(Dispatchers.IO) { RawFile.write(rawFile, cf.data) }
                val st = live ?: LiveStacker(cf.meta.width, cf.meta.height, cf.meta.cfa, colorMatrix,
                    if (profile.mode == ShootMode.MOON) LiveMode.SINGLE else liveMode).also { live = it }
                val stats = st.add(cf.data, cf.meta)
                val rec = FrameRecord(index, rawFile, cf.meta)
                synchronized(frames) { frames.add(rec) }
                if (profile.mode == ShootMode.METEOR) {
                    val md = meteor ?: MeteorDetector(cf.meta.width / 2, cf.meta.height / 2, profile.meteorSensitivity).also { meteor = it }
                    val calib = FloatArray(cf.meta.width * cf.meta.height)
                    Calibration.calibrate(cf.data, cf.meta, calib)
                    val streaks = md.process(Calibration.superpixelLuma(calib, cf.meta.width, cf.meta.height))
                    if (streaks.isNotEmpty()) {
                        synchronized(meteorHits) { meteorHits.add(index to streaks) }
                        msg("☄ Streak in frame #$index (${streaks.size})")
                    }
                }
                val argb = st.render(stretchTarget = profile.targetBackground.coerceAtLeast(0.12f))
                val (px, bw, bh) = rotateArgb(argb, st.qw, st.qh, rotation)
                val bmp = Bitmap.createBitmap(px, bw, bh, Bitmap.Config.ARGB_8888)
                if (profile.saveTimelapseFrames) withContext(Dispatchers.IO) {
                    FileOutputStream(File(timelapseDir, "tl_%04d.jpg".format(index))).use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                }
                update { u ->
                    u.copy(live = bmp, last = stats, history = (u.history + stats).takeLast(400),
                        integratedSec = u.integratedSec + cf.meta.exposureNs / 1e9, meteors = meteorHits.size)
                }
            }
        }

        // Never plan more frames than fit in storage (keeping 1 GB free). Each frame needs its
        // RAW plus, while processing, an aligned copy of the same size.
        lens.rawSize?.let { rs ->
            val frameBytes = rs.width.toLong() * rs.height * 2 * 2
            val fit = ((store.freeBytes() - 1_000_000_000L) / frameBytes).toInt().coerceAtLeast(1)
            if (planned > fit) { msg("Storage allows $fit frames; plan reduced from $planned"); planned = fit }
        }
        update { it.copy(phase = Phase.Capturing, startedMs = System.currentTimeMillis(), plannedFrames = planned) }
        val maxMs = (profile.maxTotalMinutes * 60_000).toLong()
        val startMs = System.currentTimeMillis()
        var index = 0
        try {
            while (!stopRequested) {
                if (planned > 0 && index >= planned) break
                if (System.currentTimeMillis() - startMs > maxMs) { msg("Maximum session time reached"); break }
                val rawBytes = (lens.rawSize?.let { it.width.toLong() * it.height * 2 } ?: 24_000_000L)
                if (store.freeBytes() < 600L * 1024 * 1024 + rawBytes * (index + 2)) { msg("Storage almost full — stopping to leave room for processing"); break }
                val th = thermal.read()
                update { it.copy(batteryTempC = th.batteryTempC) }
                val cap = settings.maxCaptureTempC
                val tooWarm = cap > 0f && !th.batteryTempC.isNaN() && th.batteryTempC > cap
                if (th.shouldPause || tooWarm) {
                    update { it.copy(phase = Phase.ThermalPause) }
                    msg(if (tooWarm) "Phone at %.0f°C (limit %.0f°C) — pausing to cool down".format(th.batteryTempC, cap)
                        else "Phone is hot (${th.label}) — pausing to cool down")
                    while (!stopRequested) {
                        val now = thermal.read()
                        update { it.copy(batteryTempC = now.batteryTempC) }
                        val ok = !now.shouldPause && (cap <= 0f || now.batteryTempC.isNaN() || now.batteryTempC <= cap - 2f)
                        if (ok) break
                        delay(5000)
                    }
                    update { it.copy(phase = Phase.Capturing) }
                }
                update { it.copy(frame = index, exposureStartedMs = System.currentTimeMillis()) }
                val t0 = SystemClock.elapsedRealtimeNanos()
                val dng = if (profile.saveFrameDngs) FileOutputStream(File(dir, "frames/frame_%04d.dng".format(index))) else null
                val cf = try { camera.captureRaw(shot(expNs, iso), dng, rotation) } finally { dng?.close() }
                val t1 = SystemClock.elapsedRealtimeNanos()
                val meta = cf.meta.copy(batteryTempC = th.batteryTempC)
                if (meta0Holder[0] == null) {
                    meta0Holder[0] = meta
                    cf.shading?.let { shading = it; SessionInfo.saveShading(dir, it) }
                }
                val bumped = sensors.bumpedBetween(t0, t1)
                val captured = CapturedFrame(cf.data, meta, cf.shading, cf.result)
                channel.send(index to captured)
                if (bumped) { msg("Frame #$index: phone moved during exposure"); markMotion(frames, index) }
                index++
                if (profile.intervalSec > 0) delay((profile.intervalSec * 1000).toLong())
            }
        } finally {
            channel.close()
        }
        consumer.join()
        if (frames.isEmpty()) { update { it.copy(phase = Phase.Failed("No frames captured")) }; return }
        frames.sortBy { it.index }
        // Motion flags may have been raised before the record existed.
        motionIndices.forEach { mi -> frames.firstOrNull { it.index == mi }?.motionFlag = true }

        // 5. Darks.
        val meta0 = meta0Holder[0]!!
        val darks = ArrayList<Pair<File, FrameMeta>>()
        var libraryDark: FloatArray? = null
        val lensKey = lens.target.toString()
        // Use what the sensor really did (HALs may clamp exposure/ISO).
        val match = if (profile.darkPolicy == DarkPolicy.NONE) null else
            darkLib.best(lensKey, meta0.exposureNs, meta0.iso, meta0.batteryTempC, meta0.width, meta0.height)
        fun useLibrary() {
            val m = match ?: return
            libraryDark = darkLib.load(m)
            msg("Using ${m.description} (%s, ISO %d, %.0f°C, %d frames)".format(formatExp(m.entry.exposureNs), m.entry.iso, m.entry.tempC, m.entry.frames))
        }
        if (profile.darkPolicy == DarkPolicy.LIBRARY || profile.darkPolicy == DarkPolicy.AUTO_HOT_PIXELS) useLibrary()
        val wantDarks = profile.darkFrames > 0 && (profile.darkPolicy == DarkPolicy.CAPTURE_AT_END ||
            (profile.darkPolicy == DarkPolicy.LIBRARY && libraryDark == null))
        if (wantDarks) {
            update { it.copy(phase = Phase.DarkPrompt, plannedDarks = profile.darkFrames) }
            val d = CompletableDeferred<Boolean>().also { darkDecision = it }
            val capture = runCatching { d.await() }.getOrDefault(false)
            if (capture) {
                update { it.copy(phase = Phase.CapturingDarks) }
                delay(1500)
                for (k in 0 until profile.darkFrames) {
                    update { it.copy(darkFrame = k, exposureStartedMs = System.currentTimeMillis()) }
                    val cf = camera.captureRaw(shot(expNs, iso))
                    val f = File(dir, "darks/dark_%04d.raw16".format(k))
                    withContext(Dispatchers.IO) { RawFile.write(f, cf.data) }
                    darks.add(f to cf.meta)
                }
                msg("${darks.size} dark frames captured")
            } else useLibrary()
        }
        camera.stopPreview()

        // 6. Stack.
        writeSessionJson(dir, frames, meta0, null, emptyList())
        val progress = { stage: String, f: Float -> update { it.copy(phase = Phase.Processing(stage, f)) } }
        val workDir = File(dir, "work")
        val keepWork = profile.mode == ShootMode.METEOR && meteorHits.isNotEmpty()
        val master: CfaImage
        var skyCells: FloatArray? = null; var cw = 0; var ch = 0
        val log = ArrayList<String>()
        var used = frames.size
        var drizzleInputs: List<app.starfollower.processing.DrizzleInput> = emptyList()
        var totalExp = frames.sumOf { it.meta.exposureNs } / 1e9
        if (profile.mode == ShootMode.TRAILS) {
            val dark = libraryDark ?: if (darks.isNotEmpty()) {
                app.starfollower.processing.Stacker(StackMethod.MEDIAN).stack(darks.map { app.starfollower.processing.RawDarkSource(it.first, it.second) })
            } else null
            val hot = dark?.let { Calibration.hotPixelsFromDark(it) }
            master = TrailStacker.stack(frames, dark, hot, profile.cometFade) { progress("Combining trails", it) }
            shading?.let { Calibration.applyShadingMap(master, it.gains, it.cols, it.rows, profile.lensShadingStrength) }
            log.add("Star trails from ${frames.size} frames")
        } else {
            val config = StackConfig(
                method = profile.stackMethod, kappaLow = profile.kappaLow, kappaHigh = profile.kappaHigh,
                alignMode = if (profile.mode == ShootMode.MOON) AlignMode.DISK_CENTROID else AlignMode.STARS,
                foreground = profile.foreground, rejectBadFrames = profile.rejectBadFrames,
                hotPixelRepair = profile.darkPolicy != DarkPolicy.NONE || darks.isNotEmpty() || libraryDark != null,
                shadingStrength = profile.lensShadingStrength, keepBestFraction = profile.keepBestFraction,
                keepWorkFiles = keepWork,
            )
            val pipe = StackPipeline(workDir, config, progress)
            val res = pipe.run(frames, darks, shading, libraryDark)
            drizzleInputs = pipe.drizzleInputs
            pipe.builtMasterDark?.let { md ->
                if (profile.darkPolicy == DarkPolicy.LIBRARY || profile.darkPolicy == DarkPolicy.CAPTURE_AT_END) {
                    runCatching { darkLib.store(lensKey, expNs, iso, meta0.batteryTempC, meta0.width, meta0.height, darks.size, md) }
                }
            }
            master = res.master; skyCells = res.skyCells; cw = res.cellsW; ch = res.cellsH
            used = res.usedFrames; totalExp = res.totalExposureSec
            log.addAll(res.log)
            if (keepWork) {
                // Meteor composite, streaks mapped into reference coordinates.
                val hits = meteorHits.mapNotNull { (idx, streaks) ->
                    val f = frames.firstOrNull { it.index == idx } ?: return@mapNotNull null
                    val inv = (f.transform as? Affine)?.inverse()
                    val mapped = streaks.map { s ->
                        if (inv == null) s else {
                            fun mx(x: Double, y: Double) = (inv.mapX(x * 2 + 0.5, y * 2 + 0.5) - 0.5) / 2
                            fun my(x: Double, y: Double) = (inv.mapY(x * 2 + 0.5, y * 2 + 0.5) - 0.5) / 2
                            s.copy(x0 = mx(s.x0, s.y0), y0 = my(s.x0, s.y0), x1 = mx(s.x1, s.y1), y1 = my(s.x1, s.y1))
                        }
                    }
                    (f.alignedFile ?: return@mapNotNull null) to mapped
                }
                TrailStacker.compositeStreaks(master, hits)
                log.add("Composited ${hits.size} meteor frames")
                workDir.deleteRecursively()
            }
        }
        withContext(Dispatchers.IO) {
            FloatFile.write(File(dir, "master_cfa.f32"), master.data)
            skyCells?.let { FloatFile.write(File(dir, "sky_cells.f32"), it) }
        }

        // 7. Develop + 8. export (in their own scope so the full-size buffers can be freed before drizzle).
        val dp = developParams(profile)
        val name = "StarFollower_${dir.name}"
        val exif = MediaExport.ExifInfo(
            exposureSec = totalExp, iso = iso, focalMm = lens.focalMm, fNumber = lens.fNumber,
            description = "${profile.name}: $used × %.1f s, ISO %d, %s".format(expNs / 1e9, iso, lens.displayName),
            lat = if (settings.addLocationToExif) location?.first else null, lon = if (settings.addLocationToExif) location?.second else null,
        )
        val (uri, bmp, globals) = developAndExport(dir, master, meta0, skyCells, cw, ch, dp, log, progress, rotation, name, exif, totalExp, iso)

        // 9. Optional higher-resolution version (Bayer drizzle), while the RAW frames still exist.
        var drizzleNote: String? = null
        if (settings.drizzleScale > 1f && drizzleInputs.size >= 2 && globals != null) {
            drizzleNote = runCatching {
                drizzle(dir, drizzleInputs, master, shading, skyCells, cw, ch, globals, dp, progress, rotation, name, exif)
            }.getOrElse { t -> Log.e(TAG, "drizzle", t); msg("High-resolution version failed: ${if (t is OutOfMemoryError) "out of memory" else t.message}"); null }
            drizzleNote?.let { log.add(it) }
        }
        withContext(Dispatchers.IO) { if (!profile.keepRawsForReprocess) File(dir, "frames").deleteRecursively() }

        writeSessionJson(dir, frames, meta0, mapOf(
            "usedFrames" to used, "totalExposureSec" to totalExp, "cellsW" to cw, "cellsH" to ch,
            "uri" to (uri?.toString() ?: ""), "rotation" to rotation,
        ), log + _ui.value.messages)
        if (settings.vibrateOnDone) vibrate()
        update { it.copy(phase = Phase.Done(dir, uri), result = bmp, drizzleNote = drizzleNote) }
    }

    private suspend fun developAndExport(
        dir: File, master: CfaImage, meta0: FrameMeta, skyCells: FloatArray?, cw: Int, ch: Int, dp: DevelopParams,
        log: MutableList<String>, progress: (String, Float) -> Unit, rotation: Int, name: String, exif: MediaExport.ExifInfo,
        totalExp: Double, iso: Int,
    ): Triple<Uri?, Bitmap, app.starfollower.processing.DevelopGlobals?> {
        val enhancer = if (profile.useMl) ModelRegistry.list(context).firstOrNull { it.kind == "denoise" }?.let { NeuralEnhancer.create(context, it) } else null
        enhancer?.let { log.add("Neural enhancer: ${it.spec.name} on ${it.accelerator}") }
        val dev = Develop.run(master, lens.colorCalibration, meta0.neutral, skyCells, cw, ch, dp, enhancer, progress = progress,
            onLinear = if (!profile.saveTiff) null else { lin ->
                // Written immediately in 16 bits, normalised, without keeping a copy in memory.
                val top = max(1e-6f, Stats.percentile(lin.luminance(), 0.9999))
                runCatching {
                    MediaExport.saveFile(context, "${name}_linear.tif", "image/tiff") { os -> TiffWriter.writeRgb16(os, lin, scale = 1f / top) }
                }
            })
        enhancer?.close()
        log.addAll(dev.log)
        progress("Saving", 0.95f)
        val argb = Stretch.toArgb(dev.display)
        val (px, bw, bh) = rotateArgb(argb, dev.display.width, dev.display.height, rotation)
        val bmp = Bitmap.createBitmap(px, bw, bh, Bitmap.Config.ARGB_8888)
        val uri = withContext(Dispatchers.IO) {
            val u = MediaExport.saveJpeg(context, bmp, name, exif, alsoCopyTo = File(dir, "result.jpg"))
            if (profile.saveStackedDng) {
                MediaExport.saveFile(context, "$name.dng", "image/x-adobe-dng") { os ->
                    TiffWriter.writeDng(os, master, lens.colorCalibration, meta0.neutral, android.os.Build.MANUFACTURER, android.os.Build.MODEL,
                        totalExp, iso, dngOrientation(rotation))
                }
            }
            u
        }
        return Triple(uri, bmp, dev.globals)
    }

    /**
     * Bayer-drizzles the aligned frames onto a finer grid and develops it band by band with the
     * normal development's measurements. Saves "<name>_drizzle.jpg". Returns a log line.
     */
    private suspend fun drizzle(
        dir: File, inputs: List<app.starfollower.processing.DrizzleInput>, master: CfaImage, shading: ShadingMap?,
        skyCells: FloatArray?, cw: Int, ch: Int, globals: app.starfollower.processing.DevelopGlobals, dp: DevelopParams,
        progress: (String, Float) -> Unit, rotation: Int, name: String, exif: MediaExport.ExifInfo,
    ): String? {
        val w = master.width; val h = master.height
        val scale = app.starfollower.processing.Drizzle.fitScale(w, h, settings.drizzleScale, 64_000_000L)
        if (scale < 1.1f) return null
        val ow = (w * scale).toInt(); val oh = (h * scale).toInt()
        val needBytes = ow.toLong() * oh * 6 + 300L * 1024 * 1024
        if (store.freeBytes() < needBytes) { msg("Not enough free storage for the high-resolution version"); return null }
        val used = app.starfollower.processing.Drizzle.select(inputs, 80)
        val pixfrac = app.starfollower.processing.Drizzle.pixfracFor(used.size)
        val work = File(dir, "drizzle")
        val dz = app.starfollower.processing.Drizzle(scale, pixfrac).run(used, master,
            if (shading != null && profile.lensShadingStrength > 0f) shading else null, profile.lensShadingStrength,
            skyCells, cw, ch, work) { progress("Drizzling ×%.1f".format(scale), it) }
        try {
            val rotated = rotation == 90 || rotation == 270
            val out = Bitmap.createBitmap(if (rotated) oh else ow, if (rotated) ow else oh, Bitmap.Config.ARGB_8888)
            // Measurements were made on the normal development (half size if halfResolution).
            val modelScale = if (dp.halfResolution) scale * 2f else scale
            app.starfollower.processing.DrizzleDevelop.run(dz, globals, dp, skyCells, cw, ch, modelScale = modelScale,
                progress = { progress("Developing high resolution", it) }) { y0, rows, argb ->
                val (px, rw, rh) = rotateArgb(argb, ow, rows, rotation)
                val (x, y) = when (rotation) { 90 -> (oh - y0 - rows) to 0; 270 -> y0 to 0; 180 -> 0 to (oh - y0 - rows); else -> 0 to y0 }
                out.setPixels(px, 0, rw, x, y, rw, rh)
            }
            progress("Saving high resolution", 0.98f)
            withContext(Dispatchers.IO) { MediaExport.saveJpeg(context, out, "${name}_drizzle", exif, quality = 94) }
            out.recycle()
        } finally {
            dz.delete(); work.deleteRecursively()
        }
        return "High resolution: ${ow}×${oh} (drizzle ×%.1f, pixfrac %.2f, ${used.size} frames)".format(scale, pixfrac)
    }

    private fun formatExp(ns: Long) = if (ns >= 1_000_000_000L) "%.1f s".format(ns / 1e9) else "1/%d s".format((1e9 / ns).toInt())

    private val motionIndices = HashSet<Int>()
    private fun markMotion(frames: List<FrameRecord>, index: Int) {
        synchronized(frames) { frames.firstOrNull { it.index == index }?.motionFlag = true }
        motionIndices.add(index)
    }

    /** Clockwise rotation to apply to sensor-oriented images so they come out upright. */
    private fun jpegRotation(): Int {
        val roll = sensors.pointing.value?.rollDeg ?: 0.0
        val device = ((Math.round(roll / 90.0).toInt() * 90) % 360 + 360) % 360
        return ((lens.sensorOrientation - device) % 360 + 360) % 360
    }

    private fun dngOrientation(rot: Int) = when (rot) { 90 -> 6; 180 -> 3; 270 -> 8; else -> 1 }

    private fun vibrate() = runCatching {
        val v = context.getSystemService(android.os.Vibrator::class.java)
        v?.vibrate(android.os.VibrationEffect.createWaveform(longArrayOf(0, 120, 80, 120), -1))
    }

    private fun writeSessionJson(dir: File, frames: List<FrameRecord>, meta0: FrameMeta, extra: Map<String, Any>?, log: List<String>) {
        val o = JSONObject()
        o.put("title", "${profile.name} · ${lens.displayName}")
        o.put("created", System.currentTimeMillis())
        o.put("profile", profile.toJson())
        o.put("lensName", lens.displayName); o.put("lensTarget", lens.target.toString())
        o.put("width", meta0.width); o.put("height", meta0.height); o.put("cfa", meta0.cfa.name)
        o.put("color", SessionInfo.colorToJson(lens.colorCalibration))
        meta0.neutral?.let { o.put("neutral", JSONArray(it.map { v -> v.toDouble() })) }
        o.put("focalMm", lens.focalMm); o.put("fNumber", lens.fNumber); o.put("sensorOrientation", lens.sensorOrientation)
        val arr = JSONArray()
        for (f in frames) arr.put(JSONObject().apply {
            put("index", f.index); put("raw", f.rawFile.name); put("meta", SessionInfo.metaToJson(f.meta))
            put("stars", f.stars.size); if (!f.fwhm.isNaN()) put("fwhm", f.fwhm)
            put("rejected", f.rejected); f.rejectReason?.let { put("reason", it) }
            f.transform?.let { put("transform", it.encode()) }
        })
        o.put("frames", arr)
        extra?.forEach { (k, v) -> o.put(k, v) }
        o.put("log", JSONArray(log))
        File(dir, "session.json").writeText(o.toString(1))
    }

    companion object {
        private const val TAG = "SessionRunner"

        fun developParams(p: CaptureProfile) = DevelopParams(
            halfResolution = p.halfResolution, whiteBalance = p.whiteBalance, kelvin = p.kelvin,
            gradientRemoval = p.gradientRemoval, gradientDegree = p.gradientDegree,
            denoise = Denoise.Params(luminanceStrength = p.denoiseLuma, chromaStrength = p.denoiseChroma),
            useMlEnhancer = p.useMl,
            stretch = Stretch.Params(mode = p.stretchMode, targetBackground = p.targetBackground, saturation = p.saturation,
                foregroundBoostStops = p.foregroundBoostStops),
            starReduction = p.starReduction, sharpen = p.sharpen, photographicTone = p.photographicTone,
        )
    }
}
