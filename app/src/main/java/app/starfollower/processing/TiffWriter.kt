package app.starfollower.processing

import java.io.BufferedOutputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * Minimal little-endian TIFF/DNG writer (single IFD, single strip, uncompressed).
 * Used for 16-bit linear TIFFs and for stacked-RAW DNGs (CFA data at 16-bit precision, so the
 * extra bit depth gained by stacking is kept — Camera2's DngCreator is limited to the sensor's
 * native white level).
 */
class TiffWriter {
    private class Entry(val tag: Int, val type: Int, val count: Int, val data: ByteArray)

    private val entries = ArrayList<Entry>()

    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)

    fun short(tag: Int, vararg v: Int) = apply {
        val b = le(2 * v.size); v.forEach { b.putShort(it.toShort()) }; entries.add(Entry(tag, 3, v.size, b.array()))
    }
    fun long(tag: Int, vararg v: Long) = apply {
        val b = le(4 * v.size); v.forEach { b.putInt(it.toInt()) }; entries.add(Entry(tag, 4, v.size, b.array()))
    }
    fun bytes(tag: Int, vararg v: Int) = apply { entries.add(Entry(tag, 1, v.size, ByteArray(v.size) { v[it].toByte() })) }
    fun ascii(tag: Int, s: String) = apply { val a = (s + "\u0000").toByteArray(Charsets.US_ASCII); entries.add(Entry(tag, 2, a.size, a)) }
    fun rational(tag: Int, vararg v: Double) = apply {
        val b = le(8 * v.size); v.forEach { val (n, d) = toRational(it, false); b.putInt(n.toInt()); b.putInt(d.toInt()) }
        entries.add(Entry(tag, 5, v.size, b.array()))
    }
    fun srational(tag: Int, vararg v: Double) = apply {
        val b = le(8 * v.size); v.forEach { val (n, d) = toRational(it, true); b.putInt(n.toInt()); b.putInt(d.toInt()) }
        entries.add(Entry(tag, 10, v.size, b.array()))
    }

    private fun toRational(v: Double, signed: Boolean): Pair<Long, Long> {
        val d = 1_000_000L
        val max = if (signed) Int.MAX_VALUE.toLong() else 0xFFFFFFFFL
        var den = d
        var num = (v * den).roundToLong()
        while (kotlin.math.abs(num) > max && den > 1) { den /= 10; num = (v * den).roundToLong() }
        return Pair(num, den)
    }
    private fun Double.roundToLong() = kotlin.math.round(this).toLong()

    /** Writes header + IFD + [pixelBytes] bytes produced by [pixels] (the single strip). */
    fun write(out: OutputStream, width: Int, height: Int, pixelBytes: Long, pixels: (OutputStream) -> Unit) {
        val bos = BufferedOutputStream(out, 1 shl 20)
        // Layout: header(8) | IFD | external values | pixel strip.
        val tmpEntries = entries.toMutableList()
        // Placeholders for strip offset/byte count (filled in after layout).
        tmpEntries.removeAll { it.tag == 273 || it.tag == 279 }
        tmpEntries.add(Entry(273, 4, 1, ByteArray(4)))
        tmpEntries.add(Entry(279, 4, 1, le(4).putInt(pixelBytes.toInt()).array()))
        tmpEntries.sortBy { it.tag }
        val ifdSize = 2 + tmpEntries.size * 12 + 4
        var extOffset = 8 + ifdSize
        val extOffsets = IntArray(tmpEntries.size)
        for ((i, e) in tmpEntries.withIndex()) {
            if (e.data.size > 4) { extOffsets[i] = extOffset; extOffset += e.data.size + (e.data.size and 1) }
        }
        val stripOffset = extOffset
        val header = le(8)
        header.put('I'.code.toByte()); header.put('I'.code.toByte()); header.putShort(42); header.putInt(8)
        bos.write(header.array())
        val ifd = le(ifdSize)
        ifd.putShort(tmpEntries.size.toShort())
        for ((i, e) in tmpEntries.withIndex()) {
            ifd.putShort(e.tag.toShort()); ifd.putShort(e.type.toShort()); ifd.putInt(e.count)
            if (e.tag == 273) ifd.putInt(stripOffset)
            else if (e.data.size > 4) ifd.putInt(extOffsets[i])
            else { val v = ByteArray(4); e.data.copyInto(v); ifd.put(v) }
        }
        ifd.putInt(0)
        bos.write(ifd.array())
        for (e in tmpEntries) if (e.data.size > 4) { bos.write(e.data); if (e.data.size and 1 == 1) bos.write(0) }
        pixels(bos)
        bos.flush()
        @Suppress("UNUSED_VARIABLE") val unused = width + height
    }

    companion object {
        /** 16-bit RGB TIFF of a [0,1] image (linear or display-referred). */
        fun writeRgb16(out: OutputStream, img: RgbImage, software: String = "StarFollower", scale: Float = 1f) {
            val w = img.width; val h = img.height
            TiffWriter()
                .long(256, w.toLong()).long(257, h.toLong())
                .short(258, 16, 16, 16).short(259, 1).short(262, 2)
                .short(274, 1).short(277, 3).long(278, h.toLong()).short(284, 1)
                .ascii(305, software)
                .write(out, w, h, w.toLong() * h * 6) { os ->
                    val row = le16(w * 6)
                    for (y in 0 until h) {
                        row.clear()
                        for (x in 0 until w) {
                            val i = y * w + x
                            row.putShort(q16(img.r[i] * scale)); row.putShort(q16(img.g[i] * scale)); row.putShort(q16(img.b[i] * scale))
                        }
                        os.write(row.array())
                    }
                }
        }

        /**
         * Stacked-RAW DNG: CFA data in [0,1] written with black 0 / white 65535, plus the
         * camera's colour matrices, so any raw converter can develop the stack.
         */
        fun writeDng(
            out: OutputStream, cfa: CfaImage, cal: ColorCalibration, neutral: FloatArray?,
            make: String, model: String, exposureSec: Double, iso: Int, orientation: Int = 1,
        ) {
            val w = cfa.width; val h = cfa.height
            val pattern = IntArray(4) { cfa.cfa.colorAtTile(it) }
            val t = TiffWriter()
                .long(254, 0).long(256, w.toLong()).long(257, h.toLong())
                .short(258, 16).short(259, 1).short(262, if (cfa.cfa == CfaPattern.MONO) 34892 else 32803)
                .ascii(271, make).ascii(272, model)
                .short(274, orientation).short(277, 1).long(278, h.toLong()).short(284, 1)
                .ascii(305, "StarFollower stack")
                .rational(33434, exposureSec)
                .short(34855, iso.coerceIn(1, 65535))
                .bytes(50706, 1, 4, 0, 0).bytes(50707, 1, 1, 0, 0)
                .ascii(50708, "$make $model")
                .long(50714, 0).long(50717, 65535)
            if (cfa.cfa != CfaPattern.MONO) {
                t.short(33421, 2, 2).bytes(33422, *pattern).bytes(50710, 0, 1, 2).short(50711, 1)
            }
            cal.colorMatrix1?.let { m -> t.srational(50721, *m.map { it.toDouble() }.toDoubleArray()) }
            cal.colorMatrix2?.let { m -> t.srational(50722, *m.map { it.toDouble() }.toDoubleArray()) }
            neutral?.let { n -> t.rational(50728, *n.map { it.toDouble() }.toDoubleArray()) }
            if (cal.colorMatrix1 != null) t.short(50778, cal.illuminant1)
            if (cal.colorMatrix2 != null) t.short(50779, cal.illuminant2)
            cal.forwardMatrix1?.let { m -> t.srational(50964, *m.map { it.toDouble() }.toDoubleArray()) }
            cal.forwardMatrix2?.let { m -> t.srational(50965, *m.map { it.toDouble() }.toDoubleArray()) }
            t.write(out, w, h, w.toLong() * h * 2) { os ->
                val row = le16(w * 2)
                for (y in 0 until h) {
                    row.clear()
                    for (x in 0 until w) row.putShort(q16(cfa.data[y * w + x]))
                    os.write(row.array())
                }
            }
        }

        private fun le16(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
        private fun q16(v: Float): Short = (if (v.isNaN()) 0 else (v * 65535f).roundToInt().coerceIn(0, 65535)).toShort()
    }
}
