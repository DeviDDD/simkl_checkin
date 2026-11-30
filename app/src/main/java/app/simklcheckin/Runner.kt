package app.simklcheckin

import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.ViewGroup
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.webkit.WebView

/**
 * One check-in run: opens simkl.com for each pending account, one after another.
 * With [host] null the pages load without ever appearing on screen; with a host
 * they are shown inside it (used only by the "watch a test run" debug screen).
 * An account is marked done only when its page reaches the home learned during setup.
 * Everything here runs on the main thread.
 */
class Runner(
    private val ctx: Context,
    private val host: ViewGroup?,
    private val force: Boolean,
    private val checkUpdate: Boolean,
    private val onStatus: (String) -> Unit = {},
    private val onEnd: () -> Unit,
) {
    companion object {
        private const val PAGE_TIMEOUT_MS = 45_000L
        private const val DWELL_MS = 1_500L
        /** Android allows a short background task about 3 minutes; stop well before that. */
        private const val BUDGET_MS = 150_000L

        /** Only one run at a time, whether from an alarm, the network or a test. */
        var busy = false
            private set

        fun online(ctx: Context): Boolean {
            val cm = ctx.getSystemService(ConnectivityManager::class.java)
            val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
            return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
                caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        }
    }

    private val handler = Handler(Looper.getMainLooper())
    private val startedAt = SystemClock.elapsedRealtime()
    private val queue = ArrayDeque<Int>()
    private var current: WebView? = null
    private var account = -1
    private var generation = 0
    private var dwelling = false
    private var trimCache = false
    private var ended = false

    private val timeout = Runnable { fail() }

    /** Returns false if another run is already in progress. */
    fun start(): Boolean {
        if (busy) return false
        busy = true

        if (!Browser.supported()) {
            Store.log(ctx, "WebView on this phone is too old for separate profiles")
            end()
            return true
        }
        for (i in 0 until Store.COUNT) {
            val skip = Store.home(ctx, i) == null ||
                (!force && (Store.isDone(ctx, i) || Store.isPaused(ctx, i)))
            if (!skip) queue.addLast(i)
        }
        if (queue.isEmpty()) {
            end()
            return true
        }
        if (!online(ctx)) {
            Store.log(ctx, "No internet, will retry when the connection returns")
            Retry.whenOnline(ctx)
            end()
            return true
        }
        trimCache = Store.cacheTrimDue(ctx)
        next()
        return true
    }

    private fun next() {
        if (ended) return
        val i = queue.removeFirstOrNull() ?: return finish()
        val left = BUDGET_MS - (SystemClock.elapsedRealtime() - startedAt)
        if (left < PAGE_TIMEOUT_MS + DWELL_MS) {
            Store.log(ctx, "Out of time, remaining accounts wait for the next slot")
            trimCache = false
            return finish()
        }

        account = i
        dwelling = false
        val token = ++generation
        onStatus("Checking in account ${i + 1}…")
        val wv = Browser.create(
            ctx, i,
            headless = host == null,
            onChange = { if (token == generation) check() },
            onBlocked = { h -> Store.log(ctx, "Account ${i + 1}: refused to open $h") },
        )
        current = wv
        if (host != null) {
            host.addView(wv, ViewGroup.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        } else {
            Browser.layoutOffscreen(ctx, wv)
        }
        wv.loadUrl(Browser.URL)
        handler.postDelayed(timeout, PAGE_TIMEOUT_MS)
    }

    /** Called on every page event instead of polling. */
    private fun check() {
        val wv = current ?: return
        if (ended || dwelling) return
        if (wv.progress == 100 && Browser.isHome(ctx, account, wv.url)) {
            dwelling = true
            handler.removeCallbacks(timeout)
            val token = generation
            // Stay on the loaded page briefly before closing it.
            handler.postDelayed({ if (token == generation && !ended) succeed() }, DWELL_MS)
        }
    }

    private fun succeed() {
        val i = account
        Store.markDone(ctx, i)
        Store.clearFailures(ctx, i)
        Store.cancelAttention(ctx, i)
        Store.log(ctx, "Account ${i + 1} checked in")
        closeCurrent()
        next()
    }

    private fun fail() {
        val wv = current ?: return next()
        val i = account
        val where = "${wv.title ?: "no title"} (${Browser.normalize(wv.url)})"
        when (Browser.classify(wv.url, wv.title, wv.progress)) {
            Browser.Stuck.CHALLENGE -> {
                Store.log(ctx, "Account ${i + 1} FAILED, security check at: $where")
                Store.notifyAttention(ctx, i, "Simkl is showing a security check. Tap to complete it.")
            }
            Browser.Stuck.LOGGED_OUT -> {
                if (Store.addLoggedOut(ctx, i) >= 2) {
                    Store.pauseToday(ctx, i)
                    Store.log(ctx, "Account ${i + 1} looks logged out, paused for today")
                    Store.notifyAttention(ctx, i, "Looks logged out. Tap to log in again.")
                } else {
                    Store.log(ctx, "Account ${i + 1} looks logged out, will try once more")
                }
            }
            Browser.Stuck.OTHER -> {
                Store.log(ctx, "Account ${i + 1} FAILED, stuck at: $where")
                Store.notifyAttention(ctx, i, "Check-in did not finish. Tap to check this account.")
            }
        }
        closeCurrent()
        next()
    }

    private fun closeCurrent() {
        generation++
        handler.removeCallbacks(timeout)
        val wv = current ?: return
        current = null
        wv.stopLoading()
        if (trimCache) wv.clearCache(true)
        Browser.flush(wv)
        host?.removeView(wv)
        wv.destroy()
    }

    private fun finish() {
        if (ended) return
        if (trimCache) Store.markCacheTrimmed(ctx)
        onStatus("Finished")
        if (checkUpdate && online(ctx) && Store.shouldCheckUpdate(ctx)) {
            Updater.checkDaily(ctx.applicationContext) { end() }
        } else {
            end()
        }
    }

    private fun end() {
        if (ended) return
        ended = true
        busy = false
        // State changed during the run, so the next alarm may now be tomorrow.
        Scheduler.schedule(ctx)
        onEnd()
    }

    /** Stops immediately without reporting back, e.g. when Android ends the task or the screen closes. */
    fun abort() {
        if (ended) return
        ended = true
        busy = false
        closeCurrent()
        handler.removeCallbacksAndMessages(null)
        Scheduler.schedule(ctx)
    }
}
