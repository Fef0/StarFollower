package app.starfollower.processing

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files
import kotlin.random.Random

class DrizzleTest {

    /** Undersampled stars + sub-pixel drift between frames: drizzle must resolve them better than upscaling the stack. */
    @Test
    fun drizzleSharperThanUpscaledStack() {
        val w = 480; val h = 360
        val sky = SyntheticSky(w, h, nStars = 260, seed = 3)
        val dir = Files.createTempDirectory("sfdrz").toFile()
        val rnd = Random(5)
        val frames = (0 until 16).map { k ->
            val raw = sky.render(0.0, rnd.nextDouble(0.0, 4.0), rnd.nextDouble(0.0, 4.0), noise = 0.003, sigmaPx = 0.65, frameSeed = 300 + k)
            val f = File(dir, "raw_$k.raw16"); RawFile.write(f, raw)
            FrameRecord(k, f, sky.meta.copy(timestampNs = k * 1_000_000_000L))
        }
        val pipe = StackPipeline(File(dir, "work"), StackConfig(foreground = ForegroundMode.SKY_ONLY, rejectBadFrames = false))
        val res = pipe.run(frames, emptyList(), null)
        assertEquals(16, pipe.drizzleInputs.size)

        val t0 = System.nanoTime()
        val dz = Drizzle(scale = 2f, pixfrac = Drizzle.pixfracFor(16)).run(pipe.drizzleInputs, res.master, null, 1f, null, 0, 0, File(dir, "drz"))
        println("drizzle ${dz.width}x${dz.height} pixfrac ${dz.pixfrac} in ${(System.nanoTime() - t0) / 1e6} ms")
        assertEquals(w * 2, dz.width); assertEquals(h * 2, dz.height)
        val full = dz.readBand(0, dz.height)
        assertTrue("NaN in output", full.g.none { it.isNaN() })

        // Upscaled stack for comparison: demosaic + bilinear ×2.
        val rgb = Debayer.mhc(res.master)
        val up = FloatArray(dz.width * dz.height) { i ->
            val x = (i % dz.width + 0.5) / 2 - 0.5; val y = (i / dz.width + 0.5) / 2 - 0.5
            val x0 = x.toInt().coerceIn(0, w - 2); val y0 = y.toInt().coerceIn(0, h - 2)
            val fx = (x - x0).toFloat().coerceIn(0f, 1f); val fy = (y - y0).toFloat().coerceIn(0f, 1f)
            (rgb.g[y0 * w + x0] * (1 - fx) + rgb.g[y0 * w + x0 + 1] * fx) * (1 - fy) + (rgb.g[(y0 + 1) * w + x0] * (1 - fx) + rgb.g[(y0 + 1) * w + x0 + 1] * fx) * fy
        }
        val p = StarDetector.Params(maxStars = 120, border = 16)
        val fD = StarDetector.medianFwhm(StarDetector.detect(full.g, dz.width, dz.height, p))
        val fU = StarDetector.medianFwhm(StarDetector.detect(up, dz.width, dz.height, p))
        println("FWHM (output px): drizzle=$fD upscaled=$fU")
        assertTrue("drizzle $fD vs upscaled $fU", fD < fU * 0.92)

        // Flux / background conservation.
        val bgD = Stats.medianSigma(full.g).first; val bgU = Stats.medianSigma(up).first
        assertEquals(bgU.toDouble(), bgD.toDouble(), 0.004)

        // Band development with the globals of the normal development covers the whole image.
        val dev = Develop.run(res.master, ColorCalibration(), null, null, 0, 0, DevelopParams())
        var rows = 0
        DrizzleDevelop.run(dz, dev.globals!!, DevelopParams(), null, 0, 0, bandRows = 100) { y0, n, argb ->
            assertEquals(rows, y0); assertEquals(n * dz.width, argb.size); rows += n
        }
        assertEquals(dz.height, rows)
        dir.deleteRecursively()
    }
}

class SkyTest {
    @Test
    fun planetsAtKnownOppositions() {
        // Opposition: elongation from the Sun ≈ 180°.
        fun elong(p: app.starfollower.astro.Planets.Planet, ms: Long) =
            app.starfollower.astro.Ephemeris.angularDistance(app.starfollower.astro.Planets.position(p, ms), app.starfollower.astro.Ephemeris.sun(ms))
        val jupiter = 1_768_003_200_000L   // 2026-01-10
        val mars = 1_737_028_800_000L      // 2025-01-16
        val saturn = 1_758_412_800_000L    // 2025-09-21
        println("elongations: J=${elong(app.starfollower.astro.Planets.Planet.JUPITER, jupiter)} M=${elong(app.starfollower.astro.Planets.Planet.MARS, mars)} S=${elong(app.starfollower.astro.Planets.Planet.SATURN, saturn)}")
        assertTrue(elong(app.starfollower.astro.Planets.Planet.JUPITER, jupiter) > 177)
        assertTrue(elong(app.starfollower.astro.Planets.Planet.MARS, mars) > 175)
        assertTrue(elong(app.starfollower.astro.Planets.Planet.SATURN, saturn) > 175)
        // Venus never strays more than ~47° from the Sun.
        for (k in 0 until 40) {
            val ms = 1_700_000_000_000L + k * 20L * 86_400_000L
            assertTrue(elong(app.starfollower.astro.Planets.Planet.VENUS, ms) < 48)
        }
    }

    @Test
    fun catalogParsesAndProjectorCentres() {
        val f = listOf(File("src/main/assets/sky.txt"), File("app/src/main/assets/sky.txt")).first { it.exists() }
        val cat = app.starfollower.astro.SkyCatalog.parse(f.inputStream())
        assertTrue(cat.stars.size > 2000)
        assertTrue(cat.lines.size > 80)
        assertTrue(cat.labels.size in 88..89)
        val sirius = cat.stars.first { it.name == "Sirius" }
        assertEquals(-1.44f, sirius.mag, 0.01f)
        // Phone pointing due (magnetic) north at the horizon: device −Z → world +Y, device +Y → world +Z.
        // World = R·device: columns are device axes in world coordinates.
        val r = floatArrayOf(1f, 0f, 0f, 0f, 0f, -1f, 0f, 1f, 0f)
        val pr = app.starfollower.astro.SkyProjector(r, 0.0, 60.0, 1000f, 1000f)
        val out = FloatArray(2)
        assertTrue(pr.project(pr.enu(app.starfollower.astro.AltAz(0.0, 0.0)), out))
        assertEquals(500f, out[0], 0.5f); assertEquals(500f, out[1], 0.5f)
        // 10° up appears above centre; 10° east appears right of centre.
        pr.project(pr.enu(app.starfollower.astro.AltAz(10.0, 0.0)), out); assertTrue(out[1] < 500f)
        pr.project(pr.enu(app.starfollower.astro.AltAz(0.0, 10.0)), out); assertTrue(out[0] > 500f)
        // Behind the camera is not drawn.
        assertTrue(!pr.project(pr.enu(app.starfollower.astro.AltAz(0.0, 180.0)), out))
    }
}

class DrizzleBench {
    @Test
    fun bench() {
        if (System.getenv("SF_BENCH") == null) return
        val w = 1280; val h = 960
        val sky = SyntheticSky(w, h, nStars = 400, seed = 9)
        val dir = Files.createTempDirectory("sfbench").toFile()
        val rnd = Random(2)
        val frames = (0 until 24).map { k ->
            val raw = sky.render(0.0, rnd.nextDouble(0.0, 4.0), rnd.nextDouble(0.0, 4.0), noise = 0.003, sigmaPx = 0.8, frameSeed = 50 + k)
            val f = File(dir, "raw_$k.raw16"); RawFile.write(f, raw)
            FrameRecord(k, f, sky.meta.copy(timestampNs = k * 1_000_000_000L))
        }
        val pipe = StackPipeline(File(dir, "work"), StackConfig(foreground = ForegroundMode.SKY_ONLY, rejectBadFrames = false))
        val res = pipe.run(frames, emptyList(), null)
        repeat(3) {
            val t0 = System.nanoTime()
            Drizzle(scale = 2f, pixfrac = 0.7f).run(pipe.drizzleInputs, res.master, null, 1f, null, 0, 0, File(dir, "drz")).delete()
            val ms = (System.nanoTime() - t0) / 1e6

            println("bench run $it: %.0f ms, %.1f ns per output pixel-frame (threads=${Parallel.threads})".format(ms, ms * 1e6 / (w * h * 4.0 * frames.size)))
        }
        dir.deleteRecursively()
    }
}
