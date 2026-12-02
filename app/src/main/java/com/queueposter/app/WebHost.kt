package com.queueposter.app

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.webkit.MimeTypeMap
import android.webkit.RenderProcessGoneDetail
import android.webkit.WebChromeClient
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.webkit.WebViewAssetLoader
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InputStream

/**
 * Serves the app's pages from https://appassets.androidplatform.net:
 *   /www/    the extension's own files, unmodified (the newest over-the-air copy if there is one, else the APK's copy)
 *   /shell/  android-shim.js, engine.html ... (always from the APK: they are tied to the native code)
 *   /user/   files the person owns (.env, prompts.json); never replaced by updates
 */
object WebHost {
    @Volatile private var loader: WebViewAssetLoader? = null

    private fun loader(app: App): WebViewAssetLoader = loader ?: synchronized(this) {
        loader ?: WebViewAssetLoader.Builder()
            .setDomain("appassets.androidplatform.net")
            .addPathHandler("/www/") { p -> www(app, p) }
            .addPathHandler("/shell/") { p -> asset(app, "shell/$p") }
            .addPathHandler("/user/") { p -> user(app, p) }
            .build().also { loader = it }
    }

    private fun mime(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "html" -> "text/html"
        "js", "mjs" -> "text/javascript"
        "css" -> "text/css"
        "json" -> "application/json"
        "svg" -> "image/svg+xml"
        "txt", "env" -> "text/plain"
        else -> MimeTypeMap.getSingleton().getMimeTypeFromExtension(name.substringAfterLast('.', "")) ?: "application/octet-stream"
    }

    private fun respond(name: String, s: InputStream): WebResourceResponse {
        val r = WebResourceResponse(mime(name), "utf-8", s)
        r.responseHeaders = mapOf("Cache-Control" to "no-store")      // an update must show up on the next load
        return r
    }

    private fun notFound() = WebResourceResponse("text/plain", "utf-8", 404, "Not Found", mapOf("Cache-Control" to "no-store"), ByteArrayInputStream(ByteArray(0)))

    private fun asset(app: App, path: String): WebResourceResponse =
        try { respond(path, app.assets.open(path)) } catch (e: IOException) { notFound() }

    private fun www(app: App, path: String): WebResourceResponse {
        val rel = path.trimStart('/')
        if (rel.contains("..")) return notFound()
        val over = app.updater.overlayDir()
        val stream: InputStream = try {
            val f = over?.let { File(it, rel) }
            if (f != null && f.isFile && f.canonicalPath.startsWith(over.canonicalPath)) FileInputStream(f) else app.assets.open("www/$rel")
        } catch (e: IOException) { return notFound() }
        // The dashboard page is the one page that needs the shim: add it here, so the extension's file stays untouched.
        if (rel == "dashboard.html") {
            val html = stream.use { it.readBytes().toString(Charsets.UTF_8) }
            val withShim = Regex("(?i)(<!doctype html>)").replaceFirst(html, "$1<script src=\"/shell/android-shim.js\"></script>")
            val out = withShim + "<link rel=\"stylesheet\" href=\"/shell/android.css\"><script src=\"/shell/android-ui.js\"></script>"
            return respond(rel, ByteArrayInputStream(out.toByteArray()))
        }
        return respond(rel, stream)
    }

    private fun user(app: App, path: String): WebResourceResponse {
        val rel = path.trimStart('/')
        if (rel != ".env" && rel != "prompts.json") return notFound()
        val f = File(File(app.filesDir, "user"), rel)
        return if (f.isFile) respond(rel, FileInputStream(f)) else notFound()
    }

    /** Common settings for the two pages the app owns (the visible dashboard and the hidden engine). */
    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    fun setup(wv: WebView, app: App, onGone: () -> Unit, chrome: WebChromeClient? = null) {
        with(wv.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE   // article photos may be plain http
            setSupportMultipleWindows(false)
            textZoom = 100
        }
        wv.addJavascriptInterface(Bridge(app.hub, wv), "NQPNative")
        wv.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(v: WebView, r: WebResourceRequest): WebResourceResponse? = loader(app).shouldInterceptRequest(r.url)
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean {
                if (r.url.toString().startsWith(U.ORIGIN)) return false
                // links to other sites open in the person's browser: these two pages never navigate away
                if (r.url.scheme == "http" || r.url.scheme == "https") {
                    runCatching { app.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(r.url.toString())).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)) }
                }
                return true
            }
            override fun onRenderProcessGone(v: WebView, d: RenderProcessGoneDetail): Boolean { onGone(); return true }
        }
        if (chrome != null) wv.webChromeClient = chrome
    }
}
