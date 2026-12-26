package dev.m0browser.browser.download

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import android.os.SystemClock
import dev.m0browser.M0Application
import dev.m0browser.MainActivity
import dev.m0browser.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/** Started only from an explicit download/resume gesture in the foreground activity. */
class DownloadService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val manager get() = (application as M0Application).downloads
    private val notifications get() = checkNotNull(getSystemService(NotificationManager::class.java))
    private var watching = false
    private var lastUpdate = 0L
    private var lastId: String? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        try {
            notifications.createNotificationChannel(NotificationChannel(CHANNEL, "文件下载", NotificationManager.IMPORTANCE_LOW))
            startForeground(NOTICE, notice(null))
        } catch (_: RuntimeException) {
            manager.serviceUnavailable()
            stopSelf(startId)
            return START_NOT_STICKY
        }
        if (!watching) {
            watching = true
            scope.launch {
                manager.items.collect { rows ->
                    val item = rows.firstOrNull { it.active } ?: return@collect
                    val now = SystemClock.elapsedRealtime()
                    if (lastId != item.id || now - lastUpdate >= 1000 || item.state == DownloadState.Saving) {
                        lastId = item.id
                        lastUpdate = now
                        runCatching { notifications.notify(NOTICE, notice(item)) }
                    }
                }
            }
        }
        manager.connected(this)
        return START_NOT_STICKY
    }

    private fun notice(item: DownloadItem?): Notification {
        val percent = item?.progress?.fraction?.let { (it * 100).toInt() }
        val label = when {
            item == null -> "正在准备下载"
            item.state == DownloadState.Saving -> "正在保存文件"
            percent == null -> "正在下载"
            else -> "正在下载 · $percent%"
        }
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
            .setAction(SHOW_DOWNLOADS).addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP), PendingIntent.FLAG_IMMUTABLE)
        return Notification.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_download)
            .setContentTitle(label)
            .setContentText(if (item?.session != null) "无痕下载" else item?.name)
            .setContentIntent(open)
            .setProgress(100, percent ?: 0, percent == null)
            .setOnlyAlertOnce(true).setOngoing(true).setShowWhen(false)
            .setVisibility(Notification.VISIBILITY_PRIVATE).build()
    }

    internal fun finishDownloads() {
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    override fun onTimeout(startId: Int, fgsType: Int) {
        manager.disconnected(this)
        finishDownloads()
    }

    override fun onDestroy() {
        scope.cancel()
        manager.disconnected(this)
        super.onDestroy()
    }

    companion object {
        const val SHOW_DOWNLOADS = "dev.m0browser.SHOW_DOWNLOADS"
        private const val CHANNEL = "file_downloads"
        private const val NOTICE = 7401
    }
}
