package app.starfollower

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.content.ContextCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import app.starfollower.capture.Phase
import app.starfollower.ui.CameraScreen
import app.starfollower.ui.GuideScreen
import app.starfollower.ui.MainViewModel
import app.starfollower.ui.PlannerScreen
import app.starfollower.ui.ProfileEditorScreen
import app.starfollower.ui.Screen
import app.starfollower.ui.SensorLabScreen
import app.starfollower.ui.SessionDetailScreen
import app.starfollower.ui.SessionsScreen
import app.starfollower.ui.SettingsScreen
import app.starfollower.ui.StarFollowerTheme

class MainActivity : ComponentActivity() {
    private val vm: MainViewModel by viewModels()

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        vm.onPermissions(res[Manifest.permission.CAMERA] == true || hasCamera())
        if (android.os.Build.VERSION.SDK_INT >= 33) notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
    }

    private val notifPermission = registerForActivityResult(ActivityResultContracts.RequestPermission()) { }

    private fun hasCamera() = ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        // Long exposures need the screen on; the app dims itself during capture.
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        if (hasCamera()) vm.onPermissions(true)
        else permissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_COARSE_LOCATION, Manifest.permission.ACCESS_FINE_LOCATION))
        // Progress notification for captures in the background (Android 13+ asks for it).
        if (android.os.Build.VERSION.SDK_INT >= 33 && hasCamera() &&
            ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }

        setContent {
            val red by vm.redMode.collectAsState()
            val fullscreen by vm.fullscreen.collectAsState()
            LaunchedEffect(fullscreen) { applyFullscreen(fullscreen) }
            val screen by vm.screen.collectAsState()
            val granted by vm.hasPermission.collectAsState()
            val toast by vm.toast.collectAsState()
            val session by vm.session.collectAsState()
            LaunchedEffect(toast) { toast?.let { Toast.makeText(this@MainActivity, it, Toast.LENGTH_LONG).show(); vm.toast.value = null } }
            // Lowest backlight while capturing so the screen does not light the foreground.
            LaunchedEffect(session?.phase is Phase.Capturing) {
                window.attributes = window.attributes.apply {
                    screenBrightness = if (session?.phase is Phase.Capturing && vm.settings.dimDuringCapture) 0.01f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
                }
            }
            StarFollowerTheme(red) {
                BackHandler(enabled = screen != Screen.Camera) {
                    vm.screen.value = when (screen) {
                        is Screen.SessionDetail -> Screen.Sessions
                        Screen.SensorLab, Screen.Guide, Screen.DarkLibrary, Screen.ModeOrder -> Screen.Settings
                        else -> Screen.Camera
                    }
                }
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    if (!granted) {
                        Column(Modifier.align(Alignment.Center).padding(24.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                            Text("StarFollower needs the camera to photograph the night sky. Location (optional) powers the sky planner and the NPF rule.",
                                color = MaterialTheme.colorScheme.onBackground)
                            Button(onClick = { permissions.launch(arrayOf(Manifest.permission.CAMERA, Manifest.permission.ACCESS_COARSE_LOCATION)) },
                                modifier = Modifier.padding(top = 16.dp)) { Text("Grant access") }
                        }
                    } else when (val s = screen) {
                        Screen.Camera -> CameraScreen(vm)
                        Screen.Sessions -> SessionsScreen(vm)
                        is Screen.SessionDetail -> SessionDetailScreen(vm, s.dir)
                        Screen.Planner -> PlannerScreen(vm)
                        Screen.SensorLab -> SensorLabScreen(vm)
                        Screen.Settings -> SettingsScreen(vm)
                        is Screen.ProfileEditor -> ProfileEditorScreen(vm, s.profile)
                        Screen.Guide -> GuideScreen(vm)
                        Screen.DarkLibrary -> app.starfollower.ui.DarkLibraryScreen(vm)
                        Screen.ModeOrder -> app.starfollower.ui.ModeOrderScreen(vm)
                    }
                }
            }
        }
    }

    /** Volume keys act as a shutter (no touching the phone on the tripod). */
    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) && vm.screen.value == Screen.Camera) {
            val p = vm.session.value?.phase
            if (p == null || p is Phase.Done || p is Phase.Failed || p is Phase.Idle) { vm.dismissSession(); vm.startSession() } else vm.stopSession()
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    private fun applyFullscreen(on: Boolean) {
        val c = WindowCompat.getInsetsController(window, window.decorView)
        if (on) {
            c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            c.hide(WindowInsetsCompat.Type.systemBars())
        } else c.show(WindowInsetsCompat.Type.systemBars())
    }

    /** Bars come back after dialogs, permission prompts and app switches; hide them again. */
    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applyFullscreen(vm.fullscreen.value)
    }

    override fun onPause() { super.onPause(); vm.onPause() }
    override fun onResume() { super.onResume(); vm.onResume() }
}
