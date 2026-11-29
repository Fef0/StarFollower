package app.starfollower.processing

import app.starfollower.astro.Ephemeris
import app.starfollower.astro.NpfRule
import app.starfollower.astro.SkyPlanner
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin

class ProcessingTest {

    private fun detectFull(sky: SyntheticSky, raw: ShortArray): List<Star> {
        val cal = FloatArray(sky.w * sky.h)
        Calibration.calibrate(raw, sky.meta, cal)
        val luma = Calibration.superpixelLuma(cal, sky.w, sky.h)
        return StarDetector.detect(luma, sky.w / 2, sky.h / 2)
            .map { it.copy(x = it.x * 2 + 0.5, y = it.y * 2 + 0.5) }
    }

    @Test
    fun detectsStarsWithSubpixelAccuracy() {
        val sky = SyntheticSky(800, 600)
        val stars = detectFull(sky, sky.render(0.0, 0.0, 0.0))
        assertTrue("found ${stars.size}", stars.size > 60)
        // Each bright detection should be close to a true star.
        var close = 0
        for (s in stars.take(40)) {
            val d = sky.stars.minOf { hypot(it.first - s.x, it.second - s.y) }
            if (d < 0.6) close++
        }
        assertTrue("close=$close", close >= 32)
    }

    @Test
    fun registrationRecoversRotationAndShift() {
        val sky = SyntheticSky(1000, 750)
        val ref = detectFull(sky, sky.render(0.0, 0.0, 0.0, frameSeed = 1))
        val rot = 0.4; val dx = 17.3; val dy = -9.6
        val tgt = detectFull(sky, sky.render(rot, dx, dy, frameSeed = 2))
        val r = Registration.register(ref, tgt, 1000, 750)
        assertNotNull(r)
        r!!
        // Check the mapping at several points against the true transform.
        val a = Math.toRadians(rot); val cx = 500.0; val cy = 375.0
        for ((x, y) in listOf(100.0 to 100.0, 900.0 to 650.0, 500.0 to 375.0, 200.0 to 600.0)) {
            val ex = cos(a) * (x - cx) - sin(a) * (y - cy) + cx + dx
            val ey = sin(a) * (x - cx) + cos(a) * (y - cy) + cy + dy
            val err = hypot(r.transform.mapX(x, y) - ex, r.transform.mapY(x, y) - ey)
            assertTrue("err=$err at ($x,$y) via ${r.method}", err < 0.35)
        }
        assertTrue(r.inliers >= 30)
    }

    @Test
    fun registrationWithPriorIsFastPath() {
        val sky = SyntheticSky(800, 600)
        val ref = detectFull(sky, sky.render(0.0, 0.0, 0.0, frameSeed = 1))
        val tgt = detectFull(sky, sky.render(0.05, 2.0, 1.0, frameSeed = 3))
        val r = Registration.register(ref, tgt, 800, 600, prior = Affine.IDENTITY)
        assertNotNull(r)
        assertTrue(r!!.method.startsWith("prior"))
    }

    @Test
    fun stackerRejectsOutliers() {
        val st = Stacker(StackMethod.WINSORIZED)
        val v = floatArrayOf(0.10f, 0.11f, 0.09f, 0.10f, 0.105f, 0.095f, 0.10f, 0.9f, 0.10f, 0.102f, 0.098f, 0.1f)
        val res = st.combine(StackMethod.WINSORIZED, v.copyOf(), FloatArray(v.size) { 1f }, v.size)
        assertEquals(0.1f, res, 0.005f)
        val ks = st.combine(StackMethod.KAPPA_SIGMA, v.copyOf(), FloatArray(v.size) { 1f }, v.size)
        assertEquals(0.1f, ks, 0.005f)
        val mean = st.combine(StackMethod.MEAN, v.copyOf(), FloatArray(v.size) { 1f }, v.size)
        assertTrue(mean > 0.15f)
    }

    @Test
    fun encodedFramesRoundTrip() {
        val dir = Files.createTempDirectory("sf").toFile()
        val data = floatArrayOf(-0.01f, 0f, 0.5f, 1f, Float.NaN, 0.123456f)
        val f = EncodedFrameFile.write(File(dir, "a.e16"), data, 3, 2)
        val back = f.readAll()
        for (i in data.indices) {
            if (data[i].isNaN()) assertTrue(back[i].isNaN()) else assertEquals(data[i], back[i], 2e-5f)
        }
        dir.deleteRecursively()
    }

    @Test
    fun onTheFlyCalibrationMatchesFullFrame() {
        val sky = SyntheticSky(200, 150)
        val hot = intArrayOf(10 * 200 + 20, 11 * 200 + 33, 75 * 200 + 101, 149 * 200 + 7, 0 * 200 + 5)
        val raw = sky.render(0.0, 0.0, 0.0, hotPixels = hot.toList())
        val dir = Files.createTempDirectory("sfcal").toFile()
        val f = File(dir, "r.raw16"); RawFile.write(f, raw)
        val dark = FloatArray(200 * 150) { (it % 7) * 0.001f }
        val full = FloatArray(200 * 150).also { Calibration.calibrate(raw, sky.meta, it, dark, 1f, hot.sortedArray()) }
        val src = CalibratedRawSource(f, sky.meta, dark, hot.sortedArray())
        for ((y0, y1) in listOf(0 to 150, 0 to 11, 11 to 76, 75 to 150, 9 to 12)) {
            val out = FloatArray((y1 - y0) * 200)
            src.readRows(y0, y1, out)
            for (i in out.indices) assertEquals("band $y0-$y1 idx $i", full[y0 * 200 + i], out[i], 1e-6f)
        }
        dir.deleteRecursively()
    }

    @Test
    fun hotPixelsFoundFromLights() {
        val sky = SyntheticSky(400, 300)
        val hot = listOf(150 * 400 + 200, 40 * 400 + 33, 250 * 400 + 301)
        val frames = (0 until 2).map { k ->
            val raw = sky.render(k * 0.3, k * 5.0, k * 3.0, hotPixels = hot, frameSeed = k + 10)
            FloatArray(400 * 300).also { Calibration.calibrate(raw, sky.meta, it) }
        }
        val found = Calibration.hotPixelsFromLights(frames, 400, 300, sky.cfa).toSet()
        assertTrue("found=$found", found.containsAll(hot))
        assertTrue("false positives: ${found.size}", found.size <= 6)
    }

    @Test
    fun fullPipelineImprovesSnrAndMergesForeground() {
        val w = 640; val h = 480
        val sky = SyntheticSky(w, h, nStars = 250)
        val dir = Files.createTempDirectory("sfpipe").toFile()
        val frames = (0 until 8).map { k ->
            val raw = sky.render(k * 0.15, k * 2.5, k * -1.2, noise = 0.01, ground = true, frameSeed = 100 + k)
            val f = File(dir, "raw_$k.raw16")
            RawFile.write(f, raw)
            FrameRecord(k, f, sky.meta.copy(timestampNs = k * 1_000_000_000L))
        }
        val pipe = StackPipeline(File(dir, "work"), StackConfig())
        val res = pipe.run(frames, emptyList(), null)
        println(res.log.joinToString("\n"))
        assertTrue("used ${res.usedFrames}", res.usedFrames >= 7)
        // Noise = robust spread of (image − noiseless truth) in the sky, single frame vs stack.
        val k = res.referenceIndex
        val truthRaw = sky.render(k * 0.15, k * 2.5, k * -1.2, noise = 0.0, ground = true, frameSeed = 1)
        val truth = FloatArray(w * h).also { Calibration.calibrate(truthRaw, sky.meta, it) }
        val single = FloatArray(w * h).also { Calibration.calibrate(RawFile.read(frames[k].rawFile, w * h), sky.meta, it) }
        fun patchSigma(d: FloatArray): Float {
            val vals = ArrayList<Float>()
            for (y in 40 until 300) for (x in 40 until 600) vals.add(d[y * w + x] - truth[y * w + x])
            return Stats.medianSigma(vals.toFloatArray()).second
        }
        val s1 = patchSigma(single); val s8 = patchSigma(res.master.data)
        println("sigma single=$s1 stacked=$s8")
        assertTrue("stack should be less noisy: $s1 vs $s8", s8 < s1 * 0.5f)
        // Ground should be classified as foreground (low sky weight) in the bottom rows.
        val cells = res.skyCells!!
        val bottom = (0 until res.cellsW).map { cells[(res.cellsH - 1) * res.cellsW + it] }.average()
        val top = (0 until res.cellsW).map { cells[it] }.average()
        println("sky weight top=$top bottom=$bottom")
        assertTrue(bottom < 0.5)
        assertTrue(top > 0.5)

        // Develop end to end (half-res for speed) and write outputs.
        val dev = Develop.run(res.master, ColorCalibration(), null, res.skyCells, res.cellsW, res.cellsH, DevelopParams(halfResolution = true))
        val argb = Stretch.toArgb(dev.display)
        assertEquals(dev.display.size, argb.size)
        val bos = ByteArrayOutputStream()
        TiffWriter.writeDng(bos, res.master, ColorCalibration(), floatArrayOf(0.5f, 1f, 0.6f), "Test", "Synthetic", 10.0, 1600)
        assertTrue(bos.size() > w * h * 2)
        dir.deleteRecursively()
    }

    @Test
    fun ephemerisSanity() {
        // J2000.0: GMST ≈ 280.46°.
        val j2000 = 946_728_000_000L
        assertEquals(280.46, Ephemeris.gmstDeg(j2000), 0.01)
        // June solstice 2026-06-21 08:24 UT: Sun declination ≈ +23.44°.
        val sol = 1_782_030_240_000L
        assertEquals(23.44, Ephemeris.sun(sol).decDeg, 0.05)
        // Alt/az round trip.
        val p = Ephemeris.GALACTIC_CENTER
        val hz = Ephemeris.altAz(p, sol, 45.0, 9.0)
        val back = Ephemeris.raDec(hz, sol, 45.0, 9.0)
        assertEquals(p.raDeg, back.raDeg, 1e-6)
        assertEquals(p.decDeg, back.decDeg, 1e-6)
        // A plan computes without crashing and finds darkness at mid latitude in winter.
        val plan = SkyPlanner.plan(1_796_000_000_000L, 41.0, 16.0)
        assertNotNull(plan.astroDusk)
    }

    @Test
    fun npfRuleForOnePlusMain() {
        // IMX789 binned 2.24 µm, f/1.8, ~6.9 mm real focal length.
        val t = NpfRule.maxExposureSec(1.8, 6.9, 2.24)
        assertTrue("t=$t", t in 8.0..12.0)
        assertTrue(abs(NpfRule.rule500(23.0) - 21.7) < 0.1)
    }

    @Test
    fun affineScaledCoordsRoundTrip() {
        val t = Affine(0.999, -0.02, 13.0, 0.02, 0.999, -4.0)
        val s = t.inScaledCoords(2.0, 0.5)
        val back = s.fromScaledCoords(2.0, 0.5)
        assertEquals(t.c, back.c, 1e-9); assertEquals(t.f, back.f, 1e-9)
        // ScaledTransform agrees with inScaledCoords.
        val st = ScaledTransform(t, 2.0, 0.5)
        assertEquals(s.mapX(100.0, 50.0), st.mapX(100.0, 50.0), 1e-9)
    }
}
