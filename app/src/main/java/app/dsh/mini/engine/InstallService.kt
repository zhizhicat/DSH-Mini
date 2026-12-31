package app.dsh.mini.engine

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import androidx.core.app.NotificationCompat

/**
 * 安装与更新事件的集散处：服务在后台线程产生事件，投递到主线程交给界面；
 * 界面 onStart 挂监听、onStop 摘掉，重建后按 running/progress/stage 接回。
 */
object InstallBus {
    sealed class Event {
        data class Update(val progress: Float, val stage: String) : Event()
        data class Done(val kind: String, val result: Result<Unit>, val selection: RuntimeInstaller.Selection) : Event()
    }

    @Volatile var running = false
    @Volatile var progress = 0f
    @Volatile var stage = ""

    /** 一个阶段的名字与耗时（毫秒） */
    class StageMark(var name: String, var ms: Long)

    /** 阶段耗时（v116-beta2）：每次换阶段记一笔；括号里的计数变化（如「解压运行时（N 个文件）」）算同一个阶段 */
    private val marks = mutableListOf<StageMark>()
    private var currentMark: StageMark? = null
    private var currentSince = 0L

    fun markStage(name: String, now: Long = System.currentTimeMillis()) = synchronized(marks) {
        val cur = currentMark
        if (cur != null && cur.name.substringBefore('（') == name.substringBefore('（')) { cur.name = name; return@synchronized }
        cur?.let { it.ms = now - currentSince }
        currentMark = StageMark(name, 0).also { marks.add(it) }
        currentSince = now
    }

    /**
     * 到目前为止各阶段的耗时（正在进行的阶段算到此刻）。
     * v124 修：安装结束后最后一个阶段定格在结束时刻，不再随时间往上跳
     */
    fun stageMarks(now: Long = System.currentTimeMillis()): List<StageMark> = synchronized(marks) {
        currentMark?.let { it.ms = now - currentSince }
        marks.toList()
    }

    /** 安装结束：把最后一个阶段的耗时定住（否则诊断页会一直往上跳秒） */
    fun finishStages(now: Long = System.currentTimeMillis()) = synchronized(marks) {
        currentMark?.let { it.ms = now - currentSince }
        currentMark = null
    }

    fun resetStages() = synchronized(marks) { marks.clear(); currentMark = null }
    /** 界面监听（只在主线程读写） */
    var listener: ((Event) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())

    internal fun publish(progress: Float, stage: String) {
        if (progress > 0f) this.progress = progress
        if (stage.isNotEmpty()) this.stage = stage
        main.post { listener?.invoke(Event.Update(progress, stage)) }
    }

    internal fun finish(kind: String, result: Result<Unit>, selection: RuntimeInstaller.Selection) {
        running = false
        main.post { listener?.invoke(Event.Done(kind, result, selection)) }
    }
}

/**
 * 安装/更新前台服务（v115）：下载与安装不再跟着界面跑，通知栏常驻一条进度，
 * 退后台、息屏时系统不会因为「后台应用」掐断网络；安装期间持有一把 CPU 唤醒锁，防止息屏后停摆。
 * 用户把界面关了安装也继续；进程被杀则留下「装到一半」标记，下次打开可继续（断点续传 + 重新探测源）。
 */
class InstallService : Service() {

    companion object {
        const val CHANNEL_ID = "dsh_install"
        const val NOTIFICATION_ID = 2
        const val EXTRA_KIND = "kind"
        const val KIND_INSTALL = "install"
        const val KIND_UPGRADE = "upgrade"
        const val KIND_NODE = "node"
        const val KIND_DSH = "dsh"
        /** v124：补装 DSH 补丁（文档预览引擎） */
        const val KIND_PATCH = "patch"

        /** 本次安装参数（Selection 不是可序列化对象，经内存传递；服务与界面同进程） */
        @Volatile
        private var pendingSelection: RuntimeInstaller.Selection? = null

        fun start(context: Context, kind: String, selection: RuntimeInstaller.Selection) {
            if (running()) return
            pendingSelection = selection
            InstallBus.running = true
            InstallBus.progress = 0f
            InstallBus.stage = "准备中"
            InstallBus.resetStages()
            context.startForegroundService(Intent(context, InstallService::class.java).putExtra(EXTRA_KIND, kind))
        }

        fun running(): Boolean = InstallBus.running
    }

    private val main = Handler(Looper.getMainLooper())
    private var worker: Thread? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastPct = -1
    private var lastText = ""
    private var lastNotify = 0L

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "安装与更新", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "运行时下载与安装进度"
                    setShowBadge(false)
                },
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val kind = intent?.getStringExtra(EXTRA_KIND)
        val sel = pendingSelection
        if (kind == null || sel == null || worker != null) {
            // 没有任务可做（系统重拉且进程里没有任务）：收摊，不挂空通知
            stopSelf()
            return START_NOT_STICKY
        }
        startForegroundChecked(build("准备中", 0))
        // 息屏后 CPU 可能休眠让下载停摆：安装期间持有一把局部唤醒锁，结束即释放
        wakeLock = getSystemService(PowerManager::class.java)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "DSH-Mini:install").apply { acquire(30 * 60 * 1000L) }
        worker = Thread({
            val l = RuntimeInstaller.layout(filesDir)
            val r = when (kind) {
                KIND_INSTALL -> RuntimeInstaller.install(this, l, sel, ::onProgress, ::onStage)
                KIND_UPGRADE -> RuntimeInstaller.upgradeBundle(l, sel, ::onProgress, ::onStage)
                KIND_NODE -> RuntimeInstaller.downloadNodeBundle(l, sel, ::onProgress, ::onStage)
                KIND_PATCH -> RuntimeInstaller.installPatch(l, sel, ::onProgress, ::onStage)
                else -> RuntimeInstaller.installKernelOnly(l, sel, ::onProgress, ::onStage)
            }
            wakeLock?.let { if (it.isHeld) it.release() }
            wakeLock = null
            // 先定格最后一个阶段的耗时，再通知界面
            InstallBus.finishStages()
            main.post {
                worker = null
                InstallBus.finish(kind, r, sel)
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
        }, "dsh-install").also { it.start() }
        return START_NOT_STICKY
    }

    private var lastPubPct = -1
    private var lastPubAt = 0L

    /** 进度只在整百分比变化时上报（每个数据块都回调，原样转发只会把主线程刷爆） */
    private fun onProgress(p: Double) {
        val pct = (p * 100).toInt()
        val now = System.currentTimeMillis()
        if (pct != lastPubPct || now - lastPubAt >= 1000) {
            lastPubPct = pct
            lastPubAt = now
            InstallBus.publish(p.toFloat(), "")
        }
        notifyProgress(p.toFloat(), null)
    }

    private fun onStage(s: String) {
        InstallBus.markStage(s)
        InstallBus.publish(0f, s)
        notifyProgress(InstallBus.progress, s)
    }

    /** 通知只在百分比变化或阶段文字变化时刷新；阶段文字频繁变化时限速到每 500ms 一次 */
    private fun notifyProgress(p: Float, stage: String?) {
        val pct = (p * 100).toInt()
        val now = System.currentTimeMillis()
        val textChanged = stage != null && stage != lastText
        if (pct == lastPct && !textChanged) return
        if (pct == lastPct && now - lastNotify < 500) {
            main.postDelayed({ notifyProgress(InstallBus.progress, null) }, 500)
            return
        }
        lastPct = pct
        lastNotify = now
        if (stage != null) lastText = stage
        if (notificationGranted(this)) {
            getSystemService(NotificationManager::class.java)
                .notify(NOTIFICATION_ID, build(lastText.ifEmpty { "下载中" }, pct))
        }
    }

    private fun build(text: String, pct: Int): Notification {
        val tap = Intent(this, app.dsh.mini.MainActivity::class.java).addFlags(
            Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP,
        )
        val pi = PendingIntent.getActivity(
            this, 1, tap,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle("DSH-Mini · 正在安装")
            .setContentText(text)
            .setProgress(100, pct, pct <= 0)
            .setContentIntent(pi)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .build()
    }

    private fun startForegroundChecked(n: Notification) {
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIFICATION_ID, n, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIFICATION_ID, n)
        }
    }

    private fun notificationGranted(context: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onDestroy() {
        wakeLock?.let { if (it.isHeld) it.release() }
        wakeLock = null
        super.onDestroy()
    }
}
