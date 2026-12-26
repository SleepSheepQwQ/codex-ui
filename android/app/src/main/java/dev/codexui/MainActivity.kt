package dev.codexui

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.Button
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast

/**
 * Thin WebView shell around the codex-ui bridge.
 *
 * The bridge (server.mjs) runs in Termux on the phone; this app only renders
 * http://127.0.0.1:PORT in a WebView. First launch asks for the port once and
 * remembers it. No bundled server, no native modules, no background service.
 */
class MainActivity : Activity() {

    private lateinit var web: WebView
    private lateinit var errorPane: LinearLayout
    private lateinit var errorText: TextView
    private var currentUrl: String = ""
    private var failing = false

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        web = WebView(this).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.useWideViewPort = true
            settings.loadWithOverviewMode = true
            webChromeClient = WebChromeClient()
            webViewClient = object : WebViewClient() {
                override fun onReceivedError(view: WebView, req: WebResourceRequest, err: WebResourceError) {
                    if (req.isForMainFrame) showError(err.description?.toString() ?: "load error")
                }
            }
        }

        errorText = TextView(this).apply {
            textSize = 14f
            setPadding(48, 48, 48, 24)
        }
        val retry = Button(this).apply {
            text = "重试"
            setOnClickListener { failing = false; load(currentUrl) }
        }
        val change = Button(this).apply {
            text = "改地址"
            setOnClickListener { askUrl() }
        }
        errorPane = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = android.view.Gravity.CENTER
            setPadding(48, 48, 48, 48)
            addView(errorText)
            addView(retry)
            addView(change)
            visibility = View.GONE
        }

        val root = FrameLayout(this).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            addView(web, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            addView(errorPane, FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        }
        setContentView(root)

        val saved = getSharedPreferences("codexui", MODE_PRIVATE).getString("url", null)
        if (saved.isNullOrEmpty()) askUrl() else load(saved)
    }

    private fun askUrl() {
        val input = EditText(this).apply {
            setText(currentUrl.ifEmpty { "http://127.0.0.1:8787" })
            setSelection(text.length)
            hint = "http://127.0.0.1:8787"
        }
        android.app.AlertDialog.Builder(this)
            .setTitle("codex-ui 桥地址")
            .setMessage("先在 Termux 里运行：cd ~/codex-ui && npm start")
            .setView(input)
            .setCancelable(false)
            .setPositiveButton("连接") { _, _ ->
                var u = input.text.toString().trim()
                if (!u.startsWith("http")) u = "http://$u"
                getSharedPreferences("codexui", MODE_PRIVATE).edit().putString("url", u).apply()
                failing = false
                load(u)
            }
            .setNegativeButton("退出") { _, _ -> finish() }
            .show()
    }

    private fun load(url: String) {
        currentUrl = url
        errorPane.visibility = View.GONE
        web.visibility = View.VISIBLE
        web.loadUrl(url)
    }

    private fun showError(detail: String) {
        if (failing) return
        failing = true
        web.visibility = View.GONE
        errorPane.visibility = View.VISIBLE
        errorText.text = "连不上 $currentUrl\n\n$detail\n\n请确认 Termux 里的桥已启动：\ncd ~/codex-ui && npm start"
        Toast.makeText(this, "桥未启动或地址不对", Toast.LENGTH_SHORT).show()
    }

    override fun onBackPressed() {
        if (web.canGoBack()) web.goBack() else super.onBackPressed()
    }

    override fun onDestroy() {
        web.destroy()
        super.onDestroy()
    }
}
