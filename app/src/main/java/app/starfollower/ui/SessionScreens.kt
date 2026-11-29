package app.starfollower.ui

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.displayCutoutPadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.starfollower.capture.SessionInfo
import app.starfollower.capture.SessionRunner
import app.starfollower.processing.DevelopParams
import app.starfollower.processing.StretchMode
import app.starfollower.processing.WhiteBalanceMode
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

@Composable
fun ScreenScaffold(title: String, onBack: () -> Unit, actions: @Composable () -> Unit = {}, content: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
    Column(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding().displayCutoutPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
            SmallButton("← Back", onBack)
            Text(title, color = MaterialTheme.colorScheme.onBackground, fontSize = 18.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f).padding(start = 8.dp))
            actions()
        }
        content()
    }
}

@Composable
fun SessionsScreen(vm: MainViewModel) {
    var list by remember { mutableStateOf(vm.sessions()) }
    var confirm by remember { mutableStateOf<SessionInfo?>(null) }
    val fmt = remember { SimpleDateFormat("d MMM yyyy HH:mm", Locale.getDefault()) }
    ScreenScaffold("Sessions", { vm.screen.value = Screen.Camera }) {
        val free = vm.sessionStore.freeBytes() / (1024 * 1024 * 1024.0)
        Text("Stored in Android/data/app.starfollower/files/sessions · %.1f GB free".format(free),
            fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
        if (list.isEmpty()) Text("No sessions yet. Go shoot some stars!", modifier = Modifier.padding(24.dp), color = MaterialTheme.colorScheme.onSurfaceVariant)
        LazyColumn(Modifier.fillMaxSize().padding(8.dp)) {
            items(list.size) { i ->
                val s = list[i]
                Row(Modifier.fillMaxWidth().padding(4.dp).clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surfaceContainer)
                    .clickable { vm.screen.value = Screen.SessionDetail(s.dir) }.padding(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    val thumb = remember(s.dir) {
                        runCatching { BitmapFactory.decodeFile(s.previewFile.absolutePath, BitmapFactory.Options().apply { inSampleSize = 8 }) }.getOrNull()
                    }
                    Box(Modifier.size(84.dp).clip(RoundedCornerShape(8.dp)).background(MaterialTheme.colorScheme.surfaceVariant)) {
                        thumb?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop,
                            colorFilter = if (LocalRedMode.current) ColorFilter.colorMatrix(RedFilterMatrix) else null) }
                    }
                    Column(Modifier.weight(1f).padding(start = 12.dp)) {
                        Text(s.title, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
                        Text(fmt.format(Date(s.createdMs)), color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                        Text("${s.usedFrames}/${s.frameCount} frames · ${formatDuration(s.totalExposureSec)} integration",
                            color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 12.sp)
                    }
                    SmallButton("Delete", { confirm = s })
                }
            }
        }
    }
    confirm?.let { s ->
        AlertDialog(onDismissRequest = { confirm = null }, title = { Text("Delete session?") },
            text = { Text("Removes the RAW frames and the stacked master from app storage. Pictures already exported to the gallery stay.") },
            confirmButton = { Button(onClick = { vm.deleteSession(s); list = vm.sessions(); confirm = null }) { Text("Delete") } },
            dismissButton = { TextButton(onClick = { confirm = null }) { Text("Cancel") } })
    }
}

/** Re-processing editor: develops the stacked master again with new parameters. */
@Composable
fun SessionDetailScreen(vm: MainViewModel, dir: java.io.File) {
    val info = remember(dir) { runCatching { SessionInfo.read(dir) }.getOrNull() }
    if (info == null) { ScreenScaffold("Session", { vm.screen.value = Screen.Sessions }) { Text("Cannot read session") }; return }
    val base = remember(info) { SessionRunner.developParams(info.profile) }
    var params by remember { mutableStateOf(base) }
    var bmp by remember { mutableStateOf<Bitmap?>(runCatching { BitmapFactory.decodeFile(info.previewFile.absolutePath) }.getOrNull()) }
    var busy by remember { mutableStateOf(false) }
    var version by remember { mutableIntStateOf(0) }
    var showLog by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    // Debounced live preview at half resolution.
    LaunchedEffect(version) {
        if (version == 0 || !info.hasMaster) return@LaunchedEffect
        delay(350)
        busy = true
        bmp = vm.reprocess(info, params, full = false) ?: bmp
        busy = false
    }
    fun change(p: DevelopParams) { params = p; version++ }

    val ctx = androidx.compose.ui.platform.LocalContext.current
    ScreenScaffold(info.title, { vm.screen.value = Screen.Sessions }, actions = {
        SmallButton("Log", { showLog = true })
        SmallButton("Share", {
            val text = java.io.File(info.dir, "session.json").readText()
            ctx.startActivity(android.content.Intent.createChooser(android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/plain"; putExtra(android.content.Intent.EXTRA_SUBJECT, "StarFollower session ${info.dir.name}"); putExtra(android.content.Intent.EXTRA_TEXT, text)
            }, "Share session report"))
        })
    }) {
        Box(Modifier.fillMaxWidth().heightIn(max = 380.dp), contentAlignment = Alignment.Center) {
            bmp?.let { Image(it.asImageBitmap(), null, Modifier.fillMaxWidth(), contentScale = ContentScale.Fit,
                colorFilter = if (LocalRedMode.current) ColorFilter.colorMatrix(RedFilterMatrix) else null) }
            if (busy) CircularProgressIndicator()
        }
        Column(Modifier.fillMaxWidth().weight(1f).verticalScroll(rememberScrollState()).padding(horizontal = 16.dp)) {
            Text("${info.usedFrames}/${info.frameCount} frames · ${formatDuration(info.totalExposureSec)} · ${info.lensName}",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            if (!info.hasMaster) Text("No stacked master kept for this session; editing is not available.", color = MaterialTheme.colorScheme.error)
            SectionTitle("Tone")
            ChoiceRow(StretchMode.entries, params.stretch.mode, { it.label }) { change(params.copy(stretch = params.stretch.copy(mode = it))) }
            LabeledSwitch("Photographic tone curve", params.photographicTone, { change(params.copy(photographicTone = it)) }, "Natural look instead of an astro stretch")
            LabeledSlider("Background level", params.stretch.targetBackground, 0.03f..0.35f, { "%.0f%%".format(it * 100) }, { change(params.copy(stretch = params.stretch.copy(targetBackground = it))) })
            LabeledSlider("Black point (σ)", params.stretch.shadowClipSigma, 0.5f..5f, { "%.1f".format(it) }, { change(params.copy(stretch = params.stretch.copy(shadowClipSigma = it))) })
            LabeledSlider("Saturation", params.stretch.saturation, 0f..2.5f, { "%.2f".format(it) }, { change(params.copy(stretch = params.stretch.copy(saturation = it))) })
            LabeledSlider("Foreground lift", params.stretch.foregroundBoostStops, 0f..3f, { "+%.1f EV".format(it) }, { change(params.copy(stretch = params.stretch.copy(foregroundBoostStops = it))) })
            LabeledSlider("Exposure", params.exposureStops, -2f..2f, { "%+.1f EV".format(it) }, { change(params.copy(exposureStops = it)) })
            SectionTitle("Colour")
            ChoiceRow(WhiteBalanceMode.entries.filter { it != WhiteBalanceMode.CUSTOM }, params.whiteBalance, { it.label }) { change(params.copy(whiteBalance = it)) }
            if (params.whiteBalance == WhiteBalanceMode.KELVIN) LabeledSlider("Temperature", params.kelvin, 2500f..9000f, { "%.0f K".format(it) }, { change(params.copy(kelvin = it)) })
            SectionTitle("Light pollution")
            LabeledSwitch("Remove gradients", params.gradientRemoval, { change(params.copy(gradientRemoval = it)) })
            LabeledSlider("Model degree", params.gradientDegree.toFloat(), 1f..4f, { it.toInt().toString() }, { change(params.copy(gradientDegree = it.toInt())) }, steps = 2)
            LabeledSwitch("Neutralise background", params.neutralizeBackground, { change(params.copy(neutralizeBackground = it)) })
            SectionTitle("Noise & detail")
            LabeledSwitch("Neural enhancer (if a model is installed)", params.useMlEnhancer, { change(params.copy(useMlEnhancer = it)) }, "Applied on full-resolution export")
            LabeledSlider("Luminance denoise", params.denoise.luminanceStrength, 0f..2f, { "%.2f".format(it) }, { change(params.copy(denoise = params.denoise.copy(luminanceStrength = it))) })
            LabeledSlider("Colour denoise", params.denoise.chromaStrength, 0f..3f, { "%.2f".format(it) }, { change(params.copy(denoise = params.denoise.copy(chromaStrength = it))) })
            LabeledSlider("Star reduction", params.starReduction, 0f..1f, { "%.0f%%".format(it * 100) }, { change(params.copy(starReduction = it)) })
            LabeledSlider("Sharpen", params.sharpen, 0f..2f, { "%.2f".format(it) }, { change(params.copy(sharpen = it)) })
            Spacer(Modifier.height(12.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(enabled = info.hasMaster && !busy, onClick = {
                    scope.launch {
                        busy = true
                        val full = vm.reprocess(info, params, full = true)
                        if (full != null) { bmp = full; vm.exportBitmap(info, full) }
                        busy = false
                    }
                }) { Text("Export full-res") }
                OutlinedButton(enabled = info.hasMaster, onClick = { vm.exportDng(info) }) { Text("Stacked DNG") }
                OutlinedButton(onClick = { change(base) }) { Text("Reset") }
            }
            Spacer(Modifier.height(24.dp))
        }
    }
    if (showLog) {
        AlertDialog(onDismissRequest = { showLog = false }, title = { Text("Processing log") },
            text = { Column(Modifier.verticalScroll(rememberScrollState())) { info.log.forEach { Text(it, fontSize = 12.sp) } } },
            confirmButton = { TextButton(onClick = { showLog = false }) { Text("Close") } })
    }
}

