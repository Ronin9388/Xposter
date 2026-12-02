package com.queueposter.app

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder

/**
 * What chrome.storage.local was: one JSON value per key.
 *
 * The values are kept as the JSON TEXT the page sent and are never parsed here (the queue can hold megabytes of
 * thumbnails). One file per key, written atomically; an in-memory copy answers reads. Files, not SQLite, because a
 * single SQLite row above ~2 MB cannot be read back through Android's cursor window.
 */
class Store(ctx: Context) {
    private val dir = File(ctx.filesDir, "kv").apply { mkdirs() }
    private val cache = LinkedHashMap<String, String>()
    private var loaded = false

    private fun fileOf(k: String) = File(dir, URLEncoder.encode(k, "UTF-8") + ".json")

    private fun load() {
        if (loaded) return
        dir.listFiles()?.forEach { f ->
            when {
                f.name.endsWith(".tmp") -> f.delete()
                f.name.endsWith(".json") -> cache[URLDecoder.decode(f.name.removeSuffix(".json"), "UTF-8")] = f.readText()
            }
        }
        loaded = true
    }

    private fun write(k: String, v: String) {
        val f = fileOf(k)
        val t = File(dir, f.name + ".tmp")
        t.writeText(v)
        if (!t.renameTo(f)) { f.delete(); t.renameTo(f) }
    }

    /** {"key": <raw json>, ...} for the asked keys (all keys when null). */
    @Synchronized
    fun get(keys: JSONArray?): String {
        load()
        val want = keys?.let { a -> (0 until a.length()).map { a.getString(it) }.toSet() }
        val sb = StringBuilder("{")
        var first = true
        for ((k, v) in cache) {
            if (want != null && k !in want) continue
            if (!first) sb.append(',')
            first = false
            sb.append(U.quote(k)).append(':').append(v)
        }
        return sb.append('}').toString()
    }

    /** Stores the items ({key: "<json text>"}) and returns the chrome.storage.onChanged payload. */
    @Synchronized
    fun set(items: JSONObject): String {
        load()
        val sb = StringBuilder("{")
        var first = true
        for (k in items.keys()) {
            val v = items.getString(k)
            val old = cache[k]
            cache[k] = v
            write(k, v)
            if (!first) sb.append(',')
            first = false
            sb.append(U.quote(k)).append(':')
            // old / new values are only worth sending for the settings object (the one thing that listens to them)
            if (k == "cfg") {
                sb.append("{\"newValue\":").append(v)
                if (old != null) sb.append(",\"oldValue\":").append(old)
                sb.append('}')
            } else sb.append("{}")
        }
        return sb.append('}').toString()
    }

    @Synchronized
    fun remove(keys: List<String>): String {
        load()
        val sb = StringBuilder("{")
        var first = true
        for (k in keys) {
            if (cache.remove(k) == null) continue
            fileOf(k).delete()
            if (!first) sb.append(',')
            first = false
            sb.append(U.quote(k)).append(":{}")
        }
        return sb.append('}').toString()
    }

    @Synchronized
    fun clear() {
        load()
        cache.clear()
        dir.listFiles()?.forEach { it.delete() }
    }
}
