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

        /** 引擎状态变化后刷新通知文字（启动中 / 运行中 / 已停止） */
        fun update(context: Context) {
            if (!notificationGranted(context)) return
            val nm = context.getSystemService(NotificationManager::class.java)
            nm.notify(NOTIFICATION_ID, build(context))
        }

        private fun build(context: Context): Notification {
            val text = when {
                EngineManager.readyUrl() != null -> "引擎运行中 · 点按返回"
                EngineManager.isRunning() -> "引擎启动中…"
                else -> "引擎已停止 · 点按返回"
            }
            // 点按通知回到应用（已在栈顶则交给原实例，不重建）
            val tap = Intent(context, app.dsh.mini.MainActivity::class.java).addFlags(
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
            )
            val pi = android.app.PendingIntent.getActivity(
                context, 0, tap,
                android.app.PendingIntent.FLAG_UPDATE_CURRENT or android.app.PendingIntent.FLAG_IMMUTABLE,
            )
            return NotificationCompat.Builder(context, CHANNEL_ID)
                .setContentTitle("DSH-Mini")
                .setContentText(text)
                .setContentIntent(pi)
                .setSmallIcon(android.R.drawable.ic_media_play)
                .setOngoing(true)
                .build()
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
            ACTION_START -> {
                startForegroundChecked(build(this))
                return START_STICKY
            }
            // intent 为 null = 应用进程被系统回收后服务被自动拉起。引擎进程随应用进程一起没了，
            // 这里不再只挂一个空通知装作在运行：引擎确实不在就直接收摊（v112）
            else -> {
                if (EngineManager.isRunning()) {
                    startForegroundChecked(build(this))
                    return START_STICKY
                }
                stopSelf()
                return START_NOT_STICKY
            }
        }
    }

    private fun startForegroundChecked(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIFICATION_ID, n,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        if (EngineManager.isRunning()) EngineManager.stop()
        super.onDestroy()
    }
}
