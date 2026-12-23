package app.dsh.mini.engine

import android.content.Context
import java.io.BufferedInputStream
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.zip.GZIPInputStream

object RuntimeInstaller {

    const val DSH_KERNEL_VERSION = "@deepseek-ai/dsh@0.3.0-rc.4"
    const val NPM_REGISTRY = "https://registry.npmmirror.com"
    private const val BUNDLE_URL =
        "https://github.com/zhizhicat/DSH-Mini/releases/download/runtime-v0.0.1/runtime-bundle-aarch64.tar.gz"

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
