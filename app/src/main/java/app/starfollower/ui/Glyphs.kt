package app.starfollower.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.cos
import kotlin.math.sin

/** Small line icons drawn in code (no icon font dependency). */
enum class Glyph { SETTINGS, GRID, SKYMAP, MOON, PLANNER, FOCUS, TUNE, CLOSE }

@Composable
fun GlyphIcon(g: Glyph, tint: Color, modifier: Modifier = Modifier, size: Dp = 22.dp) {
    Canvas(modifier.size(size)) { drawGlyph(g, tint) }
}

/** Round icon button for the camera bars; [active] highlights a toggle that is on. */
@Composable
fun GlyphButton(g: Glyph, label: String, onClick: () -> Unit, modifier: Modifier = Modifier, active: Boolean = false,
                enabled: Boolean = true, badge: String? = null) {
    val accent = MaterialTheme.colorScheme.tertiary
    val tint = when { !enabled -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.35f); active -> accent; else -> MaterialTheme.colorScheme.onSurface }
    Column(modifier.clip(CircleShape).clickable(enabled = enabled, onClick = onClick).semantics { contentDescription = label }.padding(6.dp),
        horizontalAlignment = Alignment.CenterHorizontally) {
        Box(contentAlignment = Alignment.Center) {
            if (badge != null) Text(badge, color = tint, fontSize = 13.sp, fontWeight = androidx.compose.ui.text.font.FontWeight.Bold)
            else GlyphIcon(g, tint)
        }
    }
}

/** Circular text button (used for "HR" and lens zoom pills). */
@Composable
fun RoundTextButton(text: String, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier, size: Dp = 40.dp) {
    val bg = if (selected) Color.Black.copy(alpha = 0.6f) else Color.Black.copy(alpha = 0.35f)
    val fg = if (selected) MaterialTheme.colorScheme.tertiary else MaterialTheme.colorScheme.onSurface
    Box(modifier.size(size).clip(CircleShape).background(bg).clickable(onClick = onClick), contentAlignment = Alignment.Center) {
        Text(text, color = fg, fontSize = if (selected) 12.sp else 11.sp, fontWeight = if (selected) androidx.compose.ui.text.font.FontWeight.Bold else null)
    }
}

private fun DrawScope.drawGlyph(g: Glyph, c: Color) {
    val w = size.width; val s = w / 24f
    val st = Stroke(width = 1.8f * s, cap = StrokeCap.Round)
    fun p(x: Float, y: Float) = Offset(x * s, y * s)
    when (g) {
        Glyph.SETTINGS -> {
            drawCircle(c, 3.2f * s, p(12f, 12f), style = st)
            for (i in 0 until 8) {
                val a = Math.PI / 4 * i
                drawLine(c, p(12f + 6.2f * cos(a).toFloat(), 12f + 6.2f * sin(a).toFloat()),
                    p(12f + 9f * cos(a).toFloat(), 12f + 9f * sin(a).toFloat()), strokeWidth = 2.6f * s, cap = StrokeCap.Round)
            }
            drawCircle(c, 6.4f * s, p(12f, 12f), style = st)
        }
        Glyph.GRID -> {
            drawRect(c, p(3f, 3f), androidx.compose.ui.geometry.Size(18f * s, 18f * s), style = st)
            for (k in 1..2) {
                drawLine(c, p(3f + 6f * k, 3f), p(3f + 6f * k, 21f), strokeWidth = 1.4f * s)
                drawLine(c, p(3f, 3f + 6f * k), p(21f, 3f + 6f * k), strokeWidth = 1.4f * s)
            }
        }
        Glyph.SKYMAP -> {
            val pts = listOf(p(4f, 17f), p(9f, 9f), p(15f, 12f), p(20f, 5f))
            for (i in 0 until pts.size - 1) drawLine(c, pts[i], pts[i + 1], strokeWidth = 1.3f * s)
            drawLine(c, pts[2], p(17f, 19f), strokeWidth = 1.3f * s)
            (pts + p(17f, 19f)).forEach { drawCircle(c, 2f * s, it) }
        }
        Glyph.MOON -> {
            val path = Path().apply {
                addOval(androidx.compose.ui.geometry.Rect(p(4f, 4f), androidx.compose.ui.geometry.Size(16f * s, 16f * s)))
            }
            drawPath(path, c, style = st)
            drawCircle(c, 6.5f * s, p(15.5f, 9.5f))
            drawCircle(Color.Black, 6.5f * s, p(16.5f, 8.5f))
        }
        Glyph.PLANNER -> {
            drawRoundRect(c, p(3f, 5f), androidx.compose.ui.geometry.Size(18f * s, 16f * s), androidx.compose.ui.geometry.CornerRadius(2f * s), style = st)
            drawLine(c, p(3f, 10f), p(21f, 10f), strokeWidth = 1.6f * s)
            drawLine(c, p(8f, 3f), p(8f, 7f), strokeWidth = 1.8f * s, cap = StrokeCap.Round)
            drawLine(c, p(16f, 3f), p(16f, 7f), strokeWidth = 1.8f * s, cap = StrokeCap.Round)
            drawCircle(c, 2f * s, p(15f, 15.5f))
        }
        Glyph.FOCUS -> {
            for ((x, y) in listOf(3f to 3f, 21f to 3f, 3f to 21f, 21f to 21f)) {
                val dx = if (x < 12) 5f else -5f; val dy = if (y < 12) 5f else -5f
                drawLine(c, p(x, y), p(x + dx, y), strokeWidth = 1.8f * s, cap = StrokeCap.Round)
                drawLine(c, p(x, y), p(x, y + dy), strokeWidth = 1.8f * s, cap = StrokeCap.Round)
            }
            drawCircle(c, 3.5f * s, p(12f, 12f), style = st)
        }
        Glyph.TUNE -> {
            for ((y, k) in listOf(6f to 15f, 12f to 8f, 18f to 13f)) {
                drawLine(c, p(3f, y), p(21f, y), strokeWidth = 1.6f * s, cap = StrokeCap.Round)
                drawCircle(c, 2.4f * s, p(k, y))
            }
        }
        Glyph.CLOSE -> {
            drawLine(c, p(5f, 5f), p(19f, 19f), strokeWidth = 2f * s, cap = StrokeCap.Round)
            drawLine(c, p(19f, 5f), p(5f, 19f), strokeWidth = 2f * s, cap = StrokeCap.Round)
        }
    }
}
