package com.questcast.app.streaming

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.questcast.app.R
import com.questcast.app.ui.MainActivity

/**
 * Lightweight foreground service keeping CastHttpServer and LanDiscoveryEngine alive
 * in the background on Quest / Android TV / Android 12+ devices when the user enables
 * "允许本机接收投屏".
 */
class CastReceiverService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) {
            runningFlag = false
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }

        // Always startForeground immediately to satisfy Android foreground service contract
        startReceiverForegroundNotification()
        runningFlag = true
        CastRuntime.getInstance(applicationContext).startServices()
        return START_STICKY
    }

    override fun onDestroy() {
        runningFlag = false
        super.onDestroy()
    }

    private fun startReceiverForegroundNotification() {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        val channel = NotificationChannel(
            CHANNEL_ID,
            "后台接收投屏服务",
            NotificationManager.IMPORTANCE_LOW
        )
        manager.createNotificationChannel(channel)

        val openIntent = PendingIntent.getActivity(
            this,
            10,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
        val stopIntent = PendingIntent.getService(
            this,
            11,
            Intent(this, CastReceiverService::class.java).apply { action = ACTION_STOP },
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )

        val runtime = CastRuntime.getInstance(applicationContext)
        val notification: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(R.drawable.ic_cast_notify)
            .setContentTitle(getString(R.string.app_name))
            .setContentText("已就绪接收局域网投屏与流转（${runtime.localProfile.ipAddress}）")
            .setContentIntent(openIntent)
            .setOngoing(true)
            .addAction(0, "关闭后台接收", stopIntent)
            .build()

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            startForeground(NOTIFICATION_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC)
        } else {
            startForeground(NOTIFICATION_ID, notification)
        }
    }

    companion object {
        private const val CHANNEL_ID = "questlinkcast_receiver"
        private const val NOTIFICATION_ID = 18766

        const val ACTION_START = "com.questcast.app.action.START_RECEIVER"
        const val ACTION_STOP = "com.questcast.app.action.STOP_RECEIVER"

        @Volatile
        private var runningFlag = false

        fun isRunning(): Boolean = runningFlag

        fun start(context: Context) {
            val intent = Intent(context, CastReceiverService::class.java).apply {
                action = ACTION_START
            }
            ContextCompat.startForegroundService(context, intent)
        }

        fun stop(context: Context) {
            val intent = Intent(context, CastReceiverService::class.java).apply {
                action = ACTION_STOP
            }
            context.startService(intent)
        }
    }
}
