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

    /** 引擎 web 端口（启动参数与就绪地址校验共用同一个值） */
    const val DEFAULT_PORT = 3080

    private var process: Process? = null
    private var readyUrl: String? = null

    /** 就绪地址没通过校验时的原因（null = 未发生）；供退出报错链路引用 */
    @Volatile
    private var readyRejection: String? = null

    fun readyRejection(): String? = readyRejection

    /** 引擎是否在运行 */
    fun isRunning(): Boolean =
        process?.isAlive == true

    /** 就绪后的带 token URL（未就绪为 null） */
    fun readyUrl(): String? =
        if (isRunning()) readyUrl else null

    /**
     * 就绪地址校验（v112）：只接受 http、主机 127.0.0.1、端口等于启动时指定的端口、带非空 token 的地址。
     * @return null 表示通过；否则返回不通过的原因（不含令牌本身）
     */
    fun readyUrlProblem(raw: String, port: Int): String? {
        val u = runCatching { java.net.URI(raw.trim()) }.getOrNull() ?: return "地址无法解析"
        if (!u.scheme.equals("http", ignoreCase = true)) return "协议不是 http（${u.scheme}）"
        if (!u.host.equals("127.0.0.1", ignoreCase = true)) return "主机不是 127.0.0.1（${u.host}）"
        if (u.port != port) return "端口不是 $port（${u.port}）"
        if (u.rawUserInfo != null) return "地址里带了用户信息"
        val token = u.rawQuery.orEmpty().split('&')
            .firstOrNull { it == "token" || it.startsWith("token=") }
            ?.removePrefix("token=")
        if (token.isNullOrEmpty()) return "缺少 token"
        return null
    }

    /**
     * 启动引擎。
     * @param l 目录结构（files/{runtime,dsh-home,workspace,tmp}，见 RuntimeInstaller.Layout）
     * @param port web 端口（默认 [DEFAULT_PORT]）
     * @param onReady 就绪回调（子线程，携带 tokenized URL）
     * @param onExit 进程退出回调（子线程，携带 exit code）
     */
    fun start(
        l: RuntimeInstaller.Layout,
        port: Int = DEFAULT_PORT,
        extraEnv: Map<String, String> = emptyMap(),
        nodeArgs: List<String> = emptyList(),
        onReady: (String) -> Unit,
        onExit: (Int) -> Unit,
    ): Result<Unit> = runCatching {
        check(!isRunning()) { "engine already running" }

        val dshHome = l.dshHome
        val nodeBin = l.nodeBin
        val bashBin = l.bashBin
        check(l.kernelBin.isFile) { "dsh kernel not installed: ${l.kernelBin}" }
        ensureRequireBuiltinBinding(l)

        readyUrl = null
        readyRejection = null
        val argv = buildList {
            add(nodeBin.absolutePath)
            addAll(nodeArgs)
            // SIGSEGV 等致命错误时生成诊断报告（含 native 堆栈帧），落 tmp 供尸检
            add("--report-on-fatalerror")
            add("--report-directory=${l.tmpDir.absolutePath}")
            add(l.kernelBin.absolutePath)
            add("--profile")
            add("web")
            add("--no-open")
            add("--port")
            add(port.toString())
        }
        // su 闸门（同官方安卓版做法）：PATH 首位放一个只报错的 su 遮罩。
        // 作用范围仅限按名字调用 su 的情况（PATH 查找先命中这里）；按绝对路径调用 /system/bin/su
        // 不经过 PATH，这里拦不住。真正的边界是安卓应用沙箱——未 root 的机器上系统本就没有可用的 su。
        val gateDir = l.binDir.apply { mkdirs() }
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
            environment()["LD_LIBRARY_PATH"] = RuntimeInstaller.ldLibraryPath(l)
            environment()["HOME"] = dshHome.absolutePath
            environment()["TMPDIR"] = l.tmpDir.absolutePath
            // bionic 线程默认栈小于 glibc（安卓上深 native 调用有爆栈嫌疑，SIGSEGV
            // 无遗言的经典机理）：libuv 线程池栈调大到 16MB（登录写凭据走 fs 线程池）
            environment()["UV_THREADPOOL_STACK_SIZE"] = "16777216"
            // 内核用 cwd 创建默认工作区：不设则落在 "/" 上报"无法创建默认工作区"
            val ws = l.workspaceDir
            ws.mkdirs()
            directory(ws)
        }
        process = pb.start()

        // 诊断头：node 自检 + 完整 argv，启动失败时一眼分辨"node 坏了"还是"参数/兼容层坏了"
        l.tmpDir.mkdirs()
        val logFile = File(l.tmpDir, "engine.log")
        val errFile = File(l.tmpDir, "engine.err.log")
        logFile.delete()
        errFile.delete()
        val header = StringBuilder().apply {
            appendLine("---- DSH-Mini 诊断头 ----")
            appendLine("argv: " + argv.joinToString(" "))
            runCatching {
                val v = ProcessBuilder(nodeBin.absolutePath, "--version").apply {
                    environment()["LD_LIBRARY_PATH"] = File(l.nodeDir, "lib").absolutePath
                }.start().inputStream.bufferedReader().readText().trim()
                appendLine("node --version: $v")
            }.onFailure {
                appendLine("node --version: 失败 ${it.message}")
            }
            // bash 自检：确认释放的是 Termux 版且依赖库可加载（库找不到时这里会直接报错）。
            // 带超时：bash 若异常挂起不能拖住引擎启动
            runCatching {
                val proc = ProcessBuilder(bashBin.absolutePath, "--version").apply {
                    environment()["LD_LIBRARY_PATH"] = RuntimeInstaller.ldLibraryPath(l)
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
                    environment()["LD_LIBRARY_PATH"] = File(l.nodeDir, "lib").absolutePath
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
                val root = l.dshDir
                appendLine("---- native 模块清单 ----")
                root.walkTopDown()
                    .filter { it.isFile && (it.name.endsWith(".node") || it.name.endsWith(".so")) }
                    .take(200)
                    .forEach { appendLine("  ${it.relativeTo(root)} (${it.length()}B)") }
                appendLine("------------------------")
            }
            appendLine("------------------------")
        }
        logFile.appendText(header.toString())

        val p = process!!
        Thread {
            val out = java.io.BufferedWriter(java.io.FileWriter(logFile, true))
            val err = java.io.BufferedWriter(java.io.FileWriter(errFile))
            try {
                val outFuture = java.util.concurrent.CompletableFuture.runAsync {
                    BufferedReader(java.io.InputStreamReader(p.inputStream)).useLines { lines ->
                        for (line in lines) {
                            synchronized(out) {
                                // v111：落盘前打码敏感查询参数（就绪行含 ?token=…），内存态 readyUrl 保持原值
                                out.write(Redactor.line(line))
                                out.newLine()
                                out.flush()
                            }
                            if (line.startsWith("dsh web: ")) {
                                // v112：只认第一次就绪信号；地址须通过校验，不通过则记原因并停掉引擎
                                if (readyUrl == null && readyRejection == null) {
                                    val raw = line.removePrefix("dsh web: ").trim()
                                    val problem = readyUrlProblem(raw, port)
                                    if (problem == null) {
                                        readyUrl = raw
                                        onReady(raw)
                                    } else {
                                        readyRejection = problem
                                        synchronized(out) {
                                            out.write("[DSH-Mini] 就绪地址未通过校验，已停止引擎：$problem")
                                            out.newLine()
                                            out.flush()
                                        }
                                        runCatching { p.destroy() }
                                    }
                                }
                            }
                        }
                    }
                }
                BufferedReader(java.io.InputStreamReader(p.errorStream)).useLines { lines ->
                    for (line in lines) {
                        synchronized(err) {
                            err.write(Redactor.line(line))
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
     * APK 内 assets/runtime/require_builtin.node（NDK r30，静态 libc++），释放后位于 native/napi-v9-android-arm64/，
     * 启动前放置到 npm 包约定的本地 build 路径。没有这个模块时引擎无法启动
     * （v53 实证：JS 替代实现加载不了内核需要的内部模块），下面的兜底只用于让报错指向缺模块。
     * 模块文件随 APK 发布（assets/runtime），由 RuntimeInstaller.extractNativeBinding 释放到 native/ 目录。
     */
    private fun ensureRequireBuiltinBinding(l: RuntimeInstaller.Layout) {
        val pkgDir = File(l.dshDir, "node_modules/node-addon-require-builtin")
        if (!pkgDir.isDirectory) return
        // v51 stderr 实证：shim 伪装 platform=linux 后，native-custom-loader 只按
        // linux 命名搜索（node-v137-linux-arm64-musl / napi-v9-linux-arm64-musl），
        // 不会尝试 android 命名路径。NDK 编译版内容与目录命名无关（bionic 实现），
        // 故同文件落位 android + linux 双命名，伪装前后两套查找都能命中。
        val nativeSrc = File(l.nativeDir, "napi-v9-android-arm64/require_builtin.node")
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
        // 兜底：native/ 目录里没有模块时写入 JS 替代入口。它不能让引擎启动（见上），
        // 只是把失败原因写明为「缺模块」，好过静默
        if (indexJs.exists() && !indexJs.readText().contains("js-stub")) {
            indexJs.writeText(JS_STUB_INDEX)
        }
    }

    /** JS 替代版 node-addon-require-builtin 入口（仅作兜底；v53 实证它无法让引擎启动，正常路径用的是 native 版） */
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
