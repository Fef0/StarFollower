package app.starfollower.device

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.params.ColorSpaceTransform
import android.os.Build
import android.util.Log
import android.util.Range
import android.util.Size
import app.starfollower.processing.CfaPattern
import app.starfollower.processing.ColorCalibration
import kotlin.math.abs
import kotlin.math.hypot

/** How to reach a camera: open [openId]; if [physicalId] is set, stream from that sub-camera. */
data class CameraTarget(val openId: String, val physicalId: String? = null) {
    override fun toString() = if (physicalId != null) "$openId/$physicalId" else openId
}

/** Everything the app needs to know about one usable camera, from Camera2 + the device profile. */
class CameraLens(
    val target: CameraTarget,
    val characteristics: CameraCharacteristics,
    val role: LensRole,
    val spec: LensSpec?,
    val hidden: Boolean,
) {
    private fun <T> c(key: CameraCharacteristics.Key<T>): T? = runCatching { characteristics.get(key) }.getOrNull()

    val facing: Int = c(CameraCharacteristics.LENS_FACING) ?: CameraMetadata.LENS_FACING_BACK
    val focalMm: Double = c(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.toDouble() ?: 4.0
    val fNumber: Double = c(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()?.toDouble() ?: (spec?.fNumber ?: 2.0)
    val physicalSizeMm = c(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
    val pixelArray: Size? = c(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
    val activeArray = c(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
    val sensorOrientation: Int = c(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val capabilities: Set<Int> = c(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
    val hardwareLevel: Int = c(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: -1
    val rawCapable = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW in capabilities
    val manualSensor = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in capabilities
    val logicalMulti = CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in capabilities
    val exposureRangeNs: Range<Long>? = c(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
    val maxFrameDurationNs: Long? = c(CameraCharacteristics.SENSOR_INFO_MAX_FRAME_DURATION)
    val isoRange: Range<Int>? = c(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
    val maxAnalogIso: Int? = c(CameraCharacteristics.SENSOR_MAX_ANALOG_SENSITIVITY)
    /** Auto-exposure compensation range (index units) and step in EV, if supported. */
    val aeCompensation: Pair<Range<Int>, Float>? = c(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let { r ->
        val step = c(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat() ?: 0f
        if (step > 0f && r.upper > r.lower) r to step else null
    }
    val minFocusDiopters: Float = c(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val hyperfocalDiopters: Float = c(CameraCharacteristics.LENS_INFO_HYPERFOCAL_DISTANCE) ?: 0f
    val focusCalibration: Int = c(CameraCharacteristics.LENS_INFO_FOCUS_DISTANCE_CALIBRATION) ?: 0
    val oisModes: IntArray = c(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
    val shadingMapModes: IntArray = c(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES) ?: IntArray(0)
    val cfa: CfaPattern = CfaPattern.fromCamera2(c(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT))
    val whiteLevel: Int = c(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023
    val blackLevelPattern: FloatArray = c(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { p ->
        FloatArray(4) { p.getOffsetForIndex(it and 1, it shr 1).toFloat() }
    } ?: FloatArray(4) { 64f }

    val rawSizes: List<Size> = c(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ?.getOutputSizes(ImageFormat.RAW_SENSOR)?.sortedByDescending { it.width.toLong() * it.height } ?: emptyList()
    val yuvSizes: List<Size> = c(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        ?.getOutputSizes(ImageFormat.YUV_420_888)?.sortedByDescending { it.width.toLong() * it.height } ?: emptyList()

    val rawSize: Size? get() = rawSizes.firstOrNull()

    /** Diagonal-based 35 mm-equivalent focal length. */
    val equivFocalMm: Double get() {
        val ps = physicalSizeMm ?: return spec?.equivFocalMm ?: (focalMm * 6.0)
        return focalMm * 43.27 / hypot(ps.width.toDouble(), ps.height.toDouble())
    }

    /** Pixel pitch of the RAW stream in µm (accounts for quad-Bayer binning). */
    val rawPixelUm: Double get() {
        val ps = physicalSizeMm; val rs = rawSize; val pa = pixelArray
        if (ps != null && rs != null && pa != null && pa.width > 0) {
            val nativeUm = ps.width * 1000.0 / pa.width
            return nativeUm * pa.width / rs.width
        }
        return spec?.rawPixelUm ?: 1.4
    }

    val maxExposureNs: Long get() {
        val e = exposureRangeNs?.upper ?: 1_000_000_000L
        val fd = maxFrameDurationNs ?: e
        return minOf(e, maxOf(fd, 1L))
    }

    /** Horizontal field of view in degrees (along the sensor's long side). */
    val hFovDeg: Double get() {
        val ps = physicalSizeMm ?: return 70.0
        return Math.toDegrees(2 * kotlin.math.atan(ps.width / (2 * focalMm)))
    }
    val vFovDeg: Double get() {
        val ps = physicalSizeMm ?: return 55.0
        return Math.toDegrees(2 * kotlin.math.atan(ps.height / (2 * focalMm)))
    }

    val colorCalibration: ColorCalibration get() = ColorCalibration(
        colorMatrix1 = c(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1)?.toFloats(),
        colorMatrix2 = c(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2)?.toFloats(),
        forwardMatrix1 = c(CameraCharacteristics.SENSOR_FORWARD_MATRIX1)?.toFloats(),
        forwardMatrix2 = c(CameraCharacteristics.SENSOR_FORWARD_MATRIX2)?.toFloats(),
        illuminant1 = c(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 17,
        illuminant2 = c(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 21,
    )

    val displayName: String get() {
        val base = spec?.let { "${role.label} · ${it.sensor.substringBefore(" (")}" } ?: role.label
        return "$base · %.0f mm".format(equivFocalMm)
    }

    override fun toString() = "CameraLens($target, $role, f=%.2f mm, eq=%.0f mm, raw=%s, maxExp=%.1fs)"
        .format(focalMm, equivFocalMm, rawSize, maxExposureNs / 1e9)
}

private fun ColorSpaceTransform.toFloats(): FloatArray {
    val r = IntArray(18)
    copyElements(r, 0)
    return FloatArray(9) { r[2 * it].toFloat() / (if (r[2 * it + 1] == 0) 1 else r[2 * it + 1]) }
}

/**
 * Enumerates every camera reachable on this phone: listed IDs, hidden IDs some OEMs (OnePlus,
 * Oppo, Xiaomi) only expose on direct request, and physical sub-cameras of logical
 * multi-cameras. De-duplicates modules seen through several paths, preferring direct IDs.
 */
object CameraInventory {
    private const val TAG = "CameraInventory"

    fun scan(context: Context): List<CameraLens> {
        val mgr = context.getSystemService(CameraManager::class.java)
        val profile = DeviceRegistry.current()
        val quirks = profile?.quirks ?: DeviceRegistry.GENERIC_QUIRKS
        val listed = runCatching { mgr.cameraIdList.toList() }.getOrDefault(emptyList())
        val hidden = quirks.probeHiddenIds?.map { it.toString() }?.filter { it !in listed }?.filter { id ->
            runCatching { mgr.getCameraCharacteristics(id); true }.getOrDefault(false)
        } ?: emptyList()

        val found = ArrayList<CameraLens>()
        fun add(target: CameraTarget, chars: CameraCharacteristics, isHidden: Boolean) {
            val tmp = CameraLens(target, chars, LensRole.UNKNOWN, null, isHidden)
            val role = guessRole(tmp)
            val spec = profile?.lens(role)
            found.add(CameraLens(target, chars, role, spec, isHidden))
        }
        for (id in listed + hidden) {
            val chars = runCatching { mgr.getCameraCharacteristics(id) }.getOrNull() ?: continue
            add(CameraTarget(id), chars, id in hidden)
            if (Build.VERSION.SDK_INT >= 28) {
                val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)?.toSet() ?: emptySet()
                if (CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA in caps) {
                    for (pid in chars.physicalCameraIds) {
                        val pc = runCatching { mgr.getCameraCharacteristics(pid) }.getOrNull() ?: continue
                        add(CameraTarget(id, pid), pc, false)
                    }
                }
            }
        }
        // De-duplicate: same facing, focal length and pixel array ⇒ same module.
        val unique = ArrayList<CameraLens>()
        for (l in found.sortedWith(compareBy({ it.target.physicalId != null }, { it.hidden }))) {
            val dup = unique.any { u ->
                u.facing == l.facing && abs(u.focalMm - l.focalMm) < 0.05 && u.pixelArray == l.pixelArray && !u.logicalMulti && !l.logicalMulti
            }
            if (!dup) unique.add(l)
        }
        // Logical multi-cameras whose physical members are all listed are redundant for astro.
        val result = unique.filter { l -> !(l.logicalMulti && unique.any { it.target.openId == l.target.openId && it.target.physicalId != null }) }
            .sortedWith(compareBy({ it.facing != CameraMetadata.LENS_FACING_BACK }, { roleOrder(it.role) }))
        result.forEach { Log.i(TAG, it.toString()) }
        return result
    }

    private fun roleOrder(r: LensRole) = when (r) {
        LensRole.MAIN -> 0; LensRole.ULTRAWIDE -> 1; LensRole.TELEPHOTO -> 2; LensRole.MONO -> 3; LensRole.FRONT -> 4; LensRole.UNKNOWN -> 5
    }

    fun guessRole(l: CameraLens): LensRole {
        if (l.facing == CameraMetadata.LENS_FACING_FRONT) return LensRole.FRONT
        if (l.cfa == CfaPattern.MONO && l.rawCapable) return LensRole.MONO
        val eq = l.equivFocalMm
        // Tiny 2 MP mono/depth/macro helpers sit in the "main" focal range but are useless for astro.
        val px = l.pixelArray?.let { it.width.toLong() * it.height } ?: Long.MAX_VALUE
        if (px < 4_000_000L && eq in 19.0..40.0) return LensRole.MONO
        return when {
            eq < 19 -> LensRole.ULTRAWIDE
            eq < 40 -> LensRole.MAIN
            else -> LensRole.TELEPHOTO
        }
    }

    /**
     * One camera per (facing, role): OEMs often expose the same module several times (a logical
     * camera, its physical member, a hidden ID). Keeps the most direct, RAW-capable path; the
     * rest stay visible in the Sensor lab.
     */
    fun primary(all: List<CameraLens>): List<CameraLens> =
        all.groupBy { it.facing to it.role }.values.map { g -> g.maxBy { score(it) } }
            .sortedWith(compareBy({ it.facing != CameraMetadata.LENS_FACING_BACK }, { roleOrder(it.role) }))

    private fun score(l: CameraLens): Long {
        var s = 0L
        if (l.rawCapable) s += 1_000_000_000L
        if (l.manualSensor) s += 100_000_000L
        if (!l.hidden) s += 10_000_000L
        if (!l.logicalMulti) s += 1_000_000L
        if (l.target.physicalId == null) s += 100_000L
        s += minOf(99_999L, (l.rawSize?.let { it.width.toLong() * it.height } ?: 0L) / 1000)
        return s
    }

    /** The default astro camera: the RAW-capable main lens, else any RAW lens, else the first. */
    fun pickDefault(lenses: List<CameraLens>): CameraLens? =
        lenses.firstOrNull { it.role == LensRole.MAIN && it.rawCapable }
            ?: lenses.firstOrNull { it.rawCapable && it.facing == CameraMetadata.LENS_FACING_BACK }
            ?: lenses.firstOrNull()
}
