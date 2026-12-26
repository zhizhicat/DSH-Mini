package app.dsh.mini.engine

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.Manifest
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat

/**
 * DSH 引擎前台服务（P2-3）：通知栏常驻保活，退后台/锁屏不杀。
 * Android 13+ 需运行时请求 POST_NOTIFICATIONS（MainActivity 负责；
 * 被拒时服务仍运行，仅通知不可见——保活能力不变）。
 */
class EngineService : Service() {

    companion object {
        const val CHANNEL_ID = "dsh_engine"
        const val NOTIFICATION_ID = 1
        const val ACTION_START = "app.dsh.mini.engine.START"
        const val ACTION_STOP = "app.dsh.mini.engine.STOP"

        fun start(context: Context) {
            context.startForegroundService(Intent(context, EngineService::class.java).setAction(ACTION_START))
        }

        fun stop(context: Context) {
            context.startService(Intent(context, EngineService::class.java).setAction(ACTION_STOP))
        }

        /** Android 13+ 通知权限是否已授予 */
        fun notificationGranted(context: Context): Boolean =
            Build.VERSION.SDK_INT < 33 ||
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
    }

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(NotificationManager::class.java)
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "DSH 引擎", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "DSH 引擎运行状态"
                    setShowBadge(false)
                }
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                EngineManager.stop()
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
                return START_NOT_STICKY
            }
            else -> {
                if (Build.VERSION.SDK_INT >= 34) {
                    startForeground(
                        NOTIFICATION_ID, buildNotification(),
                        android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
                    )
                } else {
                    startForeground(NOTIFICATION_ID, buildNotification())
                }
                return START_STICKY
            }
        }
    }

    private fun buildNotification(): Notification =
        NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("DSH-Mini")
            .setContentText(if (EngineManager.readyUrl() != null) "引擎运行中 · 点按返回" else "引擎启动中…")
            .setSmallIcon(android.R.drawable.ic_media_play)
            .setOngoing(true)
            .build()

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (EngineManager.isRunning()) EngineManager.stop()
        super.onDestroy()
    }
}
