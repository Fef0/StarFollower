package app.starfollower.ui

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.starfollower.astro.Ephemeris
import app.starfollower.astro.RaDec
import app.starfollower.camera.FocusSetting
import app.starfollower.capture.Phase
import app.starfollower.capture.SessionUi
import app.starfollower.device.LensRole
import app.starfollower.sensors.Pointing
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

@Composable
fun CameraScreen(vm: MainViewModel) {
    val preview by vm.camera.preview.collectAsState()
    val lens by vm.lens.collectAsState()
    val lenses by vm.lenses.collectAsState()
    val profiles by vm.profiles.collectAsState()
    val profile by vm.currentProfile.collectAsState()
    val plan by vm.plan.collectAsState()
    val session by vm.session.collectAsState()
    val stability by vm.sensors.stability.collectAsState()
    val pointing by vm.sensors.pointing.collectAsState()
    val location by vm.location.collectAsState()
    val focusInfo by vm.focusInfo.collectAsState()
    val focus by vm.focus.collectAsState()
    val boost by vm.previewBoost.collectAsState()
    val red = LocalRedMode.current
    var showFocus by remember { mutableStateOf(false) }
    var dimmed by remember { mutableStateOf(false) }
    var showGrid by remember { mutableStateOf(vm.settings.gridOverlay) }

    val phase = session?.phase
    val active = phase != null && phase !is Phase.Done && phase !is Phase.Failed && phase !is Phase.Idle
    // Auto-dim the screen while capturing (saves battery, keeps the screen from lighting the scene).
    LaunchedEffect(phase is Phase.Capturing) {
        if (phase is Phase.Capturing && vm.settings.dimDuringCapture) { delay(8000); dimmed = true } else dimmed = false
    }
    LaunchedEffect(pointing?.altitudeDeg?.let { (it / 5).toInt() }, location) { vm.updatePlan() }

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Column(Modifier.fillMaxSize()) {
            // ---- Top bar -------------------------------------------------------------------
            Row(Modifier.fillMaxWidth().statusBarsPadding().displayCutoutPadding().padding(horizontal = 8.dp, vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
                LazyRow(Modifier.weight(1f)) {
                    items(lenses.size) { i ->
                        val l = lenses[i]
                        if (l.role == LensRole.FRONT || l.role == LensRole.MONO) return@items
                        Chip("${l.role.label} %.0fmm".format(l.equivFocalMm) + if (!l.rawCapable) " (no RAW)" else "", l == lens, { if (!active) vm.openLens(l) }, Modifier.padding(end = 6.dp))
                    }
                }
                SmallButton(if (red) "☾ Red" else "☾", { vm.toggleRed() })
                SmallButton("☰", { vm.screen.value = Screen.Settings })
            }
            // Plan summary.
            plan?.let { p ->
                val frames = if (p.frames == 0) "∞" else p.frames.toString()
                val total = if (p.frames == 0) "until stopped" else "≈ " + formatDuration(p.frames * p.exposureNs / 1e9) + " total"
                Text(
                    "${profile.name} · $frames × ${formatExposure(p.exposureNs)} · ISO ${p.iso} · $total · NPF %.1fs · max %.1fs".format(p.npfSec, p.hardwareMaxSec),
                    color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, modifier = Modifier.padding(horizontal = 12.dp),
                )
            }
            // ---- Viewfinder / live stack --------------------------------------------------
            Box(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                val liveBmp = session?.live
                val resultBmp = (phase as? Phase.Done)?.let { session?.result }
                val bmp: Bitmap? = resultBmp ?: if (active && liveBmp != null) liveBmp else preview?.bitmap
                if (bmp != null) {
                    BoxWithConstraints(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        val aspect = bmp.width.toFloat() / bmp.height
                        Box(Modifier.aspectRatio(aspect, matchHeightConstraintsFirst = maxWidth / maxHeight > aspect)) {
                            Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Fit,
                                colorFilter = if (red) ColorFilter.colorMatrix(RedFilterMatrix) else null)
                            if (!active && resultBmp == null) {
                                if (showGrid) GridOverlay()
                                LevelOverlay(pointing)
                                if (vm.settings.showOverlay) SkyTargetsOverlay(pointing, location, lens?.vFovDeg ?: 60.0, lens?.hFovDeg ?: 45.0)
                            }
                        }
                    }
                } else {
                    Text(if (lens == null) "Looking for cameras…" else "Starting camera…", color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // Status overlays.
                Column(Modifier.align(Alignment.TopStart).padding(8.dp)) {
                    if (!active) {
                        val st = if (stability.steady) "● Tripod steady" else "○ Handheld (%.2f°/s)".format(stability.motion)
                        Text(st, color = if (stability.steady) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                        pointing?.let { Text("Alt %.0f° Az %.0f°".format(it.altitudeDeg, it.azimuthDeg), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp) }
                        if (!focusInfo.hfr.isNaN()) Text("Focus HFR %.2f px · %d stars".format(focusInfo.hfr, focusInfo.stars), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
                    }
                }
                session?.let { s -> if (active) SessionHud(s, Modifier.align(Alignment.TopCenter)) }
                if (phase is Phase.Processing) ProcessingOverlay(phase, Modifier.align(Alignment.Center))
                if (phase is Phase.Failed) Text("Failed: ${phase.message}", color = MaterialTheme.colorScheme.error, modifier = Modifier.align(Alignment.Center).padding(24.dp))
                if (phase is Phase.WaitingSteady) BigNotice("Waiting for the phone to be still…\nPut it on a tripod or a steady surface.", Modifier.align(Alignment.Center))
                if (phase is Phase.Countdown) BigNotice("${phase.seconds}", Modifier.align(Alignment.Center), big = true)
                if (phase is Phase.Calibrating) BigNotice("Measuring the sky…", Modifier.align(Alignment.Center))
                if (phase is Phase.ThermalPause) BigNotice("Cooling down…", Modifier.align(Alignment.Center))
                if (phase is Phase.CapturingDarks) BigNotice("Dark frame ${session!!.darkFrame + 1}/${session!!.plannedDarks}\nKeep the lens covered", Modifier.align(Alignment.Center))
            }
            // ---- Focus panel ----------------------------------------------------------------
            AnimatedVisibility(showFocus && !active) {
                Column(Modifier.fillMaxWidth().background(MaterialTheme.colorScheme.surface.copy(alpha = 0.9f)).padding(12.dp)) {
                    val d = (focus as? FocusSetting.Diopters)?.value ?: 0f
                    val maxD = max(0.5f, min(2f, lens?.minFocusDiopters ?: 1f))
                    LabeledSlider("Focus (diopters, 0 = ∞)", d, 0f..maxD, { "%.3f D".format(it) }, { vm.setFocus(FocusSetting.Diopters(it)) })
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedButton(onClick = { vm.setFocus(FocusSetting.Infinity) }) { Text("∞") }
                        Button(onClick = { vm.runStarAutofocus() }, enabled = !focusInfo.autofocusRunning) { Text(if (focusInfo.autofocusRunning) "Focusing…" else "Star autofocus") }
                        OutlinedButton(onClick = { vm.setFocus(FocusSetting.Auto) }) { Text("AF") }
                    }
                    if (focusInfo.status.isNotEmpty()) Text(focusInfo.status, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text("Sharpness (lower HFR = sharper)", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Sparkline(focusInfo.history)
                    LabeledSlider("Viewfinder brightness", boost, -2f..3f, { "%+.1f EV".format(it) }, { vm.setBoost(it) })
                    lens?.let { l ->
                        Text("Calibration: " + when (l.focusCalibration) { 2 -> "calibrated"; 1 -> "approximate"; else -> "uncalibrated" } +
                            " · hyperfocal %.2f D".format(l.hyperfocalDiopters), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                }
            }
            // ---- Profiles + controls --------------------------------------------------------
            LazyRow(Modifier.fillMaxWidth().padding(vertical = 6.dp, horizontal = 8.dp)) {
                items(profiles.size) { i ->
                    val p = profiles[i]
                    Chip(p.name, p.id == profile.id, { if (!active) vm.selectProfile(p) }, Modifier.padding(end = 6.dp))
                }
            }
            Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(bottom = 10.dp, start = 16.dp, end = 16.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    SmallButton("Gallery", { vm.screen.value = Screen.Sessions }, enabled = !active)
                    SmallButton("Planner", { vm.screen.value = Screen.Planner }, enabled = !active)
                }
                val progress = session?.let { s ->
                    if (phase is Phase.Capturing || phase is Phase.CapturingDarks) {
                        var now by remember { mutableLongStateOf(System.currentTimeMillis()) }
                        LaunchedEffect(s.exposureStartedMs) { while (true) { now = System.currentTimeMillis(); delay(100) } }
                        ((now - s.exposureStartedMs) / (s.exposureNs / 1e6)).toFloat()
                    } else 0f
                } ?: 0f
                when {
                    phase is Phase.Done || phase is Phase.Failed -> ShutterButton(false, 0f, true, { vm.dismissSession() })
                    active -> ShutterButton(true, progress, phase is Phase.Capturing || phase is Phase.WaitingSteady || phase is Phase.Countdown, { vm.stopSession() })
                    else -> ShutterButton(false, 0f, lens?.rawCapable == true, { vm.startSession() })
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    SmallButton("Focus", { showFocus = !showFocus }, enabled = !active)
                    SmallButton(if (active) "Cancel" else "Edit", {
                        if (active) vm.cancelSession() else vm.screen.value = Screen.ProfileEditor(profile)
                    })
                }
            }
            if (phase is Phase.Done) {
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.Center) {
                    Button(onClick = { vm.screen.value = Screen.SessionDetail(phase.sessionDir) }) { Text("Open & edit") }
                    Spacer(Modifier.width(12.dp))
                    OutlinedButton(onClick = { vm.dismissSession() }) { Text("New shot") }
                }
            }
        }
        // Grid toggle (long-press area substitute): tap top-right corner of viewfinder.
        Box(Modifier.align(Alignment.CenterEnd).padding(end = 4.dp).size(36.dp).clip(CircleShape).clickable { showGrid = !showGrid; vm.settings.gridOverlay = showGrid }) {
            Text("#", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.align(Alignment.Center))
        }
        if (dimmed) {
            Box(Modifier.fillMaxSize().background(Color.Black).clickable { dimmed = false }, contentAlignment = Alignment.Center) {
                session?.let { s -> Text("Frame ${s.frame + 1}${if (s.plannedFrames > 0) "/${s.plannedFrames}" else ""} · ${formatDuration(s.integratedSec)}\nTap to wake",
                    color = Color(0xFF400000), fontSize = 12.sp) }
            }
        }
        if (phase is Phase.DarkPrompt) {
            AlertDialog(
                onDismissRequest = {},
                title = { Text("Dark frames") },
                text = { Text("Cover the lens completely (a lens cap, your palm, or face-down on a dark cloth) and tap Start. ${session?.plannedDarks} frames with the same settings will be taken to remove thermal noise and hot pixels.") },
                confirmButton = { Button(onClick = { vm.answerDarks(true) }) { Text("Start") } },
                dismissButton = { TextButton(onClick = { vm.answerDarks(false) }) { Text("Skip") } },
            )
        }
    }
}

@Composable
private fun BigNotice(text: String, modifier: Modifier, big: Boolean = false) {
    Box(modifier.clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha = 0.6f)).padding(20.dp)) {
        Text(text, color = MaterialTheme.colorScheme.onSurface, fontSize = if (big) 64.sp else 16.sp, fontWeight = if (big) FontWeight.Bold else FontWeight.Normal)
    }
}

@Composable
private fun ProcessingOverlay(p: Phase.Processing, modifier: Modifier) {
    Column(modifier.clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha = 0.75f)).padding(20.dp).width(260.dp)) {
        Text(p.stage, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(8.dp))
        LinearProgressIndicator(progress = { p.fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
private fun SessionHud(s: SessionUi, modifier: Modifier) {
    Column(modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.45f)).padding(8.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            Stat("frame", "${s.frame + 1}${if (s.plannedFrames > 0) "/${s.plannedFrames}" else ""}")
            Stat("integrated", formatDuration(s.integratedSec))
            Stat("exposure", formatExposure(s.exposureNs))
            Stat("ISO", "${s.iso}")
            s.last?.let { Stat("stars", "${it.stars}") }
            s.last?.let { if (!it.fwhmPx.isNaN()) Stat("FWHM", "%.1f".format(it.fwhmPx)) }
            if (!s.batteryTempC.isNaN()) Stat("temp", "%.0f°".format(s.batteryTempC))
            if (s.meteors > 0) Stat("meteors", "${s.meteors}")
        }
        if (s.history.size > 2) Sparkline(s.history.map { it.stars.toDouble() }, height = 24.dp)
        s.messages.lastOrNull()?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp) }
    }
}

@Composable
private fun GridOverlay() {
    val c = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f)
    Canvas(Modifier.fillMaxSize()) {
        for (i in 1..2) {
            drawLine(c, Offset(size.width * i / 3, 0f), Offset(size.width * i / 3, size.height))
            drawLine(c, Offset(0f, size.height * i / 3), Offset(size.width, size.height * i / 3))
        }
    }
}

/** Artificial horizon: a line showing the true horizon tilt, green when level. */
@Composable
private fun LevelOverlay(p: Pointing?) {
    p ?: return
    val ok = abs(p.rollDeg) < 1.0
    val c = if (ok) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.secondary.copy(alpha = 0.7f)
    Canvas(Modifier.fillMaxSize()) {
        rotate(-p.rollDeg.toFloat(), center) {
            drawLine(c, Offset(center.x - size.width * 0.18f, center.y), Offset(center.x - 24f, center.y), strokeWidth = 3f)
            drawLine(c, Offset(center.x + 24f, center.y), Offset(center.x + size.width * 0.18f, center.y), strokeWidth = 3f)
        }
        drawCircle(c, 6f, center, style = Stroke(2f))
    }
}

/**
 * Where the Milky Way core, the Moon and the celestial pole are relative to the frame (from the
 * rotation-vector sensor and location; compass accuracy limits this to a few degrees).
 */
@Composable
private fun SkyTargetsOverlay(p: Pointing?, loc: Pair<Double, Double>?, vFov: Double, hFov: Double) {
    p ?: return
    loc ?: return
    val now = System.currentTimeMillis()
    val targets = remember(now / 30_000, loc) {
        val (lat, lon) = loc
        listOf(
            Triple("Milky Way core", Ephemeris.altAz(Ephemeris.GALACTIC_CENTER, now, lat, lon), Color(0xFFFFD27A)),
            Triple("Moon", Ephemeris.altAz(Ephemeris.moon(now), now, lat, lon), Color(0xFFE0E0E0)),
            Triple(if (lat >= 0) "Polaris" else "S. pole", Ephemeris.altAz(if (lat >= 0) RaDec(37.95, 89.264) else RaDec(0.0, -90.0), now, lat, lon), Color(0xFF8FE3C8)),
        )
    }
    val text = androidx.compose.ui.text.rememberTextMeasurer()
    val style = androidx.compose.ui.text.TextStyle(fontSize = 11.sp)
    Canvas(Modifier.fillMaxSize()) {
        // Portrait: the sensor's long side (hFov) is vertical on screen.
        val degPerPxX = vFov / size.width
        val degPerPxY = hFov / size.height
        for ((name, h, color) in targets) {
            if (h.altDeg < -5) continue
            var dAz = h.azDeg - p.azimuthDeg
            while (dAz > 180) dAz -= 360; while (dAz < -180) dAz += 360
            val dx = dAz * cos(Math.toRadians((h.altDeg + p.altitudeDeg) / 2))
            val dy = h.altDeg - p.altitudeDeg
            val r = Math.toRadians(-p.rollDeg)
            val rx = dx * cos(r) - dy * sin(r); val ry = dx * sin(r) + dy * cos(r)
            val sx = center.x + (rx / degPerPxX).toFloat()
            val sy = center.y - (ry / degPerPxY).toFloat()
            val inside = sx in 0f..size.width && sy in 0f..size.height
            if (inside) {
                drawCircle(color, 14f, Offset(sx, sy), style = Stroke(2.5f))
                drawText(text, name, Offset(sx + 18f, sy - 8f), style.copy(color = color))
            } else {
                // Edge arrow pointing towards the target.
                val ang = kotlin.math.atan2((sy - center.y).toDouble(), (sx - center.x).toDouble())
                val ex = (center.x + cos(ang) * size.width * 0.44).toFloat()
                val ey = (center.y + sin(ang) * size.height * 0.44).toFloat()
                drawCircle(color, 8f, Offset(ex, ey))
                drawText(text, name, Offset(ex - 30f, ey + 10f), style.copy(color = color))
            }
        }

    }
}

