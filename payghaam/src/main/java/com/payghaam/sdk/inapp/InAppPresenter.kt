package com.payghaam.sdk.inapp

import android.annotation.SuppressLint
import android.annotation.TargetApi
import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import org.json.JSONObject

/**
 * Shows one HTML message in a transparent WebView, in a full-screen dialog over
 * the current Activity, so presenting never touches the app's own views.
 * All callbacks run on the main thread.
 */
internal class InAppPresenter {
    var onAction: ((InAppAction) -> Unit)? = null
    /** A plain link in the message HTML, not a `data-pg-action` button. */
    var onLink: ((String) -> Unit)? = null
    /** Rendering failed; the manager closes the message so the queue does not stall. */
    var onFailed: (() -> Unit)? = null
    /** The message is visible: the moment an impression is real. */
    var onVisible: (() -> Unit)? = null
    /** Back pressed or the dialog was cancelled by the system. */
    var onCancelled: (() -> Unit)? = null
    /** The page died after the user had seen it, so it closes without a retry. */
    var onGone: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private var dialog: Dialog? = null
    private var webView: WebView? = null
    private var visible = false
    private var generation = 0
    private val readyTimeout = Runnable {
        if (dialog != null && !visible) {
            Log.w(TAG, "in-app: message did not become ready in time")
            onFailed?.invoke()
        }
    }

    val isPresenting: Boolean get() = dialog != null

    @SuppressLint("SetJavaScriptEnabled")
    fun present(activity: Activity, html: String, language: String?) {
        hide()
        if (activity.isFinishing || activity.isDestroyed) {
            onFailed?.invoke()
            return
        }
        val gen = ++generation
        val web = try {
            WebView(activity)
        } catch (t: Throwable) {
            // No WebView provider (being updated, or disabled on this device).
            Log.w(TAG, "in-app: WebView unavailable: ${t.message}")
            onFailed?.invoke()
            return
        }
        web.setBackgroundColor(Color.TRANSPARENT)
        web.isVerticalScrollBarEnabled = false
        web.overScrollMode = WebView.OVER_SCROLL_NEVER
        web.settings.apply {
            // On for our one nonce'd script; the CSP blocks every other script.
            javaScriptEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            domStorageEnabled = false
            databaseEnabled = false
            javaScriptCanOpenWindowsAutomatically = false
            setSupportMultipleWindows(false)
            setGeolocationEnabled(false)
            mediaPlaybackRequiresUserGesture = true
        }
        web.addJavascriptInterface(Bridge(gen), "PayghaamInApp")
        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest): Boolean {
                // Nothing loads in this WebView after the message itself: links
                // leave the app, and anything else is stopped.
                val url = request.url.toString()
                if (request.hasGesture() && InAppStep.isOpenable(url)) onLink?.invoke(url)
                return true
            }

            override fun onPageFinished(view: WebView, url: String?) {
                // Normally the bridge's "ready" arrives first; this covers a
                // document whose script did not run, so the message still shows.
                if (gen == generation) reveal()
            }

            // Returning false here, or not overriding it, makes Android kill the
            // whole app when the WebView's renderer dies (API 26+). A popup must
            // never take the host app down with it.
            @TargetApi(26)
            override fun onRenderProcessGone(view: WebView, detail: RenderProcessGoneDetail): Boolean {
                if (view !== webView) {
                    view.destroy()
                    return true
                }
                Log.w(TAG, "in-app: WebView renderer gone (crashed=${detail.didCrash()})")
                val seen = visible
                hide()
                if (seen) onGone?.invoke() else onFailed?.invoke()
                return true
            }

            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                // A missing image is the author's problem, not a reason to close.
                if (request.isForMainFrame && gen == generation) {
                    Log.w(TAG, "in-app: load failed: ${error.description}")
                    onFailed?.invoke()
                }
            }
        }

        val d = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar_Fullscreen)
        d.setContentView(web, ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addFlags(WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS)
            setWindowAnimations(android.R.style.Animation_Dialog)
        }
        d.setCancelable(true)
        d.setOnCancelListener { if (gen == generation) onCancelled?.invoke() }
        web.alpha = 0f
        dialog = d
        webView = web
        visible = false
        try {
            d.show()
        } catch (t: Throwable) {
            // The activity's window went away between the check and show().
            Log.w(TAG, "in-app: could not show: ${t.message}")
            dialog = null
            webView = null
            web.destroy()
            onFailed?.invoke()
            return
        }
        web.loadDataWithBaseURL(null, InAppHtml.prepare(html, language, InAppHtml.newNonce()), "text/html", "utf-8", null)
        main.postDelayed(readyTimeout, 8_000)
    }

    fun hide() {
        main.removeCallbacks(readyTimeout)
        generation++
        val d = dialog ?: return
        val web = webView
        dialog = null
        webView = null
        visible = false
        d.setOnCancelListener(null)
        runCatching { if (d.isShowing) d.dismiss() }
        web?.apply {
            removeJavascriptInterface("PayghaamInApp")
            stopLoading()
            destroy()
        }
    }

    private fun reveal() {
        if (visible || dialog == null) return
        visible = true
        main.removeCallbacks(readyTimeout)
        webView?.animate()?.alpha(1f)?.setDuration(200)?.start()
        onVisible?.invoke()
    }

    /**
     * The JavaScript interface. Its methods run on a WebView thread, so each hops
     * to the main thread, and a message from a page we have since replaced is
     * dropped by its generation.
     */
    private inner class Bridge(private val gen: Int) {
        @JavascriptInterface
        fun postMessage(json: String) {
            val body = runCatching { InAppJson.toMap(JSONObject(json)) }.getOrNull() ?: return
            main.post {
                if (gen != generation) return@post
                val action = InAppAction.parse(body)
                if (action == null) {
                    Log.w(TAG, "in-app: ignored bridge message ${body["action"]}")
                    return@post
                }
                if (action === InAppAction.Ready) reveal() else onAction?.invoke(action)
            }
        }
    }

    private companion object {
        const val TAG = "Payghaam"
    }
}
