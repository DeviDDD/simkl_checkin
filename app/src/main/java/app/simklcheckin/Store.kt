package app.simklcheckin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/** Small persistent state: per-account progress, learned home pages and the log. */
object Store {
    const val COUNT = 3
    private const val LOG_LINES = 10
    private const val KEEP_DAYS = 62
    private const val WEEK_MS = 7L * 24 * 60 * 60 * 1000

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("simkl", Context.MODE_PRIVATE)

    /** Simkl counts days in UTC, so "today" is always the UTC date. */
    fun today(): String {
        val f = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        f.timeZone = TimeZone.getTimeZone("UTC")
        return f.format(Date())
    }

    // ---- Per-account progress ----

    fun isDone(ctx: Context, i: Int): Boolean = prefs(ctx).getString("done$i", "") == today()

    /** Marks today done and remembers the date, for the monthly counter planned for the new screens. */
    fun markDone(ctx: Context, i: Int) {
        val p = prefs(ctx)
        val t = today()
        val days = ((p.getStringSet("days$i", null) ?: emptySet()) + t).sorted().takeLast(KEEP_DAYS).toSet()
        p.edit().putString("done$i", t).putStringSet("days$i", days).apply()
    }

    /** UTC dates (yyyy-MM-dd) this account checked in, for roughly the last two months. */
    fun days(ctx: Context, i: Int): Set<String> = prefs(ctx).getStringSet("days$i", null) ?: emptySet()

    /** The logged-in page Simkl redirected to when the account was set up. */
    fun home(ctx: Context, i: Int): String? = prefs(ctx).getString("home$i", null)

    fun setHome(ctx: Context, i: Int, url: String) {
        prefs(ctx).edit().putString("home$i", url).apply()
    }

    /** An account that looked logged out twice today is left alone until tomorrow or until it is set up again. */
    fun isPaused(ctx: Context, i: Int): Boolean = prefs(ctx).getString("paused$i", "") == today()

    fun pauseToday(ctx: Context, i: Int) {
        prefs(ctx).edit().putString("paused$i", today()).apply()
    }

    /** Counts today's logged-out results for an account and returns the new count. */
    fun addLoggedOut(ctx: Context, i: Int): Int {
        val p = prefs(ctx)
        val t = today()
        val raw = p.getString("out$i", "") ?: ""
        val n = (if (raw.startsWith("$t:")) raw.substringAfter(':').toIntOrNull() ?: 0 else 0) + 1
        p.edit().putString("out$i", "$t:$n").apply()
        return n
    }

    fun clearFailures(ctx: Context, i: Int) {
        prefs(ctx).edit().remove("out$i").remove("paused$i").apply()
    }

    /** True when every configured account is done (or paused) for the current UTC day. */
    fun allDone(ctx: Context): Boolean =
        (0 until COUNT).all { home(ctx, it) == null || isDone(ctx, it) || isPaused(ctx, it) }

    // ---- Housekeeping ----

    /** Returns true at most once per UTC day. */
    fun shouldCheckUpdate(ctx: Context): Boolean {
        val p = prefs(ctx)
        if (p.getString("updateDay", "") == today()) return false
        p.edit().putString("updateDay", today()).apply()
        return true
    }

    /** The newest version the user has already been told about, so each one is announced once. */
    fun notifiedVersion(ctx: Context): Int = prefs(ctx).getInt("notifiedVersion", 0)

    fun setNotifiedVersion(ctx: Context, v: Int) {
        prefs(ctx).edit().putInt("notifiedVersion", v).apply()
    }

    /** The browser cache is emptied about once a week so it cannot slowly fill the phone. */
    fun cacheTrimDue(ctx: Context): Boolean =
        System.currentTimeMillis() - prefs(ctx).getLong("cacheTrim", 0) > WEEK_MS

    fun markCacheTrimmed(ctx: Context) {
        prefs(ctx).edit().putLong("cacheTrim", System.currentTimeMillis()).apply()
    }

    fun lastNetRetry(ctx: Context): Long = prefs(ctx).getLong("netRetry", 0)

    fun setLastNetRetry(ctx: Context) {
        prefs(ctx).edit().putLong("netRetry", System.currentTimeMillis()).apply()
    }

    // ---- Debug log ----

    fun loggingOn(ctx: Context): Boolean = prefs(ctx).getBoolean("logging", false)

    /** Turning the log off also deletes the log file. */
    fun setLogging(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("logging", on).apply()
        if (!on) File(ctx.filesDir, "log.txt").delete()
    }

    @Synchronized
    fun log(ctx: Context, msg: String) {
        if (!loggingOn(ctx)) return
        val f = File(ctx.filesDir, "log.txt")
        val stamp = SimpleDateFormat("dd MMM HH:mm", Locale.US).format(Date())
        val lines = (if (f.exists()) f.readLines() else emptyList()) + "$stamp  ${redact(ctx, msg)}"
        f.writeText(lines.takeLast(LOG_LINES).joinToString("\n"))
    }

    fun readLog(ctx: Context): String {
        val f = File(ctx.filesDir, "log.txt")
        return if (f.exists()) f.readLines().reversed().joinToString("\n") else "(empty)"
    }

    /** Hides the parts of saved home addresses (usually a username or ID) so a shared log does not reveal them. */
    fun redact(ctx: Context, text: String): String {
        var out = text
        for (i in 0 until COUNT) {
            val home = home(ctx, i) ?: continue
            home.substringAfter('/', "").split('/').filter { it.length >= 3 }.forEach { part ->
                out = out.replace(part, "•••", ignoreCase = true)
            }
        }
        return out
    }

    // ---- Notifications ----

    /** Tells the user an account needs a manual look (logged out, or a check to tap). */
    fun notifyAttention(ctx: Context, account: Int, msg: String) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("attention", "Needs attention", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open = PendingIntent.getActivity(
            ctx,
            100 + account,
            Intent(ctx, LoginActivity::class.java).putExtra("account", account),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(ctx, "attention")
            .setSmallIcon(android.R.drawable.stat_notify_error)
            .setContentTitle("Simkl account ${account + 1} needs attention")
            .setContentText(msg)
            .setContentIntent(open)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .build()
        try {
            nm.notify(account, n)
        } catch (e: SecurityException) {
            // Notification permission not granted; the log still records the failure.
        }
    }

    fun cancelAttention(ctx: Context, account: Int) {
        ctx.getSystemService(NotificationManager::class.java).cancel(account)
    }
}
