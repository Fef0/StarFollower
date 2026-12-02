package app.starfollower.ui

import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.scrollBy
import kotlinx.coroutines.flow.first
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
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
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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

/**
 * Camera screen laid out like a phone camera: tool bar on top, a 3:4 viewfinder with lens zoom
 * pills, the mode carousel, and gallery / shutter / focus at the bottom.
 */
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
    val rotation by vm.sensors.rotation.collectAsState()
    val compassAcc by vm.sensors.compassAccuracy.collectAsState()
    val location by vm.location.collectAsState()
    val focusInfo by vm.focusInfo.collectAsState()
    val focus by vm.focus.collectAsState()
    val boost by vm.previewBoost.collectAsState()
    val drizzle by vm.drizzleScale.collectAsState()
    val skyMap by vm.skyMap.collectAsState()
    val azOffset by vm.skyMapAzOffset.collectAsState()
    val showGrid by vm.showGrid.collectAsState()
    val thumb by vm.lastThumb.collectAsState()
    val darkRunner by vm.darkRunner.collectAsState()
    val red = LocalRedMode.current
    var showFocus by remember { mutableStateOf(false) }
    var dimmed by remember { mutableStateOf(false) }

    val phase = session?.phase
    val active = session?.let { !it.ended } == true && phase !is Phase.Done && phase !is Phase.Failed
    // Auto-dim the screen while capturing (saves battery, keeps the screen from lighting the scene).
    LaunchedEffect(phase is Phase.Capturing) {
        if (phase is Phase.Capturing && vm.settings.dimDuringCapture) { delay(8000); dimmed = true } else dimmed = false
    }
    LaunchedEffect(pointing?.altitudeDeg?.let { (it / 5).toInt() }, location) { vm.updatePlan() }
    val accent = MaterialTheme.colorScheme.tertiary
    val muted = MaterialTheme.colorScheme.onSurfaceVariant

    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Column(Modifier.fillMaxSize()) {
            // ---- Top tool bar ----------------------------------------------------------------
            Row(Modifier.fillMaxWidth().statusBarsPadding().displayCutoutPadding().padding(horizontal = 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                GlyphButton(Glyph.SETTINGS, "Settings", { vm.screen.value = Screen.Settings }, enabled = !active)
                GlyphButton(Glyph.PLANNER, "Night planner", { vm.screen.value = Screen.Planner }, enabled = !active)
                GlyphButton(Glyph.SKYMAP, "Sky map", { vm.toggleSkyMap() }, active = skyMap)
                GlyphButton(Glyph.GRID, "Grid", { vm.toggleGrid() }, active = showGrid)
                GlyphButton(Glyph.GRID, "High resolution (drizzle)", { vm.cycleDrizzle() }, active = drizzle > 1f, enabled = !active,
                    badge = if (drizzle > 1f) "HR ${if (drizzle == 2f) "2" else "1.5"}×" else "HR")
                GlyphButton(Glyph.MOON, "Red night mode", { vm.toggleRed() }, active = red)
            }

            // ---- Viewfinder -----------------------------------------------------------------
            BoxWithConstraints(Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                val aspect = 3f / 4f
                Box(Modifier.aspectRatio(aspect, matchHeightConstraintsFirst = maxWidth / maxHeight > aspect).clip(RoundedCornerShape(4.dp))) {
                    val liveBmp = session?.live
                    val resultBmp = (phase as? Phase.Done)?.let { session?.result }
                    val bmp: Bitmap? = resultBmp ?: if (active && liveBmp != null) liveBmp else preview?.bitmap
                    val hFov = lens?.vFovDeg ?: 60.0   // sensor's short side is horizontal in portrait
                    val framing = !active && resultBmp == null
                    if (bmp != null) {
                        Image(bmp.asImageBitmap(), null, Modifier.fillMaxSize()
                            .pointerInput(skyMap, framing, hFov) {
                                if (skyMap && framing) detectHorizontalDragGestures { _, dx ->
                                    vm.nudgeSkyMap((-dx * hFov / size.width).toFloat())
                                }
                            }
                            .pointerInput(skyMap, framing) { if (skyMap && framing) detectTapGestures(onDoubleTap = { vm.resetSkyMapOffset() }) },
                            contentScale = if (resultBmp != null) ContentScale.Fit else ContentScale.Crop,
                            colorFilter = if (red) ColorFilter.colorMatrix(RedFilterMatrix) else null)
                    } else {
                        Text(if (lens == null) "Looking for cameras…" else "Starting camera…", color = muted, modifier = Modifier.align(Alignment.Center))
                    }
                    if (framing) {
                        if (showGrid) GridOverlay()
                        val loc = location
                        if (skyMap && loc != null && rotation != null) {
                            SkyMapOverlay(vm.graph.catalog, rotation, loc, hFov, azOffset, red)
                        } else if (vm.settings.showOverlay) SkyTargetsOverlay(pointing, location, lens?.vFovDeg ?: 60.0, lens?.hFovDeg ?: 45.0)
                        LevelOverlay(pointing)
                    }
                    // Status chips (top-left).
                    Column(Modifier.align(Alignment.TopStart).padding(8.dp)) {
                        if (framing) {
                            InfoChip(if (stability.steady) "● Tripod" else "○ Handheld", if (stability.steady) accent else muted)
                            if (!focusInfo.hfr.isNaN()) InfoChip("Focus %.1f px · %d★".format(focusInfo.hfr, focusInfo.stars), muted)
                            if (skyMap && location == null) InfoChip("Sky map needs location (Planner)", muted)
                            if (skyMap && location != null && compassAcc < 2) InfoChip("Compass imprecise: wave the phone in a figure 8", MaterialTheme.colorScheme.secondary)
                            if (skyMap && location != null && abs(azOffset) > 0.05f) InfoChip("Sky map shifted %+.0f° · double-tap to reset".format(azOffset), muted)
                        }
                    }
                    session?.let { s -> if (active) SessionHud(s, Modifier.align(Alignment.TopCenter)) }
                    // Lens zoom pills (bottom of the viewfinder).
                    if (!active && resultBmp == null) {
                        val usable = lenses.filter { it.role != LensRole.FRONT && it.role != LensRole.MONO }
                        val main = usable.firstOrNull { it.role == LensRole.MAIN } ?: usable.firstOrNull()
                        if (usable.size > 1 && main != null) {
                            Row(Modifier.align(Alignment.BottomCenter).padding(bottom = 10.dp).clip(RoundedCornerShape(24.dp))
                                .background(Color.Black.copy(alpha = 0.35f)).padding(4.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                                for (l in usable.sortedBy { it.equivFocalMm }) {
                                    val z = l.equivFocalMm / main.equivFocalMm
                                    val label = if (abs(z - Math.round(z)) < 0.05) "%.0f×".format(z) else "%.1f×".format(z)
                                    RoundTextButton(if (l == lens) label else label.removeSuffix("×").let { if (it.startsWith("0")) it.substring(1) else it },
                                        l == lens, { vm.openLens(l) }, size = if (l == lens) 42.dp else 36.dp)
                                }
                            }
                        }
                    }
                    if (phase is Phase.Processing) ProcessingOverlay(phase, Modifier.align(Alignment.Center))
                    if (phase is Phase.Failed) Text("Failed: ${phase.message}", color = MaterialTheme.colorScheme.error, modifier = Modifier.align(Alignment.Center).padding(24.dp))
                    if (phase is Phase.CoolingDown) CoolingNotice(phase, { vm.skipCooldown() }, Modifier.align(Alignment.Center))
                    if (phase is Phase.WaitingSteady) BigNotice("Waiting for the phone to be still…\nPut it on a tripod or a steady surface.", Modifier.align(Alignment.Center))
                    if (phase is Phase.Countdown) BigNotice("${phase.seconds}", Modifier.align(Alignment.Center), big = true)
                    if (phase is Phase.Calibrating) BigNotice("Measuring the sky…", Modifier.align(Alignment.Center))
                    if (phase is Phase.ThermalPause) BigNotice("Paused to cool down…\n%.0f°C".format(session?.batteryTempC ?: Float.NaN), Modifier.align(Alignment.Center))
                    if (phase is Phase.CapturingDarks) BigNotice("Dark frame ${session!!.darkFrame + 1}/${session!!.plannedDarks}\nKeep the lens covered", Modifier.align(Alignment.Center))
                    if (phase is Phase.Done) {
                        Column(Modifier.align(Alignment.BottomCenter).padding(12.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            session?.drizzleNote?.let { InfoChip("✓ $it", accent) }
                            Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                                Button(onClick = { vm.screen.value = Screen.SessionDetail(phase.sessionDir) }) { Text("Open & edit") }
                                OutlinedButton(onClick = { vm.dismissSession() }) { Text("New shot") }
                            }
                        }
                    }
                    darkRunner?.let { dr -> DarkCaptureCard(dr, vm, Modifier.align(Alignment.Center)) }
                    // Focus / brightness panel slides over the bottom of the viewfinder.
                    LaunchedEffect(showFocus && !active) { vm.setFocusPanel(showFocus && !active) }
                    if (showFocus && !active) Box(Modifier.align(Alignment.BottomCenter)) {
                        FocusPanel(vm, focus, focusInfo, boost, lens?.minFocusDiopters ?: 1f, lens?.focusCalibration ?: 0, lens?.hyperfocalDiopters ?: 0f)
                    }
                }
            }

            // ---- Plan summary --------------------------------------------------------------
            plan?.let { p ->
                val frames = if (p.frames == 0) "∞" else p.frames.toString()
                val total = if (p.frames == 0) "until you stop" else "≈ " + formatDuration(p.frames * p.exposureNs / 1e9)
                Row(Modifier.fillMaxWidth().clickable(enabled = !active) { vm.screen.value = Screen.ProfileEditor(profile) }.padding(vertical = 4.dp),
                    horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                    Text("$total · $frames × ${formatExposure(p.exposureNs)} · ISO ${p.iso}", color = muted, fontSize = 12.sp)
                    Spacer(Modifier.width(6.dp))
                    GlyphIcon(Glyph.TUNE, muted, size = 16.dp)
                }
            }

            // ---- Mode carousel ----------------------------------------------------------------
            ModeCarousel(profiles.map { it.name }, profiles.indexOfFirst { it.id == profile.id }.coerceAtLeast(0), enabled = !active) { i ->
                vm.selectProfile(profiles[i])
            }

            // ---- Bottom controls -------------------------------------------------------------
            Row(Modifier.fillMaxWidth().navigationBarsPadding().padding(top = 6.dp, bottom = 14.dp, start = 28.dp, end = 28.dp),
                verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.SpaceBetween) {
                // Gallery thumbnail.
                Box(Modifier.size(52.dp).clip(CircleShape).border(2.dp, MaterialTheme.colorScheme.onSurface.copy(alpha = 0.6f), CircleShape)
                    .background(Color(0xFF111522)).clickable(enabled = !active) { vm.screen.value = Screen.Sessions }, contentAlignment = Alignment.Center) {
                    val t = thumb
                    if (t != null) Image(t.asImageBitmap(), "Gallery", Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                        colorFilter = if (red) ColorFilter.colorMatrix(RedFilterMatrix) else null)
                    else Text("Gallery", fontSize = 9.sp, color = muted)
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
                    active -> ShutterButton(true, progress, phase is Phase.Capturing || phase is Phase.WaitingSteady || phase is Phase.Countdown || phase is Phase.CoolingDown, { vm.stopSession() })
                    else -> ShutterButton(false, 0f, lens?.rawCapable == true, { vm.startSession() })
                }
                if (active) {
                    Box(Modifier.size(52.dp).clip(CircleShape).background(Color.White.copy(alpha = 0.08f)).clickable { vm.cancelSession() }, contentAlignment = Alignment.Center) {
                        GlyphIcon(Glyph.CLOSE, MaterialTheme.colorScheme.onSurface)
                    }
                } else {
                    Box(Modifier.size(52.dp).clip(CircleShape).background(if (showFocus) accent.copy(alpha = 0.25f) else Color.White.copy(alpha = 0.08f))
                        .clickable { showFocus = !showFocus }, contentAlignment = Alignment.Center) {
                        GlyphIcon(Glyph.FOCUS, if (showFocus) accent else MaterialTheme.colorScheme.onSurface)
                    }
                }
            }
        }
        if (dimmed) {
            Box(Modifier.fillMaxSize().background(Color.Black).clickable { dimmed = false }, contentAlignment = Alignment.Center) {
                session?.let { s -> Text("Frame ${s.frame + 1}${if (s.plannedFrames > 0) "/${s.plannedFrames}" else ""} · ${formatDuration(s.integratedSec)}\nTap to wake · you can also lock the phone",
                    color = Color(0xFF400000), fontSize = 12.sp, textAlign = TextAlign.Center) }
            }
        }
        if (phase is Phase.DarkPrompt) {
            AlertDialog(
                onDismissRequest = {},
                title = { Text("Dark frames") },
                text = { Text("Cover the lens completely (a lens cap, your palm, or face-down on a dark cloth) and tap Start. ${session?.plannedDarks} frames with the same settings will be taken to remove thermal noise and hot pixels. Skip uses the dark library if it has a close match.") },
                confirmButton = { Button(onClick = { vm.answerDarks(true) }) { Text("Start") } },
                dismissButton = { TextButton(onClick = { vm.answerDarks(false) }) { Text("Skip") } },
            )
        }
    }
}

@Composable
private fun InfoChip(text: String, color: Color) {
    Text(text, color = color, fontSize = 11.sp, modifier = Modifier.padding(bottom = 4.dp).clip(RoundedCornerShape(10.dp))
        .background(Color.Black.copy(alpha = 0.45f)).padding(horizontal = 8.dp, vertical = 3.dp))
}

/**
 * Mode names in a strip that behaves like a phone camera's: the selected mode sits in the centre,
 * tapping a mode slides it there, and swiping the strip selects whichever mode it stops on.
 */
@Composable
private fun ModeCarousel(names: List<String>, selected: Int, enabled: Boolean, onSelect: (Int) -> Unit) {
    val state = rememberLazyListState(initialFirstVisibleItemIndex = selected)
    val fling = androidx.compose.foundation.gestures.snapping.rememberSnapFlingBehavior(
        state, androidx.compose.foundation.gestures.snapping.SnapPosition.Center)
    fun centredIndex(): Int? {
        val info = state.layoutInfo
        val mid = (info.viewportStartOffset + info.viewportEndOffset) / 2
        return info.visibleItemsInfo.minByOrNull { kotlin.math.abs(it.offset + it.size / 2 - mid) }?.index
    }
    suspend fun centre(index: Int, animate: Boolean) {
        val info = state.layoutInfo
        val item = info.visibleItemsInfo.firstOrNull { it.index == index }
        if (item == null) { state.scrollToItem(index); return centre(index, animate) }
        val mid = (info.viewportStartOffset + info.viewportEndOffset) / 2
        val delta = (item.offset + item.size / 2 - mid).toFloat()
        if (kotlin.math.abs(delta) < 1f) return
        if (animate) state.animateScrollBy(delta) else state.scrollBy(delta)
    }
    var first by remember { mutableStateOf(true) }
    LaunchedEffect(selected, names.size) {
        if (selected !in names.indices) return@LaunchedEffect
        // Wait for a layout pass so item sizes are known.
        androidx.compose.runtime.snapshotFlow { state.layoutInfo.visibleItemsInfo.isNotEmpty() }.first { it }
        centre(selected, animate = !first)
        first = false
    }
    // A swipe that settles on another mode selects it.
    val curSelected by androidx.compose.runtime.rememberUpdatedState(selected)
    val curEnabled by androidx.compose.runtime.rememberUpdatedState(enabled)
    val curOnSelect by androidx.compose.runtime.rememberUpdatedState(onSelect)
    LaunchedEffect(Unit) {
        androidx.compose.runtime.snapshotFlow { state.isScrollInProgress }.collect { scrolling ->
            if (!scrolling) centredIndex()?.let { i -> if (i != curSelected && curEnabled) curOnSelect(i) }
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().height(40.dp)) {
        // Half the width on each side lets the first and last modes reach the centre too.
        val side = maxWidth / 2
        LazyRow(state = state, flingBehavior = fling, userScrollEnabled = enabled,
            contentPadding = PaddingValues(horizontal = side), verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.fillMaxSize()) {
            itemsIndexed(names) { i, n ->
                val sel = i == selected
                Text(n.uppercase(), modifier = Modifier.clip(RoundedCornerShape(16.dp)).clickable(enabled = enabled) { onSelect(i) }
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                    color = if (sel) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface.copy(alpha = if (enabled) 0.75f else 0.4f),
                    fontSize = 13.sp, fontWeight = if (sel) FontWeight.Bold else FontWeight.Medium, letterSpacing = 1.sp)
            }
        }
    }
}

@Composable
private fun FocusPanel(vm: MainViewModel, focus: FocusSetting, focusInfo: FocusInfo, boost: Float, minFocus: Float, calibration: Int, hyperfocal: Float) {
    Column(Modifier.fillMaxWidth().background(Color.Black.copy(alpha = 0.78f)).padding(12.dp)) {
        val d = (focus as? FocusSetting.Diopters)?.value ?: 0f
        val maxD = max(0.5f, min(2f, minFocus))
        LabeledSlider("Focus (diopters, 0 = ∞)", d, 0f..maxD, { "%.3f D".format(it) }, { vm.setFocus(FocusSetting.Diopters(it)) })
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(onClick = { vm.setFocus(FocusSetting.Infinity) }) { Text("∞") }
            Button(onClick = { vm.runStarAutofocus() }, enabled = !focusInfo.autofocusRunning) { Text(if (focusInfo.autofocusRunning) "Focusing…" else "Star autofocus") }
            OutlinedButton(onClick = { vm.setFocus(FocusSetting.Auto) }) { Text("AF") }
        }
        if (focusInfo.status.isNotEmpty()) Text(focusInfo.status, fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Sharpness (lower HFR = sharper)", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
        Sparkline(focusInfo.history, height = 28.dp)
        LabeledSlider("Viewfinder brightness", boost, -2f..3f, { "%+.1f EV".format(it) }, { vm.setBoost(it) })
        Text("Night-vision viewfinder while this panel is open, so stars are visible for focusing.", fontSize = 11.sp,
            color = MaterialTheme.colorScheme.onSurfaceVariant)
        Text("Focus calibration: " + when (calibration) { 2 -> "calibrated"; 1 -> "approximate"; else -> "uncalibrated" } +
            " · hyperfocal %.2f D".format(hyperfocal), fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
    }
}

@Composable
private fun CoolingNotice(p: Phase.CoolingDown, onSkip: () -> Unit, modifier: Modifier) {
    Column(modifier.clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha = 0.7f)).padding(20.dp).width(270.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Cooling down", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
        Text(if (p.tempC.isNaN()) "" else "%.1f°C → %.0f°C".format(p.tempC, p.targetC), color = MaterialTheme.colorScheme.tertiary, fontSize = 22.sp)
        Text("A cooler sensor gives cleaner frames. Lock the screen, take the phone out of its case and keep it in the open air. " +
            "Waited ${p.waitedSec / 60}:%02d of ${p.maxSec / 60}:00.".format(p.waitedSec % 60),
            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp, textAlign = TextAlign.Center)
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = onSkip) { Text("Start now") }
    }
}

@Composable
private fun DarkCaptureCard(r: app.starfollower.capture.DarkCaptureRunner, vm: MainViewModel, modifier: Modifier) {
    val st by r.state.collectAsState()
    Column(modifier.clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha = 0.8f)).padding(20.dp).width(280.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Text("Dark library", color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Bold)
        Text(st.message, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, textAlign = TextAlign.Center)
        if (!st.finished) {
            Text("Keep the lens covered", color = MaterialTheme.colorScheme.tertiary, fontSize = 12.sp)
            Spacer(Modifier.height(8.dp))
            LinearProgressIndicator(progress = { st.progress.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        }
        Spacer(Modifier.height(8.dp))
        OutlinedButton(onClick = { vm.finishDarkCapture() }) { Text(if (st.finished) "Close" else "Cancel") }
    }
}

@Composable
private fun BigNotice(text: String, modifier: Modifier, big: Boolean = false) {
    Box(modifier.clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha = 0.6f)).padding(20.dp)) {
        Text(text, color = MaterialTheme.colorScheme.onSurface, fontSize = if (big) 64.sp else 16.sp, fontWeight = if (big) FontWeight.Bold else FontWeight.Normal,
            textAlign = TextAlign.Center)
    }
}

@Composable
private fun ProcessingOverlay(p: Phase.Processing, modifier: Modifier) {
    Column(modifier.clip(RoundedCornerShape(16.dp)).background(Color.Black.copy(alpha = 0.75f)).padding(20.dp).width(260.dp)) {
        Text(p.stage, color = MaterialTheme.colorScheme.onSurface)
        Spacer(Modifier.height(8.dp))
        LinearProgressIndicator(progress = { p.fraction.coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        Text("You can lock the phone; it keeps working.", color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp, modifier = Modifier.padding(top = 6.dp))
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
    val c = Color.White.copy(alpha = 0.3f)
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
    val c = if (ok) MaterialTheme.colorScheme.tertiary else Color.White.copy(alpha = 0.5f)
    Canvas(Modifier.fillMaxSize()) {
        rotate(-p.rollDeg.toFloat(), center) {
            drawLine(c, Offset(center.x - size.width * 0.18f, center.y), Offset(center.x - 24f, center.y), strokeWidth = 3f)
            drawLine(c, Offset(center.x + 24f, center.y), Offset(center.x + size.width * 0.18f, center.y), strokeWidth = 3f)
        }
        drawCircle(c, 6f, center, style = Stroke(2f))
    }
}

/**
 * Fallback when the sky map is off: where the Milky Way core, the Moon and the celestial pole are
 * relative to the frame (edge arrows when outside).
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
                val ang = kotlin.math.atan2((sy - center.y).toDouble(), (sx - center.x).toDouble())
                val ex = (center.x + cos(ang) * size.width * 0.44).toFloat()
                val ey = (center.y + sin(ang) * size.height * 0.44).toFloat()
                drawCircle(color, 8f, Offset(ex, ey))
                drawText(text, name, Offset(ex - 30f, ey + 10f), style.copy(color = color))
            }
        }
    }
}
