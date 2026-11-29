package app.starfollower.processing

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.nio.file.Files

/**
 * Full 12 MP (OnePlus 9 Pro main camera RAW size) pipeline under a phone-like heap. Run with
 * SF_HEAVY=1; the test JVM is capped at 512 MB like android:largeHeap on the device.
 */
class FullResolutionTest {
    @Test
    fun twelveMegapixelSessionFitsInPhoneHeap() {
        assumeTrue(System.getenv("SF_HEAVY") != null)
        val w = 4000; val h = 3000
        val sky = SyntheticSky(w, h, nStars = 1500)
        val dir = Files.createTempDirectory("sf12").toFile()
        val rt = Runtime.getRuntime()
        println("max heap ${rt.maxMemory() / 1048576} MB")
        val frames = (0 until 6).map { k ->
            val f = File(dir, "raw_$k.raw16")
            RawFile.write(f, sky.render(k * 0.05, k * 1.5, k * -0.7, noise = 0.01, ground = true, frameSeed = k))
            FrameRecord(k, f, sky.meta)
        }
        System.gc()
        var t = System.nanoTime()
        val res = StackPipeline(File(dir, "work"), StackConfig()).run(frames, emptyList(), null)
        println("stack: %.1f s, used ${res.usedFrames}, heap used ${(rt.totalMemory() - rt.freeMemory()) / 1048576} MB".format((System.nanoTime() - t) / 1e9))
        res.log.forEach { println("  $it") }
        t = System.nanoTime()
        val dev = Develop.run(res.master, ColorCalibration(), null, res.skyCells, res.cellsW, res.cellsH, DevelopParams(starReduction = 0.3f))
        println("develop: %.1f s, %dx%d".format((System.nanoTime() - t) / 1e9, dev.display.width, dev.display.height))
        dir.deleteRecursively()
    }
}
