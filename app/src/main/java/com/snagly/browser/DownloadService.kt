package com.snagly.browser

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.*

/** Keeps the process alive and shows progress while downloads run in the background. */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var watcher: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        ensureChannel()
        val n = build(DownloadCenter.jobs.value)
        if (Build.VERSION.SDK_INT >= 29) startForeground(NOTIF_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        else startForeground(NOTIF_ID, n)
        if (watcher == null) {
            watcher = scope.launch {
                var idleTicks = 0
                DownloadCenter.jobs.collect { list ->
                    val active = list.count { it.active }
                    if (active == 0) {
                        idleTicks++
                        // brief grace period so a job that is about to start isn't missed
                        delay(1500)
                        if (DownloadCenter.activeCount() == 0) {
                            notifyDone(list)
                            stopForeground(STOP_FOREGROUND_REMOVE)
                            stopSelf()
                        }
                    } else {
                        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, build(list))
                    }
                }
            }
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() { scope.cancel(); watcher = null; super.onDestroy() }

    private fun ensureChannel() {
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(NotificationChannel(CH, "Downloads", NotificationManager.IMPORTANCE_LOW))
            nm.createNotificationChannel(NotificationChannel(CH_DONE, "Finished downloads", NotificationManager.IMPORTANCE_DEFAULT))
        }
    }

    private fun pending() = PendingIntent.getActivity(
        this, 0, Intent(this, DownloadsActivity::class.java),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
    )

    private fun build(list: List<DlJob>): Notification {
        val active = list.filter { it.active }
        val dl = active.filter { it.state == St.DOWNLOADING || it.state == St.MERGING }
        val avg = if (dl.isEmpty()) 0f else dl.map { it.progress }.average().toFloat()
        val text = when {
            dl.isNotEmpty() -> "${dl.size} downloading · ${active.size - dl.size} waiting"
            else -> "${active.size} preparing…"
        }
        return NotificationCompat.Builder(this, CH)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("Snagly · " + (active.firstOrNull()?.title?.take(40) ?: "Downloads"))
            .setContentText(text)
            .setProgress(100, (avg * 100).toInt(), dl.isEmpty())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(pending())
            .build()
    }

    private fun notifyDone(list: List<DlJob>) {
        val ok = list.count { it.state == St.DONE }
        val bad = list.count { it.state == St.FAILED }
        if (ok + bad == 0) return
        val n = NotificationCompat.Builder(this, CH_DONE)
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Downloads finished")
            .setContentText("$ok saved" + if (bad > 0) " · $bad failed" else "")
            .setAutoCancel(true)
            .setContentIntent(pending())
            .build()
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID + 1, n)
    }

    companion object {
        const val CH = "snagly_dl"
        const val CH_DONE = "snagly_done"
        const val NOTIF_ID = 4711
    }
}
