package com.dvaosem.highlights28

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.ParcelFileDescriptor
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.KeyEvent
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.File
import java.io.FileInputStream
import java.io.InputStream
import java.util.Collections

/**
 * WebView shell: UI (assets/index.html) beží lokálne z APK, video sa číta
 * priamo z URI súboru (nič sa nekopíruje ani nenahráva).
 */
class MainActivity : Activity() {

    companion object {
        const val HOST = "appassets.androidplatform.net"
        private const val REQ_PICK = 1
        private const val REQ_NOTIF = 2
    }

    private lateinit var web: WebView

    // URI videí, ktoré používateľ vybral (WebView smie čítať len tie)
    private val allowed: MutableSet<String> = Collections.synchronizedSet(HashSet())

    @Volatile
    private var volKeys = true

    @Volatile
    private var updateUrl: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#080C14"))
        setContentView(web)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
            mixedContentMode = WebSettings.MIXED_CONTENT_NEVER_ALLOW
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldInterceptRequest(
                view: WebView, request: WebResourceRequest
            ): WebResourceResponse? {
                val u = request.url
                if (u.host != HOST) return null
                return when (u.path) {
                    "/", "/index.html" -> WebResourceResponse(
                        "text/html", "utf-8", assets.open("index.html")
                    )
                    "/video" -> serveVideo(request)
                    else -> err(404)
                }
            }

            override fun shouldOverrideUrlLoading(
                view: WebView, request: WebResourceRequest
            ): Boolean {
                if (request.url.host == HOST) return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                } catch (_: Exception) {
                }
                return true
            }
        }

        web.addJavascriptInterface(Bridge(), "AndroidBridge")
        ExportService.listener = { s -> js("window.onExportProgress&&window.onExportProgress($s)") }
        web.loadUrl("https://$HOST/index.html")
    }

    // ---------- lifecycle ----------

    override fun onResume() {
        super.onResume()
        web.onResume()
    }

    override fun onPause() {
        web.onPause() // pozastaví aj prehrávanie videa
        super.onPause()
    }

    override fun onDestroy() {
        ExportService.listener = null
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("(window.h28Back?window.h28Back():false)") { r ->
            if (r != "true") finish()
        }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (volKeys && (keyCode == KeyEvent.KEYCODE_VOLUME_UP || keyCode == KeyEvent.KEYCODE_VOLUME_DOWN)) {
            if (event?.repeatCount == 0) {
                val k = if (keyCode == KeyEvent.KEYCODE_VOLUME_UP) "up" else "down"
                js("window.onVolumeKey&&window.onVolumeKey('$k')")
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode != REQ_PICK || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
        allowed.add(uri.toString())
        js("window.onVideoPicked&&window.onVideoPicked(${info(uri)})")
    }

    // ---------- helpers ----------

    private fun js(code: String) = runOnUiThread { web.evaluateJavascript(code, null) }

    private fun info(uri: Uri): String {
        var name = "video.mp4"
        var size = 0L
        contentResolver.query(uri, null, null, null, null)?.use { c ->
            if (c.moveToFirst()) {
                val ni = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                val si = c.getColumnIndex(OpenableColumns.SIZE)
                if (ni >= 0) name = c.getString(ni) ?: name
                if (si >= 0) size = c.getLong(si)
            }
        }
        return JSONObject().put("uri", uri.toString()).put("name", name).put("size", size).toString()
    }

    private fun err(code: Int) = WebResourceResponse(
        "text/plain", "utf-8", code, "Error", emptyMap(), ByteArrayInputStream(ByteArray(0))
    )

    /** Streamuje súbor z content URI s podporou HTTP Range (potrebné na seekovanie vo <video>). */
    private fun serveVideo(req: WebResourceRequest): WebResourceResponse {
        val key = req.url.getQueryParameter("u") ?: return err(400)
        if (!allowed.contains(key)) return err(403)
        val pfd = try {
            contentResolver.openFileDescriptor(Uri.parse(key), "r")
        } catch (_: Exception) {
            null
        } ?: return err(404)

        val total = pfd.statSize
        if (total <= 0) {
            pfd.close()
            return err(404)
        }

        val range = req.requestHeaders["Range"] ?: req.requestHeaders["range"]
        var start = 0L
        var end = total - 1
        var partial = false
        if (range != null && range.startsWith("bytes=")) {
            val p = range.removePrefix("bytes=").split("-")
            val s = p.getOrNull(0)?.toLongOrNull()
            val e = p.getOrNull(1)?.toLongOrNull()
            if (s != null) {
                start = s
                if (e != null) end = minOf(e, total - 1)
                partial = true
            } else if (e != null) {
                start = maxOf(0L, total - e)
                partial = true
            }
        }
        if (start > end || start >= total) {
            pfd.close()
            return err(416)
        }

        val len = end - start + 1
        val fis = FileInputStream(pfd.fileDescriptor)
        fis.channel.position(start)

        val headers = HashMap<String, String>()
        headers["Accept-Ranges"] = "bytes"
        headers["Content-Length"] = len.toString()
        headers["Cache-Control"] = "no-store"
        if (partial) headers["Content-Range"] = "bytes $start-$end/$total"

        return WebResourceResponse(
            "video/mp4", null,
            if (partial) 206 else 200,
            if (partial) "Partial Content" else "OK",
            headers,
            LimitedStream(fis, pfd, len)
        )
    }

    private class LimitedStream(
        private val inp: FileInputStream,
        private val pfd: ParcelFileDescriptor,
        private var left: Long
    ) : InputStream() {
        override fun read(): Int {
            if (left <= 0) return -1
            val b = inp.read()
            if (b >= 0) left--
            return b
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left <= 0) return -1
            val n = inp.read(b, off, minOf(len.toLong(), left).toInt())
            if (n > 0) left -= n
            return n
        }

        override fun available(): Int = minOf(left, 65536L).toInt()

        override fun close() {
            try {
                inp.close()
            } catch (_: Exception) {
            }
            try {
                pfd.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun installApk(f: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
            )
            js("window.onUpdateProgress&&window.onUpdateProgress(-2)")
            return
        }
        val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
        startActivity(
            Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    // ---------- JS bridge ----------

    private inner class Bridge {

        @JavascriptInterface
        fun pickVideo() {
            runOnUiThread {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "video/*"
                    addFlags(
                        Intent.FLAG_GRANT_READ_URI_PERMISSION or
                            Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION
                    )
                }
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_PICK)
            }
        }

        /** Znovu otvorí naposledy použité video (ak ešte máme trvalé oprávnenie). Vráti info JSON alebo "". */
        @JavascriptInterface
        fun reopen(uriStr: String): String {
            val ok = contentResolver.persistedUriPermissions.any {
                it.isReadPermission && it.uri.toString() == uriStr
            }
            if (!ok) return ""
            return try {
                val uri = Uri.parse(uriStr)
                contentResolver.openFileDescriptor(uri, "r")?.close() ?: return ""
                allowed.add(uriStr)
                info(uri)
            } catch (_: Exception) {
                ""
            }
        }

        @JavascriptInterface
        fun setVolumeKeys(on: Boolean) {
            volKeys = on
        }

        /** Vráti "ok" alebo kód chyby. */
        @JavascriptInterface
        fun startExport(json: String): String {
            return try {
                val src = JSONObject(json).getString("src")
                if (!allowed.contains(src)) return "forbidden"
                if (ExportService.running) return "busy"

                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    runOnUiThread {
                        requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIF)
                    }
                }
                ContextCompat.startForegroundService(
                    this@MainActivity,
                    Intent(this@MainActivity, ExportService::class.java).putExtra("json", json)
                )
                "ok"
            } catch (e: Exception) {
                e.message ?: "error"
            }
        }

        @JavascriptInterface
        fun exportStatus(): String = ExportService.status

        @JavascriptInterface
        fun getAppBuild(): Int =
            packageManager.getPackageInfo(packageName, 0).longVersionCode.toInt()

        @JavascriptInterface
        fun checkUpdate(manual: Boolean) {
            Thread {
                val r = JSONObject().put("manual", manual)
                try {
                    val latest = UpdateManager.latest()
                    val current = getAppBuild()
                    updateUrl = latest.url
                    r.put("available", latest.build > current && latest.url != null)
                    r.put("build", latest.build)
                    r.put("current", current)
                } catch (e: Exception) {
                    r.put("error", e.message ?: "error")
                }
                js("window.onUpdate&&window.onUpdate($r)")
            }.start()
        }

        @JavascriptInterface
        fun installUpdate() {
            val url = updateUrl ?: return
            Thread {
                try {
                    val f = UpdateManager.download(this@MainActivity, url) { p ->
                        js("window.onUpdateProgress&&window.onUpdateProgress($p)")
                    }
                    runOnUiThread { installApk(f) }
                } catch (_: Exception) {
                    js("window.onUpdateProgress&&window.onUpdateProgress(-1)")
                }
            }.start()
        }
    }
}
