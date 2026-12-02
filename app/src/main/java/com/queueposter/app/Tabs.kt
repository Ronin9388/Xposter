package com.queueposter.app

import android.annotation.SuppressLint
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.JsResult
import android.webkit.WebChromeClient
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.webkit.WebResourceRequest
import org.json.JSONArray
import org.json.JSONObject
import java.util.UUID
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * chrome.tabs for the engine: every "tab" is an off-screen WebView with a desktop user agent, sharing the app's cookies
 * (so the one-time X login is remembered). chrome.scripting.executeScript(func) becomes evaluateJavascript(func source),
 * and the result comes back through the NQPTab bridge, because evaluateJavascript cannot wait for a promise.
 */
class Tabs(private val app: App) {
    private class Tab(val id: Int, val view: WebView) {
        @Volatile var url = ""
        @Volatile var status = "loading"
        val waiters = ConcurrentHashMap<String, (Boolean, String) -> Unit>()
    }

    private val tabs = ConcurrentHashMap<Int, Tab>()
    private val seq = AtomicInteger(1000)
    private val main = Handler(Looper.getMainLooper())

    private fun <T> onMain(f: () -> T): T {
        if (Looper.myLooper() == Looper.getMainLooper()) return f()
        val t = FutureTask(Callable { f() })
        main.post(t)
        return t.get(30, TimeUnit.SECONDS)
    }

    private fun json(t: Tab) = JSONObject().put("id", t.id).put("url", t.url).put("status", t.status)
        .put("active", false).put("discarded", false).put("windowId", 1)

    fun create(url: String): String = onMain {
        val id = seq.incrementAndGet()
        val tab = Tab(id, newView(id))
        tab.url = url
        tabs[id] = tab
        tab.view.loadUrl(url)
        json(tab).toString()
    }

    fun update(id: Int, url: String?): String = onMain {
        val t = tabs[id] ?: throw IllegalStateException("No tab with id: $id")
        if (!url.isNullOrBlank()) { t.status = "loading"; t.url = url; t.view.loadUrl(url) }
        json(t).toString()
    }

    fun reload(id: Int): String = onMain {
        val t = tabs[id] ?: throw IllegalStateException("No tab with id: $id")
        t.view.reload()
        "null"
    }

    fun get(id: Int): String = json(tabs[id] ?: throw IllegalStateException("No tab with id: $id")).toString()

    fun list(): String = JSONArray().also { a -> tabs.values.forEach { a.put(json(it)) } }.toString()

    fun remove(ids: List<Int>) = onMain {
        for (id in ids) {
            val t = tabs.remove(id) ?: continue
            failAll(t, "The tab was closed")
            t.view.stopLoading()
            t.view.destroy()
        }
    }

    fun destroyAll() {
        val ids = tabs.keys.toList()
        if (ids.isNotEmpty()) remove(ids)
    }

    /** Runs `code` (a parenthesised function expression) with the JSON array `argsRaw` inside the tab; reports {"result":..} or an error. */
    fun exec(id: Int, code: String, argsRaw: String, done: (Boolean, String) -> Unit) {
        val t = tabs[id] ?: throw IllegalStateException("No tab with id: $id")
        val call = UUID.randomUUID().toString()
        t.waiters[call] = done
        val js = "(async()=>{try{const __r=await $code.apply(null,JSON.parse(${U.quote(argsRaw)}));" +
            "NQPTab.done(${U.quote(call)},JSON.stringify({result:__r===undefined?null:__r}))}" +
            "catch(e){NQPTab.done(${U.quote(call)},JSON.stringify({error:String((e&&e.message)||e)}))}})()"
        main.post { if (tabs[id] === t) t.view.evaluateJavascript(js, null) }
        main.postDelayed({ t.waiters.remove(call)?.invoke(false, "The page script did not finish in 5 minutes") }, 5 * 60_000L)
    }

    private fun failAll(t: Tab, why: String) {
        for (k in t.waiters.keys.toList()) t.waiters.remove(k)?.invoke(false, why)
    }

    private fun event(t: Tab, status: String) {
        val tab = JSONObject().put("id", t.id).put("url", t.url).put("status", status)
        val ev = JSONObject().put("id", t.id).put("change", JSONObject().put("status", status).put("url", t.url)).put("tab", tab)
        app.hub.event(app.hub.engine, "tab", ev.toString())
    }

    /** What the page can call. Only done(): the page can never reach the app's own bridge. */
    private inner class Bridge(private val tab: () -> Tab?) {
        @JavascriptInterface
        fun done(call: String, json: String) {
            val t = tab() ?: return
            val w = t.waiters.remove(call) ?: return
            if (json.startsWith("{\"error\":")) w(false, runCatching { JSONObject(json).getString("error") }.getOrDefault("script error")) else w(true, json)
        }
    }

    @SuppressLint("SetJavaScriptEnabled", "JavascriptInterface")
    private fun newView(id: Int): WebView {
        val wv = WebView(app)
        with(wv.settings) {
            javaScriptEnabled = true
            domStorageEnabled = true
            userAgentString = U.desktopUa(app)
            mediaPlaybackRequiresUserGesture = false
            useWideViewPort = true
            loadWithOverviewMode = true
            setSupportMultipleWindows(false)
            javaScriptCanOpenWindowsAutomatically = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
        }
        CookieManager.getInstance().setAcceptThirdPartyCookies(wv, true)
        wv.addJavascriptInterface(Bridge { tabs[id] }, "NQPTab")
        wv.webViewClient = object : WebViewClient() {
            override fun onPageStarted(v: WebView, url: String, f: Bitmap?) {
                val t = tabs[id] ?: return
                t.url = url; t.status = "loading"
                failAll(t, "The page navigated before the script finished")
                event(t, "loading")
            }
            override fun onPageFinished(v: WebView, url: String) {
                val t = tabs[id] ?: return
                t.url = url; t.status = "complete"
                event(t, "complete")
            }
            // X must not hand the page over to another app (intent://, twitter://)
            override fun shouldOverrideUrlLoading(v: WebView, r: WebResourceRequest): Boolean =
                r.url.scheme != "http" && r.url.scheme != "https"
        }
        // nobody is there to answer a "leave this page?" box: accept it, so navigating away from the composer never hangs
        wv.webChromeClient = object : WebChromeClient() {
            override fun onJsAlert(v: WebView, u: String, m: String, r: JsResult): Boolean { r.confirm(); return true }
            override fun onJsConfirm(v: WebView, u: String, m: String, r: JsResult): Boolean { r.confirm(); return true }
            override fun onJsBeforeUnload(v: WebView, u: String, m: String, r: JsResult): Boolean { r.confirm(); return true }
        }
        // An unattached WebView has size 0 and x.com would lay out nothing: give it a desktop-sized virtual screen.
        val d = app.resources.displayMetrics.density
        val w = (1280 * d).toInt()
        val h = (900 * d).toInt()
        wv.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY))
        wv.layout(0, 0, w, h)
        wv.onResume()
        wv.resumeTimers()
        return wv
    }
}
