package com.queueposter.app

import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import android.app.PendingIntent
import android.util.Base64
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.MessageDigest
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.zip.ZipInputStream

/**
 * Two kinds of update, both announced by ONE signed file (latest.json + latest.json.sig) that you publish:
 *
 *  web  a new copy of the extension's files (the app's code). Downloaded, checked, unpacked into files/ota/<version>/ and used
 *       from the next load on. No reinstall. Rolled back automatically if the new code never starts.
 *  apk  a new app (new native code). Downloaded, checked and handed to Android's installer, which asks the person to confirm.
 *
 * Nothing is trusted unless latest.json carries a valid ECDSA signature from the key built into the app (QP_UPDATE_PUBKEY),
 * and every file's SHA-256 matches the value inside the signed manifest.
 */
class Updater(private val app: App) {
    private val root = File(app.filesDir, "ota")
    @Volatile private var overlay: File? = null
    @Volatile var last: JSONObject? = null
        private set

    fun init() {
        val prob = File(root, "probation")
        if (prob.exists()) {          // backup of the in-process watchdog: two app starts in a row without the engine coming up = roll back
            val n = prob.readText().trim().toIntOrNull() ?: 0
            if (n >= 2) { dropOverlay(); return }
            prob.writeText((n + 1).toString())
        }
        overlay = pick()
        last = app.prefs.getString("updState", null)?.let { runCatching { JSONObject(it) }.getOrNull() }
    }

    fun overlayDir(): File? = overlay

    private fun bundledVersion(): String =
        JSONObject(app.assets.open("www/manifest.json").bufferedReader().use { it.readText() }).getString("version")

    fun webVersion(): String = overlay?.let { runCatching { JSONObject(File(it, "manifest.json").readText()).getString("version") }.getOrNull() } ?: bundledVersion()

    private fun pick(): File? {
        val v = File(root, "current").takeIf { it.exists() }?.readText()?.trim()?.takeIf { it.isNotEmpty() } ?: return null
        val dir = File(root, v)
        if (!File(dir, "dashboard.html").isFile) return null
        if (U.semver(v, bundledVersion()) <= 0) return null                        // an installed app that ships newer code wins
        val min = runCatching { JSONObject(File(dir, ".meta.json").readText()).optInt("minShell", 1) }.getOrDefault(1)
        return if (min > BuildConfig.VERSION_CODE) null else dir                   // code that needs a newer app is not used
    }

    fun confirmBoot() { File(root, "probation").delete() }

    fun rollback() = dropOverlay()

    private fun dropOverlay() {
        overlay = null
        File(root, "current").delete()
        File(root, "probation").delete()
        root.listFiles()?.filter { it.isDirectory }?.forEach { it.deleteRecursively() }
    }

    // ---------- checking ----------
    private fun verify(data: ByteArray, sigB64: String): Boolean {
        val pk = BuildConfig.UPDATE_PUBKEY
        if (pk.isBlank()) return false                                              // unsigned updates are never accepted
        val key = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.decode(pk, Base64.DEFAULT)))
        return Signature.getInstance("SHA256withECDSA").run {
            initVerify(key); update(data); verify(Base64.decode(sigB64.trim(), Base64.DEFAULT))
        }
    }

    /** Returns {"web":{...}?, "apk":{...}?, "checkedAt":ms}. Throws with a readable message when it cannot tell. */
    @Synchronized
    fun checkNow(): JSONObject {
        val url = BuildConfig.UPDATE_URL
        check(url.isNotBlank()) { "No update address is set in this build." }
        check(url.startsWith("https://")) { "The update address must start with https://" }
        val data = app.http.getBytes(url, 1 shl 20)
        val sig = String(app.http.getBytes("$url.sig", 4096))
        if (!verify(data, sig)) throw SecurityException("The update file is not signed by your key. Update refused.")
        val j = JSONObject(String(data))
        val out = JSONObject().put("checkedAt", System.currentTimeMillis())

        j.optJSONObject("web")?.let { w ->
            val newer = U.semver(w.getString("version"), webVersion()) > 0
            if (newer && w.optInt("minShell", 1) <= BuildConfig.VERSION_CODE) out.put("web", w.put("url", URL(URL(url), w.getString("url")).toString()))
        }
        j.optJSONObject("apk")?.let { k ->
            if (k.getInt("versionCode") > BuildConfig.VERSION_CODE) out.put("apk", k.put("url", URL(URL(url), k.getString("url")).toString()))
        }
        last = out
        app.prefs.edit().putString("updState", out.toString()).apply()
        return out
    }

    // ---------- applying a code update ----------
    @Synchronized
    fun applyWeb(): String {
        val w = checkNow().optJSONObject("web") ?: throw IllegalStateException("No code update is available.")
        val ver = w.getString("version")
        require(Regex("^\\d+(\\.\\d+){0,3}$").matches(ver)) { "Bad version in the update file" }
        root.mkdirs()
        val zip = File(app.cacheDir, "web-$ver.zip")
        download(w.getString("url"), zip, w.getString("sha256"), 80L shl 20)
        val tmp = File(root, "$ver.tmp").also { it.deleteRecursively(); it.mkdirs() }
        try {
            unzip(zip, tmp)
            for (f in listOf("dashboard.html", "background.js", "lib.js", "presets.js", "skins.js", "manifest.json")) require(File(tmp, f).isFile) { "The update is missing $f" }
            require(JSONObject(File(tmp, "manifest.json").readText()).getString("version") == ver) { "The update's version does not match" }
            File(tmp, ".meta.json").writeText(JSONObject().put("minShell", w.optInt("minShell", 1)).toString())
            val fin = File(root, ver)
            fin.deleteRecursively()
            check(tmp.renameTo(fin)) { "Could not install the update" }
        } catch (e: Throwable) {
            tmp.deleteRecursively(); zip.delete(); throw e
        }
        zip.delete()
        File(root, "current").writeText(ver)
        File(root, "probation").writeText("0")
        overlay = pick()
        root.listFiles()?.filter { it.isDirectory && it.name != ver }?.forEach { it.deleteRecursively() }
        return ver
    }

    // ---------- applying an app update ----------
    fun installApk() {
        val k = (last ?: checkNow()).optJSONObject("apk") ?: throw IllegalStateException("No app update is available.")
        if (!app.packageManager.canRequestPackageInstalls()) {
            app.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}")).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            throw IllegalStateException("Allow installs from Queue Poster in the screen that just opened, then press Install again.")
        }
        val apk = File(app.cacheDir, "update.apk")
        download(k.getString("url"), apk, k.getString("sha256"), 200L shl 20)
        val pi = app.packageManager.packageInstaller
        val id = pi.createSession(PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL))
        pi.openSession(id).use { s ->
            FileInputStream(apk).use { i -> s.openWrite("app.apk", 0, apk.length()).use { o -> i.copyTo(o); s.fsync(o) } }
            val cb = PendingIntent.getBroadcast(app, id, Intent(app, InstallReceiver::class.java), PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            s.commit(cb.intentSender)
        }
    }

    // ---------- files ----------
    private fun download(url: String, dest: File, sha256: String, maxBytes: Long) {
        require(url.startsWith("https://")) { "Downloads must use https" }
        val c = URL(url).openConnection() as HttpURLConnection
        try {
            c.connectTimeout = 20_000; c.readTimeout = 60_000
            check(c.responseCode == 200) { "Download failed (HTTP ${c.responseCode})" }
            val md = MessageDigest.getInstance("SHA-256")
            var total = 0L
            c.inputStream.use { i ->
                FileOutputStream(dest).use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = i.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > maxBytes) throw SecurityException("The download is larger than expected")
                        md.update(buf, 0, n); o.write(buf, 0, n)
                    }
                }
            }
            val got = md.digest().joinToString("") { "%02x".format(it) }
            if (!got.equals(sha256.trim(), true)) { dest.delete(); throw SecurityException("The download does not match its signed checksum. Update refused.") }
        } finally { c.disconnect() }
    }

    private fun unzip(zip: File, out: File) {
        val base = out.canonicalPath + File.separator
        var total = 0L
        ZipInputStream(FileInputStream(zip).buffered()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                val f = File(out, e.name)
                if (!f.canonicalPath.startsWith(base)) throw SecurityException("Unsafe file name in the update")
                if (e.isDirectory) { f.mkdirs(); continue }
                f.parentFile?.mkdirs()
                FileOutputStream(f).use { o ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = z.read(buf)
                        if (n < 0) break
                        total += n
                        if (total > 150L shl 20) throw SecurityException("The update is unexpectedly large")
                        o.write(buf, 0, n)
                    }
                }
            }
        }
    }
}
