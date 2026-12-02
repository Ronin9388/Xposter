package com.queueposter.app

import android.util.Base64
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap

/**
 * A browser page cannot read other sites (CORS); a Chrome extension could. This is the extension's "fetch" for the app:
 * the shim sends every cross-site request here. No cookies are sent or kept, exactly like an extension's background fetch.
 */
class Http(private val app: App) {
    class Resp(val status: Int, val message: String, val headers: Map<String, String>, val url: String, val body: ByteArray)

    private val active = ConcurrentHashMap<String, HttpURLConnection>()
    private val ua by lazy { U.desktopUa(app) }

    fun cancel(rid: String) {
        active.remove(rid)?.disconnect()
    }

    fun request(
        rid: String, startUrl: String, startMethod: String, headers: Map<String, String>,
        startBody: ByteArray?, timeoutMs: Int, maxBytes: Int = 120 * 1024 * 1024,
    ): Resp {
        var url = startUrl
        var method = startMethod
        var body = startBody
        var hops = 0
        while (true) {
            val u = URL(url)
            require(u.protocol == "http" || u.protocol == "https") { "Only http and https addresses can be fetched" }
            val conn = u.openConnection() as HttpURLConnection
            active[rid] = conn
            try {
                conn.instanceFollowRedirects = false
                conn.connectTimeout = 20_000
                conn.readTimeout = timeoutMs
                conn.requestMethod = method
                var hasUa = false
                for ((k, v) in headers) {
                    if (k.equals("accept-encoding", true) || k.equals("host", true) || k.equals("content-length", true)) continue
                    if (k.equals("user-agent", true)) hasUa = true
                    conn.setRequestProperty(k, v)
                }
                if (!hasUa) conn.setRequestProperty("User-Agent", ua)
                if (headers.keys.none { it.equals("accept", true) }) conn.setRequestProperty("Accept", "*/*")
                if (headers.keys.none { it.equals("accept-language", true) }) conn.setRequestProperty("Accept-Language", "en-US,en;q=0.9")
                if (body != null && method != "GET" && method != "HEAD") {
                    conn.doOutput = true
                    conn.setFixedLengthStreamingMode(body.size)
                    conn.outputStream.use { it.write(body!!) }
                }
                val code = conn.responseCode
                if (code in intArrayOf(301, 302, 303, 307, 308) && hops < 10) {
                    val loc = conn.getHeaderField("Location")
                    if (loc != null) {
                        url = URL(u, loc).toString()
                        hops++
                        if (code != 307 && code != 308) { method = if (method == "HEAD") "HEAD" else "GET"; body = null }
                        continue
                    }
                }
                val stream: InputStream? = if (code >= 400) conn.errorStream else conn.inputStream
                val bytes = if (method == "HEAD" || stream == null) ByteArray(0) else stream.use { readLimited(it, maxBytes) }
                val hs = LinkedHashMap<String, String>()
                for ((k, v) in conn.headerFields) if (k != null) hs[k.lowercase()] = v.joinToString(", ")
                return Resp(code, conn.responseMessage ?: "", hs, url, bytes)
            } finally {
                active.remove(rid)
                conn.disconnect()
            }
        }
    }

    /** The "http" call from the pages. Returns {status, statusText, headers, url, body(base64)}. */
    fun fetch(a: JSONObject): String {
        val hj = a.optJSONObject("headers") ?: JSONObject()
        val headers = hj.keys().asSequence().associateWith { hj.getString(it) }
        val body = if (a.isNull("body")) null else Base64.decode(a.getString("body"), Base64.DEFAULT)
        val r = request(a.getString("rid"), a.getString("url"), a.optString("method", "GET").uppercase(), headers, body, a.optInt("timeout", 60_000))
        return JSONObject()
            .put("status", r.status).put("statusText", r.message).put("url", r.url)
            .put("headers", JSONObject(r.headers as Map<*, *>))
            .put("body", Base64.encodeToString(r.body, Base64.NO_WRAP))
            .toString()
    }

    fun getBytes(url: String, max: Int): ByteArray {
        val r = request("get-" + System.nanoTime(), url, "GET", mapOf("Cache-Control" to "no-cache"), null, 30_000, max)
        if (r.status != 200) throw IOException("HTTP ${r.status} for $url")
        return r.body
    }

    private fun readLimited(s: InputStream, max: Int): ByteArray {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(32 * 1024)
        while (true) {
            val n = s.read(buf)
            if (n < 0) break
            if (out.size() + n > max) throw IOException("The answer is bigger than ${max / 1024 / 1024} MB")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }
}
