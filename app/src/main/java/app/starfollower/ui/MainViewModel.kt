package app.starfollower.ui

import android.annotation.SuppressLint
import android.app.Application
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.location.LocationManager
import android.util.Log
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import app.starfollower.astro.AltAz
import app.starfollower.astro.Ephemeris
import app.starfollower.camera.AstroCamera
import app.starfollower.camera.FocusSetting
import app.starfollower.camera.PreviewSettings
import app.starfollower.capture.AppSettings
import app.starfollower.capture.CaptureProfile
import app.starfollower.capture.ExposurePlan
import app.starfollower.capture.ExposurePlanner
import app.starfollower.capture.MediaExport
import app.starfollower.capture.ProfileStore
import app.starfollower.capture.SessionInfo
import app.starfollower.capture.SessionRunner
import app.starfollower.capture.SessionStore
import app.starfollower.capture.SessionUi
import app.starfollower.device.CameraInventory
import app.starfollower.device.CameraLens
import app.starfollower.device.DeviceRegistry
import app.starfollower.ml.ModelRegistry
import app.starfollower.ml.NeuralEnhancer
import app.starfollower.processing.CfaImage
import app.starfollower.processing.Develop
import app.starfollower.processing.DevelopParams
import app.starfollower.processing.FloatFile
import app.starfollower.processing.StarDetector
import app.starfollower.processing.Stretch
import app.starfollower.processing.TiffWriter
import app.starfollower.processing.rotateArgb
import app.starfollower.sensors.DeviceSensors
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

sealed interface Screen {
    data object Camera : Screen
    data object Sessions : Screen
    data class SessionDetail(val dir: File) : Screen
    data object Planner : Screen
    data object SensorLab : Screen
    data object Settings : Screen
    data class ProfileEditor(val profile: CaptureProfile) : Screen
    data object Guide : Screen
}

data class FocusInfo(val hfr: Double, val stars: Int, val history: List<Double>, val autofocusRunning: Boolean, val status: String = "")

class MainViewModel(app: Application) : AndroidViewModel(app) {
    val settings = AppSettings(app)
    private val profileStore = ProfileStore(app)
    val sessionStore = SessionStore(app)
    val profile = DeviceRegistry.current()
    val camera = AstroCamera(app, profile?.quirks ?: DeviceRegistry.GENERIC_QUIRKS)
    val sensors = DeviceSensors(app)

    val screen = MutableStateFlow<Screen>(Screen.Camera)
    /** One entry per lens role (what the camera screen offers). */
    val lenses = MutableStateFlow<List<CameraLens>>(emptyList())
    /** Every camera path found, including duplicates and hidden IDs (Sensor lab). */
    val allLenses = MutableStateFlow<List<CameraLens>>(emptyList())
    val lens = MutableStateFlow<CameraLens?>(null)
    val profiles = MutableStateFlow(profileStore.load())
    val currentProfile = MutableStateFlow(profiles.value.firstOrNull { it.id == settings.profileId } ?: profiles.value.first())
    val redMode = MutableStateFlow(settings.redMode)
    val fullscreen = MutableStateFlow(settings.fullscreen)
    val focus = MutableStateFlow<FocusSetting>(if (settings.focusDiopters > 0f) FocusSetting.Diopters(settings.focusDiopters) else FocusSetting.Infinity)
    val focusInfo = MutableStateFlow(FocusInfo(Double.NaN, 0, emptyList(), false))
    val previewBoost = MutableStateFlow(settings.previewBoost)
    val location = MutableStateFlow<Pair<Double, Double>?>(null)
    val plan = MutableStateFlow<ExposurePlan?>(null)
    val toast = MutableStateFlow<String?>(null)
    val hasPermission = MutableStateFlow(false)

    private val runner = MutableStateFlow<SessionRunner?>(null)
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    val session: StateFlow<SessionUi?> = runner.flatMapLatest { it?.ui ?: flowOf(null) }
        .stateIn(viewModelScope, SharingStarted.Eagerly, null)

    private var focusJob: Job? = null
    private var cameraStarted = false

    fun onPermissions(granted: Boolean) {
        hasPermission.value = granted
        if (granted && !cameraStarted) startCamera()
        refreshLocation()
    }

    private fun startCamera() {
        cameraStarted = true
        sensors.start()
        viewModelScope.launch(Dispatchers.Default) {
            val all = runCatching { CameraInventory.scan(getApplication()) }.getOrDefault(emptyList())
            allLenses.value = all
            val list = CameraInventory.primary(all)
            lenses.value = list
            val wanted = currentProfile.value.lens
            val saved = settings.lensTarget
            val pick = list.firstOrNull { it.target.toString() == saved && it.role == wanted }
                ?: list.firstOrNull { it.role == wanted && it.rawCapable }
                ?: CameraInventory.pickDefault(list)
            pick?.let { openLens(it) }
        }
        if (!collecting) {
            collecting = true
            viewModelScope.launch(Dispatchers.Default) {
                camera.preview.collect { f ->
                    if (f == null) return@collect
                    previewAutoExposure(f.meanLevel, f.exposureNs, f.iso)
                    if (!focusInfo.value.autofocusRunning) measureFocus(f.focusCrop, f.focusCropSize)
                }
            }
        }
    }
    private var collecting = false

    fun openLens(l: CameraLens) {
        viewModelScope.launch(Dispatchers.Default) {
            runCatching {
                camera.open(l)
                lens.value = l
                settings.lensTarget = l.target.toString()
                restartPreview()
                updatePlan()
            }.onFailure { Log.e("VM", "open", it); toast.value = "Cannot open ${l.displayName}: ${it.message}" }
        }
    }

    // ---- Viewfinder auto exposure ------------------------------------------------------------
    // Sensor exposure/ISO track the scene so the preview never clips to white; software gain is
    // only added once the sensor is at its preview limits (dark sky), and the user's brightness
    // offset (previewBoost, in EV) shifts the target.
    @Volatile private var pvExp = 50_000_000L
    @Volatile private var pvIso = 400
    @Volatile private var pvGain = 1f
    @Volatile private var lastAeMs = 0L

    fun restartPreview() {
        val l = lens.value ?: return
        camera.startPreview(PreviewSettings(
            exposureNs = pvExp, iso = pvIso, focus = focus.value,
            boostStops = (Math.log(pvGain.toDouble()) / Math.log(2.0)).toFloat(), temporalFrames = 4, ois = false,
        ))
        @Suppress("UNUSED_VARIABLE") val unused = l
    }

    private fun previewAutoExposure(mean: Float, frameExpNs: Long, frameIso: Int) {
        val l = lens.value ?: return
        if (session.value?.phase.let { it != null && it !is app.starfollower.capture.Phase.Done && it !is app.starfollower.capture.Phase.Failed && it !is app.starfollower.capture.Phase.Idle }) return
        if (focusInfo.value.autofocusRunning) return
        val now = System.currentTimeMillis()
        if (now - lastAeMs < 400 || frameExpNs <= 0 || frameIso <= 0 || mean.isNaN()) return
        lastAeMs = now
        val target = (0.16 * Math.pow(2.0, previewBoost.value.toDouble())).coerceIn(0.03, 0.6)
        // Damped correction from what the sensor really used for the measured frame.
        val shown = (mean * pvGain).coerceAtLeast(1e-4f)  // what the user sees (pre-gain mean × gain)
        val ratio = Math.pow(target / shown, 0.7).coerceIn(1 / 16.0, 16.0)
        val wanted = frameExpNs.toDouble() * frameIso * pvGain * ratio
        val minExp = (l.exposureRangeNs?.lower ?: 100_000L).toDouble()
        val fluidExp = 66_000_000.0
        val maxExp = minOf(profile?.quirks?.previewMaxExposureNs ?: 250_000_000L, l.maxExposureNs).toDouble()
        val isoMin = (l.isoRange?.lower ?: 50).toDouble(); val isoMax = (l.isoRange?.upper ?: 3200).toDouble()
        // 1) exposure up to 1/15 s at base ISO, 2) ISO up to max, 3) exposure up to the preview
        // limit, 4) software gain (up to 32×) for the rest.
        var exp = (wanted / isoMin).coerceIn(minExp, fluidExp)
        var iso = (wanted / exp).coerceIn(isoMin, isoMax)
        if (iso >= isoMax) exp = (wanted / isoMax).coerceIn(minExp, maxExp)
        iso = (wanted / exp).coerceIn(isoMin, isoMax)
        val gain = (wanted / (exp * iso)).coerceIn(1.0, 32.0).toFloat()
        val changed = kotlin.math.abs(exp / pvExp - 1) > 0.2 || kotlin.math.abs(iso / pvIso - 1) > 0.2
        pvGain = gain
        camera.setPreviewGain(gain)
        if (changed) { pvExp = exp.toLong(); pvIso = iso.toInt(); restartPreview() }
    }

    fun selectProfile(p: CaptureProfile) {
        currentProfile.value = p
        settings.profileId = p.id
        val l = lens.value
        if (l == null || l.role != p.lens) lenses.value.firstOrNull { it.role == p.lens && it.rawCapable }?.let { openLens(it) }
        updatePlan()
    }

    fun saveProfile(p: CaptureProfile) {
        profiles.value = profileStore.upsert(p)
        selectProfile(profiles.value.first { it.id == p.id })
    }

    fun deleteProfile(p: CaptureProfile) {
        profiles.value = profileStore.delete(p.id)
        if (currentProfile.value.id == p.id) selectProfile(profiles.value.first())
    }

    fun updatePlan() {
        val l = lens.value ?: return
        plan.value = ExposurePlanner.plan(currentProfile.value, l, currentDeclination())
    }

    /** Declination the camera points at (for the NPF rule), if location and pointing are known. */
    fun currentDeclination(): Double {
        val loc = location.value ?: return 0.0
        val p = sensors.pointing.value ?: return 0.0
        return Ephemeris.raDec(AltAz(p.altitudeDeg, p.azimuthDeg), System.currentTimeMillis(), loc.first, loc.second).decDeg
    }

    fun setBoost(v: Float) { previewBoost.value = v; settings.previewBoost = v; restartPreview() }

    fun setFullscreen(on: Boolean) { fullscreen.value = on; settings.fullscreen = on }
    fun toggleRed() { redMode.value = !redMode.value; settings.redMode = redMode.value }

    fun setFocus(f: FocusSetting) {
        focus.value = f
        settings.focusDiopters = (f as? FocusSetting.Diopters)?.value ?: 0f
        restartPreview()
    }

    // ---- Focus assist --------------------------------------------------------------------------

    private fun measureFocus(crop: FloatArray, size: Int): Pair<Double, Int> {
        val stars = StarDetector.detect(crop, size, size, StarDetector.Params(sigmaThreshold = 6f, maxStars = 20, window = 5, border = 8, maxFwhm = 40.0))
        if (stars.isEmpty()) {
            focusInfo.value = focusInfo.value.copy(hfr = Double.NaN, stars = 0)
            return Pair(Double.NaN, 0)
        }
        val bg = app.starfollower.processing.Stats.medianSigma(crop).first
        val hfrs = stars.take(8).map { StarDetector.halfFluxRadius(crop, size, size, it, bg) }.filter { !it.isNaN() }.sorted()
        val hfr = if (hfrs.isEmpty()) Double.NaN else hfrs[hfrs.size / 2]
        val fi = focusInfo.value
        focusInfo.value = fi.copy(hfr = hfr, stars = stars.size, history = (fi.history + hfr).takeLast(60))
        return Pair(hfr, stars.size)
    }

    /**
     * Star autofocus: sweeps the focus distance around infinity measuring the half-flux radius
     * of stars in the centre, then refines around the minimum. Works because phone "infinity"
     * (0 diopters) is often not exactly at infinity, especially when the lens is cold.
     */
    fun runStarAutofocus() {
        val l = lens.value ?: return
        if (focusJob?.isActive == true) return
        focusJob = viewModelScope.launch(Dispatchers.Default) {
            focusInfo.value = focusInfo.value.copy(autofocusRunning = true, status = "Sweeping…")
            suspend fun measureAt(d: Float): Double {
                focus.value = FocusSetting.Diopters(d); restartPreview()
                delay(900)
                val vals = ArrayList<Double>()
                repeat(3) {
                    delay(250)
                    camera.preview.value?.let { f -> measureFocus(f.focusCrop, f.focusCropSize).first.takeIf { !it.isNaN() }?.let { vals.add(it) } }
                }
                return if (vals.isEmpty()) Double.MAX_VALUE else vals.sorted()[vals.size / 2]
            }
            val maxD = minOf(1.2f, maxOf(0.2f, l.minFocusDiopters))
            val coarse = (0..10).map { it * maxD / 10f }
            val scores = coarse.map { d -> d to measureAt(d) }
            var best = scores.minBy { it.second }
            if (best.second == Double.MAX_VALUE) {
                focusInfo.value = focusInfo.value.copy(autofocusRunning = false, status = "No stars found — aim at a bright star")
                setFocus(FocusSetting.Infinity); return@launch
            }
            val step = maxD / 10f
            val fine = (-3..3).map { (best.first + it * step / 3f).coerceIn(0f, maxD) }.distinct()
            val fineScores = fine.map { d -> d to measureAt(d) }
            best = (fineScores + best).minBy { it.second }
            setFocus(FocusSetting.Diopters(best.first))
            focusInfo.value = focusInfo.value.copy(autofocusRunning = false, status = "Focused at %.3f D (HFR %.2f px)".format(best.first, best.second))
        }
    }

    // ---- Sessions --------------------------------------------------------------------------------

    fun startSession() {
        val l = lens.value ?: run { toast.value = "No camera"; return }
        if (!l.rawCapable) { toast.value = "${l.displayName} has no RAW support; choose another lens"; return }
        if (runner.value?.ui?.value?.phase.let { it != null && it !is app.starfollower.capture.Phase.Done && it !is app.starfollower.capture.Phase.Failed && it !is app.starfollower.capture.Phase.Idle }) return
        val r = SessionRunner(getApplication(), camera, l, currentProfile.value, sensors, settings, viewModelScope,
            currentDeclination(), focus.value, location.value)
        runner.value = r
        r.start()
    }

    fun stopSession() = runner.value?.stopCapturing()
    fun cancelSession() { runner.value?.cancel(); runner.value = null; restartPreview() }
    fun answerDarks(capture: Boolean) = runner.value?.answerDarks(capture)
    fun dismissSession() { runner.value = null; restartPreview() }

    fun sessions(): List<SessionInfo> = sessionStore.list()

    fun deleteSession(s: SessionInfo) { sessionStore.delete(s.dir) }

    /** Re-develops a session's stacked master with new parameters. Returns an upright bitmap. */
    suspend fun reprocess(s: SessionInfo, p: DevelopParams, full: Boolean): Bitmap? = withContext(Dispatchers.Default) {
        runCatching {
            val data = FloatFile.read(File(s.dir, "master_cfa.f32"))
            val master = CfaImage(s.width, s.height, s.cfa, data)
            val enhancer = if (p.useMlEnhancer && full) ModelRegistry.list(getApplication()).firstOrNull { it.kind == "denoise" }
                ?.let { NeuralEnhancer.create(getApplication(), it) } else null
            val dev = Develop.run(master, s.colorCalibration, s.asShotNeutral, s.skyCells(), s.cellsW, s.cellsH,
                p.copy(halfResolution = !full || p.halfResolution), enhancer)
            enhancer?.close()
            val argb = Stretch.toArgb(dev.display)
            val (px, w, h) = rotateArgb(argb, dev.display.width, dev.display.height, s.json.optInt("rotation", 90))
            Bitmap.createBitmap(px, w, h, Bitmap.Config.ARGB_8888)
        }.onFailure { Log.e("VM", "reprocess", it); toast.value = "Re-processing failed: ${it.message}" }.getOrNull()
    }

    fun exportBitmap(s: SessionInfo, bmp: Bitmap) {
        viewModelScope.launch(Dispatchers.IO) {
            val uri = MediaExport.saveJpeg(getApplication(), bmp, "StarFollower_${s.dir.name}_edit_${System.currentTimeMillis() / 1000}", null)
            toast.value = if (uri != null) "Saved to Pictures/StarFollower" else "Save failed"
        }
    }

    fun exportDng(s: SessionInfo) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val data = FloatFile.read(File(s.dir, "master_cfa.f32"))
                MediaExport.saveFile(getApplication(), "StarFollower_${s.dir.name}.dng", "image/x-adobe-dng") { os ->
                    TiffWriter.writeDng(os, CfaImage(s.width, s.height, s.cfa, data), s.colorCalibration, s.asShotNeutral,
                        android.os.Build.MANUFACTURER, android.os.Build.MODEL, s.totalExposureSec, s.profile.iso)
                }
            }.onSuccess { toast.value = "Stacked DNG saved" }.onFailure { toast.value = "DNG export failed: ${it.message}" }
        }
    }

    // ---- Location --------------------------------------------------------------------------------

    @SuppressLint("MissingPermission")
    fun refreshLocation() {
        val ctx = getApplication<Application>()
        val ok = ContextCompat.checkSelfPermission(ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (ok) {
            val lm = ctx.getSystemService(LocationManager::class.java)
            val loc = lm.getProviders(true).mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
            if (loc != null) { location.value = loc.latitude to loc.longitude; return }
        }
        val lat = settings.manualLat; val lon = settings.manualLon
        if (!lat.isNaN() && !lon.isNaN()) location.value = lat.toDouble() to lon.toDouble()
    }

    fun setManualLocation(lat: Double, lon: Double) {
        settings.manualLat = lat.toFloat(); settings.manualLon = lon.toFloat()
        location.value = lat to lon
    }

    override fun onCleared() {
        sensors.stop()
        camera.release()
    }

    fun onPause() {
        // Keep running if a session is active (the screen must stay on anyway).
        if (session.value == null) { camera.close(); cameraStarted = false; sensors.stop() }
    }

    fun onResume() {
        if (hasPermission.value && !cameraStarted) {
            cameraStarted = true
            sensors.start()
            lens.value?.let { openLens(it) } ?: startCamera()
        }
    }
}
