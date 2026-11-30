package app.starfollower.capture

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import androidx.core.content.ContextCompat
import app.starfollower.AppGraph
import app.starfollower.MainActivity
import app.starfollower.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

/**
 * Keeps a capture going with the screen off or the app in the background: a camera-type
 * foreground service (so Android lets the app keep the camera), a partial wake lock (so the CPU
 * keeps stacking and processing), and a progress notification with Stop / dark-frame actions.
 */
class CaptureService : Service() {
    private var job: Job? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val g = AppGraph.get(this)
        when (intent?.action) {
            ACTION_STOP -> { g.runner.value?.stopCapturing(); g.darkRunner.value?.cancel(); return START_NOT_STICKY }
            ACTION_DARKS_YES -> { g.runner.value?.answerDarks(true); return START_NOT_STICKY }
            ACTION_DARKS_NO -> { g.runner.value?.answerDarks(false); return START_NOT_STICKY }
        }
        ensureChannel(this)
        val first = build(this, "Starting…", "", -1f, stoppable = false, darkPrompt = false)
        ServiceCompat.startForeground(this, NOTIF_ID, first,
            if (Build.VERSION.SDK_INT >= 30) ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA else 0)
        if (wake == null) {
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "StarFollower:capture").apply { setReferenceCounted(false); acquire(6 * 3600_000L) }
        }
        if (job == null) job = g.scope.launch { observe(g) }
        return START_NOT_STICKY
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private suspend fun observe(g: AppGraph) {
        val nm = getSystemService(NotificationManager::class.java)
        val sessionFlow = g.runner.flatMapLatest { it?.ui ?: flowOf(null) }
        val darkFlow = g.darkRunner.flatMapLatest { it?.state ?: flowOf(null) }
        var lastPost = 0L
        combine(sessionFlow, darkFlow) { s, d -> s to d }.collect { (s, d) ->
            val st = describe(s, d)
            if (st == null) {
                // Nothing running any more.
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
                stopSelf(); return@collect
            }
            val now = System.currentTimeMillis()
            if (now - lastPost > 1000 || st.done) {
                lastPost = now
                nm.notify(NOTIF_ID, build(this, st.title, st.text, st.progress, st.stoppable, st.darkPrompt))
            }
            if (st.done) {
                ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_DETACH)
                stopSelf()
            }
        }
    }

    private class Status(val title: String, val text: String, val progress: Float, val stoppable: Boolean, val darkPrompt: Boolean, val done: Boolean)

    private fun describe(s: SessionUi?, d: DarkCaptureState?): Status? {
        if (d != null && !d.finished) {
            return Status("Building dark library", d.message, d.progress, true, false, false)
        }
        s ?: return null
        if (s.ended && s.phase !is Phase.Done && s.phase !is Phase.Failed) return null
        val frames = "Frame ${s.frame + 1}${if (s.plannedFrames > 0) "/${s.plannedFrames}" else ""} · ${fmt(s.integratedSec)} integrated"
        return when (val p = s.phase) {
            Phase.Idle -> Status("Starting…", "", -1f, true, false, false)
            is Phase.CoolingDown -> Status("Cooling down before shooting", "Battery %.0f°C → %.0f°C".format(p.tempC, p.targetC), -1f, true, false, false)
            Phase.WaitingSteady -> Status("Waiting for the phone to be still", "", -1f, true, false, false)
            is Phase.Countdown -> Status("Starting in ${p.seconds}", "", -1f, true, false, false)
            Phase.Calibrating -> Status("Measuring the sky", "", -1f, true, false, false)
            Phase.Capturing -> Status("Capturing", frames, if (s.plannedFrames > 0) (s.frame.toFloat() / s.plannedFrames) else -1f, true, false, false)
            Phase.ThermalPause -> Status("Paused: phone too warm", frames, -1f, true, false, false)
            Phase.DarkPrompt -> Status("Dark frames", "Cover the lens, then tap Start", -1f, false, true, false)
            Phase.CapturingDarks -> Status("Dark frames", "Dark ${s.darkFrame + 1}/${s.plannedDarks} · keep the lens covered", s.darkFrame.toFloat() / s.plannedDarks.coerceAtLeast(1), false, false, false)
            is Phase.Processing -> Status("Processing", p.stage, p.fraction, false, false, false)
            is Phase.Done -> Status("Photo ready", "Saved to Pictures/StarFollower", 1f, false, false, true)
            is Phase.Failed -> Status("Capture failed", p.message, 0f, false, false, true)
        }
    }

    private fun fmt(sec: Double): String { val s = sec.toInt(); return if (s >= 60) "${s / 60}m ${s % 60}s" else "${s}s" }

    override fun onDestroy() {
        job?.cancel(); job = null
        runCatching { wake?.release() }; wake = null
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL = "capture"
        private const val NOTIF_ID = 42
        const val ACTION_STOP = "app.starfollower.STOP"
        const val ACTION_DARKS_YES = "app.starfollower.DARKS_YES"
        const val ACTION_DARKS_NO = "app.starfollower.DARKS_NO"

        /** Call from the foreground (Android only allows camera services started while visible). */
        fun start(context: Context) {
            runCatching { ContextCompat.startForegroundService(context, Intent(context, CaptureService::class.java)) }
        }

        private fun ensureChannel(c: Context) {
            val nm = c.getSystemService(NotificationManager::class.java)
            if (nm.getNotificationChannel(CHANNEL) == null) {
                nm.createNotificationChannel(NotificationChannel(CHANNEL, "Capture progress", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "Progress of long exposures and processing"
                    setShowBadge(false)
                })
            }
        }

        private fun pending(c: Context, action: String, code: Int) = PendingIntent.getService(c, code,
            Intent(c, CaptureService::class.java).setAction(action), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)

        private fun build(c: Context, title: String, text: String, progress: Float, stoppable: Boolean, darkPrompt: Boolean): Notification {
            val open = PendingIntent.getActivity(c, 0, Intent(c, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP),
                PendingIntent.FLAG_IMMUTABLE)
            return NotificationCompat.Builder(c, CHANNEL)
                .setSmallIcon(R.drawable.ic_notification)
                .setContentTitle(title)
                .setContentText(text)
                .setContentIntent(open)
                .setOngoing(true)
                .setOnlyAlertOnce(true)
                .setSilent(true)
                .setCategory(NotificationCompat.CATEGORY_PROGRESS)
                .setForegroundServiceBehavior(NotificationCompat.FOREGROUND_SERVICE_IMMEDIATE)
                .apply {
                    if (progress >= 0f) setProgress(1000, (progress.coerceIn(0f, 1f) * 1000).toInt(), false)
                    else setProgress(0, 0, true)
                    if (stoppable) addAction(0, "Stop", pending(c, ACTION_STOP, 1))
                    if (darkPrompt) {
                        addAction(0, "Start darks", pending(c, ACTION_DARKS_YES, 2))
                        addAction(0, "Skip", pending(c, ACTION_DARKS_NO, 3))
                    }
                }
                .build()
        }
    }
}
