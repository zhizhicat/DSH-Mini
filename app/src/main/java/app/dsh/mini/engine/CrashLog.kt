package app.dsh.mini.engine

import android.app.Application
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 崩溃记录（v115）：未捕获的异常先写进文件再交给系统默认处理（崩溃对话框照常出现）。
 * 文件在 tmp/crash/，每份一个，文件名带时间；启动时界面读出未读的那份提示，用户看过后改为 .read 后缀。
 */
object CrashLog {
    private const val DIR = "tmp/crash"

    fun dir(filesDir: File): File = File(filesDir, DIR)

    fun install(app: Application) {
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { write(app, t, e) }
            previous?.uncaughtException(t, e)
        }
    }

    private fun write(app: Application, t: Thread, e: Throwable) {
        val dir = dir(app.filesDir).apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val ver = runCatching {
            val pi = app.packageManager.getPackageInfo(app.packageName, 0)
            "${pi.versionName} (${pi.versionCode})"
        }.getOrDefault("?")
        val sw = StringWriter()
        e.printStackTrace(PrintWriter(sw))
        // 同一秒内只留一份，避免连环崩溃刷屏
        File(dir, "crash-$stamp.txt").writeText(
            "时间：$stamp\n版本：$ver\n线程：${t.name}\n安装中：${InstallBus.running}（${InstallBus.stage} ${(InstallBus.progress * 100).toInt()}%）\n\n" +
                // 堆栈逐行过打码器：异常信息里若带着地址，查询串里的令牌同样不落盘
                sw.toString().lineSequence().joinToString("\n") { Redactor.line(it) },
        )
        // 只保留最近 10 份
        dir.listFiles { f -> f.name.startsWith("crash-") }?.sortedByDescending { it.name }?.drop(10)?.forEach { it.delete() }
    }

    /** 未读的最新一份；没有返回 null */
    fun unread(context: android.content.Context): File? =
        dir(context.filesDir).listFiles { f -> f.name.endsWith(".txt") }?.maxByOrNull { it.name }

    /** 全部记录（新的在前），供诊断页查看 */
    fun all(context: android.content.Context): List<File> =
        dir(context.filesDir).listFiles()?.sortedByDescending { it.name } ?: emptyList()

    fun markRead(f: File) {
        runCatching { f.renameTo(File(f.parentFile, f.name.removeSuffix(".txt") + ".read")) }
    }
}
