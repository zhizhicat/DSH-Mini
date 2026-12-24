package app.dsh.mini.engine

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream

object RuntimeInstaller {

    const val DSH_KERNEL_VERSION = "@deepseek-ai/dsh@0.3.0-rc.4"
    const val NPM_REGISTRY = "https://registry.npmmirror.com"
    private const val BUNDLE_PATH =
        "zhizhicat/DSH-Mini/releases/download/runtime-v0.0.1/runtime-bundle-aarch64.tar.gz"

    // 下载源列表：直连优先，国内网络自动 fallback 到加速镜像
    private val BUNDLE_SOURCES = listOf(
        "https://github.com/$BUNDLE_PATH",
        "https://gh-proxy.com/https://github.com/$BUNDLE_PATH",
        "https://ghproxy.net/https://github.com/$BUNDLE_PATH",
    )

    data class Layout(val dshHome: File) {
        val binDir: File get() = File(dshHome, "bin")
        val bashBin: File get() = File(binDir, "bash")
        val nodeBin: File get() = File(dshHome, "node/bin/node")
        val npmCli: File get() = File(dshHome, "node/lib/node_modules/npm/bin/npm-cli.js")
        val kernelBin: File get() = File(dshHome, "dsh/node_modules/@deepseek-ai/dsh/lib/bin.js")
        val tmpDir: File get() = File(dshHome, "tmp")
        val manifest: File get() = File(dshHome, "manifest.json")
    }

    fun layout(dshHome: File) = Layout(dshHome)

    /**
     * 从 APK assets 释放原生 require_builtin.node（android-arm64 N-API，NDK r30 交叉编译）。
     * 与 bundle 解耦：装 App 即得，不依赖 bundle 重新下载。幂等。
     */
    fun extractNativeBinding(context: Context, l: Layout) {
        val dstDir = File(l.dshHome, "native/napi-v9-android-arm64")
        val dst = File(dstDir, "require_builtin.node")
        if (dst.isFile) return
        dstDir.mkdirs()
        context.assets.open("runtime/require_builtin.node").use { input ->
            FileOutputStream(dst).use { input.copyTo(it) }
        }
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
        val compatDir = File(l.dshHome, "compat")
        compatDir.mkdirs()
        val shim = File(compatDir, "android-compat-shim.cjs")
        context.assets.open("runtime/android-compat-shim.cjs").use { input ->
            shim.outputStream().use { input.copyTo(it) }
        }

        // 2) bionic flock addon 注入内核 node_modules
        val pkgDir = File(
            l.dshHome,
            "dsh/node_modules/@deepseek-ai/node-addon-system-linux-arm64",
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

        // 3) node-pty linux prebuild 禁用（登录 SIGSEGV 二分实验）：伪装 platform=linux
        //    后 node-gyp-build 会选中 glibc 编译的 pty.node，bionic 加载/执行行为存疑；
        //    改名让它优雅报错（MODULE_NOT_FOUND）而非疑似段错误。禁用后终端功能不可用，
        //    但登录链路可继续二分归因。
        runCatching {
            val ptyPrebuilds = File(
                l.dshHome,
                "dsh/node_modules/node-pty/prebuilds/linux-arm64",
            )
            val disabled = File(
                l.dshHome,
                "dsh/node_modules/node-pty/prebuilds/linux-arm64.disabled",
            )
            if (ptyPrebuilds.isDirectory && !disabled.isDirectory) {
                ptyPrebuilds.renameTo(disabled)
            }
        }
    }

    val androidCompatShimPath: (Layout) -> File = { File(it.dshHome, "compat/android-compat-shim.cjs") }

    fun isInstalled(l: Layout): Boolean =
        l.bashBin.isFile && l.nodeBin.isFile && l.npmCli.isFile && l.kernelBin.isFile

    fun install(context: Context, l: Layout, onProgress: (Double) -> Unit, onStage: (String) -> Unit): Result<Unit> =
        runCatching {
            l.dshHome.mkdirs()
            l.tmpDir.mkdirs()
            l.binDir.mkdirs()
            onStage("释放 bash")
            context.assets.open("runtime/bash.aarch64").use { input ->
                FileOutputStream(l.bashBin).use { input.copyTo(it) }
            }
            ProcessBuilder("chmod", "0700", l.bashBin.absolutePath).start().waitFor()
            onProgress(0.05)

            onStage("下载运行时")
            val bundleTar = File(l.tmpDir, "runtime-bundle.tar.gz")
            var lastErr: Exception? = null
            var ok = false
            for (src in BUNDLE_SOURCES) {
                try {
                    onStage("下载运行时（${hostOf(src)}）")
                    download(src, bundleTar) { frac -> onProgress(0.05 + frac * 0.40) }
                    ok = true
                    break
                } catch (e: Exception) {
                    lastErr = e
                    bundleTar.delete()
                }
            }
            if (!ok) throw (lastErr ?: IllegalStateException("all download sources failed"))

            onStage("解压运行时")
            extractTarGz(bundleTar, l.dshHome,
                { frac -> onProgress(0.45 + frac * 0.15) },
                { count -> onStage("解压运行时（$count 个文件）") })
            bundleTar.delete()
            // 可执行权限只补真正需要的二进制，避免逐文件 fork
            for (bin in listOf(l.nodeBin, File(l.dshHome, "node/bin/corepack"))) {
                if (bin.isFile) {
                    ProcessBuilder("chmod", "0755", bin.absolutePath).start().waitFor()
                }
            }

            onStage("安装 DSH 内核")
            // 清空上次安装的日志，避免 append 模式累积旧错误混淆诊断
            File(l.tmpDir, "npm-install.log").delete()
            File(l.tmpDir, "npm-install.err").delete()
            val npm = ProcessBuilder(
                l.nodeBin.absolutePath, l.npmCli.absolutePath,
                "install", "--prefix", File(l.dshHome, "dsh").absolutePath,
                "--registry", NPM_REGISTRY,
                DSH_KERNEL_VERSION,
                "--no-audit", "--no-fund", "--loglevel", "error",
                // Android 无编译器：跳过原生模块安装脚本（如 koffi 需本地编译，无 Android 预编译包）。
                // 缺失的原生功能到运行时才暴露，不阻塞内核安装
                "--ignore-scripts",
            ).apply {
                environment()["PATH"] = "${l.nodeBin.parentFile.absolutePath}:${l.binDir.absolutePath}:/system/bin:/system/xbin"
                environment()["LD_LIBRARY_PATH"] = File(l.dshHome, "node/lib").absolutePath
                environment()["HOME"] = l.dshHome.absolutePath
                environment()["TMPDIR"] = l.tmpDir.absolutePath
            }
            val npmProc = npm.start()
            npmProc.inputStream.use { it.copyTo(FileOutputStream(File(l.tmpDir, "npm-install.log"))) }
            npmProc.errorStream.use { it.copyTo(FileOutputStream(File(l.tmpDir, "npm-install.err"), true)) }
            val code = npmProc.waitFor()
            check(code == 0) {
                val errTail = runCatching {
                    File(l.tmpDir, "npm-install.err").readText().trim().takeLast(600)
                }.getOrDefault("")
                val outTail = runCatching {
                    File(l.tmpDir, "npm-install.log").readText().trim().takeLast(400)
                }.getOrDefault("")
                "npm install failed (exit $code)" +
                    (if (errTail.isNotEmpty()) "\n----\n$errTail" else "") +
                    (if (outTail.isNotEmpty()) "\n----\n$outTail" else "")
            }
            onProgress(1.0)

            writeManifest(l)
        }

    private fun hostOf(url: String): String =
        runCatching { URL(url).host }.getOrDefault(url)

    private fun download(url: String, target: File, onFraction: (Double) -> Unit) {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.instanceFollowRedirects = true
        conn.connect()
        check(conn.responseCode in 200..299) { "download failed: HTTP ${conn.responseCode}" }
        val total = conn.contentLengthLong.takeIf { it > 0 } ?: -1
        conn.inputStream.use { input ->
            FileOutputStream(target).use { out ->
                val buf = ByteArray(65536)
                var read = 0L
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    read += n
                    if (total > 0) onFraction((read.toDouble() / total).coerceIn(0.0, 1.0))
                }
            }
        }
        conn.disconnect()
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

    private fun extractTarGz(
        tarGz: File, dest: File,
        onFraction: (Double) -> Unit = {},
        onCount: (Int) -> Unit = {},
    ) {
        val total = tarGz.length().coerceAtLeast(1)
        val counted = CountingInputStream(BufferedInputStream(tarGz.inputStream(), 131072))
        GZIPInputStream(counted, 131072).use { gzip ->
            TarArchiveInputStream(gzip).use { tar ->
                var count = 0
                var lastFrac = -1.0
                while (true) {
                    val entry = tar.nextTarEntry ?: break
                    val outFile = File(dest, entry.name)
                    if (entry.isDirectory) {
                        outFile.mkdirs()
                        continue
                    }
                    outFile.parentFile?.mkdirs()
                    FileOutputStream(outFile).use { tar.copyTo(it) }
                    count++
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

    private fun writeManifest(l: Layout) {
        l.manifest.writeText(
            "{\n" +
            "  \"bash\": {\"path\": \"bin/bash\", \"linked\": \"dynamic\"},\n" +
            "  \"node\": {\"version\": \"24.24.0\", \"path\": \"node/bin/node\"},\n" +
            "  \"npm\": {\"path\": \"node/lib/node_modules/npm\"},\n" +
            "  \"dsh\": {\"version\": \"" + DSH_KERNEL_VERSION + "\", \"profile\": \"web\"}\n" +
            "}\n"
        )
    }
}
