package app.simklcheckin

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import android.os.Handler
import android.os.Looper
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import kotlin.concurrent.thread
import org.json.JSONObject

/**
 * Updates from this repository's GitHub Releases. Release tags look like "v123",
 * where 123 is the versionCode the workflow built the APK with.
 *
 * The APK is never saved as a file. It streams straight into Android's installer,
 * which keeps its own temporary copy and deletes it when the install finishes.
 * A download that fails or does not match is discarded at once, and any leftover
 * from an interrupted attempt is swept away the next time the app opens.
 */
object Updater {
    private const val ASSET = "simkl-checkin.apk"
    private const val MAX_BYTES = 50L * 1024 * 1024
    private const val NOTIFICATION_ID = 950

    class Release(val version: Int, val notes: String, val url: String, val sha256: String, val size: Long)

    private val main = Handler(Looper.getMainLooper())

    /** The installer session currently being written, so the sweep leaves it alone. */
    @Volatile private var activeSession = -1

    /** Returns the newer release, or null when this build is already the newest. Throws on any problem. */
    private fun latest(): Release? {
        val repo = BuildConfig.GITHUB_REPO
        check(repo.isNotEmpty()) { "updates are off: this build did not come from GitHub Actions" }
        val conn = open("https://api.github.com/repos/$repo/releases/latest")
        conn.setRequestProperty("Accept", "application/vnd.github+json")
        val json = try {
            JSONObject(conn.inputStream.bufferedReader().use { it.readText() })
        } finally {
            conn.disconnect()
        }

        val version = json.getString("tag_name").removePrefix("v").toIntOrNull()
            ?: error("unexpected release tag")
        if (version <= BuildConfig.VERSION_CODE) return null

        val assets = json.getJSONArray("assets")
        var asset: JSONObject? = null
        for (k in 0 until assets.length()) {
            val a = assets.getJSONObject(k)
            if (a.getString("name") == ASSET) asset = a
        }
        if (asset == null) error("release has no $ASSET")

        val url = asset.getString("browser_download_url")
        check(url.startsWith("https://github.com/$repo/releases/download/")) { "unexpected download address" }
        val digest = if (asset.isNull("digest")) "" else asset.getString("digest")
        check(digest.startsWith("sha256:")) { "release has no checksum" }
        val size = asset.getLong("size")
        check(size in 1..MAX_BYTES) { "unexpected file size" }
        val notes = if (json.isNull("body")) "" else json.getString("body").trim().take(1500)
        return Release(version, notes, url, digest.removePrefix("sha256:").lowercase(), size)
    }

    /** For the main screen: finds out whether a newer version exists, without downloading it. */
    fun findNewer(onDone: (release: Release?, error: String?) -> Unit) {
        thread {
            try {
                val r = latest()
                main.post { onDone(r, null) }
            } catch (e: Exception) {
                main.post { onDone(null, "Update check failed: ${e.message}") }
            }
        }
    }

    /** Once a day during a background run: announce a new version once, never install on its own. */
    fun checkDaily(ctx: Context, onDone: () -> Unit) {
        val app = ctx.applicationContext
        thread {
            try {
                val r = latest()
                if (r != null && r.version > Store.notifiedVersion(app)) {
                    notifyAvailable(app, r.version)
                    Store.setNotifiedVersion(app, r.version)
                }
            } catch (e: Exception) {
                Store.log(app, "Update check failed: ${e.message}")
            }
            main.post(onDone)
        }
    }

    /** Downloads, verifies and hands the update to Android. Only ever started by a tap on Install. */
    fun install(ctx: Context, r: Release, onProgress: (Int) -> Unit, onDone: (String) -> Unit) {
        val app = ctx.applicationContext
        thread {
            val msg = try {
                download(app, r) { p -> main.post { onProgress(p) } }
                "Installing version ${r.version}…"
            } catch (e: Exception) {
                "Update failed: ${e.message}"
            }
            main.post { onDone(msg) }
        }
    }

    private fun download(ctx: Context, r: Release, progress: (Int) -> Unit) {
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        params.setSize(r.size)
        if (Build.VERSION.SDK_INT >= 31) {
            // You already chose to install, so skip Android's extra prompt when it allows that.
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        activeSession = id
        var committed = false
        try {
            installer.openSession(id).use { session ->
                val conn = open(r.url)
                try {
                    val sha = MessageDigest.getInstance("SHA-256")
                    var total = 0L
                    var shown = -1
                    conn.inputStream.use { input ->
                        session.openWrite(ASSET, 0, r.size).use { out ->
                            val buf = ByteArray(64 * 1024)
                            while (true) {
                                val n = input.read(buf)
                                if (n < 0) break
                                total += n
                                check(total <= r.size) { "download larger than expected" }
                                sha.update(buf, 0, n)
                                out.write(buf, 0, n)
                                val pct = (total * 100 / r.size).toInt()
                                if (pct != shown) {
                                    shown = pct
                                    progress(pct)
                                }
                            }
                            session.fsync(out)
                        }
                    }
                    check(total == r.size) { "download incomplete" }
                    val hex = sha.digest().joinToString("") { "%02x".format(it) }
                    check(hex == r.sha256) { "checksum did not match, download discarded" }
                } finally {
                    conn.disconnect()
                }
                val result = PendingIntent.getBroadcast(
                    ctx,
                    1,
                    Intent(ctx, InstallReceiver::class.java),
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
                )
                session.commit(result.intentSender)
                committed = true
            }
        } finally {
            // Anything not handed to Android is deleted now, not left in storage.
            if (!committed) {
                try {
                    installer.abandonSession(id)
                } catch (_: Exception) {
                }
            }
            activeSession = -1
        }
    }

    /** Deletes leftovers of earlier interrupted downloads. Safe to call often. */
    fun sweep(ctx: Context) {
        val installer = ctx.packageManager.packageInstaller
        for (s in installer.mySessions) {
            if (s.sessionId == activeSession || s.isCommitted) continue
            try {
                installer.abandonSession(s.sessionId)
            } catch (_: Exception) {
            }
        }
    }

    private fun open(url: String): HttpURLConnection {
        check(url.startsWith("https://")) { "refused a non-secure address" }
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.instanceFollowRedirects = true
        return c
    }

    private fun notifyAvailable(ctx: Context, version: Int) {
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel("updates", "App updates", NotificationManager.IMPORTANCE_DEFAULT)
        )
        val open = PendingIntent.getActivity(
            ctx,
            NOTIFICATION_ID,
            Intent(ctx, MainActivity::class.java)
                .putExtra("update", true)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val n = Notification.Builder(ctx, "updates")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Simkl Check-in update available")
            .setContentText("Version $version is ready. Tap to review and install.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try {
            nm.notify(NOTIFICATION_ID, n)
        } catch (e: SecurityException) {
            // Notification permission not granted; the main screen still offers the update.
        }
    }
}

/** Receives the installer's verdict; shows Android's confirm screen if it wants one. */
class InstallReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    try {
                        ctx.startActivity(confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                    } catch (e: Exception) {
                        Store.log(ctx, "Update waiting: open the app and tap Install again")
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> Store.log(ctx, "App updated")
            else -> {
                val why = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                Store.log(ctx, "Update failed ($status): $why")
                Updater.sweep(ctx)
            }
        }
    }
}
