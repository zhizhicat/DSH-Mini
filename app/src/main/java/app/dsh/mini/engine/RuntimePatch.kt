package app.dsh.mini.engine

import org.json.JSONObject
import java.io.File

/**
 * DSH 补丁（v124）：不随内核安装的可选组件，在「设置 → 运行时 → DSH 补丁」里单独下载。
 * 目前只有文档预览引擎的 WebAssembly 版本。
 *
 * 为什么是 WebAssembly 版（12-31 实证）：内核自带的引擎是按 Linux/glibc 编译的原生程序，
 * 手机上的 npm 会按系统类型直接跳过它（装不上，装上也不能运行）。WebAssembly 版本没有系统限制，
 * 文档组件在原生引擎缺失时会改用它；沙箱实测补装后转换成功（简单文档约 4 秒，内存峰值约 665 MB）。
 * 版本搭配：官方说明要求它与引擎主包同一系列（主包 0.2.x 配 0.2.x），这里按主包的主次版本号选同系列最新一版。
 */
object RuntimePatch {

    /** 补丁名称（界面显示） */
    const val TITLE = "文档预览引擎（WebAssembly 版）"

    /** 内核里的引擎主包：有它文档组件才会找引擎 */
    const val HOST_PACKAGE = "@deepseek-ai/libreoffice-kit"

    /** 要补装的 WebAssembly 引擎包 */
    const val WASM_PACKAGE = "@deepseek-ai/libreoffice-kit-wasm"

    /** 体积提示（压缩包约 46 MB，解压后约 146 MB） */
    const val SIZE_NOTE = "下载约 46 MB，占用约 146 MB，转换文档时内存占用较高"

    /**
     * 补丁状态。
     * @param applicable 当前内核有没有引擎主包（0.2.x 内核没有，无法补装）
     * @param installedVersion 手机上已装引擎的版本（没装为 null）
     * @param matchesInstalled 已装引擎与当前内核的主包是否同一系列（装了但不同系列时提示重新下载）
     */
    data class State(val applicable: Boolean, val installedVersion: String?, val matchesInstalled: Boolean) {
        val upToDate: Boolean get() = installedVersion != null && matchesInstalled
    }

    /** 读某个已安装包的版本；没装返回 null */
    private fun packageVersion(dir: File): String? {
        val pkg = File(dir, "package.json")
        if (!pkg.isFile) return null
        return runCatching { JSONObject(pkg.readText()).optString("version") }.getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** 引擎主包目录 */
    private fun hostDir(l: RuntimeInstaller.Layout) = File(l.dshDir, "node_modules/$HOST_PACKAGE")

    /** 已装 WebAssembly 引擎的目录 */
    private fun wasmDir(l: RuntimeInstaller.Layout) = File(l.dshDir, "node_modules/$WASM_PACKAGE")

    /** 当前补丁状态（读手机上的文件，不碰网络） */
    fun state(l: RuntimeInstaller.Layout): State {
        val host = packageVersion(hostDir(l))
        val installed = packageVersion(wasmDir(l))
        return State(
            applicable = host != null,
            installedVersion = installed,
            matchesInstalled = host != null && installed != null && series(host) == series(installed),
        )
    }

    /** 版本的主次系列号（0.2.5 → "0.2"） */
    fun series(version: String): String? = Regex("^(\\d+\\.\\d+)").find(version)?.groupValues?.get(1)

    /** 补装用的 npm 包名：与主包同系列的最新一版（主包 0.2.5 → `@deepseek-ai/libreoffice-kit-wasm@~0.2.0`） */
    fun installSpec(hostVersion: String): String? {
        val s = series(hostVersion) ?: return null
        return "$WASM_PACKAGE@~$s.0"
    }
}
