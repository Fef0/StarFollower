package app.starfollower.ui

import android.hardware.GeomagneticField
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.sp
import app.starfollower.astro.AltAz
import app.starfollower.astro.Ephemeris
import app.starfollower.astro.Planets
import app.starfollower.astro.RaDec
import app.starfollower.astro.SkyCatalog
import app.starfollower.astro.SkyProjector
import kotlinx.coroutines.delay

/**
 * Sky map in the viewfinder: stars to magnitude ~5, constellation figures and names, the Milky Way
 * outline, planets, the Moon, the horizon and compass points, drawn where they are from the phone's
 * orientation sensor and the location. Compass error is a few degrees; drag sideways to correct it.
 */
private class SkyScene(
    val stars: Array<FloatArray>, val starMag: FloatArray, val starColor: IntArray, val starName: Array<String>,
    val lines: List<Array<FloatArray>>,
    val labels: List<Pair<String, FloatArray>>, val labelRank: IntArray,
    val milkyWay: List<Array<FloatArray>>,
    val bodies: List<Triple<String, FloatArray, Color>>,
    val horizon: Array<FloatArray>,
    val cardinals: List<Pair<String, FloatArray>>,
)

@Composable
fun SkyMapOverlay(
    catalog: SkyCatalog,
    rotation: FloatArray?,
    location: Pair<Double, Double>,
    /** Field of view across the view width, degrees. */
    hFovDeg: Double,
    azOffsetDeg: Float,
    red: Boolean,
) {
    rotation ?: return
    var tick by remember { mutableLongStateOf(System.currentTimeMillis() / 20_000) }
    LaunchedEffect(Unit) { while (true) { delay(20_000); tick = System.currentTimeMillis() / 20_000 } }
    val (lat, lon) = location
    val declination = remember(lat, lon, tick) {
        GeomagneticField(lat.toFloat(), lon.toFloat(), 0f, System.currentTimeMillis()).declination.toDouble()
    }
    val correction = declination + azOffsetDeg
    // Unit ENU vectors (true north) for everything, recomputed every 20 s as the sky turns.
    val scene = remember(catalog, lat, lon, tick) { buildScene(catalog, lat, lon) }
    val text = rememberTextMeasurer()
    val lineColor = if (red) Color(0x99B03030) else Color(0x8870A0FF)
    val labelColor = if (red) Color(0xCCB04040) else Color(0xCC9FC0FF)
    val mwColor = if (red) Color(0x55B03030) else Color(0x66D8D0FF)
    val horizonColor = if (red) Color(0xAAB04040) else Color(0xAA7FE0B0)
    val small = TextStyle(fontSize = 10.sp)
    val limit = when { hFovDeg > 70 -> 4.3f; hFovDeg > 40 -> 4.9f; else -> 5.5f }

    Canvas(Modifier.fillMaxSize()) {
        val pr = SkyProjector(rotation, correction, hFovDeg, size.width, size.height)
        val a = FloatArray(2); val b = FloatArray(2)
        val margin = size.width * 0.5f
        fun on(o: FloatArray) = o[0] > -margin && o[0] < size.width + margin && o[1] > -margin && o[1] < size.height + margin
        fun polyline(pts: Array<FloatArray>, color: Color, width: Float, closed: Boolean = false) {
            var have = false
            for (i in pts.indices) {
                val ok = pr.project(pts[i], b) && on(b)
                if (ok && have) drawLine(color, Offset(a[0], a[1]), Offset(b[0], b[1]), strokeWidth = width)
                have = ok; a[0] = b[0]; a[1] = b[1]
            }
            if (closed && pts.size > 2) {
                if (pr.project(pts.last(), a) && on(a) && pr.project(pts[0], b) && on(b)) drawLine(color, Offset(a[0], a[1]), Offset(b[0], b[1]), strokeWidth = width)
            }
        }
        // Milky Way outline.
        for (poly in scene.milkyWay) polyline(poly, mwColor, 1.4f, closed = true)
        // Horizon and compass points.
        polyline(scene.horizon, horizonColor, 2f, closed = true)
        for ((name, v) in scene.cardinals) if (pr.project(v, b) && on(b)) {
            drawText(text, name, Offset(b[0] - 6f, b[1] + 6f), small.copy(color = horizonColor, fontSize = 13.sp))
        }
        // Constellation figures.
        for (l in scene.lines) polyline(l, lineColor, 1.6f)
        // Stars.
        for (i in scene.stars.indices) {
            val m = scene.starMag[i]
            if (m > limit) continue
            if (!pr.project(scene.stars[i], b) || b[0] < 0 || b[1] < 0 || b[0] > size.width || b[1] > size.height) continue
            val r = (1.2f + (limit - m) * 1.1f).coerceAtLeast(1.2f)
            val col = if (red) Color(0xFFD04040) else Color(scene.starColor[i])
            drawCircle(col, r, Offset(b[0], b[1]))
            if (scene.starName[i].isNotEmpty() && m < 1.6f) drawText(text, scene.starName[i], Offset(b[0] + r + 4f, b[1] - 6f), small.copy(color = col.copy(alpha = 0.9f)))
        }
        // Constellation names.
        for ((k, lab) in scene.labels.withIndex()) {
            if (scene.labelRank[k] > (if (hFovDeg > 60) 2 else 3)) continue
            if (pr.project(lab.second, b) && b[0] in 0f..size.width && b[1] in 0f..size.height) {
                drawText(text, lab.first.uppercase(), Offset(b[0] - 20f, b[1]), small.copy(color = labelColor, letterSpacing = 1.5.sp))
            }
        }
        // Moon, planets, Milky Way core.
        for ((name, v, color) in scene.bodies) {
            if (!pr.project(v, b) || b[0] < -20 || b[1] < -20 || b[0] > size.width + 20 || b[1] > size.height + 20) continue
            val c = if (red) Color(0xFFE05050) else color
            if (name == "Moon") drawCircle(c, 12f, Offset(b[0], b[1]), style = Stroke(2.5f))
            else if (name == "Milky Way core") drawCircle(c, 16f, Offset(b[0], b[1]), style = Stroke(1.5f))
            else drawCircle(c, 5f, Offset(b[0], b[1]))
            drawText(text, name, Offset(b[0] + 12f, b[1] + 4f), small.copy(color = c, fontSize = 11.sp))
        }
    }
}

private fun buildScene(cat: SkyCatalog, lat: Double, lon: Double): SkyScene {
    val now = System.currentTimeMillis()
    fun enu(eq: RaDec): FloatArray {
        val h = Ephemeris.altAz(eq, now, lat, lon)
        val alt = Math.toRadians(h.altDeg + Ephemeris.refraction(h.altDeg))
        val az = Math.toRadians(h.azDeg)
        return floatArrayOf((Math.cos(alt) * Math.sin(az)).toFloat(), (Math.cos(alt) * Math.cos(az)).toFloat(), Math.sin(alt).toFloat())
    }
    fun enuH(h: AltAz): FloatArray {
        val alt = Math.toRadians(h.altDeg); val az = Math.toRadians(h.azDeg)
        return floatArrayOf((Math.cos(alt) * Math.sin(az)).toFloat(), (Math.cos(alt) * Math.cos(az)).toFloat(), Math.sin(alt).toFloat())
    }
    val stars = Array(cat.stars.size) { enu(cat.stars[it].pos) }
    val mags = FloatArray(cat.stars.size) { cat.stars[it].mag }
    val colors = IntArray(cat.stars.size) { bvColor(cat.stars[it].bv) }
    val names = Array(cat.stars.size) { cat.stars[it].name }
    val lines = cat.lines.map { l -> Array(l.points.size) { enu(l.points[it]) } }
    val labels = cat.labels.map { it.name to enu(it.pos) }
    val ranks = IntArray(cat.labels.size) { cat.labels[it].rank }
    val mw = cat.milkyWay.map { poly -> Array(poly.size) { enu(poly[it]) } }
    val bodies = ArrayList<Triple<String, FloatArray, Color>>()
    bodies.add(Triple("Moon", enu(Ephemeris.moon(now)), Color(0xFFEDEDED)))
    bodies.add(Triple("Milky Way core", enu(Ephemeris.GALACTIC_CENTER), Color(0xFFFFD27A)))
    for (p in Planets.VISIBLE) bodies.add(Triple(p.label, enu(Planets.position(p, now)), Color(0xFFFFB0E0)))
    val horizon = Array(72) { enuH(AltAz(0.0, it * 5.0)) }
    val cardinals = listOf("N" to 0.0, "NE" to 45.0, "E" to 90.0, "SE" to 135.0, "S" to 180.0, "SW" to 225.0, "W" to 270.0, "NW" to 315.0)
        .map { (n, az) -> n to enuH(AltAz(0.0, az)) }
    return SkyScene(stars, mags, colors, names, lines, labels, ranks, mw, bodies, horizon, cardinals)
}

/** Approximate star colour from the B−V index. */
private fun bvColor(bv: Float): Int {
    val t = ((bv + 0.3f) / 2.0f).coerceIn(0f, 1f)
    val r = (170 + 85 * t).toInt().coerceIn(0, 255)
    val g = (200 + 30 * (1 - kotlin.math.abs(t - 0.4f) * 2)).toInt().coerceIn(150, 255)
    val b = (255 - 140 * t).toInt().coerceIn(0, 255)
    return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
}
