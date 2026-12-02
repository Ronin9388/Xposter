package com.queueposter.app

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JsPromptResult
import android.webkit.JsResult
import android.webkit.ValueCallback
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.widget.EditText
import android.widget.FrameLayout

/** The screen: the extension's own dashboard, full screen. Everything real happens in the engine (EngineService). */
class MainActivity : Activity() {
    private lateinit var web: WebView
    private var chooser: ValueCallback<Array<Uri>>? = null
    private val app get() = application as App

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = FrameLayout(this).apply { setBackgroundColor(0xFF0B0F13.toInt()) }
        web = WebView(this)
        root.addView(web, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
        setContentView(root)
        U.fitSystemBars(root)

        WebHost.setup(web, app, onGone = { runOnUiThread { recreate() } }, chrome = chromeClient())
        app.hub.ui = web
        web.loadUrl("${U.ORIGIN}/www/dashboard.html")

        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            !app.prefs.getBoolean("askedNotif", false)) {
            app.prefs.edit().putBoolean("askedNotif", true).apply()
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1)
        }
        if (app.keepAlive) EngineService.start(app)
    }

    override fun onResume() { super.onResume(); web.onResume() }
    override fun onPause() { web.onPause(); super.onPause() }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() { moveTaskToBack(true) }   // the engine keeps running; closing the screen must not stop it

    override fun onDestroy() {
        if (app.hub.ui === web) app.hub.ui = null
        (web.parent as? ViewGroup)?.removeView(web)
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode == 77) {
            chooser?.onReceiveValue(WebChromeClient.FileChooserParams.parseResult(resultCode, data))
            chooser = null
        } else super.onActivityResult(requestCode, resultCode, data)
    }

    private fun chromeClient() = object : WebChromeClient() {
        // <input type=file> (photos, settings import)
        override fun onShowFileChooser(w: WebView, cb: ValueCallback<Array<Uri>>, p: FileChooserParams): Boolean {
            chooser?.onReceiveValue(null)
            chooser = cb
            return try { startActivityForResult(p.createIntent(), 77); true } catch (e: Exception) { chooser = null; false }
        }

        // alert / confirm / prompt are swallowed by a WebView unless the app shows them
        override fun onJsAlert(v: WebView, u: String, m: String, r: JsResult): Boolean {
            AlertDialog.Builder(this@MainActivity).setMessage(m).setPositiveButton(android.R.string.ok) { _, _ -> r.confirm() }.setOnCancelListener { r.cancel() }.show()
            return true
        }

        override fun onJsConfirm(v: WebView, u: String, m: String, r: JsResult): Boolean {
            AlertDialog.Builder(this@MainActivity).setMessage(m)
                .setPositiveButton(android.R.string.ok) { _, _ -> r.confirm() }
                .setNegativeButton(android.R.string.cancel) { _, _ -> r.cancel() }
                .setOnCancelListener { r.cancel() }.show()
            return true
        }

        override fun onJsPrompt(v: WebView, u: String, m: String, def: String?, r: JsPromptResult): Boolean {
            val input = EditText(this@MainActivity).apply { setText(def ?: "") }
            AlertDialog.Builder(this@MainActivity).setMessage(m).setView(input)
                .setPositiveButton(android.R.string.ok) { _, _ -> r.confirm(input.text.toString()) }
                .setNegativeButton(android.R.string.cancel) { _, _ -> r.cancel() }
                .setOnCancelListener { r.cancel() }.show()
            return true
        }

        override fun onConsoleMessage(m: ConsoleMessage): Boolean {
            Log.d("QP-ui", "${m.message()} (${m.sourceId()}:${m.lineNumber()})")
            return true
        }
    }
}
