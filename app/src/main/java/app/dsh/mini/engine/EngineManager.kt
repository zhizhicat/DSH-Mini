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
        extraEnv: Map<String, String> = emptyMap(),
        nodeArgs: List<String> = emptyList(),
        onReady: (String) -> Unit,
        onExit: (Int) -> Unit,
    ): Result<Unit> = runCatching {
        check(!isRunning()) { "engine already running" }

        val kernelBin = File(dshHome, "dsh/node_modules/@deepseek-ai/dsh/lib/bin.js")
        check(kernelBin.isFile) { "dsh kernel not installed: $kernelBin" }
        ensureRequireBuiltinBinding(dshHome)

        readyUrl = null
        val pb = ProcessBuilder(
            nodeBin.absolutePath,
            // 堆上限等引擎选项直接进 argv（DSH-Android 实证：安卓上 NODE_OPTIONS 不保证生效）
            *nodeArgs.toTypedArray(),
            kernelBin.absolutePath,
            "--profile", "web",
            "--no-open",
            "--port", port.toString(),
        ).apply {
            // cwd 落到 dshHome：fatal diagnostic report（--report-on-fatalerror）等
            // 产物落在已知位置，方便取证
            directory(dshHome)
            // stdout+stderr 合并：引擎正常运行日志在 stdout，只收 stderr 会近乎全空
            redirectErrorStream()
            environment().putAll(extraEnv)
            environment()["DSH_HOME"] = dshHome.absolutePath
            environment()["PATH"] = "${bashBin.parentFile.absolutePath}:/system/bin:/system/xbin"
            // node 动态链接 NDK 的 libc++_shared.so，随 bundle 分发在 node/lib/
            environment()["LD_LIBRARY_PATH"] = File(dshHome, "node/lib").absolutePath
            environment()["HOME"] = dshHome.absolutePath
            environment()["TMPDIR"] = File(dshHome, "tmp").absolutePath
            // 内核用 cwd 创建默认工作区：不设则落在 "/" 上报"无法创建默认工作区"
            val ws = File(dshHome, "workspace")
            ws.mkdirs()
            directory(ws)
        }
        process = pb.start()

        // 全量日志落盘 tmp/engine.log：逐行写文件，同时捕获 `dsh web:` 就绪行
        val p = process!!
        val logFile = File(dshHome, "tmp/engine.log")
        File(dshHome, "tmp").mkdirs()
        logFile.delete()
        Thread {
            try {
                val w = java.io.BufferedWriter(java.io.FileWriter(logFile))
                BufferedReader(java.io.InputStreamReader(p.inputStream)).useLines { lines ->
                    for (line in lines) {
                        w.write(line)
                        w.newLine()
                        w.flush()
                        if (line.startsWith("dsh web: ")) {
                            readyUrl = line.removePrefix("dsh web: ").trim()
                            readyUrl?.let(onReady)
                        }
                    }
                }
                w.close()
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
     * node-addon-require-builtin 的 Android 适配（幂等，启动引擎前调用）。
     * 官方未发布 android-arm64 预编译包且发布包不含 native sources，故自行从
     * 官方源码（deepseek-ai/dsh-node-addon-require-builtin）交叉编译：
     * bundle 内 native/napi-v9-android-arm64/require_builtin.node（NDK r30，静态 libc++），
     * 启动前放置到 npm 包约定的本地 build 路径。缺失时退回 JS stub（语义等价的
     * 无限制变体：requireBuiltin(id) → Node 内置 require，isAllowedInternalId() → true）。
     */
    private fun ensureRequireBuiltinBinding(dshHome: File) {
        val pkgDir = File(dshHome, "dsh/node_modules/node-addon-require-builtin")
        if (!pkgDir.isDirectory) return
        val buildDir = File(pkgDir, "build/napi/napi-v9-android-arm64")
        val nativeSrc = File(dshHome, "native/napi-v9-android-arm64/require_builtin.node")
        val nativeDst = File(buildDir, "require_builtin.node")
        if (nativeSrc.isFile && !nativeDst.isFile) {
            buildDir.mkdirs()
            nativeSrc.copyTo(nativeDst, overwrite = true)
        }
        if (nativeDst.isFile) {
            // native binding 就位：若 lib/index.js 曾被 stub 覆盖则恢复原版入口
            val indexJs = File(pkgDir, "lib/index.js")
            if (indexJs.exists() && indexJs.readText().contains("js-stub")) {
                indexJs.writeText(NARB_ORIGINAL_INDEX)
            }
            return
        }

        val stubFile = File(pkgDir, "lib/index.js")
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

    /** node-addon-require-builtin 0.1.10 原版 lib/index.js（stub 覆盖后恢复用） */
    private val NARB_ORIGINAL_INDEX = """
        "use strict";
        var __importDefault = (this && this.__importDefault) || function (mod) {
            return (mod && mod.__esModule) ? mod : { "default": mod };
        };
        Object.defineProperty(exports, "__esModule", { value: true });
        exports.requireBuiltin = requireBuiltin;
        exports.isAllowedInternalId = isAllowedInternalId;
        exports.getBindingInfo = getBindingInfo;
        const node_path_1 = __importDefault(require("node:path"));
        const { createEntryApi } = require('node-addon-native-custom-loader');
        const api = createEntryApi(node_path_1.default.resolve(__dirname, '..'));
        function requireBuiltin(moduleId) {
            return api.requireBuiltin(moduleId);
        }
        function isAllowedInternalId(moduleId) {
            return api.isAllowedInternalId(moduleId);
        }
        function getBindingInfo() {
            return api.getBindingInfo();
        }
        exports.default = {
            requireBuiltin,
            isAllowedInternalId,
            getBindingInfo,
        };
    """.trimIndent()
}
