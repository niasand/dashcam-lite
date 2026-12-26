package com.niasand.dashcamlite.service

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
import com.niasand.dashcamlite.MainActivity
import com.niasand.dashcamlite.R
import com.niasand.dashcamlite.log.AppLogStore
import com.niasand.dashcamlite.protocol.DashcamLog
import com.niasand.dashcamlite.session.DashcamRuntime

class ConnectionService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        running = true
        DashcamLog.i("service", "ConnectionService onCreate")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DashcamLog.i("service", "onStartCommand action=${intent?.action} flags=$flags startId=$startId")
        if (intent?.action == ACTION_STOP) {
            running = false
            DashcamRuntime.disconnect(sendResume = true)
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        val notice = notification()
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIFICATION_ID, notice, ServiceInfo.FOREGROUND_SERVICE_TYPE_CONNECTED_DEVICE)
            } else {
                startForeground(NOTIFICATION_ID, notice)
            }
            DashcamLog.i("service", "startForeground 成功")
        } catch (error: Exception) {
            DashcamLog.e("service", "startForeground 失败", error)
            AppLogStore.flush()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        DashcamLog.w("service", "onTaskRemoved，准备恢复录像并停止服务")
        DashcamRuntime.resumeForProcessEnd()
        AppLogStore.flush()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        DashcamLog.w("service", "ConnectionService onDestroy")
        DashcamRuntime.resumeForProcessEnd()
        AppLogStore.flush()
        super.onDestroy()
    }

    private fun notification(): Notification {
        val manager = getSystemService(NotificationManager::class.java)
        if (manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(
                NotificationChannel(CHANNEL, "记录仪连接", NotificationManager.IMPORTANCE_LOW),
            )
        }
        val open = PendingIntent.getActivity(
            this,
            0,
            Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_logo)
            .setContentTitle("行车记录仪Lite")
            .setContentText(DashcamRuntime.message)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "dashcam-link"
        private const val NOTIFICATION_ID = 42
        const val ACTION_STOP = "com.niasand.dashcamlite.STOP"
        @Volatile var running: Boolean = false

        fun start(context: Context) {
            val intent = Intent(context, ConnectionService::class.java)
            context.startForegroundService(intent)
        }

        fun stop(context: Context) {
            if (!running) {
                DashcamLog.i("service", "stop 跳过，服务未在运行")
                return
            }
            val intent = Intent(context, ConnectionService::class.java).setAction(ACTION_STOP)
            context.startService(intent)
        }
    }
}
