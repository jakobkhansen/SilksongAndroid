package dev.silksong.launcher

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class PortService : Service() {
    companion object {
        private const val CHANNEL = "porting"
        private const val NOTIFICATION = 73
        private const val LOCK_TIMEOUT_MS = 2 * 60 * 60 * 1000L

        // Setup and this service run in :launcher. Reserve the run on the
        // main thread before Android delivers the start, keeping credentials
        // out of intents and duplicate starts away from the same files.
        internal var current: PortSession? = null
            private set

        internal fun start(context: Context, download: TokenStore.Credentials?, gog: Boolean): PortSession {
            current?.let { return it }
            val session = PortSession(download, gog)
            current = session
            try {
                checkNotNull(context.startForegroundService(Intent(context, PortService::class.java))) {
                    "Port service unavailable"
                }
            } catch (e: RuntimeException) {
                current = null
                throw e
            }
            return session
        }
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val notifications by lazy { getSystemService(NOTIFICATION_SERVICE) as NotificationManager }
    private val wakeLock by lazy {
        (getSystemService(POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Silksong:PortService")
            .apply { setReferenceCounted(false) }
    }
    private var running = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (running) return START_NOT_STICKY
        val session = current
        if (session == null) {
            // The process was lost before delivery. Existing checkpoints let
            // setup resume safely when the user next opens it.
            stopSelf()
            return START_NOT_STICKY
        }
        running = true
        scope.launch {
            val result = try {
                // Target SDK 28: Android controls the notification prompt when
                // the first channel is created. Denial still permits the service.
                notifications.createNotificationChannel(
                    NotificationChannel(CHANNEL, "Porting progress", NotificationManager.IMPORTANCE_LOW),
                )
                startForeground(NOTIFICATION, notification(PortProgress()))
                wakeLock.acquire(LOCK_TIMEOUT_MS)
                val updates = launch { updateNotification(session) }
                try {
                    withContext(Dispatchers.IO) { applicationContext.port(session) }
                    PortResult("The game is ready.", success = true)
                } finally {
                    updates.cancel()
                }
            } catch (e: CancellationException) {
                PortResult("Porting was interrupted. Start again to resume.")
            } catch (t: Throwable) {
                LauncherLog.log("Setup failed", t)
                val expired = session.download != null &&
                    generateSequence(t) { it.cause }.any { it is SteamSession.SignInExpired }
                if (expired) {
                    TokenStore(this@PortService).clear()
                    LauncherLog.log("Steam no longer accepts the saved sign-in; signed out")
                }
                PortResult("Failed: ${t.message ?: t.javaClass.simpleName}",
                    steamExpired = expired, gogExpired = t is GogAuth.SignInNeeded)
            } finally {
                if (wakeLock.isHeld) wakeLock.release()
                stopForeground(STOP_FOREGROUND_REMOVE)
                running = false
                current = null
                stopSelf()
            }
            session.report(result)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private suspend fun updateNotification(session: PortSession) {
        var acquired = SystemClock.elapsedRealtime()
        // Download callbacks arrive in bursts. StateFlow keeps the latest
        // progress while we wait between updates, including the last one.
        delay(1000)
        session.observe { progress ->
            // A slow download can outlast the timeout. Renew only on progress
            // so a stalled port cannot keep the CPU awake indefinitely.
            val now = SystemClock.elapsedRealtime()
            if (now - acquired >= LOCK_TIMEOUT_MS / 2) {
                wakeLock.acquire(LOCK_TIMEOUT_MS)
                acquired = now
            }
            try {
                notifications.notify(NOTIFICATION, notification(progress))
            } catch (e: SecurityException) {
                LauncherLog.log("Could not update the port notification", e)
            }
            delay(1000)
        }
    }

    private fun notification(progress: PortProgress): Notification {
        val openSetup = Intent(this, SetupActivity::class.java)
            .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        val tap = PendingIntent.getActivity(this, 0, openSetup, PendingIntent.FLAG_IMMUTABLE)
        val builder = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setCategory(Notification.CATEGORY_PROGRESS)
            .setContentIntent(tap)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setContentTitle(progress.title)
            .setContentText(progress.detail)
            .setProgress(1000, progress.units, progress.indeterminate)
        if (progress.count > 0) builder.setSubText("Step ${progress.number} of ${progress.count}")
        if (Build.VERSION.SDK_INT >= 31) {
            builder.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }
        return builder.build()
    }
}
