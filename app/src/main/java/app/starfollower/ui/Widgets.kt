package app.starfollower.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/** Round shutter with an exposure progress ring and a stop square while capturing. */
@Composable
fun ShutterButton(capturing: Boolean, progress: Float, enabled: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val primary = MaterialTheme.colorScheme.primary
    val ring = MaterialTheme.colorScheme.secondary
    val onBg = MaterialTheme.colorScheme.onBackground
    val onPrimary = MaterialTheme.colorScheme.onPrimary
    Box(modifier.size(84.dp).clip(CircleShape).clickable(enabled = enabled, onClick = onClick), contentAlignment = Alignment.Center) {
        Canvas(Modifier.size(84.dp)) {
            val stroke = 5.dp.toPx()
            drawCircle(onBg.copy(alpha = 0.35f), radius = size.minDimension / 2 - stroke / 2, style = Stroke(stroke))
            if (capturing) {
                drawArc(ring, -90f, 360f * progress.coerceIn(0f, 1f), false, style = Stroke(stroke),
                    topLeft = Offset(stroke / 2, stroke / 2), size = Size(size.width - stroke, size.height - stroke))
                val s = size.minDimension * 0.28f
                drawRoundRect(primary, topLeft = Offset(center.x - s / 2, center.y - s / 2), size = Size(s, s),
                    cornerRadius = androidx.compose.ui.geometry.CornerRadius(6f, 6f))
            } else {
                drawCircle(if (enabled) primary else onBg.copy(alpha = 0.2f), radius = size.minDimension / 2 - stroke * 2.2f)
                // Little star glyph.
                val r = size.minDimension * 0.16f
                val p = Path()
                for (i in 0 until 8) {
                    val a = Math.PI / 4 * i - Math.PI / 2
                    val rr = if (i % 2 == 0) r else r * 0.35f
                    val x = center.x + (rr * kotlin.math.cos(a)).toFloat(); val y = center.y + (rr * kotlin.math.sin(a)).toFloat()
                    if (i == 0) p.moveTo(x, y) else p.lineTo(x, y)
                }
                p.close()
                drawPath(p, onPrimary)
            }
        }
    }
}

@Composable
fun Chip(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val c = MaterialTheme.colorScheme
    Box(
        modifier
            .clip(RoundedCornerShape(50))
            .background(if (selected) c.primaryContainer else c.surface.copy(alpha = 0.6f))
            .border(1.dp, if (selected) c.primary else c.outline, RoundedCornerShape(50))
            .clickable(onClick = onClick)
            .padding(horizontal = 14.dp, vertical = 7.dp),
    ) {
        Text(text, color = if (selected) c.onPrimaryContainer else c.onSurface, fontSize = 13.sp,
            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal)
    }
}

@Composable
fun SmallButton(text: String, onClick: () -> Unit, modifier: Modifier = Modifier, enabled: Boolean = true) {
    TextButton(onClick = onClick, enabled = enabled, modifier = modifier, contentPadding = PaddingValues(horizontal = 10.dp, vertical = 4.dp)) {
        Text(text, fontSize = 13.sp)
    }
}

@Composable
fun Stat(label: String, value: String, modifier: Modifier = Modifier) {
    Column(modifier.padding(horizontal = 6.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        Text(value, color = MaterialTheme.colorScheme.onSurface, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
        Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 10.sp)
    }
}

@Composable
fun LabeledSlider(label: String, value: Float, range: ClosedFloatingPointRange<Float>, format: (Float) -> String,
                  onChange: (Float) -> Unit, steps: Int = 0) {
    Column(Modifier.fillMaxWidth().padding(vertical = 2.dp)) {
        Row(Modifier.fillMaxWidth()) {
            Text(label, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 13.sp, modifier = Modifier.weight(1f))
            Text(format(value), color = MaterialTheme.colorScheme.onSurface, fontSize = 13.sp)
        }
        Slider(value = value.coerceIn(range.start, range.endInclusive), onValueChange = onChange, valueRange = range, steps = steps)
    }
}

@Composable
fun LabeledSwitch(label: String, checked: Boolean, onChange: (Boolean) -> Unit, sub: String? = null) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(label, color = MaterialTheme.colorScheme.onSurface, fontSize = 14.sp)
            if (sub != null) Text(sub, color = MaterialTheme.colorScheme.onSurfaceVariant, fontSize = 11.sp)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

@Composable
fun SectionTitle(text: String) {
    Spacer(Modifier.height(12.dp))
    Text(text.uppercase(), color = MaterialTheme.colorScheme.primary, fontSize = 12.sp, fontWeight = FontWeight.Bold)
    Spacer(Modifier.height(4.dp))
}

@Composable
fun <T> ChoiceRow(options: List<T>, selected: T, label: (T) -> String, onSelect: (T) -> Unit) {
    androidx.compose.foundation.lazy.LazyRow(Modifier.fillMaxWidth()) {
        items(options.size) { i ->
            val o = options[i]
            Chip(label(o), o == selected, { onSelect(o) }, Modifier.padding(end = 6.dp))
        }
    }
}

/** A tiny line chart (focus HFR history, star counts, FWHM per frame). */
@Composable
fun Sparkline(values: List<Double>, modifier: Modifier = Modifier, color: Color = MaterialTheme.colorScheme.secondary, height: Dp = 40.dp) {
    val grid = MaterialTheme.colorScheme.outline
    Canvas(modifier.fillMaxWidth().height(height)) {
        val v = values.filter { !it.isNaN() && it.isFinite() }
        drawLine(grid, Offset(0f, size.height), Offset(size.width, size.height))
        if (v.size < 2) return@Canvas
        val mn = v.min(); val mx = v.max(); val span = (mx - mn).takeIf { it > 1e-9 } ?: 1.0
        val p = Path()
        v.forEachIndexed { i, x ->
            val px = i * size.width / (v.size - 1)
            val py = size.height - ((x - mn) / span * size.height * 0.9 + size.height * 0.05).toFloat()
            if (i == 0) p.moveTo(px, py) else p.lineTo(px, py)
        }
        drawPath(p, color, style = Stroke(2.dp.toPx()))
    }
}

fun formatDuration(sec: Double): String {
    val s = sec.toLong()
    return when {
        s >= 3600 -> "%dh %02dm".format(s / 3600, (s % 3600) / 60)
        s >= 60 -> "%dm %02ds".format(s / 60, s % 60)
        sec >= 1 -> "%.1fs".format(sec)
        sec > 0 -> "1/%ds".format((1 / sec).toInt())
        else -> "0s"
    }
}

fun formatExposure(ns: Long): String {
    val s = ns / 1e9
    return if (s >= 1) (if (s >= 10) "%.0fs".format(s) else "%.1fs".format(s)) else "1/%d".format((1 / s).toInt())
}

@Suppress("unused")
@Composable
fun Hspace(w: Dp) = Spacer(Modifier.width(w))
