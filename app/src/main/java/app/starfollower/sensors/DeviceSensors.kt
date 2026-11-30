package app.starfollower.sensors

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.sqrt

data class Pointing(
    /** Altitude of the camera's optical axis above the horizon, degrees. */
    val altitudeDeg: Double,
    /** Magnetic azimuth of the optical axis (0 = N, 90 = E), degrees. */
    val azimuthDeg: Double,
    /** Roll of the image around the optical axis, degrees (0 = upright portrait). */
    val rollDeg: Double,
)

data class Stability(
    val steady: Boolean,
    /** RMS angular rate over the last second, deg/s. */
    val motion: Float,
    /** Seconds the phone has been continuously steady. */
    val steadyForSec: Float,
)

/**
 * Tripod detection (gyroscope RMS), pointing (rotation vector → camera axis alt/az), and
 * bump detection during exposures (timestamps of motion spikes).
 */
class DeviceSensors(context: Context) : SensorEventListener {
    private val sm = context.getSystemService(SensorManager::class.java)
    private val gyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE)
    private val rot = sm.getDefaultSensor(Sensor.TYPE_ROTATION_VECTOR)

    private val _stability = MutableStateFlow(Stability(false, 0f, 0f))
    val stability: StateFlow<Stability> = _stability
    private val _pointing = MutableStateFlow<Pointing?>(null)
    val pointing: StateFlow<Pointing?> = _pointing
    /** Device → world (east, magnetic north, up) rotation matrix, row-major 3×3. */
    private val _rotation = MutableStateFlow<FloatArray?>(null)
    val rotation: StateFlow<FloatArray?> = _rotation
    /** Compass accuracy (SensorManager.SENSOR_STATUS_*), for the sky map. */
    private val _compassAccuracy = MutableStateFlow(3)
    val compassAccuracy: StateFlow<Int> = _compassAccuracy

    private var smoothR: FloatArray? = null
    private val window = FloatArray(50)
    private var wi = 0
    private var wn = 0
    private var steadySinceNs = 0L
    @Volatile private var lastBumpNs = 0L

    /** Threshold in deg/s below which the phone counts as on a tripod. */
    var steadyThreshold = 0.25f

    fun start() {
        gyro?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        rot?.let { sm.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
    }

    fun stop() = sm.unregisterListener(this)

    /** True if the phone was bumped between [startNs] and [endNs] (SystemClock elapsed realtime ns). */
    fun bumpedBetween(startNs: Long, endNs: Long) = lastBumpNs in startNs..endNs

    override fun onSensorChanged(e: SensorEvent) {
        when (e.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                val rate = Math.toDegrees(sqrt((e.values[0] * e.values[0] + e.values[1] * e.values[1] + e.values[2] * e.values[2]).toDouble())).toFloat()
                window[wi] = rate; wi = (wi + 1) % window.size; if (wn < window.size) wn++
                var s = 0f; for (i in 0 until wn) s += window[i] * window[i]
                val rms = sqrt(s / wn)
                if (rate > 1.5f) lastBumpNs = e.timestamp
                val steady = rms < steadyThreshold && wn >= window.size / 2
                if (!steady) steadySinceNs = e.timestamp else if (steadySinceNs == 0L) steadySinceNs = e.timestamp
                _stability.value = Stability(steady, rms, if (steady) (e.timestamp - steadySinceNs) / 1e9f else 0f)
            }
            Sensor.TYPE_ROTATION_VECTOR -> {
                val r = FloatArray(9)
                SensorManager.getRotationMatrixFromVector(r, e.values)
                // Light smoothing for the sky map (sensor jitter); small steps keep it a rotation.
                val prev = smoothR
                if (prev == null) smoothR = r.copyOf() else for (i in 0 until 9) prev[i] += (r[i] - prev[i]) * 0.35f
                _rotation.value = smoothR!!.copyOf()
                // Rear camera looks along device −Z. World frame: X east, Y north, Z up.
                val vx = -r[2]; val vy = -r[5]; val vz = -r[8]
                val alt = Math.toDegrees(atan2(vz.toDouble(), sqrt((vx * vx + vy * vy).toDouble())))
                var az = Math.toDegrees(atan2(vx.toDouble(), vy.toDouble())); if (az < 0) az += 360.0
                // Roll: angle of device +Y (top of portrait screen) projected against world up.
                val upX = r[1]; val upY = r[4]; val upZ = r[7]
                val roll = Math.toDegrees(atan2((upX * vy - upY * vx).toDouble(), upZ.toDouble()))
                _pointing.value = Pointing(alt, az, if (abs(alt) > 85) 0.0 else roll)
            }
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {
        if (sensor?.type == Sensor.TYPE_ROTATION_VECTOR) _compassAccuracy.value = accuracy
    }
}

data class ThermalState(val status: Int, val batteryTempC: Float, val label: String) {
    val shouldPause get() = status >= PowerManager.THERMAL_STATUS_SEVERE
}

/** Thermal status (Android 10+) and battery temperature — a proxy for sensor temperature. */
class ThermalMonitor(private val context: Context) {
    private val pm = context.getSystemService(PowerManager::class.java)

    fun read(): ThermalState {
        val status = if (Build.VERSION.SDK_INT >= 29) pm.currentThermalStatus else 0
        val bat = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val t = (bat?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE)
        val temp = if (t == Int.MIN_VALUE) Float.NaN else t / 10f
        val label = when (status) {
            0 -> "Normal"; 1 -> "Light"; 2 -> "Moderate"; 3 -> "Severe"; 4 -> "Critical"; 5 -> "Emergency"; 6 -> "Shutdown"
            else -> "?"
        }
        return ThermalState(status, temp, label)
    }

    fun batteryPercent(): Int {
        val bm = context.getSystemService(BatteryManager::class.java)
        return bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
    }
}
