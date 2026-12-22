package com.thunderstream.app.service

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.thunderstream.app.MainActivity
import com.thunderstream.app.R
import com.thunderstream.app.ThunderStreamApp
import com.thunderstream.app.data.DownloadStatus
import com.thunderstream.app.ui.FormatUtils
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch

/**
 * Foreground service that keeps active BT/HTTP downloads and the local streaming proxy alive
 * when the app is backgrounded or screen-locked.
 */
class DownloadForegroundService : Service() {

    private val serviceScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private var monitorJob: Job? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        createNotificationChannel()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        startForeground(NOTIFICATION_ID, buildNotification("正在准备下载任务...", 0, 0L))

        if (monitorJob == null) {
            val coordinator = (application as ThunderStreamApp).downloadCoordinator
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager

            monitorJob = serviceScope.launch {
                coordinator.tasks.collectLatest { tasks ->
                    val active = tasks.filter {
                        it.status == DownloadStatus.DOWNLOADING ||
                            it.status == DownloadStatus.FETCHING_METADATA ||
                            it.status == DownloadStatus.QUEUED
                    }
                    if (active.isEmpty()) {
                        stopForeground(STOP_FOREGROUND_REMOVE)
                        stopSelf()
                    } else {
                        val totalSpeed = active.sumOf { it.downloadSpeedBytesPerSec }
                        val summary = "${active.size} 个任务下载中 · ${FormatUtils.formatSpeed(totalSpeed)}"
                        nm.notify(
                            NOTIFICATION_ID,
                            buildNotification(summary, active.size, totalSpeed)
                        )
                    }
                }
            }
        }
        return START_STICKY
    }

    override fun onDestroy() {
        serviceScope.cancel()
        super.onDestroy()
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val channel = NotificationChannel(
                CHANNEL_ID,
                "雷影下载服务",
                NotificationManager.IMPORTANCE_LOW
            ).apply {
                description = "保持 BT/磁力/HTTP 下载与边下边播服务在后台运行"
            }
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String, activeCount: Int, speed: Long): Notification {
        val openIntent = Intent(this, MainActivity::class.java)
        val pi = PendingIntent.getActivity(
            this,
            0,
            openIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_stat_thunder)
            .setContentTitle("雷影下载 ThunderStream")
            .setContentText(text)
            .setOngoing(true)
            .setSilent(true)
            .setContentIntent(pi)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "thunder_download_channel"
        private const val NOTIFICATION_ID = 1001

        fun startOrUpdate(context: Context) {
            val intent = Intent(context, DownloadForegroundService::class.java)
            runCatching {
                ContextCompat.startForegroundService(context, intent)
            }
        }
    }
}
