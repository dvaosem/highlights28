package com.dvaosem.highlights28

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.net.Uri
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.app.ServiceCompat
import org.json.JSONObject

/**
 * Foreground služba: fronta exportu klipov. Beží aj so zhasnutým displejom.
 * Stav ide do UI ako JSON cez [listener]; posledný stav je v [status].
 */
class ExportService : Service() {

    companion object {
        private const val CHANNEL = "export"
        private const val NOTIF_ID = 1

        @Volatile
        var listener: ((String) -> Unit)? = null

        @Volatile
        var status: String = ""

        @Volatile
        var running: Boolean = false

        /** URI vytvorených klipov z posledného exportu (na zdieľanie). */
        val outputs: MutableList<String> = java.util.Collections.synchronizedList(ArrayList())
    }

    @Volatile
    private var sub = ""
    private var audioSrc = false

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        createChannel()
        // musí byť zavolané vždy hneď po startForegroundService
        ServiceCompat.startForeground(
            this, NOTIF_ID, buildNotification("…", 0, true),
            ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC
        )

        val json = intent?.getStringExtra("json")
        if (json == null || running) {
            if (!running) stopSelf()
            return START_NOT_STICKY
        }

        running = true
        outputs.clear()
        Thread { runQueue(json) }.start()
        return START_NOT_STICKY
    }

    private fun runQueue(json: String) {
        var ok = 0
        var failed = 0
        var lastError = ""
        var n = 0
        try {
            val root = JSONObject(json)
            val src = Uri.parse(root.getString("src"))
            audioSrc = Clipper.isAudioOnly(this, src)
            val clips = root.optJSONArray("clips") ?: org.json.JSONArray()
            val proj = root.optString("project", "")
            sub = if (proj.isNotBlank()) safeName(proj) else ""

            if (root.optString("mode", "separate") == "compose") {
                n = 1
                val name = safeName(root.optString("name", "editor"))
                var lastPct = -1
                emit(state("running", 1, 1, name, 0, ok, failed, ""))
                try {
                    outputs.add(Composer.compose(this, json, name, sub) { pct ->
                        if (pct != lastPct) {
                            lastPct = pct
                            emit(state("running", 1, 1, name, pct, ok, failed, ""))
                        }
                    }.toString())
                    ok++
                } catch (e: Exception) {
                    failed++
                    lastError = e.message ?: e.javaClass.simpleName
                }
            } else if (root.optString("mode", "separate") == "single") {
                // všetky vybrané úseky do jedného videa
                n = 1
                val name = safeName(root.optString("name", "highlights"))
                val ranges = (0 until clips.length()).map {
                    val c = clips.getJSONObject(it)
                    c.getLong("startMs") to c.getLong("endMs")
                }
                var lastPct = -1
                emit(state("running", 1, 1, name, 0, ok, failed, ""))
                try {
                    outputs.add(Clipper.cutMany(this, src, ranges, name, sub) { pct ->
                        if (pct != lastPct && (pct == 100 || pct % 5 == 0)) {
                            lastPct = pct
                            emit(state("running", 1, 1, name, pct, ok, failed, ""))
                        }
                    }.toString())
                    ok++
                } catch (e: Exception) {
                    failed++
                    lastError = e.message ?: e.javaClass.simpleName
                }
            } else {
                n = clips.length()
                for (i in 0 until n) {
                    val c = clips.getJSONObject(i)
                    val name = safeName(c.getString("name"))
                    var lastPct = -1
                    emit(state("running", i + 1, n, name, 0, ok, failed, ""))
                    try {
                        outputs.add(Clipper.cut(
                            this, src, c.getLong("startMs"), c.getLong("endMs"), name, sub
                        ) { pct ->
                            if (pct != lastPct && (pct == 100 || pct % 5 == 0)) {
                                lastPct = pct
                                emit(state("running", i + 1, n, name, pct, ok, failed, ""))
                            }
                        }.toString())
                        ok++
                    } catch (e: Exception) {
                        failed++
                        lastError = e.message ?: e.javaClass.simpleName
                    }
                }
            }
            emit(state(if (ok > 0 || n == 0) "done" else "error", n, n, "", 100, ok, failed, lastError))
        } catch (e: Exception) {
            emit(state("error", n, n, "", 0, ok, failed, e.message ?: e.javaClass.simpleName))
        } finally {
            running = false
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            stopSelf()
        }
    }

    private fun state(
        s: String, i: Int, n: Int, name: String, pct: Int, ok: Int, failed: Int, error: String
    ): String = JSONObject().apply {
        put("state", s)
        put("i", i)
        put("n", n)
        put("name", name)
        put("pct", pct)
        put("ok", ok)
        put("failed", failed)
        put("error", error)
        put("folder", (if (audioSrc) "Music/" else "Movies/") + Clipper.FOLDER + (if (sub.isNotEmpty()) "/$sub" else ""))
    }.toString()

    private fun emit(s: String) {
        status = s
        listener?.invoke(s)
        try {
            val o = JSONObject(s)
            if (o.getString("state") == "running") {
                val text = "${o.getInt("i")}/${o.getInt("n")} · ${o.getString("name")}"
                getSystemService(NotificationManager::class.java)
                    .notify(NOTIF_ID, buildNotification(text, o.getInt("pct"), false))
            }
        } catch (_: Exception) {
        }
    }

    private fun safeName(raw: String): String =
        raw.replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").trim('_').take(80).ifEmpty { "klip" }

    private fun createChannel() {
        val ch = NotificationChannel(
            CHANNEL, getString(R.string.export_channel), NotificationManager.IMPORTANCE_LOW
        )
        getSystemService(NotificationManager::class.java).createNotificationChannel(ch)
    }

    private fun buildNotification(text: String, pct: Int, indeterminate: Boolean) =
        NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_stat)
            .setContentTitle(getString(R.string.export_channel))
            .setContentText(text)
            .setProgress(100, pct, indeterminate)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(
                PendingIntent.getActivity(
                    this, 0,
                    Intent(this, MainActivity::class.java)
                        .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
                )
            )
            .build()
}
