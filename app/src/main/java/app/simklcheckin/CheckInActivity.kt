package app.simklcheckin

import android.app.Activity
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Debug only: runs a test check-in with the pages visible, so you can watch what
 * Simkl shows. Scheduled check-ins never use this screen; they run with nothing
 * on screen. Opened from the debug section of the main screen.
 */
class CheckInActivity : Activity() {
    private var runner: Runner? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Logged-in pages: keep them out of screenshots and the recent-apps preview.
        window.addFlags(WindowManager.LayoutParams.FLAG_SECURE or WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        val pad = (16 * resources.displayMetrics.density).toInt()
        val status = TextView(this).apply { setPadding(pad, pad, pad, pad) }
        val container = FrameLayout(this)
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            fitsSystemWindows = true
            addView(status)
            addView(container, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
        })

        val r = Runner(
            this,
            host = container,
            force = true,
            checkUpdate = false,
            onStatus = { status.text = it },
            onEnd = { finish() },
        )
        runner = r
        if (!r.start()) {
            runner = null
            Toast.makeText(this, "A check-in is already running. Try again in a minute.", Toast.LENGTH_LONG).show()
            finish()
        }
    }

    override fun onDestroy() {
        runner?.abort()
        runner = null
        super.onDestroy()
    }
}
