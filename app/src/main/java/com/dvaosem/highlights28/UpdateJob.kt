package com.dvaosem.highlights28

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.job.JobParameters
import android.app.job.JobService
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import androidx.core.app.NotificationCompat

/** Kontrola novej verzie na pozadí; ak appka nebeží v popredí a nič sa nexportuje, nainštaluje ju. */
class UpdateJob : JobService() {
    override fun onStartJob(p: JobParameters): Boolean {
        if (!UpdateManager.autoEnabled(this) || MainActivity.foreground || ExportService.running) return false
        Thread {
            try {
                val latest = UpdateManager.latest(this)
                val current = packageManager.getPackageInfo(packageName, 0).longVersionCode.toInt()
                val url = latest.url
                if (latest.build > current && url != null && !MainActivity.foreground && !ExportService.running) {
                    val f = UpdateManager.download(this, url) { }
                    UpdateManager.install(this, f)
                }
            } catch (_: Exception) {
            }
            jobFinished(p, false)
        }.start()
        return true
    }

    override fun onStopJob(p: JobParameters): Boolean = true
}

/** Výsledok inštalácie: ak treba potvrdenie od používateľa, ukáže ho (v popredí hneď, inak cez notifikáciu). */
class InstallReceiver : BroadcastReceiver() {
    @Suppress("DEPRECATION")
    override fun onReceive(ctx: Context, i: Intent) {
        val st = i.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
        if (st == PackageInstaller.STATUS_SUCCESS) return
        if (st != PackageInstaller.STATUS_PENDING_USER_ACTION) {
            val msg = "Inštalácia zlyhala (" + st + "): " + (i.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) ?: "")
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(ctx.applicationContext, msg, android.widget.Toast.LENGTH_LONG).show()
            }
            try {
                val nm0 = ctx.getSystemService(NotificationManager::class.java)
                nm0.createNotificationChannel(NotificationChannel("update", "Aktualizácie", NotificationManager.IMPORTANCE_DEFAULT))
                nm0.notify(
                    3,
                    NotificationCompat.Builder(ctx, "update").setSmallIcon(R.drawable.ic_stat)
                        .setContentTitle("highlights28").setContentText(msg).setStyle(NotificationCompat.BigTextStyle().bigText(msg)).build()
                )
            } catch (_: Exception) {
            }
            return
        }
        val confirm = i.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
        confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (MainActivity.foreground) {
            ctx.startActivity(confirm)
            return
        }
        val nm = ctx.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel("update", "Aktualizácie", NotificationManager.IMPORTANCE_DEFAULT))
        val pi = PendingIntent.getActivity(ctx, 77, confirm, PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        nm.notify(
            2,
            NotificationCompat.Builder(ctx, "update")
                .setSmallIcon(R.drawable.ic_stat)
                .setContentTitle("highlights28")
                .setContentText("Nová verzia je pripravená, klikni na inštaláciu")
                .setContentIntent(pi)
                .setAutoCancel(true)
                .build()
        )
    }
}
