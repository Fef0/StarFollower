package app.starfollower.processing

import org.junit.Assume.assumeTrue
import org.junit.Test
import java.awt.image.BufferedImage
import java.io.File
import javax.imageio.ImageIO

/** Develops a master pulled from a device (set -Dsf.master=path,w,h). Skipped otherwise. */
class DebugDevelopTest {
    @Test
    fun developPulledMaster() {
        val spec = System.getProperty("sf.master") ?: System.getenv("SF_MASTER")
        assumeTrue(spec != null)
        val (path, ws, hs) = spec!!.split(",")
        val w = ws.toInt(); val h = hs.toInt()
        val data = FloatFile.read(File(path))
        println("master min=${data.min()} max=${data.max()} nan=${data.count { it.isNaN() }}")
        val img = CfaImage(w, h, CfaPattern.RGGB, data)
        val dev = Develop.run(img, ColorCalibration(), floatArrayOf(1f, 1f, 1f), null, 0, 0, DevelopParams(gradientDegree = 3))
        dev.log.forEach { println(it) }
        val cx = w / 2; val cy = h / 2
        for (dy in listOf(-100, 0, 100)) {
            val i = (cy + dy) * w + cx
            println("display at ($cx,${cy + dy}) = ${dev.display.r[i]}, ${dev.display.g[i]}, ${dev.display.b[i]} raw=${data[i]}")
        }
        val argb = Stretch.toArgb(dev.display)
        val bi = BufferedImage(w, h, BufferedImage.TYPE_INT_RGB)
        bi.setRGB(0, 0, w, h, argb, 0, w)
        ImageIO.write(bi, "png", File(File(path).parentFile, "dev.png"))
    }
}
