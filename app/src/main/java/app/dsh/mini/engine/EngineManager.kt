package app.dsh.mini.engine

import java.io.BufferedReader
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader

/**
 * DSH 引擎进程管理（P2-3 核心）。
 *
 * 协议（P0 实验钉死，见 docs/DSH-Mini-P0-spike结论.md）：
 * - 启动：`node <内核路径>/lib/bin.js --profile web --no-open --port 3080`
 * - 就绪信号 = stdout 行首 `dsh web: http://127.0.0.1:3080/?token=...`
 * - WebView 直接 loadUrl 该 URL，303+cookie 由 WebView 原生处理
 * - DSH_HOME 指向沙箱（profile 首启自动初始化，依赖为空零二次下载）
 */
object EngineManager {

    private var process: Process? = null
    private var readyUrl: String? = null

    /** 引擎是否在运行 */
    fun isRunning(): Boolean =
        process?.isAlive == true

    /** 就绪后的带 token URL（未就绪为 null） */
    fun readyUrl(): String? =
        if (isRunning()) readyUrl else null

    /**
     * 启动引擎。
     * @param dshHome 沙箱 DSH_HOME（/data/user/0/app.dsh.mini/files/dsh）
     * @param nodeBin node 可执行文件绝对路径
     * @param bashBin bash 绝对路径（经 PATH 注入，dsh 的 tool-bash 子进程用）
     * @param port web 端口（默认 3080）
     * @param onReady 就绪回调（子线程，携带 tokenized URL）
     * @param onExit 进程退出回调（子线程，携带 exit code）
     */
    fun start(
        dshHome: File,
        nodeBin: File,
        bashBin: File,
        port: Int = 3080,
        onReady: (String) -> Unit,
        onExit: (Int) -> Unit,
    ): Result<Unit> = runCatching {
        check(!isRunning()) { "engine already running" }

        val kernelBin = File(dshHome, "dsh/node_modules/@deepseek-ai/dsh/lib/bin.js")
        check(kernelBin.isFile) { "dsh kernel not installed: $kernelBin" }
        ensureRequireBuiltinStub(dshHome)

        readyUrl = null
        val pb = ProcessBuilder(
            nodeBin.absolutePath,
            kernelBin.absolutePath,
            "--profile", "web",
            "--no-open",
            "--port", port.toString(),
        ).apply {
            environment()["DSH_HOME"] = dshHome.absolutePath
            environment()["PATH"] = "${bashBin.parentFile.absolutePath}:/system/bin:/system/xbin"
            // node 动态链接 NDK 的 libc++_shared.so，随 bundle 分发在 node/lib/
            environment()["LD_LIBRARY_PATH"] = File(dshHome, "node/lib").absolutePath
            environment()["HOME"] = dshHome.absolutePath
            environment()["TMPDIR"] = File(dshHome, "tmp").absolutePath
        }
        process = pb.start()

        // stderr 落盘：引擎崩溃时供诊断（MainActivity 读尾巴显示）
        val p = process!!
        val errFile = File(dshHome, "tmp/engine.err")
        File(dshHome, "tmp").mkdirs()
        errFile.delete()
        Thread {
            runCatching { p.errorStream.copyTo(FileOutputStream(errFile)) }
        }.start()

        // stdout 行监听：捕获 `dsh web:` 就绪行
        Thread {
            try {
                BufferedReader(InputStreamReader(p.inputStream)).useLines { lines ->
                    for (line in lines) {
                        if (line.startsWith("dsh web: ")) {
                            readyUrl = line.removePrefix("dsh web: ").trim()
                            readyUrl?.let(onReady)
                        }
                    }
                }
            } catch (_: Exception) {
                // 进程被杀或流关闭，静默
            }
            val code = p.waitFor()
            process = null
            readyUrl = null
            onExit(code)
        }.start()
    }

    /** 停止引擎（优雅→强杀，无残留） */
    fun stop(): Result<Unit> = runCatching {
        val p = process ?: return@runCatching
        // 先 SIGTERM 让 dsh 走 process-shutdown 清理
        p.destroy()
        if (!p.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)) {
            p.destroyForcibly()
            p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS)
        }
        process = null
        readyUrl = null
    }

    /**
     * JS stub 替换 node-addon-require-builtin：官方未发布 android-arm64 预编译包，
     * 发布包也不带 native sources（fail closed）。该 unrestricted 变体的语义是
     * requireBuiltin(id) → Node 内置 require、isAllowedInternalId() → true（官方
     * README 确认），JS 实现完全等价，仅失去插件 require 沙箱。幂等：已存在则跳过。
     */
    private fun ensureRequireBuiltinStub(dshHome: File) {
        val stubFile = File(dshHome, "dsh/node_modules/node-addon-require-builtin/lib/index.js")
        if (stubFile.exists() && stubFile.readText().contains("js-stub")) return
        val stub = """
            "use strict";
            // DSH-Mini Android stub: no android-arm64 prebuild published upstream.
            // Unrestricted variant semantics per upstream README.
            function requireBuiltin(moduleId) { return require(moduleId); }
            function isAllowedInternalId(moduleId) { return true; }
            function getBindingInfo() {
              return Object.freeze({
                mode: 'js-stub',
                product: 'require-builtin',
                backend: 'napi',
                abi: 'napi-v9',
                bindingPath: __filename,
                bindingSource: 'js-stub'
              });
            }
            exports.requireBuiltin = requireBuiltin;
            exports.isAllowedInternalId = isAllowedInternalId;
            exports.getBindingInfo = getBindingInfo;
            exports.default = { requireBuiltin, isAllowedInternalId, getBindingInfo };
        """.trimIndent()
        stubFile.parentFile?.mkdirs()
        stubFile.writeText(stub)
    }
}
