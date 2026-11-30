package app.starfollower.processing

import java.io.File
import kotlin.math.max

enum class ForegroundMode(val label: String) {
    /** Sky aligned on stars, foreground stacked unaligned, merged by the segmenter. */
    AUTO_MERGE("Sky + foreground"),
    /** Everything aligned on stars (no foreground in frame, or a tracking mount). */
    SKY_ONLY("Sky only"),
    /** No alignment at all (tracking mount, or foreground-priority shots). */
    NO_ALIGN("No alignment"),
}

/** One captured light frame and everything measured about it. */
class FrameRecord(
    val index: Int,
    val rawFile: File,
    val meta: FrameMeta,
) {
    var stars: List<Star> = emptyList()
    var background = 0f
    var noise = 0f
    var fwhm = Double.NaN
    var transform: Transform2D? = null
    var inliers = 0
    var rejected = false
    var rejectReason: String? = null
    var calibratedFile: File? = null
    var alignedFile: File? = null
    /** Frame flagged by the motion sensor during exposure (tripod bumped). */
    var motionFlag = false
}

/** Camera2 lens shading gain map: rows × cols × 4 gains [R, Geven, Godd, B]. */
class ShadingMap(val cols: Int, val rows: Int, val gains: FloatArray)

enum class AlignMode { STARS, DISK_CENTROID }

data class StackConfig(
    val method: StackMethod = StackMethod.AUTO,
    val alignMode: AlignMode = AlignMode.STARS,
    val kappaLow: Float = 3f,
    val kappaHigh: Float = 2.5f,
    val foreground: ForegroundMode = ForegroundMode.AUTO_MERGE,
    val rejectBadFrames: Boolean = true,
    val hotPixelRepair: Boolean = true,
    val applyLensShading: Boolean = true,
    val shadingStrength: Float = 1f,
    val weightFrames: Boolean = true,
    val kernel: Warp.Kernel = Warp.Kernel.BICUBIC,
    /** Lucky imaging: keep only the sharpest fraction of frames (1 = keep all). */
    val keepBestFraction: Float = 1f,
    val keepWorkFiles: Boolean = false,
)

class StackResult(
    val master: CfaImage,
    /** Per-cell sky weights from the segmenter (null when not merged). */
    val skyCells: FloatArray?,
    val cellsW: Int,
    val cellsH: Int,
    val usedFrames: Int,
    val totalFrames: Int,
    val referenceIndex: Int,
    val totalExposureSec: Double,
    val log: List<String>,
)

/**
 * The full multi-frame pipeline (calibrate → measure → reject → register → warp → robust stack
 * → sky/foreground merge → flat-field). Pure JVM code; the Android layer only feeds frames.
 */
class StackPipeline(
    private val workDir: File,
    private val config: StackConfig,
    private val progress: (stage: String, fraction: Float) -> Unit = { _, _ -> },
) {
    private val log = ArrayList<String>()
    private fun note(s: String) { log.add(s) }

    /** The master dark built from [run]'s dark frames (to store in the dark library). */
    var builtMasterDark: FloatArray? = null
        private set

    /** The frames that went into the stack, as drizzle inputs (valid after [run], until the RAWs are deleted). */
    var drizzleInputs: List<DrizzleInput> = emptyList()
        private set

    fun run(frames: List<FrameRecord>, darks: List<Pair<File, FrameMeta>>, shading: ShadingMap?,
            masterDarkOverride: FloatArray? = null): StackResult {
        require(frames.isNotEmpty()) { "No frames" }
        workDir.mkdirs()
        val meta0 = frames[0].meta
        val w = meta0.width; val h = meta0.height
        val cfa = meta0.cfa

        // 1. Master dark and hot pixel map.
        var masterDark: FloatArray? = masterDarkOverride?.takeIf { it.size == w * h }
        if (masterDark != null) note("Master dark from library")
        if (masterDark == null && darks.isNotEmpty()) {
            progress("Building master dark", 0f)
            val method = if (darks.size >= 3) StackMethod.MEDIAN else StackMethod.MEAN
            masterDark = Stacker(method).stack(darks.map { RawDarkSource(it.first, it.second) }) { progress("Building master dark", it) }
            builtMasterDark = masterDark
            note("Master dark from ${darks.size} frames")
        }
        var hot: IntArray? = null
        if (config.hotPixelRepair && masterDark != null) {
            hot = Calibration.hotPixelsFromDark(masterDark)
            note("Hot pixels (dark): ${hot.size}")
        }

        // 2. Calibrate every frame, measure stars and background.
        if (config.hotPixelRepair && hot == null && frames.size >= 2) {
            hot = hotPixelsFromLights(frames.take(2), w, h, cfa)
            note("Hot pixels (lights): ${hot.size}")
        }
        calDark = masterDark; calHot = hot
        calibrateAll(frames, w, h, masterDark, hot)

        // 3. Frame rejection on star count, FWHM and sky brightness (clouds, wind, headlights).
        val align = config.foreground != ForegroundMode.NO_ALIGN
        if (config.rejectBadFrames && frames.size >= 4) {
            val counts = frames.map { it.stars.size.toFloat() }.toFloatArray()
            val medCount = Stats.medianInPlace(counts.copyOf())
            val fw = frames.map { it.fwhm }.filter { !it.isNaN() }.map { it.toFloat() }.toFloatArray()
            val medFwhm = if (fw.isEmpty()) Float.NaN else Stats.medianInPlace(fw.copyOf())
            val bgs = frames.map { it.background }.toFloatArray()
            val medBg = Stats.medianInPlace(bgs.copyOf())
            val noises = frames.map { it.noise }.toFloatArray()
            val medNoise = Stats.medianInPlace(noises.copyOf())
            for (f in frames) {
                when {
                    f.motionFlag -> reject(f, "moved during exposure")
                    align && config.alignMode == AlignMode.STARS && medCount >= MIN_STARS_TO_ALIGN && f.stars.size < 0.4f * medCount -> reject(f, "few stars (${f.stars.size})")
                    align && config.alignMode == AlignMode.STARS && !medFwhm.isNaN() && !f.fwhm.isNaN() && f.fwhm > 1.6 * medFwhm -> reject(f, "blurred (FWHM %.1f)".format(f.fwhm))
                    f.background > medBg + 8 * max(medNoise, 1e-5f) && f.background > 1.5f * medBg -> reject(f, "bright sky (light/cloud)")
                }
            }
        }
        if (config.keepBestFraction < 1f) {
            val live = frames.filter { !it.rejected }
            val keepN = max(1, (live.size * config.keepBestFraction).toInt())
            live.sortedBy { if (it.fwhm.isNaN()) Double.MAX_VALUE else it.fwhm }.drop(keepN).forEach { reject(it, "lucky-imaging cut") }
        }
        var live = frames.filter { !it.rejected }
        if (live.isEmpty()) { frames.forEach { it.rejected = false }; live = frames }

        // 4. Reference = sharpest frame with many stars (or the sharpest disk).
        val ref = if (config.alignMode == AlignMode.DISK_CENTROID) live.minBy { if (it.fwhm.isNaN()) Double.MAX_VALUE else it.fwhm }
        else live.maxBy { f -> f.stars.size / max(1.0, if (f.fwhm.isNaN()) 10.0 else f.fwhm).let { it * it } }
        note("Reference frame #${ref.index} (${ref.stars.size} stars, FWHM %.2f)".format(ref.fwhm))

        // 5. Register (ordered by distance in time from the reference, chaining priors).
        val alignable = config.alignMode == AlignMode.DISK_CENTROID || ref.stars.size >= MIN_STARS_TO_ALIGN
        if (align && !alignable) {
            note("Only ${ref.stars.size} stars detected — stacking without alignment (landscape / cloudy sky)")
            live.forEach { it.transform = Affine.IDENTITY }
        }
        if (align && alignable) {
            ref.transform = Affine.IDENTITY
            val byIndex = live.sortedBy { it.index }
            val refPos = byIndex.indexOf(ref)
            for (dir in listOf(-1, 1)) {
                var prior: Transform2D? = Affine.IDENTITY
                var i = refPos + dir
                while (i in byIndex.indices) {
                    val f = byIndex[i]
                    if (config.alignMode == AlignMode.DISK_CENTROID) {
                        val a = ref.stars[0]; val b = f.stars[0]
                        f.transform = Affine(1.0, 0.0, b.x - a.x, 0.0, 1.0, b.y - a.y); f.inliers = 1
                        i += dir; continue
                    }
                    val r = Registration.register(ref.stars, f.stars, w, h, prior = prior)
                    if (r == null) reject(f, "registration failed")
                    else { f.transform = r.transform; f.inliers = r.inliers; prior = r.transform }
                    i += dir
                }
            }
            live = live.filter { !it.rejected }
        }
        note("Using ${live.size}/${frames.size} frames")

        // 6. Warp + segmentation statistics.
        val merge = config.foreground == ForegroundMode.AUTO_MERGE && align && live.size >= 4
        val seg = if (merge) SkySegmenter(w, h, cell = 32) else null
        warpAll(live, w, h, align, seg)

        // 7. Robust stacking.
        val weights = if (config.weightFrames) {
            val ws = live.map { 1f / max(1e-10f, it.noise * it.noise) }
            val mx = ws.max(); FloatArray(live.size) { ws[it] / mx }
        } else null
        drizzleInputs = live.mapIndexed { k, f ->
            DrizzleInput(rawSource(f), if (align) f.transform else null, weights?.get(k) ?: 1f, f.noise)
        }
        val stacker = Stacker(config.method, config.kappaLow, config.kappaHigh)
        val sky = stacker.stack(live.map { f -> f.alignedFile?.let { EncodedFrameFile(it, w, h) } ?: rawSource(f) }, weights) { progress("Stacking sky", it) }
        var skyCells: FloatArray? = null
        val master = sky
        if (seg != null) {
            val ground = stacker.stack(live.map { rawSource(it) }, weights) { progress("Stacking foreground", it) }
            skyCells = seg.skyWeightCells()
            seg.blendInto(skyCells, master, ground)
            val groundFrac = skyCells.count { it < 0.5f }.toFloat() / skyCells.size
            note("Foreground detected in %.0f%% of the frame".format(groundFrac * 100))
        }
        // Fill remaining NaN (edges outside every aligned frame) with the unaligned reference.
        if (master.any { it.isNaN() }) {
            val refCal = calibratedFrame(ref, w, h)
            for (i in master.indices) if (master[i].isNaN()) master[i] = refCal[i]
        }

        val img = CfaImage(w, h, cfa, master)
        if (config.applyLensShading && shading != null) {
            Calibration.applyShadingMap(img, shading.gains, shading.cols, shading.rows, config.shadingStrength)
            note("Lens shading flat applied (${shading.cols}×${shading.rows})")
        }

        if (!config.keepWorkFiles) for (f in frames) f.alignedFile?.delete()
        val totalExp = live.sumOf { it.meta.exposureNs } / 1e9
        progress("Stacked", 1f)
        return StackResult(img, skyCells, seg?.gw ?: 0, seg?.gh ?: 0, live.size, frames.size, ref.index, totalExp, log)
    }

    private fun hotPixelsFromLights(sample: List<FrameRecord>, w: Int, h: Int, cfa: CfaPattern): IntArray {
        val raw = ShortArray(w * h)
        val cals = sample.map { f ->
            RawFile.read(f.rawFile, w * h, raw)
            FloatArray(w * h).also { Calibration.calibrate(raw, f.meta, it) }
        }
        return Calibration.hotPixelsFromLights(cals, w, h, cfa)
    }

    private fun calibrateAll(frames: List<FrameRecord>, w: Int, h: Int, dark: FloatArray?, hot: IntArray?) {
        val raw = ShortArray(w * h)
        val cal = FloatArray(w * h)
        val lumaW = w / 2; val lumaH = h / 2
        val luma = FloatArray(lumaW * lumaH)
        for ((k, f) in frames.withIndex()) {
            progress("Calibrating", k.toFloat() / frames.size)
            RawFile.read(f.rawFile, w * h, raw)
            Calibration.calibrate(raw, f.meta, cal, dark, 1f, hot)
            Calibration.superpixelLuma(cal, w, h, luma)
            val bg = BackgroundMap.estimate(luma, lumaW, lumaH, cell = 64)
            f.background = bg.globalLevel
            f.noise = bg.globalSigma
            if (config.alignMode == AlignMode.DISK_CENTROID) {
                // Moon / planet: one "star" at the disk centroid; FWHM slot holds 1/sharpness
                // so that "smaller is better" holds for lucky-imaging selection.
                val (cx, cy, sharp) = LuckyImaging.centroidAndSharpness(luma, lumaW, lumaH, bg.globalLevel)
                f.stars = listOf(Star(cx * 2 + 0.5, cy * 2 + 0.5, 1.0, 1f, 1.0, 100f))
                f.fwhm = if (sharp > 0) 1.0 / sharp else Double.NaN
                continue
            }
            // Star positions in full-resolution CFA coordinates.
            f.stars = StarDetector.detect(luma, lumaW, lumaH, StarDetector.Params(maxStars = 250), bg)
                .map { it.copy(x = it.x * 2 + 0.5, y = it.y * 2 + 0.5, fwhm = it.fwhm * 2) }
            f.fwhm = StarDetector.medianFwhm(f.stars)
        }
    }

    // Calibration inputs kept for on-the-fly calibration (no calibrated copies on disk).
    private var calDark: FloatArray? = null
    private var calHot: IntArray? = null

    private fun rawSource(f: FrameRecord) = CalibratedRawSource(f.rawFile, f.meta, calDark, calHot)

    private fun calibratedFrame(f: FrameRecord, w: Int, h: Int, raw: ShortArray = ShortArray(w * h), out: FloatArray = FloatArray(w * h)): FloatArray {
        RawFile.read(f.rawFile, w * h, raw)
        Calibration.calibrate(raw, f.meta, out, calDark, 1f, calHot)
        return out
    }

    private fun warpAll(live: List<FrameRecord>, w: Int, h: Int, align: Boolean, seg: SkySegmenter?) {
        if (!align) return
        val warped = FloatArray(w * h)
        val raw = ShortArray(w * h)
        val src = FloatArray(w * h)
        val frameBytes = w.toLong() * h * 2
        for ((k, f) in live.withIndex()) {
            progress("Aligning", k.toFloat() / live.size)
            if (workDir.usableSpace < frameBytes * 2) {
                throw java.io.IOException("Storage full while aligning frame ${k + 1}/${live.size}: free some space and re-process")
            }
            calibratedFrame(f, w, h, raw, src)
            Warp.warpCfa(src, w, h, f.transform ?: Affine.IDENTITY, warped, config.kernel)
            val af = File(workDir, "aln_%04d.e16".format(f.index))
            EncodedFrameFile.write(af, warped, w, h)
            f.alignedFile = af
            seg?.addFrame(seg.blockMeans(warped), seg.blockMeans(src))
        }
    }

    companion object {
        /** Fewer stars than this in the reference frame: alignment is not attempted. */
        const val MIN_STARS_TO_ALIGN = 8
    }

    private fun reject(f: FrameRecord, why: String) {
        if (f.rejected) return
        f.rejected = true; f.rejectReason = why
        note("Frame #${f.index} rejected: $why")
    }
}
