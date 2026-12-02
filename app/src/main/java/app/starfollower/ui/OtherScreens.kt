package app.starfollower.ui

import android.content.Intent
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.starfollower.BuildConfig
import app.starfollower.astro.NpfRule
import app.starfollower.astro.SkyPlanner
import app.starfollower.camera.describe
import app.starfollower.capture.CaptureProfile
import app.starfollower.capture.DarkLibrary
import app.starfollower.capture.DarkPolicy
import app.starfollower.capture.ExposurePolicy
import app.starfollower.capture.FocusPolicy
import app.starfollower.capture.ShootMode
import app.starfollower.device.DeviceRegistry
import app.starfollower.device.LensRole
import app.starfollower.ml.ModelRegistry
import app.starfollower.processing.ForegroundMode
import app.starfollower.processing.StackMethod
import app.starfollower.processing.StretchMode
import app.starfollower.processing.WhiteBalanceMode
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

// ---- Planner ---------------------------------------------------------------------------------

@Composable
fun PlannerScreen(vm: MainViewModel) {
    val loc by vm.location.collectAsState()
    val lenses by vm.lenses.collectAsState()
    var editLoc by remember { mutableStateOf(false) }
    ScreenScaffold("Sky planner", { vm.screen.value = Screen.Camera }, actions = { SmallButton("Location", { editLoc = true }) }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            if (loc == null) {
                Text("Location unknown. Grant location permission or set it manually.", color = MaterialTheme.colorScheme.onSurfaceVariant)
                Button(onClick = { editLoc = true }) { Text("Set location") }
            }
            loc?.let { (lat, lon) ->
                val plan = remember(lat, lon) { SkyPlanner.plan(System.currentTimeMillis(), lat, lon) }
                val t = SimpleDateFormat("HH:mm", Locale.getDefault())
                fun f(ms: Long?) = ms?.let { t.format(Date(it)) } ?: "—"
                Text("%.3f°, %.3f°".format(lat, lon), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                SectionTitle("Tonight")
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    Stat("sunset", f(plan.sunset)); Stat("astro dusk", f(plan.astroDusk)); Stat("astro dawn", f(plan.astroDawn)); Stat("sunrise", f(plan.sunrise))
                }
                Spacer(Modifier.height(8.dp))
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                    Stat("moon", "%.0f%% %s".format(plan.moonIllumination * 100, if (plan.moonWaxing) "waxing" else "waning"))
                    Stat("moonrise", f(plan.moonrise)); Stat("moonset", f(plan.moonset))
                    Stat("dark hours", "%.1f h".format(plan.darkHours))
                }
                SectionTitle("Milky Way core")
                if (plan.coreWindowStart != null) {
                    Text("Best window ${f(plan.coreWindowStart)} – ${f(plan.coreWindowEnd)}, highest %.0f° at %s".format(plan.coreMaxAlt, f(plan.coreMaxAltTime)),
                        color = MaterialTheme.colorScheme.onSurface)
                } else Text("Not well placed tonight (below 10° in darkness, or washed out by the Moon).", color = MaterialTheme.colorScheme.onSurfaceVariant)
                SectionTitle("Altitude over the night")
                AltitudeChart(plan)
                Text("— Sun   — Moon   — Galactic core", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                SectionTitle("Exposure limits per lens (NPF rule)")
                for (l in lenses.filter { it.role != LensRole.FRONT }) {
                    val e = NpfRule.maxExposureSec(l.fNumber, l.focalMm, l.rawPixelUm)
                    val e60 = NpfRule.maxExposureSec(l.fNumber, l.focalMm, l.rawPixelUm, 60.0)
                    Text("${l.displayName}: %.1f s at the equator, %.1f s at δ 60° · 500-rule %.0f s · Camera2 max %.1f s"
                        .format(e, e60, NpfRule.rule500(l.equivFocalMm), l.maxExposureNs / 1e9), fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                    Spacer(Modifier.height(4.dp))
                }
                Text("Tip: aiming near the celestial pole allows longer frames — stars move less there.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
    }
    if (editLoc) LocationDialog(vm) { editLoc = false }
}

@Composable
private fun LocationDialog(vm: MainViewModel, onDone: () -> Unit) {
    val cur = vm.location.value
    var lat by remember { mutableStateOf(cur?.first?.toString() ?: "") }
    var lon by remember { mutableStateOf(cur?.second?.toString() ?: "") }
    AlertDialog(onDismissRequest = onDone, title = { Text("Location") },
        text = {
            Column {
                OutlinedTextField(lat, { lat = it }, label = { Text("Latitude (°N)") })
                OutlinedTextField(lon, { lon = it }, label = { Text("Longitude (°E)") })
                TextButton(onClick = { vm.refreshLocation(); onDone() }) { Text("Use device location") }
            }
        },
        confirmButton = { Button(onClick = {
            val a = lat.toDoubleOrNull(); val b = lon.toDoubleOrNull()
            if (a != null && b != null) vm.setManualLocation(a, b)
            onDone()
        }) { Text("Save") } },
        dismissButton = { TextButton(onClick = onDone) { Text("Cancel") } })
}

@Composable
private fun AltitudeChart(plan: app.starfollower.astro.NightPlan) {
    val sun = Color(0xFFFFB74D); val moon = Color(0xFFE0E0E0); val core = Color(0xFF9DB4FF)
    val grid = MaterialTheme.colorScheme.outline
    Canvas(Modifier.fillMaxWidth().height(160.dp)) {
        val n = plan.samples.size
        if (n < 2) return@Canvas
        fun y(alt: Double) = (size.height * (1 - (alt + 30) / 120.0)).toFloat()
        drawLine(grid, Offset(0f, y(0.0)), Offset(size.width, y(0.0)), strokeWidth = 2f)
        drawLine(grid.copy(alpha = 0.4f), Offset(0f, y(-18.0)), Offset(size.width, y(-18.0)))
        // Shade astronomical night.
        plan.samples.forEachIndexed { i, s ->
            if (s.sunAlt < -18) {
                val x = i * size.width / (n - 1)
                drawLine(Color(0x2233558F), Offset(x, 0f), Offset(x, size.height), strokeWidth = size.width / n + 1)
            }
        }
        for ((sel, c) in listOf<Pair<(app.starfollower.astro.AltSample) -> Double, Color>>({ s: app.starfollower.astro.AltSample -> s.sunAlt } to sun, { s: app.starfollower.astro.AltSample -> s.moonAlt } to moon, { s: app.starfollower.astro.AltSample -> s.coreAlt } to core)) {
            val p = Path()
            plan.samples.forEachIndexed { i, s ->
                val x = i * size.width / (n - 1); val yy = y(sel(s).coerceIn(-30.0, 90.0))
                if (i == 0) p.moveTo(x, yy) else p.lineTo(x, yy)
            }
            drawPath(p, c, style = Stroke(3f))
        }
    }
}

// ---- Sensor lab ------------------------------------------------------------------------------

@Composable
fun SensorLabScreen(vm: MainViewModel) {
    val lenses by vm.allLenses.collectAsState()
    val ctx = LocalContext.current
    val clipboard = LocalClipboardManager.current
    var selected by remember { mutableStateOf(0) }
    ScreenScaffold("Sensor lab", { vm.screen.value = Screen.Settings }, actions = {
        SmallButton("Share JSON", {
            val json = sensorJson(vm).toString(2)
            clipboard.setText(AnnotatedString(json))
            ctx.startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply { type = "application/json"; putExtra(Intent.EXTRA_TEXT, json) }, "Share camera report"))
        })
    }) {
        Column(Modifier.fillMaxSize().padding(horizontal = 12.dp)) {
            val p = vm.profile
            Text("${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} (${android.os.Build.DEVICE}) · Android ${android.os.Build.VERSION.RELEASE}",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(if (p != null) "Profile: ${p.displayName} · ${p.soc}" else "No device profile — using Camera2 data only. Share this report to add your phone.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ChoiceRow(lenses.indices.toList(), selected, { i -> lenses[i].role.label + " " + lenses[i].target }) { selected = it }
            lenses.getOrNull(selected)?.let { l ->
                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    SectionTitle("Summary")
                    val s = l.spec
                    Text(buildString {
                        appendLine("Target ${l.target}${if (l.hidden) " (hidden ID)" else ""}")
                        appendLine("Sensor ${s?.sensor ?: "unknown"} ${s?.opticalFormat ?: ""}")
                        appendLine("Focal %.2f mm (%.0f mm eq) f/%.1f · FOV %.0f°×%.0f°".format(l.focalMm, l.equivFocalMm, l.fNumber, l.hFovDeg, l.vFovDeg))
                        appendLine("RAW ${l.rawSize} · pitch %.2f µm · CFA ${l.cfa} · white ${l.whiteLevel}".format(l.rawPixelUm))
                        appendLine("Exposure ${l.exposureRangeNs} ns · max frame ${l.maxFrameDurationNs} ns")
                        appendLine("ISO ${l.isoRange} · analog max ${l.maxAnalogIso}")
                        appendLine("HW level ${l.hardwareLevel} · RAW ${l.rawCapable} · manual ${l.manualSensor} · logical ${l.logicalMulti}")
                        appendLine("Focus min %.2f D · calib ${l.focusCalibration} · OIS modes ${l.oisModes.toList()}".format(l.minFocusDiopters))
                        appendLine("Shading map modes ${l.shadingMapModes.toList()}")
                        s?.notes?.let { appendLine(it) }
                    }, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurface)
                    SectionTitle("All characteristics")
                    SelectionContainer { Text(l.characteristics.describe(), fontSize = 10.sp, fontFamily = FontFamily.Monospace, color = MaterialTheme.colorScheme.onSurfaceVariant) }
                }
            }
        }
    }
}

private fun sensorJson(vm: MainViewModel): JSONObject = JSONObject().apply {
    put("manufacturer", android.os.Build.MANUFACTURER); put("model", android.os.Build.MODEL)
    put("device", android.os.Build.DEVICE); put("product", android.os.Build.PRODUCT); put("android", android.os.Build.VERSION.RELEASE)
    put("app", BuildConfig.VERSION_NAME)
    put("cameras", JSONArray().apply {
        for (l in vm.allLenses.value) put(JSONObject().apply {
            put("target", l.target.toString()); put("hidden", l.hidden); put("role", l.role.name)
            put("focalMm", l.focalMm); put("equivMm", l.equivFocalMm); put("fNumber", l.fNumber)
            put("rawSize", l.rawSize.toString()); put("pixelUm", l.rawPixelUm); put("cfa", l.cfa.name)
            put("exposureRange", l.exposureRangeNs.toString()); put("maxFrameDuration", l.maxFrameDurationNs ?: 0)
            put("isoRange", l.isoRange.toString()); put("maxAnalogIso", l.maxAnalogIso ?: 0)
            put("hwLevel", l.hardwareLevel); put("raw", l.rawCapable); put("manual", l.manualSensor)
            put("characteristics", l.characteristics.describe())
        })
    })
}

// ---- Settings --------------------------------------------------------------------------------

@Composable
fun SettingsScreen(vm: MainViewModel) {
    val ctx = LocalContext.current
    val red by vm.redMode.collectAsState()
    val full by vm.fullscreen.collectAsState()
    val drizzle by vm.drizzleScale.collectAsState()
    val skyMap by vm.skyMap.collectAsState()
    val nightVf by vm.nightViewfinder.collectAsState()
    var dim by remember { mutableStateOf(vm.settings.dimDuringCapture) }
    var overlay by remember { mutableStateOf(vm.settings.showOverlay) }
    var gps by remember { mutableStateOf(vm.settings.addLocationToExif) }
    var vibrate by remember { mutableStateOf(vm.settings.vibrateOnDone) }
    var cool by remember { mutableStateOf(vm.settings.cooldownBeforeStart) }
    var coolTarget by remember { mutableStateOf(vm.settings.cooldownTargetC) }
    var coolMax by remember { mutableStateOf(vm.settings.cooldownMaxMinutes.toFloat()) }
    var maxTemp by remember { mutableStateOf(vm.settings.maxCaptureTempC) }
    val darkCount = remember { DarkLibrary(ctx).list().size }
    val models = remember { ModelRegistry.list(ctx) }
    ScreenScaffold("Settings", { vm.screen.value = Screen.Camera }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            SectionTitle("Camera modes")
            Text("Reorder the modes in the camera's carousel, edit them, or import one shared as JSON.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = { vm.screen.value = Screen.ModeOrder }) { Text("Arrange modes") }
                OutlinedButton(onClick = { vm.screen.value = Screen.ProfileEditor(vm.currentProfile.value) }) { Text("Edit current") }
            }
            ImportProfileButton(vm)

            SectionTitle("Noise: dark library")
            Text("Dark frames record the sensor's own noise (hot pixels, amp glow, thermal signal) so it can be subtracted. " +
                "Build them once with the lens covered; every mode then uses the closest one automatically, scaled to its exposure, ISO and temperature.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Button(onClick = { vm.screen.value = Screen.DarkLibrary }) { Text("Dark library ($darkCount)") }

            SectionTitle("High resolution")
            Text("Drizzle combines the tiny shifts between frames to sample the sky more finely than one frame can. " +
                "An extra, sharper photo is saved after the normal one. Works best with 15+ frames; takes extra processing time.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            ChoiceRow(listOf(1f, 1.5f, 2f), drizzle, { if (it == 1f) "Off" else "×%.1f".format(it) }) {
                vm.drizzleScale.value = it; vm.settings.drizzleScale = it
            }

            SectionTitle("Temperature")
            LabeledSwitch("Cool down before shooting", cool, { cool = it; vm.settings.cooldownBeforeStart = it },
                "Waits (with the preview off) until the phone is cool: less thermal noise and fewer hot pixels")
            if (cool) {
                LabeledSlider("Start below", coolTarget, 25f..40f, { "%.0f°C".format(it) }, { coolTarget = it; vm.settings.cooldownTargetC = it })
                LabeledSlider("Wait at most", coolMax, 1f..30f, { "%.0f min".format(it) }, { coolMax = it; vm.settings.cooldownMaxMinutes = it.toInt() })
            }
            LabeledSlider("Pause capturing above", maxTemp, 0f..50f, { if (it < 30f) "only on Android thermal warnings" else "%.0f°C".format(it) },
                { maxTemp = if (it < 30f) 0f else it; vm.settings.maxCaptureTempC = maxTemp })
            Text("Battery temperature is used: Android does not expose the camera sensor's own temperature to apps.",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

            SectionTitle("Display")
            LabeledSwitch("Full screen", full, { vm.setFullscreen(it) }, "Hide status and navigation bars; swipe from an edge to show them")
            LabeledSwitch("Night-vision viewfinder", nightVf, { vm.setNightViewfinder(it) },
                "Off: a normal camera viewfinder (auto exposure, colours, autofocus); night vision turns on only in the focus panel. On: always boosted to show stars for framing")
            LabeledSwitch("Sky map in the viewfinder", skyMap, { vm.toggleSkyMap() }, "Stars, constellations, planets and the horizon. Drag sideways to fix compass error, double-tap to reset")
            LabeledSwitch("Sky targets (when the sky map is off)", overlay, { overlay = it; vm.settings.showOverlay = it }, "Milky Way core, Moon, pole")
            LabeledSwitch("Red night mode", red, { vm.toggleRed() }, "Keeps your eyes dark-adapted")
            LabeledSwitch("Dim screen while capturing", dim, { dim = it; vm.settings.dimDuringCapture = it })
            LabeledSwitch("Vibrate when done", vibrate, { vibrate = it; vm.settings.vibrateOnDone = it })
            Text("Captures keep running with the screen locked or the app in the background; a notification shows progress and has a Stop button.",
                fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)

            SectionTitle("Location")
            LabeledSwitch("Write GPS to EXIF", gps, { gps = it; vm.settings.addLocationToExif = it })

            SectionTitle("Neural models")
            Text("Place .tflite models (+ .json sidecar) in:\n${ModelRegistry.dir(ctx).absolutePath}", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (models.isEmpty()) Text("No models installed: the classical wavelet denoiser is used.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            models.forEach { Text("• ${it.name} (${it.kind}, tile ${it.tile}, ${it.domain})", fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface) }

            SectionTitle("Tools")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = { vm.screen.value = Screen.SensorLab }) { Text("Sensor lab") }
                OutlinedButton(onClick = { vm.screen.value = Screen.Guide }) { Text("Guide") }
            }
            SectionTitle("About")
            Text("StarFollower ${BuildConfig.VERSION_NAME} · device profile: ${vm.profile?.displayName ?: "generic"}\nSupported profiles: ${DeviceRegistry.all.joinToString { it.displayName }}\n" +
                "Star catalogue and constellation figures: d3-celestial © Olaf Frohn (BSD-3-Clause).",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

@Composable
private fun ImportProfileButton(vm: MainViewModel) {
    var open by remember { mutableStateOf(false) }
    var text by remember { mutableStateOf("") }
    OutlinedButton(onClick = { open = true }) { Text("Import JSON") }
    if (open) AlertDialog(onDismissRequest = { open = false }, title = { Text("Import profile") },
        text = { OutlinedTextField(text, { text = it }, label = { Text("Paste profile JSON") }, modifier = Modifier.height(200.dp)) },
        confirmButton = { Button(onClick = {
            runCatching { CaptureProfile.fromJson(JSONObject(text)) }.onSuccess { p ->
                vm.saveProfile(p.copy(id = if (p.builtIn) p.id + "_import" else p.id, builtIn = false)); vm.toast.value = "Imported ${p.name}"
            }.onFailure { vm.toast.value = "Invalid profile JSON" }
            open = false
        }) { Text("Import") } },
        dismissButton = { TextButton(onClick = { open = false }) { Text("Cancel") } })
}

// ---- Profile editor --------------------------------------------------------------------------

@Composable
fun ProfileEditorScreen(vm: MainViewModel, initial: CaptureProfile) {
    var p by remember { mutableStateOf(initial) }
    val clipboard = LocalClipboardManager.current
    ScreenScaffold(if (initial.builtIn) "Edit ${initial.name} (copy)" else "Edit ${initial.name}", { vm.screen.value = Screen.Camera }, actions = {
        SmallButton("Copy JSON", { clipboard.setText(AnnotatedString(p.toJson().toString(2))); vm.toast.value = "Profile JSON copied" })
    }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            OutlinedTextField(p.name, { p = p.copy(name = it) }, label = { Text("Name") }, modifier = Modifier.fillMaxWidth())
            SectionTitle("Mode & lens")
            ChoiceRow(ShootMode.entries, p.mode, { it.label }) { p = p.copy(mode = it) }
            ChoiceRow(listOf(LensRole.MAIN, LensRole.ULTRAWIDE, LensRole.TELEPHOTO, LensRole.MONO), p.lens, { it.label }) { p = p.copy(lens = it) }
            SectionTitle("Exposure")
            ChoiceRow(ExposurePolicy.entries, p.exposurePolicy, { it.label }) { p = p.copy(exposurePolicy = it) }
            if (p.exposurePolicy == ExposurePolicy.AUTO_NPF) LabeledSlider("NPF factor", p.npfFactor.toFloat(), 0.5f..3f, { "×%.2f".format(it) }, { p = p.copy(npfFactor = it.toDouble()) })
            else LabeledSlider("Exposure", kotlin.math.log10(p.exposureSec).toFloat(), -3.5f..2.1f, { formatDuration(Math.pow(10.0, it.toDouble())) }, { p = p.copy(exposureSec = Math.pow(10.0, it.toDouble())) })
            LabeledSlider("Max per-frame exposure", p.maxExposureSec.toFloat(), 1f..120f, { "%.0f s".format(it) }, { p = p.copy(maxExposureSec = it.toDouble()) })
            LabeledSlider("ISO (0 = auto)", p.iso.toFloat(), 0f..6400f, { if (it < 50) "Auto" else "%.0f".format(it) }, { p = p.copy(iso = if (it < 50) 0 else (it / 50).toInt() * 50) })
            LabeledSwitch("Auto-calibrate on a test frame", p.autoCalibrate, { p = p.copy(autoCalibrate = it) }, "Exposes the sky background to the right")
            LabeledSlider("Total exposure (0 = use frame count)", p.integrationMinutes.toFloat(), 0f..60f, { if (it < 0.5f) "off" else "%.1f min".format(it) }, { p = p.copy(integrationMinutes = if (it < 0.5f) 0.0 else it.toDouble()) })
            if (p.integrationMinutes <= 0) LabeledSlider("Frames (0 = until stopped)", p.frames.toFloat(), 0f..300f, { if (it < 1) "∞" else "%.0f".format(it) }, { p = p.copy(frames = it.toInt()) })
            LabeledSlider("Max session", p.maxTotalMinutes.toFloat(), 1f..480f, { "%.0f min".format(it) }, { p = p.copy(maxTotalMinutes = it.toDouble()) })
            LabeledSlider("Interval between frames", p.intervalSec.toFloat(), 0f..60f, { "%.0f s".format(it) }, { p = p.copy(intervalSec = it.toDouble()) })
            LabeledSlider("Start delay", p.startDelaySec.toFloat(), 0f..15f, { "%.0f s".format(it) }, { p = p.copy(startDelaySec = it.toInt()) })
            LabeledSwitch("Wait for tripod", p.waitForSteady, { p = p.copy(waitForSteady = it) }, "Also turns OIS off (it drifts during long exposures)")
            ChoiceRow(FocusPolicy.entries, p.focus, { it.label }) { p = p.copy(focus = it) }
            SectionTitle("Calibration")
            ChoiceRow(DarkPolicy.entries, p.darkPolicy, { it.label }) { p = p.copy(darkPolicy = it) }
            LabeledSlider("Dark frames", p.darkFrames.toFloat(), 0f..30f, { "%.0f".format(it) }, { p = p.copy(darkFrames = it.toInt()) })
            LabeledSlider("Lens shading (flat) strength", p.lensShadingStrength, 0f..1f, { "%.0f%%".format(it * 100) }, { p = p.copy(lensShadingStrength = it) })
            SectionTitle("Stacking")
            ChoiceRow(StackMethod.entries, p.stackMethod, { it.label }) { p = p.copy(stackMethod = it) }
            ChoiceRow(ForegroundMode.entries, p.foreground, { it.label }) { p = p.copy(foreground = it) }
            LabeledSlider("κ low", p.kappaLow, 1f..5f, { "%.1f".format(it) }, { p = p.copy(kappaLow = it) })
            LabeledSlider("κ high", p.kappaHigh, 1f..5f, { "%.1f".format(it) }, { p = p.copy(kappaHigh = it) })
            LabeledSlider("Keep best frames", p.keepBestFraction, 0.1f..1f, { "%.0f%%".format(it * 100) }, { p = p.copy(keepBestFraction = it) })
            LabeledSwitch("Reject bad frames", p.rejectBadFrames, { p = p.copy(rejectBadFrames = it) }, "Clouds, wind shake, car lights")
            if (p.mode == ShootMode.TRAILS) LabeledSlider("Comet fade", p.cometFade, 0.9f..1f, { if (it >= 0.999f) "off" else "%.3f".format(it) }, { p = p.copy(cometFade = it) })
            if (p.mode == ShootMode.METEOR) LabeledSlider("Meteor sensitivity", p.meteorSensitivity, 0.3f..3f, { "%.1f".format(it) }, { p = p.copy(meteorSensitivity = it) })
            SectionTitle("Development")
            ChoiceRow(StretchMode.entries, p.stretchMode, { it.label }) { p = p.copy(stretchMode = it) }
            ChoiceRow(WhiteBalanceMode.entries.filter { it != WhiteBalanceMode.CUSTOM }, p.whiteBalance, { it.label }) { p = p.copy(whiteBalance = it) }
            LabeledSwitch("Photographic tone", p.photographicTone, { p = p.copy(photographicTone = it) })
            LabeledSwitch("Gradient removal", p.gradientRemoval, { p = p.copy(gradientRemoval = it) })
            LabeledSlider("Gradient degree", p.gradientDegree.toFloat(), 1f..4f, { it.toInt().toString() }, { p = p.copy(gradientDegree = it.toInt()) }, steps = 2)
            LabeledSlider("Background level", p.targetBackground, 0.03f..0.35f, { "%.0f%%".format(it * 100) }, { p = p.copy(targetBackground = it) })
            LabeledSlider("Saturation", p.saturation, 0f..2.5f, { "%.2f".format(it) }, { p = p.copy(saturation = it) })
            LabeledSlider("Luminance denoise", p.denoiseLuma, 0f..2f, { "%.2f".format(it) }, { p = p.copy(denoiseLuma = it) })
            LabeledSlider("Colour denoise", p.denoiseChroma, 0f..3f, { "%.2f".format(it) }, { p = p.copy(denoiseChroma = it) })
            LabeledSwitch("Use neural enhancer", p.useMl, { p = p.copy(useMl = it) })
            LabeledSlider("Star reduction", p.starReduction, 0f..1f, { "%.0f%%".format(it * 100) }, { p = p.copy(starReduction = it) })
            LabeledSlider("Sharpen", p.sharpen, 0f..2f, { "%.2f".format(it) }, { p = p.copy(sharpen = it) })
            LabeledSlider("Foreground lift", p.foregroundBoostStops, 0f..3f, { "+%.1f EV".format(it) }, { p = p.copy(foregroundBoostStops = it) })
            LabeledSwitch("Half resolution (faster)", p.halfResolution, { p = p.copy(halfResolution = it) })
            SectionTitle("Outputs")
            LabeledSwitch("Stacked DNG", p.saveStackedDng, { p = p.copy(saveStackedDng = it) })
            LabeledSwitch("16-bit linear TIFF", p.saveTiff, { p = p.copy(saveTiff = it) }, "For Siril / PixInsight / Photoshop")
            LabeledSwitch("Per-frame DNGs", p.saveFrameDngs, { p = p.copy(saveFrameDngs = it) }, "~24 MB each")
            LabeledSwitch("Timelapse frames", p.saveTimelapseFrames, { p = p.copy(saveTimelapseFrames = it) })
            LabeledSwitch("Keep RAW frames", p.keepRawsForReprocess, { p = p.copy(keepRawsForReprocess = it) })
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    val id = if (initial.builtIn && p.name == initial.name) initial.id else if (initial.builtIn) "custom_${System.currentTimeMillis()}" else p.id
                    vm.saveProfile(p.copy(id = id, builtIn = false)); vm.screen.value = Screen.Camera
                }) { Text("Save") }
                OutlinedButton(onClick = {
                    vm.saveProfile(p.copy(id = "custom_${System.currentTimeMillis()}", name = p.name + " copy", builtIn = false)); vm.screen.value = Screen.Camera
                }) { Text("Save as new") }
                if (!initial.builtIn) OutlinedButton(onClick = { vm.deleteProfile(initial); vm.screen.value = Screen.Camera }) { Text("Delete") }
            }
            Text(p.description, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(vertical = 12.dp))
        }
    }
}

// ---- Guide -----------------------------------------------------------------------------------

@Composable
fun GuideScreen(vm: MainViewModel) {
    ScreenScaffold("Astrophotography guide", { vm.screen.value = Screen.Settings }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            for ((title, body) in GUIDE) {
                Text(title, fontWeight = FontWeight.SemiBold, color = MaterialTheme.colorScheme.primary, fontSize = 15.sp)
                Text(body, color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp, modifier = Modifier.padding(bottom = 14.dp))
            }
        }
    }
}

private val GUIDE = listOf(
    "1 · Get dark" to "Check the Planner: shoot between astronomical dusk and dawn, with the Moon down or thin. Every step darker on the Bortle scale is worth more than any processing.",
    "2 · Tripod" to "Put the phone on a tripod or a steady surface. StarFollower waits until it detects the phone is still, turns OIS off (it drifts during long exposures) and starts after a countdown so your touch does not shake the frame.",
    "3 · Focus" to "Phone 'infinity' is often not exactly infinity. Aim at a bright star or planet, open Focus and run Star autofocus — it sweeps the lens and keeps the position with the smallest stars (lowest HFR).",
    "4 · Pick a profile" to "Astro: quick 4-minute stack like Night Sight. Kepler Deep Stack: integrate as long as you like and watch faint stars appear live. Milky Way: ultra-wide with landscape. City Sky: light-polluted places. Star Trails, Moon, Meteor Watch, Night Landscape and Tracker cover the rest.",
    "5 · How long per frame?" to "The NPF rule gives the longest exposure before stars trail for your lens and pixel size (about 10–16 s on the main camera, longer on the ultra-wide). More frames beat longer frames: the noise drops with the square root of the number of frames.",
    "6 · Foreground" to "The sky rotates, the ground does not. StarFollower stacks the sky aligned on the stars and the ground unaligned, then merges them using where each one is stable — sharp stars and a sharp horizon in one picture.",
    "7 · Darks" to "Dark frames (lens covered, same settings) remove thermal glow and hot pixels. Kepler asks for them at the end and stores them in the dark library for reuse at similar temperatures.",
    "8 · Re-process" to "Every session keeps the stacked master. In the Gallery you can change white balance, light-pollution removal, stretch, saturation, denoise and star reduction, and export full resolution or a stacked 16-bit DNG for Lightroom, Siril or PixInsight.",
    "9 · Neural models" to "Optional: drop a LiteRT .tflite denoiser with a .json sidecar into the models folder (see Settings). It runs on the Snapdragon NPU/GPU. Without it, a noise-adaptive wavelet denoiser is used.",
    "10 · Add another phone" to "Open Sensor lab and share the JSON report — it contains everything needed to add a device profile. Unknown phones already work from their Camera2 data.",
)
