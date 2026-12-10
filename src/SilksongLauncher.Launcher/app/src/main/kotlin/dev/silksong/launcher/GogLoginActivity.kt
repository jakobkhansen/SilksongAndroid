// GogLoginActivity — GOG's own login page, for GogAuth.
//
// GOG has no QR sign-in and no device-code flow: a third-party client shows
// GOG's login page and catches where it sends the browser afterwards. That
// redirect, to embed.gog.com/on_login_success, carries a one-time code and the
// state this screen started with; the code goes back to the caller, which
// exchanges it (GogAuth.authenticateWithCode). The redirect itself is never
// loaded.
//
// Modelled on GameNative's GOGOAuthActivity and its WebView settings: script
// and DOM storage on, because GOG's page needs both, and file and content
// access off, because an OAuth page has no business with either.
//
// Result protocol:
//   RESULT_OK + EXTRA_CODE   the code to exchange
//   RESULT_CANCELED          backed out, or the page could not be loaded

package dev.silksong.launcher

import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebSettings
import android.webkit.WebStorage
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ProgressBar

class GogLoginActivity : Activity() {

    companion object {
        const val EXTRA_CODE = "gog_code"
        private const val SAVED_STATE = "oauth_state"
        private const val SAVED_URL = "auth_url"
    }

    private var state: String? = null
    private var savedUrl: String? = null
    private lateinit var web: WebView
    private var finishedWith = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // A rotation keeps the attempt it is in the middle of, so the redirect
        // still carries the state this screen expects.
        val (url, expected) = savedInstanceState?.let { saved ->
            val u = saved.getString(SAVED_URL)
            val s = saved.getString(SAVED_STATE)
            if (u != null && s != null) u to s else null
        } ?: GogAuth.loginUrlWithState()
        state = expected

        val progress = ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
            isIndeterminate = true
        }
        web = WebView(this).apply {
            layoutParams = ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            setBackgroundColor(Color.WHITE)
            settings.apply {
                javaScriptEnabled = true
                domStorageEnabled = true
                loadWithOverviewMode = true
                useWideViewPort = true
                builtInZoomControls = true
                displayZoomControls = false
                setSupportZoom(true)
                allowFileAccess = false
                allowContentAccess = false
                mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
            }
            webViewClient = object : WebViewClient() {
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean =
                    handle(request.url.toString())

                @Deprecated("Deprecated in API 24")
                override fun shouldOverrideUrlLoading(view: WebView, url: String): Boolean = handle(url)

                // A server-side redirect does not always go through
                // shouldOverrideUrlLoading, so the start of every page is
                // looked at as well.
                override fun onPageStarted(view: WebView, url: String, favicon: Bitmap?) {
                    if (!handle(url)) super.onPageStarted(view, url, favicon)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    progress.visibility = android.view.View.GONE
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) {
                        LauncherLog.log("gog: login page failed to load: ${error.errorCode} ${error.description}")
                    }
                }
            }
        }
        CookieManager.getInstance().setAcceptCookie(true)

        setContentView(FrameLayout(this).apply {
            setBackgroundColor(Color.parseColor("#0D0A0B"))
            addView(web)
            addView(progress, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT))
        })
        savedUrl = url
        // A fresh session every time. GOG's cookies from a previous sign-in
        // would otherwise send the page straight back with a code for that
        // same account and no form -- and signing out to use another account,
        // the way out of "this account does not own the game", would do nothing.
        WebStorage.getInstance().deleteAllData()
        CookieManager.getInstance().removeAllCookies {
            CookieManager.getInstance().flush()
            if (!isFinishing && !isDestroyed) web.loadUrl(url)
        }
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        state?.let { outState.putString(SAVED_STATE, it) }
        savedUrl?.let { outState.putString(SAVED_URL, it) }
    }

    /** True when [url] is the redirect, which is then handled here and never loaded. */
    private fun handle(url: String): Boolean {
        val parsed = runCatching { Uri.parse(url) }.getOrNull() ?: return false
        val expected = Uri.parse(GogAuth.REDIRECT_URI)
        val isRedirect = parsed.scheme.equals(expected.scheme, ignoreCase = true) &&
            parsed.host.equals(expected.host, ignoreCase = true) &&
            parsed.path == expected.path
        if (!isRedirect) return false
        if (finishedWith) return true
        if (parsed.getQueryParameter("state") != state) {
            // Not from the attempt this screen started: its code is not used.
            LauncherLog.log("gog: login redirect with the wrong state; ignored")
            return true
        }
        val code = parsed.getQueryParameter("code")
        if (code.isNullOrEmpty()) {
            LauncherLog.log("gog: login redirect without a code: ${parsed.getQueryParameter("error") ?: "no reason given"}")
            return true
        }
        finishedWith = true
        setResult(RESULT_OK, Intent().putExtra(EXTRA_CODE, code))
        finish()
        return true
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else {
            setResult(RESULT_CANCELED)
            @Suppress("DEPRECATION")
            super.onBackPressed()
        }
    }

    override fun onDestroy() {
        web.stopLoading()
        web.destroy()
        wipeSession()
        super.onDestroy()
    }

    /**
     * Forgets GOG's web session, whichever way this screen is left.
     *
     * Signing in leaves GOG's own login cookies in the WebView's cookie
     * database, in plain text, and they are a sign-in to the account in their
     * own right. The app never needs them again -- what it keeps is the token,
     * encrypted (GogAuth) -- so they are not kept either.
     */
    private fun wipeSession() {
        WebStorage.getInstance().deleteAllData()
        val cookies = CookieManager.getInstance()
        cookies.removeAllCookies { cookies.flush() }
    }
}
