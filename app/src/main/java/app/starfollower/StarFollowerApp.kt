package app.starfollower

import android.app.Application
import android.content.Context
import app.starfollower.astro.SkyCatalog
import app.starfollower.camera.AstroCamera
import app.starfollower.capture.AppSettings
import app.starfollower.capture.DarkCaptureRunner
import app.starfollower.capture.SessionRunner
import app.starfollower.device.DeviceRegistry
import app.starfollower.sensors.DeviceSensors
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow

class StarFollowerApp : Application()

/**
 * Process-wide objects. A capture session lives here, not in the screen's ViewModel, so it keeps
 * running when the screen turns off, the app is in the background or the activity is recreated
 * (the [app.starfollower.capture.CaptureService] keeps the process alive meanwhile).
 */
class AppGraph private constructor(context: Context) {
    val app: Context = context.applicationContext
    val settings = AppSettings(app)
    val deviceProfile = DeviceRegistry.current()
    val camera = AstroCamera(app, deviceProfile?.quirks ?: DeviceRegistry.GENERIC_QUIRKS)
    val sensors = DeviceSensors(app)
    /** Long-running work survives the UI. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val runner = MutableStateFlow<SessionRunner?>(null)
    val darkRunner = MutableStateFlow<DarkCaptureRunner?>(null)
    val catalog: SkyCatalog by lazy { app.assets.open("sky.txt").use { SkyCatalog.parse(it) } }

    companion object {
        @Volatile private var instance: AppGraph? = null
        fun get(context: Context): AppGraph = instance ?: synchronized(this) {
            instance ?: AppGraph(context).also { instance = it }
        }
    }
}
