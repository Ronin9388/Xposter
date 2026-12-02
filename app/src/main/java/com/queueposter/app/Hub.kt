package com.queueposter.app

import android.Manifest
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.MediaStore
import android.provider.Settings
import android.util.Base64
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebStorage
import android.webkit.WebView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/** What the pages can call: one generic async call plus a synchronous boot-info read. */
class Bridge(private val hub: Hub, private val view: WebView) {
    @JavascriptInterface
    fun call(id: String, method: String, args: String) = hub.handle(view, id, method, args)

    @JavascriptInterface
    fun boot(): String = hub.bootInfo()
}

/**
 * The native end of android-shim.js. Pages call hub.handle(); the answer goes back as
 * window.__nqp.reply(id, ok, json). Method names and payloads are listed in docs/PORTING-MAP.md
 * (and are exactly what tools/test-e2e.mjs mocks).
 */
class Hub(private val app: App) {
    @Volatile var ui: WebView? = null
    @Volatile var engine: WebView? = null
    @Volatile private var engineReady = false
    @Volatile private var confirmed = true

    private val io = Executors.newCachedThreadPool()
    private val main = Handler(Looper.getMainLooper())
    private val waiting = ConcurrentHashMap<String, Pair<WebView, String>>()   // engine message id -> who asked
    @Volatile private var lastCheck = 0L

    // ---------- plumbing ----------
    fun handle(view: WebView, id: String, method: String, argsJson: String) {
        io.execute {
            try {
                val a = if (argsJson == "null") JSONObject() else JSONObject(argsJson)
                val out = dispatch(view, id, method, a)
                if (out != null) reply(view, id, true, out)      // null = the answer comes later (see msg.send, tabs.exec)
            } catch (e: Throwable) {
                reply(view, id, false, JSONObject().put("message", e.message ?: e.toString()).toString())
            }
        }
    }

    fun reply(view: WebView?, id: String, ok: Boolean, json: String?) {
        view ?: return
        val js = "window.__nqp&&window.__nqp.reply(${U.quote(id)},$ok,${if (json == null) "null" else U.quote(json)})"
        main.post { view.evaluateJavascript(js, null) }
    }

    fun event(view: WebView?, name: String, json: String?) {
        view ?: return
        val js = "window.__nqp&&window.__nqp.event(${U.quote(name)},${if (json == null) "null" else U.quote(json)})"
        main.post { view.evaluateJavascript(js, null) }
    }

    fun broadcast(name: String, json: String?) {
        event(ui, name, json)
        event(engine, name, json)
    }

    fun attachEngine(wv: WebView?) {
        engine = wv
        engineReady = false
        for ((k, w) in waiting) { reply(w.first, w.second, false, JSONObject().put("message", "The engine restarted. Try again.").toString()); waiting.remove(k) }
    }

    fun bootInfo(): String = JSONObject()
        .put("shell", BuildConfig.VERSION_NAME).put("shellCode", BuildConfig.VERSION_CODE)
        .put("web", app.updater.webVersion()).toString()

    // ---------- the methods ----------
    private fun dispatch(view: WebView, id: String, method: String, a: JSONObject): String? = when (method) {
        "storage.get" -> app.store.get(a.optJSONArray("keys"))
        "storage.set" -> { broadcast("storage", app.store.set(a.getJSONObject("items"))); "null" }
        "storage.remove" -> { broadcast("storage", app.store.remove(strings(a.optJSONArray("keys")))); "null" }
        "storage.clear" -> { app.store.clear(); "null" }

        "http" -> app.http.fetch(a)
        "http.cancel" -> { app.http.cancel(a.getString("rid")); "null" }

        "msg.send" -> { toEngine(view, id, a.getString("message")); null }
        "msg.reply" -> {
            waiting.remove(a.getString("mid"))?.let { reply(it.first, it.second, true, a.getString("response")) }
            "null"
        }

        "tabs.create" -> app.tabs.create(a.optString("url"))
        "tabs.update" -> app.tabs.update(a.getInt("id"), a.optString("url").ifBlank { null })
        "tabs.remove" -> { app.tabs.remove(ints(a.getJSONArray("ids"))); "null" }
        "tabs.reload" -> app.tabs.reload(a.getInt("id"))
        "tabs.get" -> app.tabs.get(a.getInt("id"))
        "tabs.list" -> app.tabs.list()
        "tabs.exec" -> {
            app.tabs.exec(a.getInt("id"), a.getString("code"), a.getString("args")) { ok, out ->
                reply(view, id, ok, if (ok) out else JSONObject().put("message", out).toString())
            }
            null
        }

        "notify" -> { notify(a.optString("title", "Queue Poster"), a.optString("message")); "null" }
        "engine.ready" -> { engineReady = true; confirmed = true; app.updater.confirmBoot(); "null" }
        "engine.wake" -> { EngineService.setWake(a.optBoolean("on")); "null" }

        "file.write" -> {
            val name = a.getString("name")
            require(name == "prompts.json") { "That file cannot be written" }
            userFile(name).writeText(a.getString("text")); "null"
        }
        "file.save" -> { saveToDownloads(a.getString("name"), a.optString("mime", "application/octet-stream"), Base64.decode(a.getString("b64"), Base64.DEFAULT)); "null" }
        "env.read" -> {
            val f = userFile(".env")
            val names = if (f.exists()) f.readLines().mapNotNull { Regex("^\\s*(?:export\\s+)?([A-Za-z_][A-Za-z0-9_]*)\\s*=\\s*\\S").find(it)?.groupValues?.get(1) } else emptyList()
            JSONObject().put("names", JSONArray(names)).toString()
        }
        "env.write" -> {
            val t = a.optString("text").trim()
            val f = userFile(".env")
            if (t.isEmpty()) f.delete() else f.writeText(t + "\n")
            "null"
        }

        "app.info" -> JSONObject()
            .put("shell", BuildConfig.VERSION_NAME).put("shellCode", BuildConfig.VERSION_CODE)
            .put("web", app.updater.webVersion()).put("overlay", app.updater.overlayDir() != null)
            .put("updateUrl", BuildConfig.UPDATE_URL).put("autoCheck", app.autoCheck).put("keepAlive", app.keepAlive).toString()
        "app.setAutoCheck" -> { app.autoCheck = a.optBoolean("on"); "null" }
        "app.setKeepAlive" -> {
            app.keepAlive = a.optBoolean("on")
            if (app.keepAlive) EngineService.start(app) else app.stopService(Intent(app, EngineService::class.java))
            "null"
        }

        "update.state" -> app.updater.last?.toString() ?: "null"
        "update.check" -> checkUpdates().toString()
        "update.applyWeb" -> {
            val v = app.updater.applyWeb()
            confirmed = false
            main.postDelayed({ reloadAll() }, 400)
            main.postDelayed({ if (!confirmed) { app.updater.rollback(); reloadAll() } }, 25_000)   // the new code never started: go back
            JSONObject().put("version", v).toString()
        }
        "update.installApk" -> { app.updater.installApk(); "null" }

        "x.status" -> JSONObject().put("loggedIn", CookieManager.getInstance().getCookie("https://x.com")?.contains("auth_token=") == true).toString()
        "x.login" -> { app.startActivity(Intent(app, XLoginActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)); "null" }
        "x.logout" -> {
            main.post { CookieManager.getInstance().removeAllCookies(null); CookieManager.getInstance().flush(); WebStorage.getInstance().deleteAllData() }
            "null"
        }

        "sys.battery" -> { openBatterySettings(); "null" }
        "sys.notifications" -> {
            app.startActivity(Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).putExtra(Settings.EXTRA_APP_PACKAGE, app.packageName).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "null"
        }
        else -> throw IllegalArgumentException("Unknown call: $method")
    }

    private fun toEngine(from: WebView, id: String, rawMessage: String) {
        // the engine starts a moment after the app does
        val t0 = System.currentTimeMillis()
        while ((engine == null || !engineReady) && System.currentTimeMillis() - t0 < 15_000) Thread.sleep(100)
        val eng = engine
        if (eng == null || !engineReady) throw IllegalStateException("The background engine is not running yet. Try again in a moment.")
        val mid = UUID.randomUUID().toString()
        waiting[mid] = from to id
        event(eng, "msg", "{\"mid\":${U.quote(mid)},\"message\":$rawMessage}")
    }

    fun reloadAll() {
        main.post {
            tabsReset()
            engineReady = false
            engine?.loadUrl("${U.ORIGIN}/shell/engine.html")
            ui?.loadUrl("${U.ORIGIN}/www/dashboard.html")
        }
    }

    private fun tabsReset() = app.tabs.destroyAll()

    // ---------- updates ----------
    fun checkUpdates(): JSONObject {
        val r = app.updater.checkNow()
        broadcast("update.available", r.toString())
        return r
    }

    /** Called by the service every 30 s; does real work about once a day. */
    fun maybeCheckUpdates() {
        if (!app.autoCheck || BuildConfig.UPDATE_URL.isBlank() || !engineReady) return
        val now = System.currentTimeMillis()
        if (now - lastCheck < 22 * 3_600_000L) return
        lastCheck = now
        io.execute {
            runCatching {
                val r = checkUpdates()
                val web = r.optJSONObject("web")?.optString("version")
                val apk = r.optJSONObject("apk")?.optString("versionName")
                val key = web.orEmpty() + "|" + apk.orEmpty()
                if (key != "|" && app.prefs.getString("notifiedUpdate", "") != key) {
                    app.prefs.edit().putString("notifiedUpdate", key).apply()
                    notify("Queue Poster update available", "Open the app, tap App, then Update.")
                }
            }
        }
    }

    // ---------- small system helpers ----------
    private fun strings(a: JSONArray?): List<String> = a?.let { (0 until it.length()).map { i -> it.getString(i) } } ?: emptyList()
    private fun ints(a: JSONArray): List<Int> = (0 until a.length()).map { a.getInt(it) }
    private fun userFile(name: String): File = File(app.filesDir, "user").apply { mkdirs() }.let { File(it, name) }

    fun notify(title: String, text: String) {
        if (Build.VERSION.SDK_INT >= 33 && app.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        val nm = app.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        nm.createNotificationChannel(NotificationChannel("alerts", "Alerts", NotificationManager.IMPORTANCE_DEFAULT))
        val open = PendingIntent.getActivity(app, 0, Intent(app, MainActivity::class.java), PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val n = android.app.Notification.Builder(app, "alerts")
            .setSmallIcon(R.drawable.ic_stat).setContentTitle(title).setContentText(text)
            .setStyle(android.app.Notification.BigTextStyle().bigText(text)).setContentIntent(open).setAutoCancel(true).build()
        nm.notify((System.currentTimeMillis() % 100000).toInt() + 100, n)
    }

    private fun saveToDownloads(name: String, mime: String, bytes: ByteArray) {
        val safe = name.replace(Regex("[^A-Za-z0-9._ -]"), "_").ifBlank { "file" }
        if (Build.VERSION.SDK_INT >= 29) {
            val v = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, safe)
                put(MediaStore.Downloads.MIME_TYPE, mime)
                put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/QueuePoster")
            }
            val uri = app.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, v) ?: throw IllegalStateException("Could not create the file")
            app.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
        } else {
            val dir = app.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS) ?: app.filesDir
            File(dir, safe).writeBytes(bytes)
        }
    }

    private fun openBatterySettings() {
        val pm = app.getSystemService(Context.POWER_SERVICE) as PowerManager
        val i = if (!pm.isIgnoringBatteryOptimizations(app.packageName))
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:${app.packageName}"))
        else Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
        app.startActivity(i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    }
}
