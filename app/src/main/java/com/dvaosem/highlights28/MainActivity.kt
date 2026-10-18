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
import android.provider.OpenableColumns
import android.provider.Settings
import android.view.WindowManager
import android.webkit.JavascriptInterface
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.WindowInsetsControllerCompat
import org.json.JSONObject
import java.io.File
import java.util.Collections

/**
 * WebView shell: UI (assets/index.html) beží lokálne z APK, video sa číta
 * priamo z URI súboru (nič sa nekopíruje ani nenahráva).
 */
class MainActivity : Activity() {

    companion object {
        private const val REQ_PICK = 1
        private const val REQ_NOTIF = 2

        @Volatile
        var foreground = false
    }

    private lateinit var web: WebView

    // URI videí, ktoré používateľ vybral (WebView smie čítať len tie)
    private val allowed: MutableSet<String> = Collections.synchronizedSet(HashSet())

    private var server: LocalServer? = null

    @Volatile
    private var updateUrl: String? = null

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)

        web = WebView(this)
        web.setBackgroundColor(Color.parseColor("#141413"))
        setContentView(web)

        web.settings.apply {
            javaScriptEnabled = true
            domStorageEnabled = true
            mediaPlaybackRequiresUserGesture = false
            allowFileAccess = false
            allowContentAccess = false
        }

        web.webViewClient = object : WebViewClient() {
            override fun shouldOverrideUrlLoading(
                view: WebView, request: WebResourceRequest
            ): Boolean {
                if (request.url.host == "127.0.0.1") return false
                try {
                    startActivity(Intent(Intent.ACTION_VIEW, request.url))
                } catch (_: Exception) {
                }
                return true
            }
        }

        web.addJavascriptInterface(Bridge(), "AndroidBridge")
        ExportService.listener = { s -> js("window.onExportProgress&&window.onExportProgress($s)") }
        val token = java.util.UUID.randomUUID().toString().replace("-", "")
        server = LocalServer(this, token, allowed)
        val port = server!!.start()
        installCrashLog()
        try {
            UpdateManager.schedule(this)
        } catch (_: Throwable) {
        }
        web.loadUrl("http://127.0.0.1:$port/$token/index.html")
    }

    private fun installCrashLog() {
        val old = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                File(filesDir, "crash.txt").writeText(android.util.Log.getStackTraceString(e).take(3000))
            } catch (_: Throwable) {
            }
            old?.uncaughtException(t, e)
        }
    }

    // ---------- lifecycle ----------

    override fun onResume() {
        super.onResume()
        foreground = true
        web.onResume()
    }

    override fun onPause() {
        foreground = false
        web.onPause() // pozastaví aj prehrávanie videa
        super.onPause()
    }

    override fun onDestroy() {
        ExportService.listener = null
        server?.stop()
        web.destroy()
        super.onDestroy()
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        web.evaluateJavascript("(window.h28Back?window.h28Back():false)") { r ->
            if (r != "true") finish()
        }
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

    private fun installApk(f: File) {
        if (!packageManager.canRequestPackageInstalls()) {
            startActivity(
                Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:$packageName"))
            )
            js("window.onUpdateProgress&&window.onUpdateProgress(-2)")
            return
        }
        try {
            UpdateManager.install(this, f)
        } catch (_: Exception) {
            val uri = FileProvider.getUriForFile(this, "$packageName.files", f)
            startActivity(
                Intent(Intent.ACTION_VIEW)
                    .setDataAndType(uri, "application/vnd.android.package-archive")
                    .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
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

        /** Celá obrazovka (skryté systémové lišty) v landscape. */
        @JavascriptInterface
        fun setImmersive(on: Boolean) {
            runOnUiThread {
                val c = WindowCompat.getInsetsController(window, web)
                c.systemBarsBehavior = WindowInsetsControllerCompat.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (on) c.hide(WindowInsetsCompat.Type.systemBars())
                else c.show(WindowInsetsCompat.Type.systemBars())
            }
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
        fun vibrate(ms: Int) {
            try {
                val v = getSystemService(android.os.Vibrator::class.java)
                v.vibrate(android.os.VibrationEffect.createOneShot(ms.toLong(), android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            } catch (_: Exception) {
            }
        }

        /** Zdieľa klipy z posledného exportu. */
        @JavascriptInterface
        fun shareExport() {
            val uris = ArrayList<Uri>(ExportService.outputs.map { Uri.parse(it) })
            if (uris.isEmpty()) return
            runOnUiThread {
                val i = if (uris.size == 1)
                    Intent(Intent.ACTION_SEND).putExtra(Intent.EXTRA_STREAM, uris[0])
                else
                    Intent(Intent.ACTION_SEND_MULTIPLE).putParcelableArrayListExtra(Intent.EXTRA_STREAM, uris)
                i.type = "video/mp4"
                i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                try {
                    startActivity(Intent.createChooser(i, null))
                } catch (_: Exception) {
                }
            }
        }

        @Volatile
        private var analyzing = false

        /** Spustí analýzu zvuku; výsledok príde cez window.onAnalyzeDone(json, err). */
        @JavascriptInterface
        fun analyzeAudio(uriStr: String): String {
            if (!allowed.contains(uriStr)) return "forbidden"
            if (analyzing) return "busy"
            analyzing = true
            Thread {
                try {
                    val r = AudioAnalyzer.analyze(this@MainActivity, Uri.parse(uriStr)) { p ->
                        js("window.onAnalyzeProgress&&window.onAnalyzeProgress($p)")
                    }
                    js("window.onAnalyzeDone&&window.onAnalyzeDone($r)")
                } catch (e: Throwable) {
                    val m = JSONObject.quote(e.message ?: e.javaClass.simpleName)
                    js("window.onAnalyzeDone&&window.onAnalyzeDone(null,$m)")
                } finally {
                    analyzing = false
                }
            }.start()
            return "ok"
        }

        @JavascriptInterface
        fun hasToken(): Boolean = UpdateManager.token(this@MainActivity).isNotEmpty()

        @JavascriptInterface
        fun setToken(t: String) = UpdateManager.setToken(this@MainActivity, t)

        /** Text poslednej chyby (pád appky), prázdny ak žiadna. */
        @JavascriptInterface
        fun lastCrash(): String = try {
            File(filesDir, "crash.txt").takeIf { it.exists() }?.readText() ?: ""
        } catch (_: Exception) { "" }

        @JavascriptInterface
        fun clearCrash() {
            File(filesDir, "crash.txt").delete()
        }

        @JavascriptInterface
        fun getAutoUpdate(): Boolean = UpdateManager.autoEnabled(this@MainActivity)

        @JavascriptInterface
        fun setAutoUpdate(on: Boolean) = UpdateManager.setAuto(this@MainActivity, on)

        @JavascriptInterface
        fun getAppBuild(): Int =
            packageManager.getPackageInfo(packageName, 0).longVersionCode.toInt()

        @JavascriptInterface
        fun checkUpdate(manual: Boolean) {
            Thread {
                val r = JSONObject().put("manual", manual)
                try {
                    val latest = UpdateManager.latest(this@MainActivity)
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
