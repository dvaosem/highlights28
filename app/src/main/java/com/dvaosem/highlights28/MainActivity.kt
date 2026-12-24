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
import android.provider.MediaStore
import android.provider.OpenableColumns
import org.json.JSONArray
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
        private const val REQ_MEDIA = 5
        private const val REQ_SAVE = 3
        private const val REQ_BACKUP = 4

        @Volatile
        var foreground = false
    }

    private lateinit var web: WebView

    // URI videí, ktoré používateľ vybral (WebView smie čítať len tie)
    private val allowed: MutableSet<String> = Collections.synchronizedSet(HashSet())

    private var server: LocalServer? = null
    private var pendingSave: String? = null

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
        if (requestCode == REQ_SAVE) {
            val u = data?.data
            val txt = pendingSave
            pendingSave = null
            var ok = false
            if (resultCode == RESULT_OK && u != null && txt != null) {
                try {
                    contentResolver.openOutputStream(u, "wt")?.use { it.write(txt.toByteArray(Charsets.UTF_8)) }
                    ok = true
                } catch (_: Exception) {
                }
            }
            js("window.onBackupSaved&&window.onBackupSaved($ok)")
            return
        }
        if (requestCode == REQ_BACKUP) {
            val u = data?.data ?: return
            if (resultCode != RESULT_OK) return
            try {
                val txt = contentResolver.openInputStream(u)?.use { it.readBytes().toString(Charsets.UTF_8) } ?: ""
                js("window.onBackupLoaded&&window.onBackupLoaded(${JSONObject.quote(txt)})")
            } catch (_: Exception) {
                js("window.onBackupLoaded&&window.onBackupLoaded('')")
            }
            return
        }
        if (requestCode != REQ_PICK || resultCode != RESULT_OK) return
        val uri = data?.data ?: return
        try {
            contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
        } catch (_: Exception) {
        }
        allowed.add(uri.toString())
        js("window.onVideoPicked&&window.onVideoPicked(${info(uri)})")
    }

    private var pendingPick = false

    override fun onRequestPermissionsResult(code: Int, perms: Array<out String>, res: IntArray) {
        super.onRequestPermissionsResult(code, perms, res)
        if (code == REQ_MEDIA && pendingPick) {
            pendingPick = false
            launchPicker()
        }
    }

    /** Natívna galéria (predvolená appka); ak chýba, systémový výber súborov. */
    private fun launchPicker() {
        @Suppress("DEPRECATION")
        try {
            val i = Intent(Intent.ACTION_PICK, android.provider.MediaStore.Video.Media.EXTERNAL_CONTENT_URI)
            i.type = "video/*"
            i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            startActivityForResult(i, REQ_PICK)
        } catch (_: Exception) {
            val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "video/*"
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
            }
            startActivityForResult(i, REQ_PICK)
        }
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
        val mime = try { contentResolver.getType(uri) ?: "" } catch (_: Exception) { "" }
        return JSONObject().put("uri", uri.toString()).put("name", name).put("size", size).put("mime", mime).toString()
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
                val perm = if (Build.VERSION.SDK_INT >= 33) Manifest.permission.READ_MEDIA_VIDEO
                else Manifest.permission.READ_EXTERNAL_STORAGE
                if (checkSelfPermission(perm) != PackageManager.PERMISSION_GRANTED) {
                    pendingPick = true
                    requestPermissions(arrayOf(perm), REQ_MEDIA)
                } else launchPicker()
            }
        }

        /** Výber hudobného súboru (mp3, m4a) cez systémový výber súborov. */
        @JavascriptInterface
        fun pickAudio() {
            runOnUiThread {
                @Suppress("DEPRECATION")
                try {
                    val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                        addCategory(Intent.CATEGORY_OPENABLE)
                        type = "audio/*"
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION)
                    }
                    startActivityForResult(i, REQ_PICK)
                } catch (_: Exception) {
                }
            }
        }

        /** Znovu otvorí naposledy použité video (ak ešte máme trvalé oprávnenie). Vráti info JSON alebo "". */
        @JavascriptInterface
        fun reopen(uriStr: String): String {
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
                val jo = JSONObject(json)
                val src = jo.getString("src")
                if (!allowed.contains(src)) return "forbidden"
                if (jo.optString("mode") == "compose") {
                    val uris = ArrayList<String>()
                    jo.optJSONArray("video")?.let { a -> for (i in 0 until a.length()) uris.add(a.getJSONObject(i).getString("uri")) }
                    jo.optJSONArray("music")?.let { a -> for (i in 0 until a.length()) uris.add(a.getJSONObject(i).getString("uri")) }
                    if (uris.any { !allowed.contains(it) }) return "forbidden"
                }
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

        /** Zoznam exportovaných klipov (Movies/Highlights28 vrátane podpriečinkov) ako JSON. */
        @JavascriptInterface
        fun listClips(): String {
            val arr = JSONArray()
            try {
                val M = MediaStore.Video.Media.EXTERNAL_CONTENT_URI
                val proj = arrayOf(
                    MediaStore.Video.Media._ID, MediaStore.Video.Media.DISPLAY_NAME,
                    MediaStore.Video.Media.RELATIVE_PATH, MediaStore.Video.Media.SIZE,
                    MediaStore.Video.Media.DURATION, MediaStore.Video.Media.DATE_ADDED
                )
                val sel = "${MediaStore.Video.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING}=0"
                contentResolver.query(
                    M, proj, sel, arrayOf("Movies/${Clipper.FOLDER}%"),
                    "${MediaStore.Video.Media.DATE_ADDED} DESC"
                )?.use { c ->
                    c.moveToPosition(-1)
                    while (c.moveToNext()) {
                        val uri = android.content.ContentUris.withAppendedId(M, c.getLong(0))
                        allowed.add(uri.toString())
                        val path = (c.getString(2) ?: "").removePrefix("Movies/${Clipper.FOLDER}").trim('/')
                        arr.put(
                            JSONObject().put("uri", uri.toString()).put("name", c.getString(1) ?: "")
                                .put("folder", path).put("size", c.getLong(3)).put("dur", c.getLong(4))
                                .put("ts", c.getLong(5))
                        )
                    }
                }
            } catch (_: Exception) {
            }
            return arr.toString()
        }

        @JavascriptInterface
        fun renameClip(uriStr: String, newName: String): Boolean {
            if (!allowed.contains(uriStr)) return false
            return try {
                val v = android.content.ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, Clipper.safe(newName) + ".mp4")
                }
                contentResolver.update(Uri.parse(uriStr), v, null, null) > 0
            } catch (_: Exception) {
                false
            }
        }

        @Volatile
        private var editing = false

        /** Úprava klipu: {src, start, end, zoom, cx, cy, name, folder, precise}. Výsledok cez window.onEditDone(json). */
        @JavascriptInterface
        fun editClip(json: String): String {
            val o = JSONObject(json)
            val src = o.getString("src")
            if (!allowed.contains(src)) return "forbidden"
            if (editing) return "busy"
            editing = true
            Thread {
                var tmp: File? = null
                try {
                    val srcUri = Uri.parse(src)
                    val start = o.getLong("start")
                    val end = o.getLong("end")
                    val zoom = o.optDouble("zoom", 1.0).toFloat()
                    val name = Clipper.safe(o.optString("name", "klip_edit"))
                    val sub = o.optString("folder", "").let { if (it.isBlank()) "" else Clipper.safe(it) }
                    val out: Uri
                    if (!o.optBoolean("precise", false) && zoom <= 1.001f) {
                        out = Clipper.cut(this@MainActivity, srcUri, start, end, name, sub) { p ->
                            js("window.onEditProgress&&window.onEditProgress($p)")
                        }
                    } else {
                        tmp = File(cacheDir, "edit_tmp.mp4").also { it.delete() }
                        VideoEditor.edit(
                            this@MainActivity, srcUri, start, end, zoom,
                            o.optDouble("cx", 0.5).toFloat(), o.optDouble("cy", 0.5).toFloat(), tmp
                        ) { p -> js("window.onEditProgress&&window.onEditProgress($p)") }
                        out = Clipper.saveToMediaStore(this@MainActivity, tmp, name, sub)
                    }
                    allowed.add(out.toString())
                    js("window.onEditDone&&window.onEditDone(${JSONObject().put("ok", true).put("uri", out.toString()).put("name", name)})")
                } catch (e: Throwable) {
                    js("window.onEditDone&&window.onEditDone(${JSONObject().put("ok", false).put("error", e.message ?: e.javaClass.simpleName)})")
                } finally {
                    tmp?.delete()
                    editing = false
                }
            }.start()
            return "ok"
        }

        @JavascriptInterface
        fun getVolume(): Float {
            val am = getSystemService(android.media.AudioManager::class.java)
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            return if (max > 0) am.getStreamVolume(android.media.AudioManager.STREAM_MUSIC).toFloat() / max else 0f
        }

        @JavascriptInterface
        fun setVolume(f: Float) {
            val am = getSystemService(android.media.AudioManager::class.java)
            val max = am.getStreamMaxVolume(android.media.AudioManager.STREAM_MUSIC)
            am.setStreamVolume(android.media.AudioManager.STREAM_MUSIC, Math.round(f.coerceIn(0f, 1f) * max), 0)
        }

        @JavascriptInterface
        fun deleteClip(uriStr: String): Boolean {
            if (!allowed.contains(uriStr)) return false
            return try {
                val ok = contentResolver.delete(Uri.parse(uriStr), null, null) > 0
                if (ok) allowed.remove(uriStr)
                ok
            } catch (_: Exception) {
                false
            }
        }

        /** Zdieľa zoznam klipov (JSON pole URI). */
        @JavascriptInterface
        fun shareUris(json: String) {
            val a = JSONArray(json)
            val uris = ArrayList<Uri>()
            for (i in 0 until a.length()) {
                val s = a.getString(i)
                if (allowed.contains(s)) uris.add(Uri.parse(s))
            }
            doShare(uris)
        }

        @JavascriptInterface
        fun saveFile(name: String, text: String) {
            pendingSave = text
            runOnUiThread {
                val i = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "application/json"
                    putExtra(Intent.EXTRA_TITLE, name)
                }
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_SAVE)
            }
        }

        @JavascriptInterface
        fun pickBackup() {
            runOnUiThread {
                val i = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "*/*"
                }
                @Suppress("DEPRECATION")
                startActivityForResult(i, REQ_BACKUP)
            }
        }

        /** Zdieľa klipy z posledného exportu. */
        @JavascriptInterface
        fun shareExport() {
            doShare(ArrayList<Uri>(ExportService.outputs.map { Uri.parse(it) }))
        }

        private fun doShare(uris: ArrayList<Uri>) {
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
