package com.queueposter.app

import android.content.Context
import android.os.Build
import android.view.View
import android.view.WindowInsets
import android.webkit.WebSettings
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest

object U {
    /** The fake web origin every page of the app is served from (WebViewAssetLoader). A real https origin = localStorage / IndexedDB work. */
    const val ORIGIN = "https://appassets.androidplatform.net"

    fun quote(s: String): String = JSONObject.quote(s)

    /** Compares "1.35.0" style versions. Negative: a < b. */
    fun semver(a: String, b: String): Int {
        fun parts(s: String) = s.trim().removePrefix("v").split('-', '+')[0].split('.').map { it.toIntOrNull() ?: 0 }
        val x = parts(a)
        val y = parts(b)
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }

    fun sha256(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { s ->
            val buf = ByteArray(65536)
            while (true) {
                val n = s.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** x.com serves its desktop layout (the one the extension's selectors were written for) to a desktop browser. */
    fun desktopUa(ctx: Context): String {
        val v = Regex("Chrome/([\\d.]+)").find(WebSettings.getDefaultUserAgent(ctx))?.groupValues?.get(1) ?: "126.0.0.0"
        return "Mozilla/5.0 (X11; Linux x86_64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/$v Safari/537.36"
    }

    /** Android 15 draws apps edge to edge: keep the content out from under the bars and the keyboard. */
    @Suppress("DEPRECATION")
    fun fitSystemBars(v: View) {
        v.setOnApplyWindowInsetsListener { view, i ->
            if (Build.VERSION.SDK_INT >= 30) {
                val b = i.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.ime())
                view.setPadding(b.left, b.top, b.right, b.bottom)
            } else {
                view.setPadding(i.systemWindowInsetLeft, i.systemWindowInsetTop, i.systemWindowInsetRight, i.systemWindowInsetBottom)
            }
            i
        }
        v.requestApplyInsets()
    }
}
