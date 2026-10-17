package com.dvaosem.highlights28

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/** Samoaktualizácia z GitHub Releases (repo je verejné, bez tokenu). */
object UpdateManager {
    private const val API = "https://api.github.com/repos/dvaosem/highlights28/releases/latest"
    private const val DOWNLOAD_PREFIX = "https://github.com/dvaosem/highlights28/releases/download/"
    private const val ASSET = "highlights28.apk"

    data class Info(val build: Int, val url: String?)

    fun latest(): Info {
        val c = URL(API).openConnection() as HttpURLConnection
        c.connectTimeout = 10000
        c.readTimeout = 10000
        c.setRequestProperty("Accept", "application/vnd.github+json")
        c.setRequestProperty("User-Agent", "highlights28")
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
            val j = JSONObject(c.inputStream.bufferedReader().use { it.readText() })
            val tag = j.getString("tag_name")
            val build = Regex("(\\d+)$").find(tag)?.value?.toIntOrNull() ?: 0
            var url: String? = null
            val assets = j.getJSONArray("assets")
            for (i in 0 until assets.length()) {
                val a = assets.getJSONObject(i)
                if (a.getString("name") == ASSET) url = a.getString("browser_download_url")
            }
            return Info(build, url)
        } finally {
            c.disconnect()
        }
    }

    fun download(ctx: Context, url: String, onProgress: (Int) -> Unit): File {
        if (!url.startsWith(DOWNLOAD_PREFIX)) throw IOException("bad url")
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val out = File(dir, ASSET)
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 15000
        c.readTimeout = 30000
        c.setRequestProperty("User-Agent", "highlights28")
        try {
            if (c.responseCode != 200) throw IOException("HTTP ${c.responseCode}")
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
}
