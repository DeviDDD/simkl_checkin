package app.simklcheckin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager

/**
 * Runs a check-in in the background with nothing on screen. Android requires a
 * notification while it runs; it uses a minimum-priority, silent channel, and
 * Android usually does not even show it for runs shorter than about 10 seconds.
 */
class CheckInService : Service() {
    companion object {
        private const val NOTIFICATION_ID = 900
        private const val CHANNEL = "run"

        /** Bridges the moment between an alarm firing and the service taking its own wake lock. */
        private var bridge: PowerManager.WakeLock? = null

        fun start(ctx: Context, force: Boolean) {
            val i = Intent(ctx, CheckInService::class.java).putExtra("force", force)
            if (bridge?.isHeld != true) {
                bridge = ctx.getSystemService(PowerManager::class.java)
                    .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "simkl:start")
                    .apply {
                        setReferenceCounted(false)
                        acquire(30 * 1000L)
                    }
            }
            try {
                ctx.startForegroundService(i)
            } catch (e: Exception) {
                Store.log(ctx, "Could not start a background check-in: ${e.javaClass.simpleName}")
            }
        }
    }

    private var runner: Runner? = null
    private var wake: PowerManager.WakeLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        goForeground()
        if (runner == null) {
            // Keep the CPU awake for the run even if the screen is off.
            wake = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "simkl:run")
                .apply {
                    setReferenceCounted(false)
                    acquire(4 * 60 * 1000L)
                }
            bridge?.let { if (it.isHeld) it.release() }
            val force = intent?.getBooleanExtra("force", false) == true
            val r = Runner(this, host = null, force = force, checkUpdate = true, onEnd = { stopNow() })
            runner = r
            if (!r.start()) {
                // A test run on screen is already in progress.
                runner = null
                stopNow()
            }
        }
        return START_NOT_STICKY
    }

    private fun goForeground() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "Check-in in progress", NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
            }
        )
        val n = Notification.Builder(this, CHANNEL)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setContentTitle("Checking in to Simkl")
            .setOngoing(true)
            .setCategory(Notification.CATEGORY_SERVICE)
            .build()
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SHORT_SERVICE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun stopNow() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    /** Android's time limit for short background tasks was reached (Android 14). */
    @Deprecated("Replaced by the two-argument version on Android 15")
    override fun onTimeout(startId: Int) = timedOut()

    /** Android's time limit for short background tasks was reached (Android 15 and later). */
    override fun onTimeout(startId: Int, fgsType: Int) = timedOut()

    private fun timedOut() {
        Store.log(this, "Android ended the run at its time limit")
        runner?.abort()
        runner = null
        stopNow()
    }

    override fun onDestroy() {
        runner?.abort()
        runner = null
        wake?.let { if (it.isHeld) it.release() }
        wake = null
        super.onDestroy()
    }
}
