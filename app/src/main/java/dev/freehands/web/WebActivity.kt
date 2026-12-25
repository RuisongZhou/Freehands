package dev.freehands.web

import android.annotation.SuppressLint
import android.app.Activity
import android.graphics.Bitmap
import android.os.Bundle
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.EditText
import android.widget.LinearLayout

/**
 * Freehands' own browser: the system WebView, one page per screen. A task
 * gets it on its background display, so the user's browser and its tabs stay
 * out of it. Sign-ins made here stay here.
 */
class WebActivity : Activity() {
    lateinit var web: WebView
        private set
    var loading = false
        private set
    var failure: String? = null
        private set
    var ready = false
        private set
    private lateinit var address: EditText

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val agent = assets.open("web_agent.js").bufferedReader().readText()
        address = EditText(this).apply {
            setSingleLine()
            hint = "网址"
            textSize = 14f
            inputType = EditorInfo.TYPE_TEXT_VARIATION_URI
            imeOptions = EditorInfo.IME_ACTION_GO
            setOnEditorActionListener { _, _, _ -> go(text.toString()); true }
        }
        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            settings.allowFileAccess = false
            settings.allowContentAccess = false
            settings.mediaPlaybackRequiresUserGesture = false
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onPageStarted(view: WebView, url: String, icon: Bitmap?) {
                    loading = true
                    failure = null
                    address.setText(url)
                }

                override fun onPageFinished(view: WebView, url: String) {
                    view.evaluateJavascript(agent) { loading = false }
                }

                override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                    if (request.isForMainFrame) failure = error.description.toString()
                }

                /** Links into other apps stay unopened: a page must not start things on the phone. */
                override fun shouldOverrideUrlLoading(view: WebView, request: WebResourceRequest) =
                    request.url.scheme?.lowercase() !in listOf("http", "https")
            }
        }
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            addView(address, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
            addView(web, LinearLayout.LayoutParams(MATCH_PARENT, 0, 1f))
            setOnApplyWindowInsetsListener { v, insets ->
                val bars = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
                v.setPadding(bars.left, bars.top, bars.right, bars.bottom)
                WindowInsets.CONSUMED
            }
        }
        setContentView(column)
        onBackInvokedDispatcher.registerOnBackInvokedCallback(0) { if (web.canGoBack()) web.goBack() else finish() }
        web.requestFocus()
        Web.attach(display!!.displayId, this)
        ready = true
    }

    /** Set before the load starts, so nobody mistakes the old page for the new one. */
    fun go(url: String) {
        loading = true
        failure = null
        web.loadUrl(if ("://" in url) url else "https://$url")
    }

    fun expectLoad(step: WebView.() -> Unit) {
        loading = true
        web.step()
    }

    override fun onDestroy() {
        Web.detach(this)
        web.destroy()
        super.onDestroy()
    }
}
