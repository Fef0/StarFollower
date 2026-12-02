package app.starfollower.camera

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Size
import android.view.Surface
import app.starfollower.device.CameraLens
import app.starfollower.device.DeviceQuirks
import app.starfollower.processing.FrameMeta
import app.starfollower.processing.ShadingMap
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeout
import java.io.OutputStream
import java.util.concurrent.Executor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlin.math.max
import kotlin.math.min

/** Focus control: the infinity stop, a manual distance, or continuous AF (twilight framing). */
sealed interface FocusSetting {
    data object Infinity : FocusSetting
    data class Diopters(val value: Float) : FocusSetting
    data object Auto : FocusSetting
}

data class PreviewSettings(
    /** null = auto exposure; otherwise manual. */
    val exposureNs: Long? = 200_000_000L,
    val iso: Int? = null,
    val focus: FocusSetting = FocusSetting.Infinity,
    /** Software gain applied to the preview (night-vision boost), in stops. */
    val boostStops: Float = 2f,
    /** Number of preview frames averaged (temporal denoise). */
    val temporalFrames: Int = 4,
    val ois: Boolean = false,
    /** Auto-exposure compensation in EV (only with auto exposure). */
    val aeCompensationEv: Float = 0f,
)

data class ShotSettings(
    val exposureNs: Long,
    val iso: Int,
    val focus: FocusSetting = FocusSetting.Infinity,
    val ois: Boolean = false,
    val lensShadingMap: Boolean = true,
)

/** A captured RAW frame copied out of the camera buffers. */
class CapturedFrame(
    val data: ShortArray,
    val meta: FrameMeta,
    val shading: ShadingMap?,
    val result: TotalCaptureResult,
)

/** The latest night-vision preview frame (already rotated upright for a portrait UI). */
class PreviewFrame(
    val bitmap: Bitmap,
    /** Unrotated full-resolution luminance crop from the frame centre, for focus assist. */
    val focusCrop: FloatArray,
    val focusCropSize: Int,
    val timestampNs: Long,
    val exposureNs: Long,
    val iso: Int,
    val meanLevel: Float,
)

/**
 * Camera2 controller for astrophotography. One camera at a time; RAW_SENSOR stream for
 * captures and a YUV stream for the boosted viewfinder.
 */
class AstroCamera(context: Context, private val quirks: DeviceQuirks) {
    private val manager = context.getSystemService(CameraManager::class.java)
    private val camThread = HandlerThread("astro-camera").apply { start() }
    private val camHandler = Handler(camThread.looper)
    private val imgThread = HandlerThread("astro-images").apply { start() }
    private val imgHandler = Handler(imgThread.looper)
    private val executor = Executor { camHandler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var rawReader: ImageReader? = null
    private var yuvReader: ImageReader? = null
    var lens: CameraLens? = null
        private set
    private var previewSettings = PreviewSettings()
    private var previewing = false

    private val _preview = MutableStateFlow<PreviewFrame?>(null)
    val preview: StateFlow<PreviewFrame?> = _preview
    private val _error = MutableStateFlow<String?>(null)
    val error: StateFlow<String?> = _error

    /** Last preview capture result (exposure/ISO the HAL actually used). */
    @Volatile var lastPreviewResult: CaptureResult? = null
        private set

    /** RAW images as they arrive; matched to capture results by sensor timestamp. */
    private val rawImages = Channel<Image>(Channel.UNLIMITED)

    private val previewRenderer = PreviewRenderer()

    @SuppressLint("MissingPermission")
    suspend fun open(lens: CameraLens) {
        close()
        this.lens = lens
        val dev = suspendCancellableCoroutine { cont ->
            manager.openCamera(lens.target.openId, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) { if (cont.isActive) cont.resume(camera) else camera.close() }
                override fun onDisconnected(camera: CameraDevice) { camera.close(); if (cont.isActive) cont.resumeWithException(IllegalStateException("Camera disconnected")) }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    val msg = "Camera error $error"
                    _error.value = msg
                    if (cont.isActive) cont.resumeWithException(IllegalStateException(msg))
                }
            })
        }
        device = dev
        val rawSize = lens.rawSize
        val yuvSize = choosePreviewSize(lens, rawSize)
        val outputs = ArrayList<Surface>()
        val yuv = ImageReader.newInstance(yuvSize.width, yuvSize.height, ImageFormat.YUV_420_888, 3)
        yuv.setOnImageAvailableListener({ r -> onPreviewImage(r) }, imgHandler)
        yuvReader = yuv
        outputs.add(yuv.surface)
        if (lens.rawCapable && rawSize != null) {
            val raw = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2)
            raw.setOnImageAvailableListener({ r ->
                val img = runCatching { r.acquireNextImage() }.getOrNull() ?: return@setOnImageAvailableListener
                if (rawImages.trySend(img).isFailure) img.close()
            }, imgHandler)
            rawReader = raw
            outputs.add(raw.surface)
        }
        session = createSession(dev, outputs, lens.target.physicalId)
        Log.i(TAG, "Opened $lens, preview $yuvSize, raw $rawSize")
    }

    private fun choosePreviewSize(lens: CameraLens, raw: Size?): Size {
        val aspect = raw?.let { it.width.toDouble() / it.height } ?: (4.0 / 3.0)
        val sizes = lens.yuvSizes
        return sizes.filter { it.width <= 1600 && kotlin.math.abs(it.width.toDouble() / it.height - aspect) < 0.05 }
            .maxByOrNull { it.width * it.height }
            ?: sizes.filter { it.width <= 1600 }.maxByOrNull { it.width * it.height }
            ?: sizes.lastOrNull() ?: Size(1280, 960)
    }

    private suspend fun createSession(dev: CameraDevice, surfaces: List<Surface>, physicalId: String?): CameraCaptureSession =
        suspendCancellableCoroutine { cont ->
            val cb = object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) { if (cont.isActive) cont.resume(s) }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    if (cont.isActive) cont.resumeWithException(IllegalStateException("Session configuration failed"))
                }
            }
            if (Build.VERSION.SDK_INT >= 28) {
                val outs = surfaces.map { s -> OutputConfiguration(s).also { if (physicalId != null) it.setPhysicalCameraId(physicalId) } }
                dev.createCaptureSession(SessionConfiguration(SessionConfiguration.SESSION_REGULAR, outs, executor, cb))
            } else {
                @Suppress("DEPRECATION")
                dev.createCaptureSession(surfaces, cb, camHandler)
            }
        }

    fun startPreview(settings: PreviewSettings = previewSettings) {
        previewSettings = settings
        val dev = device ?: return
        val s = session ?: return
        val l = lens ?: return
        val yuv = yuvReader ?: return
        runCatching {
            val b = dev.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(yuv.surface)
            applyFocus(b, settings.focus, l)
            if (settings.exposureNs != null && l.manualSensor) {
                val exp = min(settings.exposureNs, quirks.previewMaxExposureNs).coerceAtLeast(l.exposureRangeNs?.lower ?: 1_000_000L)
                val iso = (settings.iso ?: (l.isoRange?.upper ?: 3200)).coerceIn(l.isoRange?.lower ?: 50, l.isoRange?.upper ?: 6400)
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
                b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                b.set(CaptureRequest.SENSOR_FRAME_DURATION, exp)
            } else {
                // Normal camera behaviour: the HAL's own auto exposure and white balance.
                b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                if (settings.aeCompensationEv != 0f) l.aeCompensation?.let { (range, step) ->
                    val idx = Math.round(settings.aeCompensationEv / step).coerceIn(range.lower, range.upper)
                    b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, idx)
                }
            }
            setOis(b, settings.ois, l)
            b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_FAST)
            previewRenderer.configure(settings.boostStops, settings.temporalFrames)
            s.setRepeatingRequest(b.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    lastPreviewResult = result
                }
            }, camHandler)
            previewing = true
        }.onFailure { Log.e(TAG, "startPreview", it); _error.value = it.message }
    }

    /** Software gain of the night-vision viewfinder (no request restart needed). */
    fun setPreviewGain(gain: Float) = previewRenderer.setGain(gain)

    fun stopPreview() {
        runCatching { session?.stopRepeating() }
        previewing = false
    }

    private fun applyFocus(b: CaptureRequest.Builder, f: FocusSetting, l: CameraLens) {
        when (f) {
            FocusSetting.Auto -> b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            FocusSetting.Infinity -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, 0f)
            }
            is FocusSetting.Diopters -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, f.value.coerceIn(0f, max(0f, l.minFocusDiopters)))
            }
        }
    }

    private fun setOis(b: CaptureRequest.Builder, on: Boolean, l: CameraLens) {
        val mode = if (on) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF
        if (mode in l.oisModes) b.set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, mode)
    }

    /**
     * Captures one RAW frame with fully manual settings. Stops the preview; call [startPreview]
     * afterwards when the sequence is over. Optionally writes the camera's own DNG too.
     */
    suspend fun captureRaw(s: ShotSettings, dngOut: OutputStream? = null, dngOrientation: Int = 0): CapturedFrame {
        val dev = device ?: error("Camera not open")
        val sess = session ?: error("No session")
        val l = lens ?: error("No lens")
        val raw = rawReader ?: error("This camera has no RAW stream")
        if (previewing) { runCatching { sess.stopRepeating() }; previewing = false }

        val exp = s.exposureNs.coerceIn(l.exposureRangeNs?.lower ?: 1L, l.maxExposureNs)
        val iso = s.iso.coerceIn(l.isoRange?.lower ?: 50, l.isoRange?.upper ?: 6400)
        val template = if (l.manualSensor) CameraDevice.TEMPLATE_MANUAL else CameraDevice.TEMPLATE_STILL_CAPTURE
        val b = dev.createCaptureRequest(template)
        b.addTarget(raw.surface)
        b.set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, exp)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        if (quirks.setFrameDuration) b.set(CaptureRequest.SENSOR_FRAME_DURATION, exp)
        applyFocus(b, s.focus, l)
        setOis(b, s.ois, l)
        b.set(CaptureRequest.NOISE_REDUCTION_MODE, CaptureRequest.NOISE_REDUCTION_MODE_OFF)
        b.set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
        b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, 100)
        if (s.lensShadingMap && CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON in l.shadingMapModes) {
            b.set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON)
        }
        if (Build.VERSION.SDK_INT >= 28) b.set(CaptureRequest.STATISTICS_OIS_DATA_MODE, CameraMetadata.STATISTICS_OIS_DATA_MODE_OFF)

        // Drop stale images from earlier requests.
        while (true) { val old = rawImages.tryReceive().getOrNull() ?: break; old.close() }
        val resultDef = CompletableDeferred<TotalCaptureResult>()
        sess.capture(b.build(), object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                resultDef.complete(result)
            }
            override fun onCaptureFailed(session: CameraCaptureSession, request: CaptureRequest, failure: CaptureFailure) {
                resultDef.completeExceptionally(IllegalStateException("Capture failed (reason ${failure.reason})"))
            }
        }, camHandler)

        val timeoutMs = exp / 1_000_000 + 15_000
        val result = withTimeout(timeoutMs) { resultDef.await() }
        val ts = result.get(CaptureResult.SENSOR_TIMESTAMP)
        val image = withTimeout(10_000) {
            var img: Image
            while (true) {
                img = rawImages.receive()
                if (ts == null || img.timestamp == ts) break
                Log.w(TAG, "Discarding RAW image ts=${img.timestamp}, waiting for $ts")
                img.close()
            }
            img
        }
        try {
            val w = image.width; val h = image.height
            val plane = image.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val data = ShortArray(w * h)
            val sb = buf.order(java.nio.ByteOrder.nativeOrder()).asShortBuffer()
            if (rowStride == w * 2) sb.get(data, 0, w * h)
            else for (y in 0 until h) { sb.position(y * rowStride / 2); sb.get(data, y * w, w) }
            if (dngOut != null) runCatching {
                DngCreator(l.characteristics, result).use { dng ->
                    dng.setOrientation(dngOrientation)
                    dng.writeImage(dngOut, image)
                }
            }.onFailure { Log.w(TAG, "DNG write failed", it) }
            return CapturedFrame(data, metaFrom(result, w, h, l), shadingFrom(result), result)
        } finally {
            image.close()
        }
    }

    private fun metaFrom(r: TotalCaptureResult, w: Int, h: Int, l: CameraLens): FrameMeta {
        val black = (if (Build.VERSION.SDK_INT >= 28) r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL) else null) ?: l.blackLevelPattern
        val white = (if (Build.VERSION.SDK_INT >= 28) r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL) else null) ?: l.whiteLevel
        val neutral = r.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.map { it.toFloat() }?.toFloatArray()
        val noise = r.get(CaptureResult.SENSOR_NOISE_PROFILE)?.flatMap { listOf(it.first, it.second) }?.toDoubleArray()
        return FrameMeta(
            width = w, height = h, cfa = l.cfa,
            blackLevel = black.copyOf(), whiteLevel = white.toFloat(),
            exposureNs = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L,
            iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0,
            timestampNs = r.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L,
            neutral = neutral, noiseProfile = noise,
            focusDistanceDiopters = r.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f,
        )
    }

    private fun shadingFrom(r: TotalCaptureResult): ShadingMap? {
        val m = r.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP) ?: return null
        val g = FloatArray(m.gainFactorCount)
        m.copyGainFactors(g, 0)
        return ShadingMap(m.columnCount, m.rowCount, g)
    }

    private fun onPreviewImage(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        try {
            val l = lens ?: return
            val res = lastPreviewResult
            val frame = previewRenderer.render(img, l.sensorOrientation,
                res?.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L, res?.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0)
            _preview.value = frame
        } catch (t: Throwable) {
            Log.w(TAG, "preview", t)
        } finally {
            img.close()
        }
    }

    fun close() {
        runCatching { session?.close() }; session = null
        runCatching { device?.close() }; device = null
        runCatching { rawReader?.close() }; rawReader = null
        runCatching { yuvReader?.close() }; yuvReader = null
        previewing = false
    }

    fun release() {
        close()
        camThread.quitSafely(); imgThread.quitSafely()
    }

    companion object { private const val TAG = "AstroCamera" }
}

/** Characteristic helper used by the UI. */
fun CameraCharacteristics.describe(): String = buildString {
    for (k in keys) append(k.name).append(" = ").append(runCatching { valueString(get(k)) }.getOrDefault("?")).append('\n')
}

fun valueString(v: Any?): String = when (v) {
    null -> "null"
    is IntArray -> v.joinToString(prefix = "[", postfix = "]")
    is FloatArray -> v.joinToString(prefix = "[", postfix = "]")
    is LongArray -> v.joinToString(prefix = "[", postfix = "]")
    is BooleanArray -> v.joinToString(prefix = "[", postfix = "]")
    is ByteArray -> v.joinToString(prefix = "[", postfix = "]")
    is Array<*> -> v.joinToString(prefix = "[", postfix = "]") { valueString(it) }
    else -> v.toString()
}
