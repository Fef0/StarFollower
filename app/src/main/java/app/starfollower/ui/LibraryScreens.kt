package app.starfollower.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import app.starfollower.capture.DarkLibrary
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Settings → Camera modes: move modes up and down in the camera's carousel. */
@Composable
fun ModeOrderScreen(vm: MainViewModel) {
    val profiles by vm.profiles.collectAsState()
    ScreenScaffold("Arrange modes", { vm.screen.value = Screen.Settings }) {
        Text("The first modes appear first in the camera. New modes you create are added at the end; move them where you like.",
            fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 16.dp))
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            profiles.forEachIndexed { i, p ->
                Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(MaterialTheme.colorScheme.surface).padding(horizontal = 12.dp, vertical = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Text("${i + 1}", color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.width(24.dp))
                    Column(Modifier.weight(1f)) {
                        Text(p.name, color = MaterialTheme.colorScheme.onSurface, fontWeight = FontWeight.Medium)
                        Text(if (p.builtIn) "built-in" else "custom", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    SmallButton("Top", { vm.moveProfile(p, -profiles.size) }, enabled = i > 0)
                    SmallButton("▲", { vm.moveProfile(p, -1) }, enabled = i > 0)
                    SmallButton("▼", { vm.moveProfile(p, 1) }, enabled = i < profiles.size - 1)
                    SmallButton("Edit", { vm.screen.value = Screen.ProfileEditor(p) })
                }
            }
        }
    }
}

/** Settings → Dark library: what is stored, and capturing new master darks. */
@Composable
fun DarkLibraryScreen(vm: MainViewModel) {
    val ctx = LocalContext.current
    val lib = remember { DarkLibrary(ctx) }
    var entries by remember { mutableStateOf(lib.list()) }
    val lens by vm.lens.collectAsState()
    val plan by vm.plan.collectAsState()
    val runner by vm.darkRunner.collectAsState()
    val running = runner?.state?.collectAsState()?.value
    LaunchedEffect(running?.finished) { entries = lib.list() }
    var frames by remember { mutableIntStateOf(12) }
    var expSec by remember { mutableFloatStateOf(((plan?.exposureNs ?: 10_000_000_000L) / 1e9).toFloat().coerceIn(0.5f, 60f)) }
    var iso by remember { mutableIntStateOf(plan?.iso?.takeIf { it > 0 } ?: 1600) }
    val df = remember { SimpleDateFormat("d MMM yyyy", Locale.getDefault()) }

    ScreenScaffold("Dark library", { vm.screen.value = Screen.Settings }) {
        Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(16.dp)) {
            Text("How it works: cover the lens completely (lens cap, a finger over the lens, or the phone face-down on a dark cloth). " +
                "The app takes several exposures of pure darkness and keeps their median: that is the sensor's own noise pattern, " +
                "which is then subtracted from your photos. Shots with a different exposure, ISO or temperature reuse the closest dark, scaled.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text("Best taken at night, at the temperature you will shoot at, for the lens you use. Lens: ${lens?.displayName ?: "none"}",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 6.dp))

            SectionTitle("Capture new darks")
            plan?.let { p ->
                OutlinedButton(onClick = { expSec = (p.exposureNs / 1e9).toFloat().coerceIn(0.1f, 60f); if (p.iso > 0) iso = p.iso }) {
                    Text("Use the current mode (${formatExposure(p.exposureNs)}, ISO ${p.iso})")
                }
            }
            LabeledSlider("Exposure", expSec, 0.5f..60f, { if (it < 2f) "%.1f s".format(it) else "%.0f s".format(it) }, { expSec = if (it < 2f) Math.round(it * 10) / 10f else Math.round(it).toFloat() })
            ChoiceRow(listOf(400, 800, 1600, 3200, 6400), iso, { "ISO $it" }) { iso = it }
            LabeledSlider("Frames", frames.toFloat(), 4f..30f, { "%.0f".format(it) }, { frames = it.toInt() })
            Text("Takes about ${formatDuration(expSec.toDouble() * frames)}. The phone can be locked meanwhile.",
                fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.height(6.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = {
                    vm.startDarkCapture(listOf((expSec * 1e9).toLong() to iso), frames); vm.screen.value = Screen.Camera
                }, enabled = lens?.rawCapable == true && running?.finished != false) { Text("Cover the lens and start") }
            }
            OutlinedButton(onClick = {
                // A small ladder covering typical astro settings; with scaling it serves most shots.
                val ladder = listOf(4L, 8L, 15L, 25L).flatMap { s -> listOf(800, 3200).map { (s * 1_000_000_000L) to it } }
                vm.startDarkCapture(ladder, 8); vm.screen.value = Screen.Camera
            }, enabled = lens?.rawCapable == true && running?.finished != false) { Text("Build a full set (8 masters, ≈ 6 min)") }

            SectionTitle("Stored (${entries.size})")
            if (entries.isEmpty()) Text("Empty.", fontSize = 12.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
            entries.forEach { d ->
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f)) {
                        Text("${formatExposure(d.exposureNs)} · ISO ${d.iso} · ${if (d.tempC.isNaN()) "?" else "%.0f°C".format(d.tempC)} · ${d.frames} frames",
                            fontSize = 13.sp, color = MaterialTheme.colorScheme.onSurface)
                        Text("${d.lens} · ${d.width}×${d.height} · ${df.format(Date(d.created))}", fontSize = 11.sp, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    SmallButton("Delete", { lib.delete(d); entries = lib.list() })
                }
            }
        }
    }
}
