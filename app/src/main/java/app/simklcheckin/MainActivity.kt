package app.simklcheckin

import android.Manifest
import android.app.Activity
import android.app.AlarmManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast

/**
 * Setup and status screen. Rebuilt every time it comes to the front.
 * Phase 1 keeps the old simple layout; the redesign comes in phase 2.
 */
class MainActivity : Activity() {
    private lateinit var box: LinearLayout

    // Update state survives re-renders while the screen is open.
    private var release: Updater.Release? = null
    private var updateMsg: String? = null
    private var installing = false
    private var progressView: TextView? = null

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
    }

    override fun onResume() {
        super.onResume()
        Scheduler.schedule(this)
        if (!installing) Updater.sweep(this)
        val fromNotification = intent.getBooleanExtra("update", false)
        if (fromNotification) intent.removeExtra("update")
        render()
        if (fromNotification && !installing) checkForUpdate()
    }

    private fun render() {
        val pad = (16 * resources.displayMetrics.density).toInt()
        box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val scroll = ScrollView(this)
        scroll.fitsSystemWindows = true
        scroll.addView(box)
        setContentView(scroll)
        progressView = null

        if (!Browser.supported()) {
            text("Android System WebView on this phone is too old to keep three accounts apart. Update it in the Play Store, then reopen this app.")
            return
        }

        for (i in 0 until Store.COUNT) {
            val state = when {
                Store.home(this, i) == null -> "tap to set up"
                Store.isDone(this, i) -> "checked in today"
                Store.isPaused(this, i) -> "logged out, tap to log in"
                else -> "pending today"
            }
            button("Account ${i + 1}: $state") {
                startActivity(Intent(this, LoginActivity::class.java).putExtra("account", i))
            }
        }

        button("Run check-in now (test)") {
            CheckInService.start(this, force = true)
            Toast.makeText(this, "Running in the background. Reopen this screen in a minute to see the result.", Toast.LENGTH_LONG).show()
        }

        val missing = missingPermission()
        if (missing != null) {
            button("Required: ${missing.first}") { missing.second() }
        } else {
            text("All permissions granted.")
        }

        renderUpdate()

        val logging = Store.loggingOn(this)
        button(if (logging) "Debug log: ON (tap to turn off and erase)" else "Debug log: OFF (tap to turn on)") {
            Store.setLogging(this, !logging)
            render()
        }
        if (logging) {
            button("Share log") {
                val send = Intent(Intent.ACTION_SEND)
                    .setType("text/plain")
                    .putExtra(Intent.EXTRA_TEXT, Store.readLog(this))
                startActivity(Intent.createChooser(send, "Share log"))
            }
            button("Watch a test run on screen") {
                startActivity(Intent(this, CheckInActivity::class.java))
            }
            text("Last 10 log lines, newest first:\n${Store.readLog(this)}")
        }
    }

    private fun renderUpdate() {
        text("Installed version: ${BuildConfig.VERSION_CODE}")
        val r = release
        if (r != null) {
            val notes = r.notes.ifEmpty { "No notes for this release." }
            text("Version ${r.version} is available.\n\nWhat's new:\n$notes")
            if (installing) {
                progressView = text("Downloading…")
            } else {
                button("Install version ${r.version}") { install(r) }
            }
        } else {
            button("Check for updates") { checkForUpdate() }
        }
        updateMsg?.let { text(it) }
    }

    private fun checkForUpdate() {
        updateMsg = "Checking…"
        render()
        Updater.findNewer { r, error ->
            release = r
            updateMsg = error ?: if (r == null) "You have the latest version." else null
            if (!isDestroyed) render()
        }
    }

    private fun install(r: Updater.Release) {
        if (!packageManager.canRequestPackageInstalls()) {
            startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName")))
            return
        }
        installing = true
        updateMsg = null
        render()
        Updater.install(
            this, r,
            onProgress = { pct -> progressView?.text = "Downloading… $pct%" },
            onDone = { msg ->
                installing = false
                updateMsg = msg
                if (!isDestroyed) render()
            },
        )
    }

    /** The first permission still missing, with the action that opens its setting. */
    private fun missingPermission(): Pair<String, () -> Unit>? {
        val pkg = Uri.parse("package:$packageName")
        if (!getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)) {
            return "turn off battery optimisation" to {
                startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, pkg))
            }
        }
        if (Build.VERSION.SDK_INT >= 31 &&
            !getSystemService(AlarmManager::class.java).canScheduleExactAlarms()
        ) {
            return "allow exact alarms" to {
                startActivity(Intent(Settings.ACTION_REQUEST_SCHEDULE_EXACT_ALARM, pkg))
            }
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            return "allow notifications" to {
                requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
            }
        }
        if (!packageManager.canRequestPackageInstalls()) {
            return "allow installing updates" to {
                startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, pkg))
            }
        }
        return null
    }

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, results: IntArray) {
        super.onRequestPermissionsResult(code, perms, results)
        render()
    }

    private fun button(label: String, onClick: () -> Unit) {
        val b = Button(this)
        b.text = label
        b.isAllCaps = false
        b.setOnClickListener { onClick() }
        box.addView(b)
    }

    private fun text(value: String): TextView {
        val t = TextView(this)
        t.text = value
        t.setTextIsSelectable(true)
        t.setPadding(0, 24, 0, 24)
        box.addView(t)
        return t
    }
}
