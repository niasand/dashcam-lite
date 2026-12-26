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
import android.os.Handler
import android.os.IBinder
import android.os.Looper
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
            Thread({
                runCatching { DashcamRuntime.disconnect(sendResume = true) }
                Handler(Looper.getMainLooper()).post {
                    stopForeground(STOP_FOREGROUND_REMOVE)
                    stopSelf()
                }
            }, "dashcam-service-stop").start()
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
        if (DashcamRuntime.client == null) {
            DashcamLog.w("service", "服务重启时没有活动会话，自行停止")
            stopForeground(STOP_FOREGROUND_REMOVE)
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        DashcamLog.w("service", "onTaskRemoved，准备恢复录像并停止服务")
        Thread({
            runCatching { DashcamRuntime.resumeForProcessEnd() }
            AppLogStore.flush()
        }, "dashcam-task-removed").start()
        stopSelf()
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        DashcamLog.w("service", "ConnectionService onDestroy")
        Thread({
            runCatching { DashcamRuntime.resumeForProcessEnd() }
            AppLogStore.flush()
        }, "dashcam-service-destroy").start()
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
            try {
                context.startForegroundService(intent)
            } catch (error: Exception) {
                val denied = Build.VERSION.SDK_INT >= 31 &&
                    error.javaClass.name.contains("ForegroundServiceStartNotAllowedException")
                DashcamLog.e(
                    "service",
                    if (denied) "后台无法启动连接服务，请回到应用前台保持连接" else "启动连接服务失败",
                    error,
                )
                AppLogStore.flush()
            }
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
