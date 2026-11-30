package app.simklcheckin

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import java.util.Calendar
import java.util.TimeZone

/**
 * Attempts run at minute 05 and 35 of every UTC hour (00:05 UTC = 5:35 AM IST).
 * Once every account is done for the UTC day, the next attempt is 00:05 UTC tomorrow.
 */
object Scheduler {
    fun nextSlot(ctx: Context): Long {
        val c = Calendar.getInstance(TimeZone.getTimeZone("UTC"))
        if (Store.allDone(ctx)) {
            c.add(Calendar.DAY_OF_YEAR, 1)
            c.set(Calendar.HOUR_OF_DAY, 0)
            c.set(Calendar.MINUTE, 5)
        } else {
            val m = c.get(Calendar.MINUTE)
            when {
                m < 5 -> c.set(Calendar.MINUTE, 5)
                m < 35 -> c.set(Calendar.MINUTE, 35)
                else -> {
                    c.add(Calendar.HOUR_OF_DAY, 1)
                    c.set(Calendar.MINUTE, 5)
                }
            }
        }
        c.set(Calendar.SECOND, 0)
        c.set(Calendar.MILLISECOND, 0)
        return c.timeInMillis
    }

    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java)
        val pi = PendingIntent.getBroadcast(
            ctx,
            0,
            Intent(ctx, AlarmReceiver::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val at = nextSlot(ctx)
        if (Build.VERSION.SDK_INT >= 31 && !am.canScheduleExactAlarms()) {
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        } else {
            am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi)
        }
    }
}

class AlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        // Queue the next slot first so a crash mid-run can never stop the schedule.
        Scheduler.schedule(ctx)
        if (Store.allDone(ctx)) return
        CheckInService.start(ctx, force = false)
    }
}

/** Alarms are lost on reboot and after an app update, so set them again. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent?) {
        Scheduler.schedule(ctx)
    }
}

/** When a run finds no internet, try again as soon as a connection is back instead of waiting for the next slot. */
object Retry {
    private const val JOB_ID = 7
    private const val MIN_GAP_MS = 5 * 60 * 1000L

    fun whenOnline(ctx: Context) {
        // A connection that exists but has no working internet could otherwise retrigger this in a loop.
        if (System.currentTimeMillis() - Store.lastNetRetry(ctx) < MIN_GAP_MS) return
        val job = JobInfo.Builder(JOB_ID, ComponentName(ctx, NetJob::class.java))
            .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
            .build()
        ctx.getSystemService(JobScheduler::class.java).schedule(job)
    }
}

class NetJob : JobService() {
    override fun onStartJob(params: JobParameters?): Boolean {
        Store.setLastNetRetry(this)
        if (!Store.allDone(this)) CheckInService.start(this, force = false)
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
