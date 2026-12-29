package app.dsh.mini.engine

import android.app.Application

/** 应用入口：装上崩溃记录（写文件后再交系统默认处理） */
class DshApp : Application() {
    override fun onCreate() {
        super.onCreate()
        CrashLog.install(this)
    }
}
