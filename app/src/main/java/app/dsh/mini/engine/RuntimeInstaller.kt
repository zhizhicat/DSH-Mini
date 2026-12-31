package app.dsh.mini.engine

import android.content.Context
import java.io.BufferedInputStream
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.FileWriter
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.GZIPInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.json.JSONObject

object RuntimeInstaller {

    /** 内置默认内核版本：仅在远程配置与缓存都不可用时作为兜底（正常从配置读取） */
    const val DSH_KERNEL_VERSION = "@deepseek-ai/dsh@0.3.0-rc.4"
    const val NPM_REGISTRY = "https://registry.npmmirror.com"

    /** 内置默认运行时包所在的 Release（0.0.1-v109 = Termux node 24.24.0），仅在配置不可用时兜底 */
    const val BUNDLE_TAG = "0.0.1-v109"
    private const val DEFAULT_NODE = "24.24.0"

    private const val BUNDLE_PATH_TEMPLATE =
        "zhizhicat/DSH-Mini/releases/download/{tag}/runtime-bundle-node-{node}-aarch64.tar.gz"

    // 内置默认下载源（配置不可用时兜底）：直连优先，再按镜像前缀拼出镜像地址（与配置的新格式同一拼法）
    private const val BUNDLE_TEMPLATE = "https://github.com/$BUNDLE_PATH_TEMPLATE"
    private val BUNDLE_SOURCES = listOf(BUNDLE_TEMPLATE) +
        listOf("https://gh-proxy.com/", "https://ghproxy.net/").map { it + BUNDLE_TEMPLATE }

    /**
     * 一次安装所用的选择（来自「下载源与版本」页）：
     * bundleTag 决定下载哪个运行时包；dshSpec 是 npm 安装用的 "包名@版本"；dshVersion 是其中的版本号（装完核对用）；
     * bundleSources 是按优先级排好的源顺序（失败依次回退）；npmRegistry 是内核安装用的 npm 源。
     * bundleSha256 / bundleSize（v110 起）：来自已签名配置，运行时包下载后必须核对，缺了就拒绝下载。
     * locks（v110 起）：打包的锁文件，下载后核对；null = 现场解析依赖（慢路）。
     */
    data class Selection(
        val bundleTag: String,
        val nodeVersion: String,
        val dshSpec: String,
        /** 运行时包的全部源（配置、锁文件包与它共用同一组主机）；实际用哪个由竞速探测决定 */
        val bundleSources: List<String>,
        val npmRegistry: String,
        val bundleSha256: String = "",
        val bundleSize: Long = 0,
        val dshVersion: String = dshSpec.substringAfterLast('@'),
        val locks: RuntimeConfig.Locks? = null,
        /** npm 源全集，失败时重新探测换一个 */
        val npmRegistries: List<String> = listOf(npmRegistry),
        /** 用户在设置页点选的源主机（null = 自动，由竞速探测决定） */
        val pinnedBundleHosts: Set<String>? = null,
        val pinnedNpmHosts: Set<String>? = null,
        /** GitHub 镜像前缀（v121 起）：给阶段文字里的源起名字、给配置文件拼镜像地址用 */
        val githubMirrors: List<String> = emptyList(),
    )

    // 配置不可用时的内置默认选择（没有校验信息，v110 起安装会被拒绝并提示刷新版本清单）
    fun defaultSelection(): Selection = Selection(
        BUNDLE_TAG, DEFAULT_NODE, DSH_KERNEL_VERSION,
        BUNDLE_SOURCES.map { it.replace("{tag}", BUNDLE_TAG).replace("{node}", DEFAULT_NODE) }, NPM_REGISTRY,
        githubMirrors = listOf("https://gh-proxy.com/", "https://ghproxy.net/"),
    )

    /**
     * 一组源的取用顺序（v115）：先探一次，谁先响应用谁（用户点选了某个源就直接用它）；
     * 当前源失败后 fail() 把它剔除，next() 重新探测剩下的。全部用完返回 null。
     * [racer] 可替换，供自检注入假探测结果。
     */
    class SourceOrder(
        val urls: List<String>,
        /** 用户点选的一组域名（null = 自动，全部参与竞速）；组内同样比谁先响应 */
        val pinnedHosts: Set<String>? = null,
        private val racer: (List<String>) -> String?,
    ) {
        private val failed = java.util.HashSet<String>()
        private var current: String? = null
        val failedHosts: Set<String> get() = failed
        fun currentHost(): String? = current?.let { hostOf(it) }

        /** 当前源在前、其余可用源在后（只读，不改状态） */
        fun hostsInOrder(): List<String> = (listOfNotNull(current) + urls).map { hostOf(it) }.distinct().filter { it !in failed }

        fun next(): String? {
            current?.let { return it }
            val rest = urls.distinct().filter { hostOf(it) !in failed && (pinnedHosts == null || hostOf(it) in pinnedHosts) }
            if (rest.isEmpty()) return null
            // 只剩一个候选就不必再探
            if (rest.size == 1) return rest[0].also { current = it }
            val c = racer(rest) ?: return null
            current = rest.firstOrNull { it == c } ?: rest.firstOrNull { hostOf(it) == hostOf(c) }
            return current
        }

        fun fail() {
            current?.let { failed += hostOf(it) }
            current = null
        }
    }

    /** 竞速探测的实际实现（自检里换成假的） */
    @Volatile
    var racer: (List<String>) -> String? = { RuntimeConfig.race(it) }

    /** DSH 内核的 npm 包名（安装后核对） */
    private const val KERNEL_PACKAGE = "@deepseek-ai/dsh"

    /** 解压上限（v110 起）：防止压缩包炸弹塞满存储 */
    private const val MAX_TAR_ENTRIES = 50_000
    private const val MAX_TAR_FILE_BYTES = 200L * 1024 * 1024
    private const val MAX_TAR_TOTAL_BYTES = 1024L * 1024 * 1024
    /** 单份锁文件的上限 */
    private const val MAX_LOCK_BYTES = 5 * 1024 * 1024

    /**
     * 目录结构（v69 起；v68 及之前全部混在 files/dsh/ 一层下）：
     *
     *   files/
     *     runtime/          运行时：升级/重装时整体替换，绝不放用户数据
     *       bash/           bin/{bash, su 闸门} + lib/（Termux bash 运行库）
     *       node/            bin/node + lib/（node 的库与 npm）
     *       dsh/             内核安装目录（package.json + node_modules）
     *       native/         自编译的原生模块
     *       compat/         安卓兼容层
     *       manifest.json   组件版本清单
     *     dsh-home/         $DSH_HOME：账号凭据、会话、附件、配置（用户资产，升级不动）
     *     workspace/        默认工作区（引擎 cwd）
     *     tmp/              临时文件与日志
     *     cache/npm/        npm 下载缓存
     */
    data class Layout(val filesDir: File) {
        val runtimeDir: File get() = File(filesDir, "runtime")
        val bashDir: File get() = File(runtimeDir, "bash")
        /** bash 与 su 闸门同目录（PATH 首位） */
        val binDir: File get() = File(bashDir, "bin")
        val bashBin: File get() = File(binDir, "bash")
        /** Termux 版 bash 的运行库（libandroid-support/readline/iconv/ncursesw），经 LD_LIBRARY_PATH 查找 */
        val bashLibDir: File get() = File(bashDir, "lib")
        val nodeDir: File get() = File(runtimeDir, "node")
        val nodeBin: File get() = File(nodeDir, "bin/node")
        val npmCli: File get() = File(nodeDir, "lib/node_modules/npm/bin/npm-cli.js")
        val dshDir: File get() = File(runtimeDir, "dsh")
        val kernelBin: File get() = File(dshDir, "node_modules/@deepseek-ai/dsh/lib/bin.js")
        val nativeDir: File get() = File(runtimeDir, "native")
        val compatDir: File get() = File(runtimeDir, "compat")
        val manifest: File get() = File(runtimeDir, "manifest.json")
        val dshHome: File get() = File(filesDir, "dsh-home")
        val workspaceDir: File get() = File(filesDir, "workspace")
        val tmpDir: File get() = File(filesDir, "tmp")
        val npmCacheDir: File get() = File(filesDir, "cache/npm")
        /** v68 及之前的旧运行时目录（重装运行时时清理） */
        val legacyDshDir: File get() = File(filesDir, "dsh")
    }

    /**
     * bash 运行时标识：APK 内 bash 及其库变化时自动重新释放。
     * 与 collect-termux-bash.py 产出的 bash-source.json 对应，改动 BASH_RUNTIME_STAMP 即触发升级。
     */
    private const val BASH_RUNTIME_STAMP = "termux-bash-5.3.20-a09255a9f2e4"

    fun layout(filesDir: File) = Layout(filesDir)

    /**
     * 从 APK assets 释放原生 require_builtin.node（android-arm64 N-API，NDK r30 交叉编译）。
     * 与 bundle 解耦：装 App 即得，不依赖 bundle 重新下载。
     * v113 起带版本判断：已有文件与 APK 内文件指纹不同（APK 升级带来的新版）才替换，
     * 此前是「有就不动」，升级 APK 后不会更新到新版模块。先写临时文件再改名，中途失败不留半个文件。
     */
    fun extractNativeBinding(context: Context, l: Layout) {
        val dstDir = File(l.nativeDir, "napi-v9-android-arm64")
        val dst = File(dstDir, "require_builtin.node")
        val assetSha = context.assets.open("runtime/require_builtin.node").use { input -> sha256Of(input) }
        val currentSha = if (dst.isFile) runCatching { sha256Of(dst) }.getOrNull() else null
        if (currentSha == assetSha) return
        dstDir.mkdirs()
        val tmp = File(dstDir, "require_builtin.node.tmp")
        context.assets.open("runtime/require_builtin.node").use { input ->
            FileOutputStream(tmp).use { input.copyTo(it) }
        }
        check(sha256Of(tmp) == assetSha) { "require_builtin.node 释放后指纹不符" }
        dst.delete()
        check(tmp.renameTo(dst)) { "require_builtin.node 落位失败" }
    }

    private fun sha256Of(input: InputStream): String {
        val md = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            md.update(buf, 0, n)
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /**
     * Android 兼容注入（幂等，每次启动前调用）：
     * 1. android-compat-shim.cjs —— --require 预加载，把 process.platform
     *    伪装为 linux（内核 JS 平台白名单只认 linux/darwin/win32）。
     * 2. bionic 编译的 system.node（NDK r27c，源码=内核官方 flock.c）注入到
     *    内核 flock 加载器要找的位置 node-addon-system-linux-arm64/bin/musl/，
     *    会话文件锁（flock）因此在安卓上真正可用。
     */
    fun ensureAndroidCompat(context: Context, l: Layout) {
        // 1) platform 伪装 shim
        val compatDir = l.compatDir
        compatDir.mkdirs()
        val shim = File(compatDir, "android-compat-shim.cjs")
        context.assets.open("runtime/android-compat-shim.cjs").use { input ->
            shim.outputStream().use { input.copyTo(it) }
        }

        // 2) bionic flock addon 注入内核 node_modules
        val pkgDir = File(
            l.dshDir,
            "node_modules/@deepseek-ai/node-addon-system-linux-arm64",
        )
        val muslDir = File(pkgDir, "bin/musl")
        val dstNode = File(muslDir, "system.node")
        if (!dstNode.isFile) {
            muslDir.mkdirs()
            context.assets.open("runtime/system-android-arm64.node").use { input ->
                FileOutputStream(dstNode).use { input.copyTo(it) }
            }
            File(pkgDir, "package.json").writeText(
                """
                {
                  "name": "@deepseek-ai/node-addon-system-linux-arm64",
                  "version": "0.1.2",
                  "description": "DSH-Mini injected: bionic (Android) build of upstream flock.c",
                  "main": "bin/musl/system.node",
                  "os": ["linux"],
                  "cpu": ["arm64"]
                }
                """.trimIndent(),
            )
        }

        // 3) node-pty 的原生文件换成安卓版：npm 包自带的 prebuilds/linux-arm64/pty.node 是 glibc
        //    编译的（依赖 libutil.so.1 等 6 个安卓没有的系统库），加载即失败，终端不可用。
        //    v56~v117 曾把该目录改名隐藏；v118~v119 改为放开观察；v119 起用 tools/pty-android/build.sh
        //    按 node-pty 1.2.0-beta.15 源码重编的安卓版覆盖它（App 内置，见 assets/runtime/pty）。
        //    幂等：内容相同则不动；切换 DSH 版本会重新解压出 glibc 版，下次启动自动再换上。
        //    ⚠️ DSH 换用别的 node-pty 版本时需同步重编（JS 与原生接口要配套）。
        runCatching {
            val prebuilds = File(l.dshDir, "node_modules/node-pty/prebuilds/linux-arm64")
            val disabled = File(l.dshDir, "node_modules/node-pty/prebuilds/linux-arm64.disabled")
            if (!prebuilds.exists() && disabled.isDirectory) disabled.renameTo(prebuilds)
            val target = File(prebuilds, "pty.node")
            val asset = context.assets.open("runtime/pty/android-arm64/pty.node").use { it.readBytes() }
            val assetSha = sha256Of(asset.inputStream())
            if (!prebuilds.isDirectory) prebuilds.mkdirs()
            // 目标不存在或读取失败时 getOrNull 为 null，同样进入替换分支
            val targetSha = runCatching { sha256Of(target) }.getOrNull()
            if (targetSha != assetSha) {
                val tmp = File(prebuilds, ".pty.node.tmp")
                tmp.writeBytes(asset)
                if (!tmp.renameTo(target)) {
                    // 目标已存在时 rename 可能失败：先删再改名
                    target.delete()
                    check(tmp.renameTo(target)) { "replace pty.node failed" }
                }
                target.setReadable(true, false)
                target.setExecutable(true, false)
            }
        }
    }

    val androidCompatShimPath: (Layout) -> File = { File(it.compatDir, "android-compat-shim.cjs") }

    /**
     * 运行时包的断点记录（与 .part 文件同目录）：版本标签、总长度与各段已完成字节数。
     * 用户改选了别的运行时包（标签或 Node 版本不同）则 .part 作废重下；没有分段数组的旧格式记录同样作废。
     * @param tag 断点记录里的标签，调用方传「Release 标签/Node 版本」
     */
    private fun partMeta(l: Layout, tag: String): JSONObject? = runCatching {
        val o = JSONObject(File(l.tmpDir, "runtime-bundle.part.json").readText())
        if (o.getString("tag") == tag && o.has("segs")) o else null
    }.getOrNull()

    /** 已下载的字节数：分段文件的长度固定等于总长，要从断点记录里累加各段 */
    private fun downloadedBytes(meta: JSONObject?): Long {
        val segs = meta?.optJSONArray("segs") ?: return 0L
        return (0 until segs.length()).sumOf { segs.getLong(it) }
    }

    /**
     * 运行时包下载（v116 起分段同时下载，见 [SegmentedDownload]）：按段续传，换源时已下载部分保留；
     * 源不认分段则单连接从头下。下完由调用方校验长度与 SHA-256。
     * 返回是否用到了续传数据（调用方据此在解压失败时判断坏段）。
     */
    private fun downloadResumable(
        l: Layout, tag: String, url: String, part: File, meta: JSONObject?, expected: Long, onFraction: (Double) -> Unit,
        onStart: (Long, Int) -> Unit,
    ): Boolean {
        val cap = if (expected > 0) expected else RuntimeConfig.MAX_DOWNLOAD_BYTES
        return SegmentedDownload().download(
            url, part, File(l.tmpDir, "runtime-bundle.part.json"), tag, expected, cap, onFraction, onStart,
        )
    }

    /**
     * 下载运行时包 → 暂存目录解压 → 校验产物 → 原子换入 node/ 与 native/。
     * 下载支持断点续传：包落在 tmp/runtime-bundle.tar.gz.part，中途退出 App 下次从断点继续；
     * 换入失败自动回滚旧目录，现有运行时与用户数据不动。
     * 进度分两段上报：onDownloadProgress 覆盖下载（0→1），onExtractProgress 覆盖解压（0→1），
     * 由调用方映射到不相交的区间，圆环一圈走完不回绕。
     */
    private fun stagedBundleSwap(
        l: Layout,
        sel: Selection,
        repo: SourceOrder,
        onDownloadProgress: (Double) -> Unit,
        onExtractProgress: (Double) -> Unit,
        onStage: (String) -> Unit,
    ) {
        l.tmpDir.mkdirs()
        // v110 起：没有配置里的校验信息就不下载（兜底选择只在没有配置时出现）
        check(sel.bundleSha256.length == 64 && sel.bundleSize > 0) {
            "版本清单里没有运行时包的校验信息，已拒绝下载。请刷新版本清单；仍不行请更新 App"
        }
        val stageDir = File(l.tmpDir, "bundle-staging")
        val bundleTar = File(l.tmpDir, "runtime-bundle.tar.gz")
        val part = File(l.tmpDir, "runtime-bundle.tar.gz.part")
        val partJson = File(l.tmpDir, "runtime-bundle.part.json")
        // 改选了别的版本：旧 .part 作废
        // v117：断点记录按「标签 + Node 版本」认，同一个 Release 里的两个 Node 包不会互相续传
        val metaTag = sel.bundleTag + "/" + sel.nodeVersion
        if (partMeta(l, metaTag) == null) { part.delete(); partJson.delete() }
        try {
            // 最多两轮：第一轮若用了续传段而解压失败（坏段），删 .part 从头再下一轮
            var attempt = 0
            while (true) {
                attempt++
                var lastErr: Exception? = null
                var ok = false
                var resumed = false
                // v115：源由竞速探测给出（用户点选的直接用）；失败剔除后重新探测下一个，已下载部分保留续传
                while (true) {
                    val src = repo.next() ?: break
                    try {
                        val m = partMeta(l, metaTag)
                        val have = if (m != null && part.isFile) downloadedBytes(m) else 0L
                        onStage(if (have > 0) "继续下载运行时（${RuntimeConfig.labelOf(src, sel.githubMirrors)}，已有 $have 字节）" else "下载运行时（${RuntimeConfig.labelOf(src, sel.githubMirrors)}）")
                        resumed = downloadResumable(l, metaTag, src, part, m, sel.bundleSize, onDownloadProgress) { total, n ->
                            // v116-beta2：定下分段数后把阶段文字补全（同一个阶段，耗时记录会并进去）
                            bundleSegments = n
                            bundleBytes = total
                            onStage(if (n > 1) "下载运行时（${RuntimeConfig.labelOf(src, sel.githubMirrors)}，$n 段同时）" else "下载运行时（${RuntimeConfig.labelOf(src, sel.githubMirrors)}，单连接）")
                        }
                        // 下载后、解压前核对内容：长度与 SHA-256 都要与已签名配置里写的一致，否则丢弃并换下一个源
                        onStage("核对运行时包")
                        verifyDownload(part, sel.bundleSize, sel.bundleSha256, "运行时包")
                        ok = true
                        break
                    } catch (e: Exception) {
                        lastErr = e
                        repo.fail()
                        // 保留 .part 供下次续传；源不认 Range 的情况已在 downloadResumable 里清掉
                        // 但校验不通过的文件不能留：删掉，换下一个源从头下
                        if (e is VerifyException) { part.delete(); partJson.delete() }
                    }
                }
                if (!ok) throw (lastErr ?: IllegalStateException("仓库文件的全部下载源都不可用"))
                bundleTar.delete()
                check(part.renameTo(bundleTar)) { "下载包改名失败" }
                partJson.delete()
                try {
                    onStage("解压运行时")
                    stageDir.deleteRecursively()
                    stageDir.mkdirs()
                    extractTarGz(bundleTar, stageDir, onExtractProgress,
                        { count -> onStage("解压运行时（$count 个文件）") })
                    swapExtractedBundle(l, stageDir)
                    break
                } catch (e: Exception) {
                    bundleTar.delete()
                    if (resumed && attempt == 1) {
                        // 续传段可能损坏：清掉从头再下一轮
                        part.delete()
                        partJson.delete()
                        continue
                    }
                    throw e
                }
            }
        } finally {
            // 残留清理：暂存目录与已解压的包无论成败都清掉；.part 保留给下次续传
            stageDir.deleteRecursively()
            bundleTar.delete()
        }
    }

    /** 校验暂存产物：node 本体、库目录、native 缺一不可，不完整不换入；然后原子换入（失败回滚旧目录） */
    private fun swapExtractedBundle(l: Layout, stageDir: File) {
        val stageNode = File(stageDir, "node")
        val stageNative = File(stageDir, "native")
        val stageNodeBin = File(stageNode, "bin/node")
        check(stageNodeBin.isFile && File(stageNode, "lib").isDirectory) {
            "解压产物不完整：缺 node/bin/node 或 node/lib"
        }
        check(stageNative.isDirectory) { "解压产物不完整：缺 native/" }
        // 可执行权限只补真正需要的二进制，避免逐文件 fork
        for (bin in listOf(stageNodeBin, File(stageNode, "bin/corepack"))) {
            if (bin.isFile) {
                ProcessBuilder("chmod", "0755", bin.absolutePath).start().waitFor()
            }
        }

        // 原子换入：旧目录先挪开 → 新目录移入 → 删旧；移入失败回滚旧目录
        l.runtimeDir.mkdirs()
        val oldNode = File(l.tmpDir, "node.old")
        val oldNative = File(l.tmpDir, "native.old")
        oldNode.deleteRecursively()
        oldNative.deleteRecursively()
        val hadNode = l.nodeDir.isDirectory
        val hadNative = l.nativeDir.isDirectory
        if (hadNode) check(l.nodeDir.renameTo(oldNode)) { "旧 node 目录挪移失败" }
        if (hadNative && !l.nativeDir.renameTo(oldNative)) {
            if (hadNode) oldNode.renameTo(l.nodeDir)
            error("旧 native 目录挪移失败")
        }
        if (!(stageNode.renameTo(l.nodeDir) && stageNative.renameTo(l.nativeDir))) {
            l.nodeDir.deleteRecursively()
            l.nativeDir.deleteRecursively()
            if (hadNode) oldNode.renameTo(l.nodeDir)
            if (hadNative) oldNative.renameTo(l.nativeDir)
            error("新运行时换入失败，已回滚旧目录")
        }
        oldNode.deleteRecursively()
        oldNative.deleteRecursively()
    }

    /**
     * 只更新 Node 运行时包（node/ + native/），内核与用户数据不动。
     * 整目录换入，旧包残留（如高版本多出的库文件）随旧目录一并清除。
     */
    fun downloadNodeBundle(
        l: Layout,
        sel: Selection,
        onProgress: (Double) -> Unit,
        onStage: (String) -> Unit,
    ): Result<Unit> = runCatching {
        // 下载占前 85%，解压占后 15%：两段映射到不相交区间，环走一圈不回绕
        stagedBundleSwap(l, sel, SourceOrder(sel.bundleSources, sel.pinnedBundleHosts, racer),
            { f -> onProgress(f * 0.85) },
            { f -> onProgress(0.85 + f * 0.15) },
            onStage)
        // 只换包不换内核：manifest 里的内核 spec 沿用已安装的，不跟着当前选择变
        val installedSpec = Regex("\"spec\": \"([^\"]+)\"")
            .find(runCatching { l.manifest.readText() }.getOrDefault(""))?.groupValues?.get(1)
        writeManifest(l, installedSpec ?: sel.dshSpec, sel.bundleTag)
    }

    /**
     * 引擎及其子进程（bash 等）的库查找路径。node/lib 在前，其次 Termux bash 的运行库目录。
     * Termux 二进制的 RUNPATH 写死 /data/data/com.termux/files/usr/lib（本应用不可达），
     * LD_LIBRARY_PATH 优先级高于 DT_RUNPATH，故 bash 的库靠这里找到。
     */
    fun ldLibraryPath(l: Layout): String =
        File(l.nodeDir, "lib").absolutePath + ":" + l.bashLibDir.absolutePath

    /**
     * 释放 Termux 版 bash 及其运行库（幂等，安装时与每次启动前调用）。
     *
     * 来源：tools/android/collect-termux-bash.py 从 Termux 官方 apt 源收集；
     * 自编 bash（NDK r30）执行内建命令后用户态自旋，故弃用，详见 docs/登录SIGSEGV排查台账.md。
     * 与 bundle 解耦：装 App 即得。bash 及全部库整体替换，以 lib/.bash-runtime 戳文件判断是否需要重做
     * （已安装旧版自编 bash 的设备升级到含 Termux bash 的 APK 后自动替换）。
     */
    fun ensureBashRuntime(context: Context, l: Layout) {
        val stamp = File(l.bashLibDir, ".bash-runtime")
        if (l.bashBin.isFile && stamp.isFile && stamp.readText().trim() == BASH_RUNTIME_STAMP) return

        l.binDir.mkdirs()
        l.bashLibDir.mkdirs()
        context.assets.open("runtime/bash.aarch64").use { input ->
            FileOutputStream(l.bashBin).use { input.copyTo(it) }
        }
        ProcessBuilder("chmod", "0700", l.bashBin.absolutePath).start().waitFor()
        val libs = context.assets.list("runtime/bash-lib").orEmpty()
        check(libs.isNotEmpty()) { "runtime/bash-lib assets missing" }
        for (name in libs) {
            context.assets.open("runtime/bash-lib/$name").use { input ->
                FileOutputStream(File(l.bashLibDir, name)).use { input.copyTo(it) }
            }
        }
        stamp.writeText(BASH_RUNTIME_STAMP)
    }

    /** GNU 命令行工具标识：与 collect-termux-gnu.py 产出的 termux-gnu-source.json 对应，变化即重新释放。 */
    private const val GNU_RUNTIME_STAMP = "termux-gnu-1d6734f6f9d4"

    /**
     * 释放 GNU 命令行工具（coreutils / findutils / grep / gawk）及其运行库，幂等，紧跟 ensureBashRuntime 调用。
     *
     * 背景（v120）：安卓自带 Toybox 缺 12 个 GNU 选项，DSH 内的 AI 命令频繁踩空；栀栀拍板全部补齐。
     * 来源：tools/android/collect-termux-gnu.py 从 Termux 官方 apt 源收集。
     * 落位：程序进 <bash>/bin（PATH 里排在 /system/bin 之前，GNU 版优先），库进 <bash>/lib（LD_LIBRARY_PATH 已含）。
     * 命令别名（coreutils 的 100 个名字、awk→gawk）用硬链接指向同一文件，不重复占空间；硬链接失败则复制。
     * 以 bin/.gnu-runtime 戳文件判断是否需要重做。
     */
    fun ensureGnuRuntime(context: Context, l: Layout) {
        val stamp = File(l.binDir, ".gnu-runtime")
        if (stamp.isFile && stamp.readText().trim() == GNU_RUNTIME_STAMP) return

        l.binDir.mkdirs()
        l.bashLibDir.mkdirs()
        fun copy(src: String, dst: File) {
            context.assets.open(src).use { input -> FileOutputStream(dst).use { input.copyTo(it) } }
        }
        val bins = context.assets.list("runtime/gnu").orEmpty()
        check(bins.isNotEmpty()) { "runtime/gnu assets missing" }
        for (name in bins) copy("runtime/gnu/$name", File(l.binDir, name))
        val libs = context.assets.list("runtime/gnu-lib").orEmpty()
        check(libs.isNotEmpty()) { "runtime/gnu-lib assets missing" }
        for (name in libs) copy("runtime/gnu-lib/$name", File(l.bashLibDir, name))
        val names = context.assets.open("runtime/gnu-names.txt").bufferedReader().readLines()
            .filter { it.contains('\t') }.map { it.substringBefore('\t') to it.substringAfter('\t') }
        check(names.size >= 100) { "gnu-names.txt unexpectedly short: ${names.size}" }
        for ((alias, target) in names) {
            if (alias == target) continue
            val src = File(l.binDir, target)
            val dst = File(l.binDir, alias)
            check(src.isFile) { "gnu target missing: $target" }
            if (dst.exists() && java.nio.file.Files.isSameFile(src.toPath(), dst.toPath())) continue
            dst.delete()
            try {
                android.system.Os.link(src.absolutePath, dst.absolutePath)
            } catch (e: Exception) {
                copy("runtime/gnu/$target", dst)
            } catch (e: UnsatisfiedLinkError) {
                copy("runtime/gnu/$target", dst)
            }
        }
        for (f in l.binDir.listFiles().orEmpty()) {
            if (f.name.startsWith(".")) continue
            f.setExecutable(true, false)
            f.setReadable(true, false)
        }
        stamp.writeText(GNU_RUNTIME_STAMP)
    }

    /**
     * 合并安卓系统 CA（/system/etc/security/cacerts）成一份 PEM 落到 tmp/cacert.pem。
     * Termux 版 node 在安卓上没有可用的默认证书库，凡是它发起的 HTTPS（引擎、npm 安装）
     * 都要用 SSL_CERT_FILE + NODE_EXTRA_CA_CERTS 指到这份文件。
     * v69 真机实证：npm 安装未带这两个变量时报 UNABLE_TO_GET_ISSUER_CERT_LOCALLY。
     * @return 生成的文件；系统目录不可读时返回 null（调用方不设置变量）
     */
    fun writeSystemCaBundle(l: Layout): File? = runCatching {
        val dir = File("/system/etc/security/cacerts")
        if (!dir.isDirectory) return null
        val out = File(l.tmpDir, "cacert.pem")
        out.parentFile?.mkdirs()
        out.bufferedWriter().use { w ->
            dir.listFiles()?.sortedBy { it.name }?.forEach { f ->
                w.append(f.readText()); w.append("\n")
            }
        }
        out
    }.getOrNull()

    fun isInstalled(l: Layout): Boolean =
        l.bashBin.isFile && l.nodeBin.isFile && l.npmCli.isFile && l.kernelBin.isFile

    /**
     * 未完成的安装标记（tmp/pending-install.json）：全量安装开始时写入、成功时清除。
     * 装到一半退出 App，下次进首页按钮变「继续安装运行时」；卸载运行时会连 tmp/ 一起清掉。
     */
    fun hasPendingInstall(l: Layout): Boolean = File(l.tmpDir, "pending-install.json").isFile
    fun setPendingInstall(l: Layout) {
        l.tmpDir.mkdirs()
        File(l.tmpDir, "pending-install.json").writeText("pending")
    }
    fun clearPendingInstall(l: Layout) { File(l.tmpDir, "pending-install.json").delete() }

    /**
     * 版本号比较（a 大返回正数，相等 0）：主版本号按数字比；带预发布后缀的低于同号正式版；
     * 预发布按 "." 分段比（alpha < rc，编号按数字比，如 rc.10 > rc.2）。
     */
    fun compareVersions(a: String, b: String): Int {
        fun core(v: String) = v.substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
        fun pre(v: String) = if ('-' in v) v.substringAfter('-') else ""
        val ca = core(a)
        val cb = core(b)
        for (i in 0 until maxOf(ca.size, cb.size)) {
            val d = ca.getOrElse(i) { 0 } - cb.getOrElse(i) { 0 }
            if (d != 0) return d
        }
        val pa = pre(a)
        val pb = pre(b)
        if (pa.isEmpty() && pb.isEmpty()) return 0
        if (pa.isEmpty()) return 1
        if (pb.isEmpty()) return -1
        val ia = pa.split('.')
        val ib = pb.split('.')
        for (i in 0 until minOf(ia.size, ib.size)) {
            val x = ia[i].toIntOrNull()
            val y = ib[i].toIntOrNull()
            val d = if (x != null && y != null) x - y else compareValues(ia[i], ib[i])
            if (d != 0) return d
        }
        return ia.size - ib.size
    }

    /**
     * 已安装设备的运行时包升级判定：manifest 记录的包标签落后于当前选用的包标签即为需升级
     * （如 runtime-v0.0.1 自编 node → runtime-v0.0.2 Termux node）。只换包，不重装内核。
     * @param bundleTag 当前选用的 Node 版本对应的运行时包标签
     */
    fun needsBundleUpgrade(l: Layout, bundleTag: String, nodeVersion: String): Boolean {
        if (!isInstalled(l)) return false
        val manifest = runCatching { l.manifest.readText() }.getOrDefault("")
        if (!manifest.contains("\"bundle\": \"$bundleTag\"")) return true
        // v117：同一个 Release 里有多个 Node 版本的包，标签相同时再看实际装着的 Node 版本
        val installed = runCatching { localVersions(l).node }.getOrNull() ?: return false
        return installed != nodeVersion
    }

    /** 只更新 Node 运行时包（node/npm/native），内核与用户数据不动。失败时旧包完好（暂存换入）。 */
    fun upgradeBundle(l: Layout, sel: Selection, onProgress: (Double) -> Unit, onStage: (String) -> Unit): Result<Unit> =
        downloadNodeBundle(l, sel, onProgress, onStage)

    /**
     * 只更新 DSH 内核（不动 node 运行时）：npm 原地装进 dsh/，失败由 npm 自身回滚。
     * 不整目录换入的原因：用户插件等额外包也在 dsh/node_modules 里，整换会把它们一起清掉。
     */
    fun installKernelOnly(
        l: Layout,
        sel: Selection,
        onProgress: (Double) -> Unit,
        onStage: (String) -> Unit,
    ): Result<Unit> = runCatching {
        check(l.nodeBin.isFile && l.npmCli.isFile) { "Node 运行时未安装，无法安装内核" }
        l.dshDir.mkdirs()
        // 降级防护：手机上已装有更新的内核时拒绝安装旧版，必须先卸载运行时
        val selected = sel.dshSpec.substringAfterLast('@')
        val installedDsh = localVersions(l).dsh
        check(installedDsh == null || compareVersions(installedDsh, selected) <= 0) {
            "DSH $selected 比已安装的 $installedDsh 旧，降级需要先卸载运行时"
        }
        // v115：锁文件包先于内核下载（0→5%），内核安装占 5%→100%
        val repo = SourceOrder(sel.bundleSources, sel.pinnedBundleHosts, racer)
        val lockEntry = prepareLocks(l, sel, repo, onStage)
        onProgress(0.05)
        val npm = SourceOrder(sel.npmRegistries, sel.pinnedNpmHosts, racer)
        installKernelWithFallback(l, l.dshDir, sel, npm, lockEntry, onStage = onStage) { f -> onProgress(0.05 + f * 0.95) }
        onProgress(1.0)
        writeManifest(l, sel.dshSpec, sel.bundleTag)
    }

    /**
     * 补装 DSH 补丁（v124，目前只有文档预览引擎的 WebAssembly 版本）：前提是内核已装。
     * 按内核里引擎主包的版本选同系列的 WebAssembly 引擎包，直接用 npm install 装进内核目录
     * （手机上的 npm 不会跳过它：它没有系统类型限制）。npm 源失败就换一个重试。
     * 装完检查引擎包确实在，不在按失败处理。
     */
    fun installPatch(
        l: Layout, sel: Selection,
        onProgress: (Double) -> Unit, onStage: (String) -> Unit,
    ): Result<Unit> = runCatching {
        check(l.nodeBin.isFile && l.npmCli.isFile) { "Node 运行时未安装，无法安装补丁" }
        check(l.kernelBin.isFile) { "DSH 内核未安装，请先安装内核" }
        val hostPkg = File(l.dshDir, "node_modules/${RuntimePatch.HOST_PACKAGE}/package.json")
        check(hostPkg.isFile) { "DSH ${sel.dshVersion} 没有${RuntimePatch.TITLE}可补装" }
        val spec = RuntimePatch.installSpec(JSONObject(hostPkg.readText()).getString("version"))
            ?: error("引擎主包的版本号无法识别：${hostPkg.readText().take(200)}")
        val logFile = File(l.tmpDir, "npm-install.log")
        val errFile = File(l.tmpDir, "npm-install.err")
        logFile.delete()
        errFile.delete()
        val npm = SourceOrder(sel.npmRegistries, sel.pinnedNpmHosts, racer)
        onProgress(0.1)
        try {
            var lastErr: Exception? = null
            while (true) {
                val reg = npm.next() ?: throw (lastErr ?: IllegalStateException("npm 的全部下载源都不可用"))
                try {
                    npmPhase = "install"
                    npmTotal = 1
                    npmFetched = 0
                    npmAdded = 0
                    onStage("下载${RuntimePatch.TITLE}（${RuntimeConfig.labelOf(reg, sel.githubMirrors)}）")
                    val proc = ProcessBuilder(npmBaseArgs(l, reg) + listOf(
                        "install", "--prefix", l.dshDir.absolutePath, "--loglevel", "http", spec,
                    )).apply { applyNpmEnv(this, l) }.start()
                    val errT = Thread {
                        runCatching {
                            BufferedReader(proc.errorStream.reader()).use { r ->
                                BufferedWriter(FileWriter(errFile, true)).use { w ->
                                    r.forEachLine { line ->
                                        w.write(line)
                                        w.newLine()
                                        w.flush()
                                        // 引擎只有一个压缩包：下完即进入解包
                                        if (npmFetched == 0 && line.contains(".tgz") && line.contains(" 200 ")) {
                                            npmFetched = 1
                                            onStage("解包${RuntimePatch.TITLE}")
                                            onProgress(0.7)
                                        }
                                    }
                                }
                            }
                        }
                    }
                    errT.start()
                    BufferedWriter(FileWriter(logFile, true)).use { log ->
                        log.write("[补丁] $spec")
                        log.newLine()
                        proc.inputStream.bufferedReader().forEachLine { log.write(it); log.newLine() }
                    }
                    val code = proc.waitFor()
                    errT.join()
                    check(code == 0) { npmFailureMessage(l, code) }
                    onStage("核对补丁")
                    check(RuntimePatch.state(l).installedVersion != null) { "引擎没有装上（npm 正常结束，但内核目录里没有引擎包）" }
                    // 同内核安装：装成功即清 npm 缓存
                    onStage("清理 npm 缓存")
                    runCatching { l.npmCacheDir.deleteRecursively() }
                    onProgress(1.0)
                    return@runCatching
                } catch (e: Exception) {
                    lastErr = e
                    npm.fail()
                    onStage("npm 源失败（${RuntimeConfig.labelOf(reg, sel.githubMirrors)}），换源重试")
                }
            }
        } finally {
            npmPhase = "idle"
        }
    }

    /** npm 公共环境：PATH/库路径/缓存/CA（证书见 writeSystemCaBundle） */
    private fun applyNpmEnv(p: ProcessBuilder, l: Layout) {
        p.environment()["PATH"] = "${l.nodeBin.parentFile.absolutePath}:${l.binDir.absolutePath}:/system/bin:/system/xbin"
        p.environment()["LD_LIBRARY_PATH"] = ldLibraryPath(l)
        p.environment()["HOME"] = l.dshHome.absolutePath
        p.environment()["TMPDIR"] = l.tmpDir.absolutePath
        // npm 缓存不落在 dsh-home（那里只放用户数据）；内核装成功后整目录清掉（见 npmInstallKernel）
        p.environment()["npm_config_cache"] = l.npmCacheDir.absolutePath
        // HTTPS 证书验证用系统 CA（见 writeSystemCaBundle）
        writeSystemCaBundle(l)?.let { ca ->
            p.environment()["SSL_CERT_FILE"] = ca.absolutePath
            p.environment()["NODE_EXTRA_CA_CERTS"] = ca.absolutePath
        }
    }

    private fun npmBaseArgs(l: Layout, registry: String) = listOf(
        l.nodeBin.absolutePath, l.npmCli.absolutePath,
        "--registry", registry,
        "--no-audit", "--no-fund", "--loglevel", "notice",
        // Android 无编译器：跳过原生模块安装脚本（如 koffi 需本地编译，无 Android 预编译包）。
        // 缺失的原生功能到运行时才暴露，不阻塞内核安装
        "--ignore-scripts",
    )

    /**
     * 内核安装带 npm 源回退（v115）：当前 npm 源失败就剔除它、重新探测剩下的再试一次；
     * 全部源都失败才报错（报最后一次的错误）。
     */
    private fun installKernelWithFallback(
        l: Layout, prefix: File, sel: Selection, npm: SourceOrder, lockEntry: Pair<File, String>?,
        onStage: (String) -> Unit, onNpmProgress: (Double) -> Unit,
    ) {
        var lastErr: Exception? = null
        while (true) {
            val reg = npm.next() ?: throw (lastErr ?: IllegalStateException("npm 的全部下载源都不可用"))
            try {
                npmInstallKernel(l, prefix, sel, reg, lockEntry, onStage, onNpmProgress)
                check(File(prefix, "node_modules/$KERNEL_PACKAGE/lib/bin.js").isFile) { "内核安装后未找到 @deepseek-ai/dsh/lib/bin.js" }
                return
            } catch (e: Exception) {
                lastErr = e
                npm.fail()
                onStage("npm 源失败（${RuntimeConfig.labelOf(reg, sel.githubMirrors)}），换源重试")
            }
        }
    }

    private fun npmFailureMessage(l: Layout, code: Int): String {
        val errTail = runCatching {
            File(l.tmpDir, "npm-install.err").readText().trim().takeLast(600)
        }.getOrDefault("")
        val outTail = runCatching {
            File(l.tmpDir, "npm-install.log").readText().trim().takeLast(400)
        }.getOrDefault("")
        return "npm install failed (exit $code)" +
            (if (errTail.isNotEmpty()) "\n----\n$errTail" else "") +
            (if (outTail.isNotEmpty()) "\n----\n$outTail" else "")
    }

    /** 诊断页实时日志头部展示的 npm 安装实时状态 */
    var npmPhase = "idle"   // idle | dry-run | install
    /** 内核安装里「下载压缩包」一段在进度里占的份额（其余是解包），见 installProgress */
    const val NPM_DOWNLOAD_SHARE = 0.875
    /** npm 预解析输出里「要动的包」：add 新增 / change 换版本；总结行（added/changed）不匹配 */
    val NPM_CHANGE_LINE = Regex("^\\s*(add|change)\\s+\\S")
    /** 运行时包下载的实测信息（v116-beta2，供安装报告）：分段数、用时、字节数 */
    @Volatile var bundleSegments = 0
    @Volatile var bundleBytes = 0L
    var npmTotal = -1       // 预解析得到的总包数（-1 = 尚未解析完）
    var npmAdded = 0        // 正式安装已解包的 add 行计数
    var npmFetched = 0      // 正式安装已下载的压缩包计数（stderr 的 .tgz 抓取行）

    /**
     * npm 安装 DSH 内核到指定 prefix，进度为真实包计数：
     * 先 --dry-run 预解析拿总包数 N（元数据进 npm 缓存，正式安装复用，不下包），
     * 正式安装解析逐包 "add" 行上报 已装/N；没有新行的间隙进度就停在那里，不放假进度。
     * 全程输出落盘（dry-run→npm-dryrun.{log,err}，正式安装→npm-install.{log,err}），
     * dry-run 期间每 5s 落一行心跳时间戳（npm 解析期 stdout 沉默，心跳证明进程还活着）。
     * 退出码非 0 抛异常。
     */
    private fun npmInstallKernel(
        l: Layout, prefix: File, sel: Selection, registry: String, lockEntry: Pair<File, String>?,
        onStage: (String) -> Unit, onNpmProgress: (Double) -> Unit,
    ) {
        prefix.mkdirs()
        val logFile = File(l.tmpDir, "npm-install.log")
        val errFile = File(l.tmpDir, "npm-install.err")
        val dryLogFile = File(l.tmpDir, "npm-dryrun.log")
        val dryErrFile = File(l.tmpDir, "npm-dryrun.err")
        logFile.delete()
        errFile.delete()
        dryLogFile.delete()
        dryErrFile.delete()
        // v116-beta3：换版本的包 npm 记作「change 名 旧版 => 新版」而不是「add」，两种都要数；
        // 否则只换内核版本（如 rc4 → rc5）时总数为 0，进度环停住、阶段文字显示 0/0
        val addLine = NPM_CHANGE_LINE
        try {
            // 安装命令只接受「包名@合法版本号」：版本号格式在入口处再挡一次（配置解析时已校验，这里是第二层）
            check(sel.dshVersion.matches(RuntimeConfig.VERSION_RE) && sel.dshSpec == "$KERNEL_PACKAGE@${sel.dshVersion}") {
                "DSH 版本号不合法：${sel.dshSpec}"
            }
            // 0) 依赖锁文件：锁里有整棵依赖树，npm 不必再逐包拉元数据（手机上几分钟 → 秒级）。
            //    v115 起锁文件包在内核之前就已下载并核对（见 prepareLocks）；这里只按所选版本取出一份。
            //    拿不到或条目不可用，就不写锁，走现场解析的慢路（不使用任何未经核对的锁），不影响可用性
            var lockNote = "版本清单里没有可用的锁文件包，现场解析依赖"
            lockEntry?.let { (archive, source) ->
                val entryName = sel.locks?.entryName(sel.dshVersion) ?: ""
                val text = runCatching { extractLockEntry(archive, entryName) }.getOrNull()
                val lockOk = text != null && runCatching {
                    // 只认带 packages 表的合法锁文件；坏文件交给 npm 只会报错，不如不写
                    JSONObject(text).optJSONObject("packages") != null
                }.getOrDefault(false)
                if (lockOk) {
                    File(prefix, "package-lock.json").writeText(text!!)
                    lockNote = "已使用锁文件（$source，已核对 SHA-256）"
                } else {
                    File(prefix, "package-lock.json").delete()
                    lockNote = "锁文件包里没有可用的 $entryName，现场解析依赖"
                }
            }
            FileWriter(dryLogFile, true).use { it.write("[锁文件] $lockNote\n") }

            // 1) 预解析：dry-run 数 add/change 行得总包数 N；失败即依赖不可解析，快败
            npmPhase = "dry-run"
            onStage("解析内核依赖（${RuntimeConfig.labelOf(registry, sel.githubMirrors)}）")
            val dryProc = ProcessBuilder(npmBaseArgs(l, registry) + listOf(
                "install", "--prefix", prefix.absolutePath, "--dry-run", sel.dshSpec,
            )).apply { applyNpmEnv(this, l) }.start()
            Thread { runCatching { dryProc.errorStream.copyTo(FileOutputStream(dryErrFile, true)) } }.start()
            val dryT0 = System.currentTimeMillis()
            val hb = Thread {
                while (dryProc.isAlive) {
                    runCatching {
                        FileWriter(dryLogFile, true).use {
                            it.write("[心跳] dry-run 已运行 ${(System.currentTimeMillis() - dryT0) / 1000}s\n")
                        }
                    }
                    try { Thread.sleep(5000) } catch (_: InterruptedException) { return@Thread }
                }
            }
            hb.start()
            var total = 0
            BufferedWriter(FileWriter(dryLogFile, true)).use { log ->
                dryProc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach {
                        log.write(it)
                        log.newLine()
                        if (addLine.containsMatchIn(it)) total++
                    }
                }
            }
            val dryCode = dryProc.waitFor()
            hb.interrupt()
            hb.join(2000)
            npmTotal = total
            FileWriter(dryLogFile, true).use { it.write("[dry-run 退出码 $dryCode] 总包数 $total\n") }
            // 所选版本已装好（npm 回「up to date」）：没有可数的进度，直接走完，阶段文字不显示 0/0
            if (total <= 0) onStage("内核依赖已是所选版本，无需下载")
            check(dryCode == 0) {
                "依赖解析失败 (exit $dryCode)\n----\n" +
                    runCatching { dryErrFile.readText().trim().takeLast(600) }.getOrDefault("")
            }

            // 2) 正式安装：两个真实计数——下载阶段数 stderr 的 .tgz 抓取行（每个压缩包下完记一行），
            //    解包阶段数 stdout 的 add 行；环的安装段前半=下载/总数，后半=解包/总数。
            //    npm 先下完所有压缩包再统一解包，所以只看 add 行会在下载期完全不动（v105 真机实证）。
            //    stderr 逐行排空防管道塞死；没有新行的间隙进度就停在那里
            npmPhase = "install"
            npmAdded = 0
            npmFetched = 0
            val tgzLine = Regex("http fetch GET 200 \\S+\\.tgz")
            val fetched = AtomicInteger(0)
            val added = AtomicInteger(0)
            fun installProgress() {
                if (total <= 0) return
                val f = fetched.get().coerceAtMost(total).toDouble()
                val a = added.get().coerceAtMost(total).toDouble()
                // v116-beta2：下载段占内核安装的 0→87.5%（进度环 60%→95%），解包段占 95%→100%。
                // 解包计数目前数不出来（add 行为 0），环会停在 95% 等装完跳到 100%。
                onNpmProgress((f * NPM_DOWNLOAD_SHARE + a * (1 - NPM_DOWNLOAD_SHARE)) / total)
            }
            if (total > 0) onStage("下载内核依赖包（0/$total）")
            val npmProc = ProcessBuilder(npmBaseArgs(l, registry) + listOf(
                "install", "--prefix", prefix.absolutePath, "--loglevel", "http", sel.dshSpec,
            )).apply { applyNpmEnv(this, l) }.start()
            val errT = Thread {
                runCatching {
                    BufferedReader(npmProc.errorStream.reader()).use { r ->
                        BufferedWriter(FileWriter(errFile, true)).use { w ->
                            r.forEachLine { line ->
                                w.write(line)
                                w.newLine()
                                w.flush()
                                if (tgzLine.containsMatchIn(line)) {
                                    val n = fetched.incrementAndGet()
                                    npmFetched = n
                                    onStage("下载内核依赖包（$n/$total）")
                                    installProgress()
                                }
                            }
                        }
                    }
                }
            }
            errT.start()
            BufferedWriter(FileWriter(logFile, true)).use { log ->
                log.write("[预解析总包数 $total]")
                log.newLine()
                npmProc.inputStream.bufferedReader().useLines { lines ->
                    lines.forEach { line ->
                        log.write(line)
                        log.newLine()
                        if (total > 0 && addLine.containsMatchIn(line)) {
                            val n = added.incrementAndGet()
                            npmAdded = n
                            onStage("解包内核依赖（$n/$total）")
                            installProgress()
                        }
                    }
                }
            }
            val code = npmProc.waitFor()
            errT.join()
            FileWriter(logFile, true).use { it.write("[install 退出码 $code] 下载 ${fetched.get()} add 行 ${added.get()}\n") }
            check(code == 0) { npmFailureMessage(l, code) }

            // 装完核对（v110 起）：实际装进去的包名和版本必须与所选一致，对不上按安装失败处理
            onStage("核对内核版本")
            verifyInstalledKernel(prefix, sel.dshVersion)

            // 装成功即清 npm 缓存（约 200+MB 压缩包）：他定的「下载成功后自动删缓存」。
            // 锁文件另行下发，下次安装解析仍走锁、不经缓存；失败时缓存保留供续传
            onStage("清理 npm 缓存")
            runCatching { l.npmCacheDir.deleteRecursively() }
        } finally {
            npmPhase = "idle"
        }
    }

    /**
     * 全量安装（v115 链路）：释放 bash → 探测源（仓库与 npm 各取先锋，其余探测即停）→ 用仓库先锋源
     * 读取版本清单（只验签确认链路可用，中途更新的配置不采用）→ 下载锁文件包（本地已有且核对通过则跳过）
     * → 下载运行时包并解压 → 用 npm 先锋源安装内核。任一源失败：剔除它、重新探测剩下的接着下，已下载部分续传。
     * 进度：bash 0→5%，清单+锁文件 5→10%，运行时包下载 10→50%、解压 50→60%，内核 60→100%。
     */
    fun install(
        context: Context, l: Layout, sel: Selection,
        onProgress: (Double) -> Unit, onStage: (String) -> Unit,
    ): Result<Unit> =
        runCatching {
            l.dshHome.mkdirs()
            l.workspaceDir.mkdirs()
            l.tmpDir.mkdirs()
            setPendingInstall(l)
            onStage("释放 bash")
            ensureBashRuntime(context, l)
            ensureGnuRuntime(context, l)
            onProgress(0.05)

            onStage("探测下载源")
            val repo = SourceOrder(sel.bundleSources, sel.pinnedBundleHosts, racer)
            val npm = SourceOrder(sel.npmRegistries, sel.pinnedNpmHosts, racer)
            // 两组源同时探，各自先响应的即先锋
            val npmPick = java.util.concurrent.Executors.newSingleThreadExecutor()
                .submit<String?> { npm.next() }
            val repoFirst = repo.next()
            check(repoFirst != null && npmPick.get() != null) { "没有可用的下载源，请检查网络后重试" }

            // 版本清单：本次安装用手机上已有的那份。这里顺手读一遍线上最新的，读到更新的只缓存给下次启动用。
            // 这一步不决定安装成败、也不剔除下载源：清单和运行时包放在不同的 Release，
            // 清单所在的 Release 还没发布时所有源都会读不到，但运行时包照样能下载
            val cfgTag = RuntimeConfig.cachedRelease(l) ?: RuntimeConfig.CONFIG_RELEASE
            val vc = runCatching { context.packageManager.getPackageInfo(context.packageName, 0).versionCode }.getOrDefault(0)
            runCatching {
                for (host in repo.hostsInOrder()) {
                    val got = RuntimeConfig.fetchConfig(context,
                        RuntimeConfig.byHost(RuntimeConfig.configUrlsFor(cfgTag, sel.githubMirrors), host),
                        RuntimeConfig.byHost(RuntimeConfig.sigUrlsFor(cfgTag, sel.githubMirrors), host), vc, cfgTag)
                    if (got != null) {
                        val localV = runCatching { RuntimeConfig.local(context, l, vc)?.configVersion }.getOrNull() ?: -1
                        if (got.config.configVersion > localV) RuntimeConfig.saveCache(l, got.text, cfgTag)
                        return@runCatching
                    }
                }
            }

            val lockEntry = prepareLocks(l, sel, repo, onStage)
            onProgress(0.10)

            stagedBundleSwap(l, sel, repo,
                { frac -> onProgress(0.10 + frac * 0.40) },
                { frac -> onProgress(0.50 + frac * 0.10) },
                onStage)
            onProgress(0.60)

            // 降级防护：手机上已装有更新的内核时拒绝安装旧版，必须先卸载运行时
            val selected = sel.dshSpec.substringAfterLast('@')
            val installedDsh = localVersions(l).dsh
            check(installedDsh == null || compareVersions(installedDsh, selected) <= 0) {
                "DSH $selected 比已安装的 $installedDsh 旧，降级需要先卸载运行时"
            }

            installKernelWithFallback(l, l.dshDir, sel, npm, lockEntry, onStage = onStage) { f -> onProgress(0.60 + f * 0.40) }
            onProgress(1.0)

            writeManifest(l, sel.dshSpec, sel.bundleTag)
        }.onSuccess { clearPendingInstall(l) }

    /**
     * 锁文件包（v115 起在运行时包之前下载）：本地缓存核对通过直接用；否则用仓库先锋源下载并核对，
     * 失败剔除该源重新探测。拿不到返回 null（调用方走现场解析的慢路，不算安装失败）。
     */
    private fun prepareLocks(
        l: Layout, sel: Selection, repo: SourceOrder, onStage: (String) -> Unit,
    ): Pair<File, String>? {
        val locks = sel.locks ?: return null
        val cacheDir = File(l.filesDir, "cache/locks")
        val cachedFile = File(cacheDir, "dsh-locks-${locks.sha256.take(12)}.tar.gz")
        if (cachedFile.isFile) {
            val ok = runCatching { verifyDownload(cachedFile, locks.size, locks.sha256, "锁文件包") }
            if (ok.isSuccess) {
                onStage("锁文件包已是最新（本地缓存）")
                return cachedFile to "本地缓存"
            }
            cachedFile.delete()
        }
        val dl = File(l.tmpDir, "dsh-locks.download")
        while (true) {
            val src = repo.next() ?: run { dl.delete(); return null }
            val host = hostOf(src)
            val name = RuntimeConfig.labelOf(src, sel.githubMirrors)
            val ok = runCatching {
                dl.delete()
                onStage("下载锁文件包（$name）")
                download(RuntimeConfig.byHost(locks.urls, host).first(), dl, locks.size) {}
                verifyDownload(dl, locks.size, locks.sha256, "锁文件包")
                true
            }.getOrNull() == true
            if (ok) {
                cacheDir.mkdirs()
                cacheDir.listFiles()?.forEach { it.delete() }
                check(dl.renameTo(cachedFile)) { "锁文件包缓存写入失败" }
                return cachedFile to name
            }
            repo.fail()
        }
    }

    private fun hostOf(url: String): String =
        runCatching { URL(url).host }.getOrDefault(url)

    /** 下载内容与清单不符（长度或 SHA-256）。与网络错误区分开：这类错误之后已下载的文件必须删掉 */
    private class VerifyException(message: String) : IllegalStateException(message)

    /**
     * 下载文件落盘后的核对（v110 起）：长度与 SHA-256 都必须与已签名配置里写的一致。
     * [expectedSize] 为 0 时只核对哈希。不符抛 VerifyException，由调用方删文件。
     */
    private fun verifyDownload(f: File, expectedSize: Long, expectedSha256: String, what: String) {
        if (expectedSize > 0 && f.length() != expectedSize) {
            throw VerifyException("$what 长度不符：${f.length()} 字节，清单写的是 $expectedSize")
        }
        val actual = sha256Of(f)
        if (!actual.equals(expectedSha256, ignoreCase = true)) {
            throw VerifyException("$what 校验不通过：文件内容与版本清单不一致（SHA-256 ${actual.take(12)}…）")
        }
    }

    private fun sha256Of(f: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        f.inputStream().use { input ->
            val buf = ByteArray(1 shl 16)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    /** 从锁文件包里取出指定版本的那一份（只读这一个条目，不落盘其他内容）；没有或超限返回 null */
    private fun extractLockEntry(archive: File, entryName: String): String? {
        GZIPInputStream(BufferedInputStream(archive.inputStream(), 1 shl 16)).use { gzip ->
            TarArchiveInputStream(gzip).use { tar ->
                var seen = 0
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    check(++seen <= MAX_TAR_ENTRIES) { "锁文件包条目数超过上限" }
                    if (entry.name != entryName) continue
                    check(entry.isFile) { "锁文件包里的条目不是普通文件" }
                    check(entry.size in 1..MAX_LOCK_BYTES) { "锁文件大小超出上限" }
                    val bytes = ByteArray(entry.size.toInt())
                    var off = 0
                    while (off < bytes.size) {
                        val n = tar.read(bytes, off, bytes.size - off)
                        if (n < 0) break
                        off += n
                    }
                    check(off == bytes.size) { "锁文件读取不完整" }
                    return String(bytes, Charsets.UTF_8)
                }
            }
        }
        return null
    }

    /** 安装后核对（v110 起）：装进去的包名和版本必须与所选一致，否则按安装失败处理 */
    private fun verifyInstalledKernel(prefix: File, version: String) {
        val pkg = File(prefix, "node_modules/$KERNEL_PACKAGE/package.json")
        val o = JSONObject(pkg.readText())
        check(o.getString("name") == KERNEL_PACKAGE) { "安装到的包名不对：${o.optString("name")}" }
        check(o.getString("version") == version) { "安装到的内核版本不对：${o.optString("version")}，应为 $version" }
    }

    /** 普通下载（不续传）。[expectedSize] > 0 时服务器声明的长度必须一致；读取过程中超过上限即中止 */
    private fun download(url: String, target: File, expectedSize: Long, onFraction: (Double) -> Unit) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.instanceFollowRedirects = true
        try {
            conn.connect()
            check(conn.responseCode in 200..299) { "download failed: HTTP ${conn.responseCode}" }
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: -1
            check(expectedSize <= 0 || total == expectedSize) { "download size mismatch: $total，清单写的是 $expectedSize" }
            val cap = if (expectedSize > 0) expectedSize else RuntimeConfig.MAX_DOWNLOAD_BYTES
            check(total <= cap) { "download too large: $total" }
            conn.inputStream.use { input ->
                FileOutputStream(target).use { out ->
                    val buf = ByteArray(65536)
                    var read = 0L
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        read += n
                        check(read <= cap) { "download too large: > $cap" }
                        out.write(buf, 0, n)
                        if (total > 0) onFraction((read.toDouble() / total).coerceIn(0.0, 1.0))
                    }
                    check(total <= 0 || read == total) { "download incomplete: $read/$total" }
                }
            }
        } finally {
            conn.disconnect()
        }
    }

    /**
     * 计数包装流：统计底层已消费的字节数，供解压进度按压缩字节占比估算。
     * GZIPInputStream 只通过 read() 消费底层流，无需覆写 skip/available。
     */
    private class CountingInputStream(input: InputStream) : InputStream() {
        var count = 0L
            private set
        private val inner = input
        override fun read(): Int {
            val r = inner.read()
            if (r >= 0) count++
            return r
        }
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            val r = inner.read(b, off, len)
            if (r > 0) count += r
            return r
        }
        override fun close() = inner.close()
    }

    /**
     * 压缩包条目名是否可以安全落盘（v110 起）：相对路径、不以 / 开头、不含反斜杠和空字节、
     * 每一段都不是空串或 . 或 ..。通过时返回去掉末尾斜杠的路径，否则返回 null。
     */
    private fun safeEntryPath(name: String): String? {
        if (name.isEmpty() || name.length > 4096 || '\\' in name || '\u0000' in name || name.startsWith("/")) return null
        val clean = name.removeSuffix("/")
        if (clean.isEmpty()) return null
        if (clean.split('/').any { it.isEmpty() || it == "." || it == ".." }) return null
        return clean
    }

    /**
     * 解压 tar.gz 到 dest（v110 起加固）：写盘之前逐条检查路径与类型，并限制条目数、单文件大小和解压总量。
     * 任何一条不合规则整包作废（调用方清掉暂存目录，现有运行时不动）。
     */
    private fun extractTarGz(
        tarGz: File, dest: File,
        onFraction: (Double) -> Unit = {},
        onCount: (Int) -> Unit = {},
    ) {
        val total = tarGz.length().coerceAtLeast(1)
        val counted = CountingInputStream(BufferedInputStream(tarGz.inputStream(), 131072))
        val base = dest.canonicalFile
        var count = 0
        var writtenTotal = 0L
        var lastFrac = -1.0
        GZIPInputStream(counted, 131072).use { gzip ->
            TarArchiveInputStream(gzip).use { tar ->
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    check(++count <= MAX_TAR_ENTRIES) { "压缩包文件数超过上限（$MAX_TAR_ENTRIES）" }
                    val rel = safeEntryPath(entry.name)
                        ?: throw SecurityException("压缩包里有不安全的路径：${entry.name.take(80)}")
                    // 只接受普通文件和目录；符号链接、硬链接、设备文件等一律拒绝
                    check(entry.isFile || entry.isDirectory) { throw SecurityException("压缩包里有不支持的条目类型：$rel") }
                    val outFile = File(base, rel)
                    // 规范化之后再确认落在解压目录内（与上面的分段检查互为双保险）
                    check(outFile.canonicalPath.startsWith(base.path + File.separator)) {
                        throw SecurityException("压缩包条目越界：$rel")
                    }
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                        continue
                    }
                    outFile.parentFile?.mkdirs()
                    var written = 0L
                    FileOutputStream(outFile).use { out ->
                        val buf = ByteArray(65536)
                        while (true) {
                            val n = tar.read(buf)
                            if (n < 0) break
                            if (n == 0) continue
                            written += n
                            writtenTotal += n
                            check(written <= MAX_TAR_FILE_BYTES && writtenTotal <= MAX_TAR_TOTAL_BYTES) {
                                throw SecurityException("解压体积超过上限")
                            }
                            out.write(buf, 0, n)
                        }
                    }
                    // 每消费约 0.5% 的压缩字节上报一次，避免过频重组
                    val frac = counted.count.toDouble() / total
                    if (frac - lastFrac > 0.005) {
                        lastFrac = frac
                        onFraction(frac.coerceIn(0.0, 1.0))
                    }
                    if (count % 100 == 0) onCount(count)
                }
                onFraction(1.0)
                onCount(count)
            }
        }
    }

    /**
     * 运行时各组件的实际版本（从手机上的二进制/文件现读，不依赖安装时写死的常量）。
     * [patch]（v124）：文档预览引擎补丁的状态，没装内核时为 null。
     */
    data class LocalVersions(val node: String?, val bash: String?, val dsh: String?, val patch: RuntimePatch.State? = null)

    /**
     * 现读本地实际版本，供设置页展示与 manifest 记录。任何一项读不到返回 null（调用方决定占位文案）。
     * node/bash 用二进制自报（版本号以实际文件为准，换任意版本都读得对）；
     * dsh 读已安装包的 package.json（与安装时指定的 spec 解耦，装了什么显示什么）。
     */
    fun localVersions(l: Layout): LocalVersions {
        val node = runBinary(l, l.nodeBin.absolutePath, "-p", "process.versions.node", timeoutSec = 15)?.trim()
        val bash = runBinary(l, l.bashBin.absolutePath, "--version")
            ?.lineSequence()?.firstOrNull()
            ?.let { Regex("(\\d+\\.\\d+\\.\\d+)").find(it)?.groupValues?.get(1) }
        val pkg = File(l.dshDir, "node_modules/@deepseek-ai/dsh/package.json")
        val dsh = runCatching {
            Regex("\"version\"\\s*:\\s*\"([^\"]+)\"").find(pkg.readText())?.groupValues?.get(1)
        }.getOrNull()
        return LocalVersions(node, bash, dsh, if (dsh != null) RuntimePatch.state(l) else null)
    }

    /** 存储占用明细的一项（v125）：名称与字节数 */
    data class StorageItem(val label: String, val bytes: Long)

    /**
     * 存储占用明细（v125，诊断页用）：按用途分几块量手机上各目录的实际字节数。
     * 硬链接只算一次（命令行工具的 100 多个命令名指向同一个文件，不能重复算）。
     * [filesTotal] 是应用数据目录的总大小，各项之和与它的差值就是没归类的零碎文件。
     */
    data class StorageUsage(val items: List<StorageItem>, val filesTotal: Long) {
        companion object {
            fun mb(bytes: Long): String = String.format(java.util.Locale.US, "%.1f MB", bytes / 1048576.0)
        }
    }

    /** 目录实际占用：普通文件按字节数累加，同一份文件（硬链接）只算一次；目录不存在算 0 */
    private fun dirSize(dir: File): Long {
        if (!dir.exists()) return 0
        var total = 0L
        val seen = HashSet<String>()
        java.nio.file.Files.walk(dir.toPath()).use { paths ->
            for (p in paths) {
                val attrs = runCatching { java.nio.file.Files.readAttributes(p, java.nio.file.attribute.BasicFileAttributes::class.java) }.getOrNull() ?: continue
                if (!attrs.isRegularFile) continue
                // fileKey 在 Linux/Android 上带设备号和 inode 号，同一份文件的硬链接 key 相同
                val key = attrs.fileKey()?.toString()
                if (key != null && !seen.add(key)) continue
                total += attrs.size()
            }
        }
        return total
    }

    fun storageUsage(l: Layout): StorageUsage {
        val cache = File(l.filesDir, "cache")
        val items = listOf(
            StorageItem("DSH 内核", dirSize(l.dshDir)),
            StorageItem("Node 运行时", dirSize(l.nodeDir)),
            StorageItem("Bash、命令行工具与兼容层", dirSize(l.bashDir) + dirSize(l.nativeDir) + dirSize(l.compatDir)),
            StorageItem("会话数据（登录、聊天记录、附件）", dirSize(l.dshHome)),
            StorageItem("工作区", dirSize(l.workspaceDir)),
            StorageItem("临时文件", dirSize(l.tmpDir)),
            StorageItem("下载缓存（npm、锁文件包）", dirSize(cache)),
        )
        return StorageUsage(items, dirSize(l.filesDir))
    }

    private fun runBinary(l: Layout, vararg argv: String, timeoutSec: Long = 10): String? = runCatching {
        val proc = ProcessBuilder(*argv).apply {
            environment()["LD_LIBRARY_PATH"] = ldLibraryPath(l)
        }.start()
        if (!proc.waitFor(timeoutSec, java.util.concurrent.TimeUnit.SECONDS)) {
            proc.destroyForcibly()
            return null
        }
        if (proc.exitValue() != 0) null else proc.inputStream.bufferedReader().readText()
    }.getOrNull()

    private fun writeManifest(l: Layout, dshSpec: String, bundleTag: String) {
        val v = localVersions(l)
        l.manifest.writeText(
            "{\n" +
            "  \"bash\": {\"path\": \"runtime/bash/bin/bash\", \"linked\": \"dynamic\", \"source\": \"termux\", \"version\": \"" + (v.bash ?: "unknown") + "\", \"libs\": \"runtime/bash/lib\"},\n" +
            "  \"node\": {\"path\": \"runtime/node/bin/node\", \"source\": \"termux\", \"version\": \"" + (v.node ?: "unknown") + "\"},\n" +
            "  \"bundle\": \"" + bundleTag + "\",\n" +
            "  \"npm\": {\"path\": \"runtime/node/lib/node_modules/npm\"},\n" +
            "  \"dsh\": {\"profile\": \"web\", \"spec\": \"" + dshSpec + "\", \"version\": \"" + (v.dsh ?: "unknown") + "\"}\n" +
            "}\n"
        )
    }
}
