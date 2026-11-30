package app.simklcheckin

import android.annotation.SuppressLint
import android.content.Context
import android.view.View
import android.webkit.CookieManager
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.ProfileStore
import androidx.webkit.WebViewCompat
import androidx.webkit.WebViewFeature

/**
 * Creates a standard WebView bound to one account's isolated profile.
 *
 * Nothing about the browser identity is altered: the user agent, headers and
 * device characteristics are whatever this phone's WebView reports by default.
 * The only restrictions are local safety ones: no access to files on the
 * phone, and top-level pages may only come from Simkl.
 */
object Browser {
    const val URL = "https://simkl.com/"
    private const val SITE = "simkl.com"

    /** Why a page did not reach the account's home in time. */
    enum class Stuck { CHALLENGE, LOGGED_OUT, OTHER }

    /** Separate cookie jars per account need WebView's multi-profile support. */
    fun supported(): Boolean = WebViewFeature.isFeatureSupported(WebViewFeature.MULTI_PROFILE)

    /**
     * @param headless true when nothing is on screen: page pop-ups are dismissed
     *   instead of shown, because there is no window to show them in.
     * @param onChange called whenever the address, load progress or load state changes.
     * @param onBlocked called with the host of a page that was refused.
     */
    @SuppressLint("SetJavaScriptEnabled")
    fun create(
        ctx: Context,
        account: Int,
        headless: Boolean,
        onChange: () -> Unit = {},
        onBlocked: (String) -> Unit = {},
    ): WebView {
        val wv = WebView(ctx)
        val name = "account${account + 1}"
        // The profile must be chosen before the WebView is used for anything else.
        ProfileStore.getInstance().getOrCreateProfile(name)
        WebViewCompat.setProfile(wv, name)

        wv.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            setGeolocationEnabled(false)
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            safeBrowsingEnabled = true
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
        }
        val cookies = cookies(wv)
        cookies.setAcceptCookie(true)
        cookies.setAcceptThirdPartyCookies(wv, true)

        val allowed = allowedHosts(ctx)
        wv.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // Parts of a page (images, scripts, security-check frames) load freely;
                // only whole-page navigations are limited.
                if (!request.isForMainFrame) return false
                val uri = request.url
                if (uri.scheme == "about") return false
                if (uri.scheme == "https" && isAllowed(uri.host, allowed)) return false
                onBlocked(uri.host ?: uri.scheme ?: "unknown")
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) = onChange()

            override fun doUpdateVisitedHistory(view: WebView, url: String?, isReload: Boolean) = onChange()
        }

        wv.webChromeClient = object : WebChromeClient() {
            override fun onProgressChanged(view: WebView, newProgress: Int) = onChange()

            override fun onJsAlert(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                if (!headless) return super.onJsAlert(view, url, message, result)
                result.cancel()
                return true
            }

            override fun onJsConfirm(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                if (!headless) return super.onJsConfirm(view, url, message, result)
                result.cancel()
                return true
            }

            override fun onJsPrompt(
                view: WebView, url: String?, message: String?, defaultValue: String?, result: JsPromptResult
            ): Boolean {
                if (!headless) return super.onJsPrompt(view, url, message, defaultValue, result)
                result.cancel()
                return true
            }

            override fun onJsBeforeUnload(view: WebView, url: String?, message: String?, result: JsResult): Boolean {
                if (!headless) return super.onJsBeforeUnload(view, url, message, result)
                result.confirm()
                return true
            }
        }
        return wv
    }

    /** Gives a WebView that is not on screen a real phone-sized page to lay out. */
    fun layoutOffscreen(ctx: Context, wv: WebView) {
        val dm = ctx.resources.displayMetrics
        wv.measure(
            View.MeasureSpec.makeMeasureSpec(dm.widthPixels, View.MeasureSpec.EXACTLY),
            View.MeasureSpec.makeMeasureSpec(dm.heightPixels, View.MeasureSpec.EXACTLY)
        )
        wv.layout(0, 0, dm.widthPixels, dm.heightPixels)
    }

    private fun cookies(wv: WebView): CookieManager = WebViewCompat.getProfile(wv).cookieManager

    /** Writes cookies to disk so the session survives the app being closed. */
    fun flush(wv: WebView) {
        cookies(wv).flush()
    }

    /** simkl.com, plus the site of any saved home page in case Simkl ever moves it. */
    private fun allowedHosts(ctx: Context): Set<String> {
        val hosts = mutableSetOf(SITE)
        for (i in 0 until Store.COUNT) {
            Store.home(ctx, i)?.substringBefore('/')?.takeIf { it.isNotEmpty() }?.let { hosts += it }
        }
        return hosts
    }

    private fun isAllowed(host: String?, allowed: Set<String>): Boolean {
        val h = host?.lowercase()?.removePrefix("www.") ?: return false
        return allowed.any { h == it || h.endsWith(".$it") }
    }

    fun normalize(url: String?): String =
        (url ?: "").lowercase()
            .substringBefore('#')
            .substringBefore('?')
            .removePrefix("https://")
            .removePrefix("http://")
            .removePrefix("www.")
            .trimEnd('/')

    /** True when the WebView is on the logged-in page learned during setup. */
    fun isHome(ctx: Context, account: Int, url: String?): Boolean {
        val home = Store.home(ctx, account) ?: return false
        return normalize(url).startsWith(home)
    }

    /** Best guess at why a page got stuck, from where it ended up. */
    fun classify(url: String?, title: String?, progress: Int): Stuck {
        val u = normalize(url)
        val t = (title ?: "").lowercase()
        return when {
            "just a moment" in t || "attention required" in t || "cdn-cgi" in u -> Stuck.CHALLENGE
            progress == 100 && (u == SITE || "login" in u || "signin" in u || "sign-in" in u || "sign_in" in u) ->
                Stuck.LOGGED_OUT
            else -> Stuck.OTHER
        }
    }
}
