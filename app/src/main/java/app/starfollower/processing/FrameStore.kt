package app.starfollower.processing

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import kotlin.math.roundToInt

/** Something the band stacker can read rows from. */
interface FrameSource {
    val width: Int
    val height: Int
    /** Reads rows [y0, y1) as normalised floats (NaN = no data) into [out] starting at index 0. */
    fun readRows(y0: Int, y1: Int, out: FloatArray)
}

/**
 * Float frames stored as 16-bit codes: code = round((v + OFFSET)·SCALE), code 0 = NaN.
 * Resolution 1/60000 of full scale (better than 4 extra bits over a 12-bit RAW) with headroom
 * for slightly negative dark-subtracted values. Half the size of float32 on disk.
 */
class EncodedFrameFile(val file: File, override val width: Int, override val height: Int) : FrameSource {

    override fun readRows(y0: Int, y1: Int, out: FloatArray) {
        val n = (y1 - y0) * width
        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
            raf.channel.read(buf, y0.toLong() * width * 2)
            buf.flip()
            val sb = buf.asShortBuffer()
            for (i in 0 until n) out[i] = decode(sb.get(i))
        }
    }

    fun readAll(): FloatArray = FloatArray(width * height).also { readRows(0, height, it) }

    companion object {
        const val OFFSET = 0.02f
        const val SCALE = 60000f

        fun encode(v: Float): Short =
            if (v.isNaN()) 0 else ((v + OFFSET) * SCALE).roundToInt().coerceIn(1, 65535).toShort()

        fun decode(s: Short): Float {
            val c = s.toInt() and 0xFFFF
            return if (c == 0) Float.NaN else c / SCALE - OFFSET
        }

        fun write(file: File, data: FloatArray, width: Int, height: Int): EncodedFrameFile {
            val buf = ByteBuffer.allocateDirect(data.size * 2).order(ByteOrder.LITTLE_ENDIAN)
            val sb = buf.asShortBuffer()
            for (v in data) sb.put(encode(v))
            buf.position(0).limit(data.size * 2)
            RandomAccessFile(file, "rw").use { raf ->
                raf.setLength(0)
                raf.channel.write(buf)
            }
            return EncodedFrameFile(file, width, height)
        }
    }
}

/** RAW_SENSOR frames stored verbatim (unsigned 16-bit little-endian). */
object RawFile {
    fun write(file: File, data: ShortArray) {
        val buf = ByteBuffer.allocateDirect(data.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        buf.asShortBuffer().put(data)
        buf.position(0).limit(data.size * 2)
        RandomAccessFile(file, "rw").use { raf -> raf.setLength(0); raf.channel.write(buf) }
    }

    fun read(file: File, size: Int, out: ShortArray = ShortArray(size)): ShortArray {
        RandomAccessFile(file, "r").use { raf ->
            val mb = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, size.toLong() * 2).order(ByteOrder.LITTLE_ENDIAN)
            mb.asShortBuffer().get(out, 0, size)
        }
        return out
    }
}

/** Raw dark frames read as calibrated (black-subtracted, normalised) data. */
class RawDarkSource(private val file: File, private val meta: FrameMeta) : FrameSource {
    override val width = meta.width
    override val height = meta.height
    override fun readRows(y0: Int, y1: Int, out: FloatArray) {
        val n = (y1 - y0) * width
        RandomAccessFile(file, "r").use { raf ->
            val buf = ByteBuffer.allocate(n * 2).order(ByteOrder.LITTLE_ENDIAN)
            raf.channel.read(buf, y0.toLong() * width * 2)
            buf.flip()
            val sb = buf.asShortBuffer()
            for (r in 0 until (y1 - y0)) {
                val y = y0 + r
                for (x in 0 until width) {
                    val i = r * width + x
                    val bl = meta.blackAt(x, y)
                    out[i] = ((sb.get(i).toInt() and 0xFFFF) - bl) / (meta.whiteLevel - bl)
                }
            }
        }
    }
}

/** Plain float32 file I/O for masters (stacked results kept for re-processing). */
object FloatFile {
    fun write(file: File, data: FloatArray) {
        val buf = ByteBuffer.allocateDirect(data.size * 4).order(ByteOrder.LITTLE_ENDIAN)
        buf.asFloatBuffer().put(data)
        buf.position(0).limit(data.size * 4)
        RandomAccessFile(file, "rw").use { raf -> raf.setLength(0); raf.channel.write(buf) }
    }

    fun read(file: File): FloatArray {
        RandomAccessFile(file, "r").use { raf ->
            val n = (raf.length() / 4).toInt()
            val mb = raf.channel.map(FileChannel.MapMode.READ_ONLY, 0, n.toLong() * 4).order(ByteOrder.LITTLE_ENDIAN)
            val out = FloatArray(n)
            mb.asFloatBuffer().get(out)
            return out
        }
    }
}
