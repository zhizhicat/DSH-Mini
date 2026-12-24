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
        val argv = buildList {
            add(nodeBin.absolutePath)
            addAll(nodeArgs)
            // SIGSEGV 等致命错误时生成诊断报告（含 native 堆栈帧），落 tmp 供尸检
            add("--report-on-fatalerror")
            add("--report-directory=${File(dshHome, "tmp").absolutePath}")
            add(kernelBin.absolutePath)
            add("--profile")
            add("web")
            add("--no-open")
            add("--port")
            add(port.toString())
        }
        // su 闸门（同官方安卓版做法）：PATH 首位放一个只报错的 su 遮罩，
        // AI 子进程调用 su 一律失败，覆盖系统的 /system/bin/su（已 root 的机器也不放行）
        val gateDir = File(dshHome, "bin").apply { mkdirs() }
        val suShim = File(gateDir, "su")
        suShim.writeText(
            "#!/system/bin/sh\n" +
                "# DSH-Mini su gate: privilege escalation is disabled\n" +
                "echo 'su: Permission denied (DSH-Mini: su is disabled)' >&2\n" +
                "exit 1\n",
        )
        suShim.setExecutable(true, false)

        val pb = ProcessBuilder(argv).apply {
            // stdout、stderr 分流落盘：合并流在"启动即死"时会互相吞行，
            // 独立文件才能看清 node 到底说了什么（诊断定案用）
            environment().putAll(extraEnv)
            environment()["DSH_HOME"] = dshHome.absolutePath
            // 安卓内核没有 bwrap / Landlock，受限模式会让命令工具拒绝执行任何命令；
            // 安全边界是安卓应用沙箱 + su 闸门（与官方安卓版一致）。
            // 内核据此同时决定：隔离方式 = 完全访问，审批策略 = 从不询问
            environment()["DSH_PERMISSION_MODE"] = "danger-full-access"
            environment()["PATH"] = "${gateDir.absolutePath}:${bashBin.parentFile.absolutePath}:/system/bin:/system/xbin"
            // Termux 版 node 内置的默认 shell 路径指向 Termux 目录（本应用不可达），
            // child_process 的 shell:true 等场景会读 SHELL，指到我们的 bash
            environment()["SHELL"] = bashBin.absolutePath
            // node 动态链接 NDK 的 libc++_shared.so，随 bundle 分发在 node/lib/；
            // 其后是 Termux 版 bash 的运行库目录（bash 作为引擎子进程继承本变量）
            environment()["LD_LIBRARY_PATH"] = RuntimeInstaller.ldLibraryPath(RuntimeInstaller.layout(dshHome))
            environment()["HOME"] = dshHome.absolutePath
            environment()["TMPDIR"] = File(dshHome, "tmp").absolutePath
            // bionic 线程默认栈小于 glibc（安卓上深 native 调用有爆栈嫌疑，SIGSEGV
            // 无遗言的经典机理）：libuv 线程池栈调大到 16MB（登录写凭据走 fs 线程池）
            environment()["UV_THREADPOOL_STACK_SIZE"] = "16777216"
            // 内核用 cwd 创建默认工作区：不设则落在 "/" 上报"无法创建默认工作区"
            val ws = File(dshHome, "workspace")
            ws.mkdirs()
            directory(ws)
        }
        process = pb.start()

        // 诊断头：node 自检 + 完整 argv，启动失败时一眼分辨"node 坏了"还是"参数/兼容层坏了"
        val logFile = File(dshHome, "tmp/engine.log")
        val errFile = File(dshHome, "tmp/engine.err.log")
        File(dshHome, "tmp").mkdirs()
        logFile.delete()
        errFile.delete()
        val header = StringBuilder().apply {
            appendLine("---- DSH-Mini 诊断头 ----")
            appendLine("argv: " + argv.joinToString(" "))
            runCatching {
                val v = ProcessBuilder(nodeBin.absolutePath, "--version").apply {
                    environment()["LD_LIBRARY_PATH"] = File(dshHome, "node/lib").absolutePath
                }.start().inputStream.bufferedReader().readText().trim()
                appendLine("node --version: $v")
            }.onFailure {
                appendLine("node --version: 失败 ${it.message}")
            }
            // bash 自检：确认释放的是 Termux 版且依赖库可加载（库找不到时这里会直接报错）。
            // 带超时：bash 若异常挂起不能拖住引擎启动
            runCatching {
                val proc = ProcessBuilder(bashBin.absolutePath, "--version").apply {
                    environment()["LD_LIBRARY_PATH"] = RuntimeInstaller.ldLibraryPath(RuntimeInstaller.layout(dshHome))
                }.start()
                val exited = proc.waitFor(5, java.util.concurrent.TimeUnit.SECONDS)
                if (!exited) {
                    proc.destroyForcibly()
                    appendLine("bash --version: 超时未退出（5s），bash 异常")
                } else {
                    val bv = proc.inputStream.bufferedReader().readText().trim().lineSequence().firstOrNull().orEmpty()
                    appendLine("bash --version: $bv (exit ${proc.exitValue()})")
                }
            }.onFailure {
                appendLine("bash --version: 失败 ${it.message}")
            }
            // Intl.Segmenter 探针（独立子进程、不加载 shim）：自编 node 在此 SIGSEGV（139），
            // Termux node 预期 exit 0。结果决定 shim 里的纯 JS 替代能否撤除
            runCatching {
                val probe = ProcessBuilder(
                    nodeBin.absolutePath, "-e",
                    "new Intl.Segmenter(undefined,{granularity:'grapheme'}).segment('abc');console.log('segment ok')",
                ).apply {
                    environment()["LD_LIBRARY_PATH"] = File(dshHome, "node/lib").absolutePath
                }.start()
                val exited = probe.waitFor(20, java.util.concurrent.TimeUnit.SECONDS)
                if (!exited) {
                    probe.destroyForcibly()
                    appendLine("Intl.Segmenter 探针: 超时（20s）")
                } else {
                    appendLine("Intl.Segmenter 探针: exit ${probe.exitValue()}")
                }
            }.onFailure {
                appendLine("Intl.Segmenter 探针: 失败 ${it.message}")
            }
            // native 模块清单：登录式 SIGSEGV 嫌疑=懒加载的错平台 prebuild（bionic
            // node 加载 glibc/musl .so 静默段错误），启动时扫一遍全部 .node/.so
            runCatching {
                val root = File(dshHome, "dsh")
                appendLine("---- native 模块清单 ----")
                root.walkTopDown()
                    .filter { it.isFile && (it.name.endsWith(".node") || it.name.endsWith(".so")) }
                    .take(200)
                    .forEach { appendLine("  ${it.relativeTo(root)} (${it.length()}B)") }
                appendLine("------------------------")
            }
            appendLine("------------------------")
        }
        File(dshHome, "tmp/engine.log").appendText(header.toString())

        val p = process!!
        Thread {
            val out = java.io.BufferedWriter(java.io.FileWriter(logFile, true))
            val err = java.io.BufferedWriter(java.io.FileWriter(errFile))
            try {
                val outFuture = java.util.concurrent.CompletableFuture.runAsync {
                    BufferedReader(java.io.InputStreamReader(p.inputStream)).useLines { lines ->
                        for (line in lines) {
                            synchronized(out) {
                                out.write(line)
                                out.newLine()
                                out.flush()
                            }
                            if (line.startsWith("dsh web: ")) {
                                readyUrl = line.removePrefix("dsh web: ").trim()
                                readyUrl?.let(onReady)
                            }
                        }
                    }
                }
                BufferedReader(java.io.InputStreamReader(p.errorStream)).useLines { lines ->
                    for (line in lines) {
                        synchronized(err) {
                            err.write(line)
                            err.newLine()
                            err.flush()
                        }
                    }
                }
                outFuture.get()
            } catch (_: Exception) {
                // 进程被杀或流关闭，静默
            } finally {
                runCatching { out.close() }
                runCatching { err.close() }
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
        // v51 stderr 实证：shim 伪装 platform=linux 后，native-custom-loader 只按
        // linux 命名搜索（node-v137-linux-arm64-musl / napi-v9-linux-arm64-musl），
        // 不会尝试 android 命名路径。NDK 编译版内容与目录命名无关（bionic 实现），
        // 故同文件落位 android + linux 双命名，伪装前后两套查找都能命中。
        val nativeSrc = File(dshHome, "native/napi-v9-android-arm64/require_builtin.node")
        val destDirs = listOf(
            "build/napi/napi-v9-android-arm64",
            "build/napi/napi-v9-linux-arm64-musl",
            "build/nodeabi/node-v137-linux-arm64-musl",
        )
        if (nativeSrc.isFile) {
            for (rel in destDirs) {
                val d = File(pkgDir, rel)
                d.mkdirs()
                nativeSrc.copyTo(File(d, "require_builtin.node"), overwrite = true)
            }
        }
        // v53 实验结论：JS stub 连启动都过不了——内核经 requireBuiltin 加载
        // internal/modules/esm_loader 等内部模块，普通 require 对 internal/* 必然
        // MODULE_NOT_FOUND（v54 stderr 实证）。故 native binding 是必需品，恢复
        // v52 双命名落位 + 原版入口；登录 SIGSEGV 另寻真凶（--report-on-fatalerror
        // 已常驻，崩溃时诊断报告落 tmp 含 native 帧接档）。
        val anyBinding = destDirs.any { File(pkgDir, "$it/require_builtin.node").isFile }
        val indexJs = File(pkgDir, "lib/index.js")
        if (anyBinding) {
            // native binding 就位：若 lib/index.js 曾被 stub 覆盖则恢复原版入口
            if (indexJs.exists() && indexJs.readText().contains("js-stub")) {
                indexJs.writeText(NARB_ORIGINAL_INDEX)
            }
            return
        }
        // 兜底：bundle 未释放 native 版时退回 stub（启动会因 internal/* 不可加载
        // 而失败，但报错明确指向缺 binding，好过静默）
        if (indexJs.exists() && !indexJs.readText().contains("js-stub")) {
            indexJs.writeText(JS_STUB_INDEX)
        }
    }

    /** JS stub 版 node-addon-require-builtin 入口（v53 起强制使用，native 嫌疑待排除） */
    private val JS_STUB_INDEX = """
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
