package com.dvaosem.highlights28

import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.os.Build
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Samoaktualizácia: bez tokenu z dvaosem.com/hl28/apk/ (latest.json + APK), s tokenom z GitHub Releases. */
object UpdateManager {
    private const val API = "https://api.github.com/repos/dvaosem/highlights28/releases/latest"
    private const val DOWNLOAD_PREFIX = "https://github.com/dvaosem/highlights28/releases/download/"
    private const val API_ASSET_PREFIX = "https://api.github.com/repos/dvaosem/highlights28/releases/assets/"
    private const val ASSET = "highlights28.apk"
    private const val HOST = "https://dvaosem.com/hl28/apk/"

    data class Info(val build: Int, val url: String?)

    fun token(ctx: Context): String =
        ctx.getSharedPreferences("h28", Context.MODE_PRIVATE).getString("token", "") ?: ""

    fun setToken(ctx: Context, t: String) {
        ctx.getSharedPreferences("h28", Context.MODE_PRIVATE).edit().putString("token", t.trim()).apply()
    }

    private fun latestHost(): Info {
        val c = URL(HOST + "latest.json").openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 10000
        c.setRequestProperty("User-Agent", "highlights28")
        c.useCaches = false
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            return Info(j.getInt("build"), j.optString("url", HOST + ASSET))
        } finally {
            c.disconnect()
        }
    }

    fun latest(ctx: Context): Info {
        val tok = token(ctx)
        if (tok.isEmpty()) return latestHost()
        val c = URL(API).openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 10000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "highlights28")
        if (tok.isNotEmpty()) c.setRequestProperty("Authorization", "Bearer $tok")
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val tag = j.getString("tag_name")
            val build = Regex("(\\d+)$").find(tag)?.value?.toIntOrNull() ?: 0
            var url: String? = null
            val assets = j.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.getString("name") == ASSET)
                    url = if (tok.isNotEmpty()) a.getString("url") else a.getString("browser_download_url")
            }
            return Info(build, url)
        } finally {
            c.disconnect()
        }
    }

    fun download(ctx: Context, url: String, onProgress: (Int) -> Unit): File {
        if (!url.startsWith(DOWNLOAD_PREFIX) && !url.startsWith(API_ASSET_PREFIX) && !url.startsWith(HOST)) throw IOException("bad url")
        val tok = token(ctx)
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val out = File(dir, ASSET)
        var cur = url
        var c: HttpURLConnection
        var hops = 0
        while (true) {
            c = URL(cur).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 15000
            c.readTimeout = 30000
            c.setRequestProperty("User-Agent", "highlights28")
            if (cur.startsWith(API_ASSET_PREFIX) && tok.isNotEmpty()) {
                c.setRequestProperty("Authorization", "Bearer $tok")
                c.setRequestProperty("Accept", "application/octet-stream")
            }
            val code = c.responseCode
            if (code in intArrayOf(301, 302, 303, 307, 308)) {
                val loc = c.getHeaderField("Location") ?: throw IOException("redirect")
                c.disconnect()
                if (!loc.startsWith("https://") || ++hops > 5) throw IOException("bad redirect")
                cur = loc
                continue
            }
            if (code != 200) {
                c.disconnect()
                throw IOException("HTTP $code")
            }
            break
        }
        try {
            val total = c.contentLengthLong
            var done = 0L
            var last = -1
            c.inputStream.use { input ->
                out.outputStream().use { output ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        output.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val p = (done * 100 / total).toInt()
                            if (p != last) {
                                last = p
                                onProgress(p)
                            }
                        }
                    }
                }
            }
        } finally {
            c.disconnect()
        }
        return out
    }

    const val ACTION_RESULT = "com.dvaosem.highlights28.INSTALL_RESULT"
    private const val JOB_ID = 1001

    fun autoEnabled(ctx: Context): Boolean =
        ctx.getSharedPreferences("h28", Context.MODE_PRIVATE).getBoolean("auto", true)

    fun setAuto(ctx: Context, on: Boolean) {
        ctx.getSharedPreferences("h28", Context.MODE_PRIVATE).edit().putBoolean("auto", on).apply()
        schedule(ctx)
    }

    /** Pravidelná kontrola na pozadí (každých ~6 h, len na Wi-Fi). */
    fun schedule(ctx: Context) {
        val js = ctx.getSystemService(JobScheduler::class.java)
        if (!autoEnabled(ctx)) {
            js.cancel(JOB_ID)
            return
        }
        try {
        if (js.getPendingJob(JOB_ID) != null) return
        js.schedule(
            JobInfo.Builder(JOB_ID, ComponentName(ctx, UpdateJob::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_UNMETERED)
                .setPeriodic(6 * 60 * 60 * 1000L)
                .setPersisted(true)
                .build()
        )
        } catch (_: Exception) {
        }
    }

    /**
     * Inštalácia cez PackageInstaller. Appka sa tak stane "installer of record" a ďalšie
     * aktualizácie (Android 12+) prebehnú bez potvrdzovania.
     */
    fun install(ctx: Context, apk: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            apk.inputStream().use { i ->
                s.openWrite("apk", 0, apk.length()).use { o ->
                    i.copyTo(o)
                    s.fsync(o)
                }
            }
            val intent = Intent(ctx, InstallReceiver::class.java).setAction(ACTION_RESULT)
            val pend = PendingIntent.getBroadcast(
                ctx, id, intent, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE
            )
            s.commit(pend.intentSender)
        }
    }
}
