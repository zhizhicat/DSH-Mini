package app.dsh.mini.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.KeyFactory
import java.security.Signature
import java.security.spec.X509EncodedKeySpec
import java.util.Base64

/**
 * 远程配置（config.json，按版本放在 GitHub Release 里）：默认下载配置 + 可选的 Node / DSH 版本清单。
 *
 * 读取方式（2026-12-26 定，详见 PROJECT-RULES.md 第 5、6 节）：
 * 1. 本地先用缓存与 APK 内置两份里 configVersion 更高的那份；
 * 2. 后台从「上次读到的合法配置地址」开始读，没有记录就从内置起点读；先直连 GitHub，失败再走加速镜像；
 * 3. 每份配置先验签（config.sig，公钥内置），再看版本不低于本地，再看指针 configRelease：
 *    指向别的 Release 就接着读那边的 config.json（最多跳 8 次），指向自己所在的 Release 就停；
 * 4. 任何一步失败都继续用本地那份，不影响使用。
 */
object RuntimeConfig {

    data class NodeEntry(val version: String, val bundleTag: String, val bundleUrls: List<String>)
    data class DshEntry(val version: String, val published: String, val node: String)
    /** lock：内核依赖锁文件地址模板（带 {version}），旧配置没有该字段时为空 → 安装时现场解析 */
    data class Sources(val npmRegistry: List<String>, val lock: List<String> = emptyList())
    data class Config(
        val configVersion: Int,
        val schema: Int,
        val minAppVersion: Int,
        /** 指针：最新配置所在的 Release 标签；最新那份配置的指针指向它自己 */
        val configRelease: String,
        val sources: Sources,
        val defaultNode: String,
        val defaultDsh: String,
        val node: List<NodeEntry>,
        val dsh: List<DshEntry>,
    ) {
        fun nodeEntry(version: String): NodeEntry? = node.firstOrNull { it.version == version }
        fun dshEntry(version: String): DshEntry? = dsh.firstOrNull { it.version == version }
        /** 运行时包地址列表（按 Node 包所在的 Release 标签查找；解析配置时已按模板填好） */
        fun bundleUrls(tag: String): List<String> = node.firstOrNull { it.bundleTag == tag }?.bundleUrls ?: emptyList()

        /** 内核依赖锁文件地址：模板带 {version}，按所选 DSH 版本替换 */
        fun lockUrls(version: String): List<String> =
            sources.lock.map { it.replace("{version}", version) }
    }

    private const val SCHEMA = 2
    private const val CACHE_NAME = "runtime-config.json"
    private const val CACHE_URL_NAME = "runtime-config.url"
    private const val ASSET_NAME = "runtime-default-config.json"
    private const val PUBKEY_ASSET = "config-pubkey.pem"

    /** 这份配置所在的 Release（发新版若带了新配置，改成新的标签；APK 内置的默认配置也来自这个 Release） */
    const val CONFIG_RELEASE = "0.0.1-v109"

    private const val RELEASE_URL = "https://github.com/zhizhicat/DSH-Mini/releases/download"
    /** 加速镜像：直连失败时依次尝试（前缀 + 原地址） */
    private val MIRRORS = listOf("https://gh-proxy.com/", "https://ghproxy.net/")

    private fun configUrls(tag: String): List<String> =
        listOf("$RELEASE_URL/$tag/config.json") + MIRRORS.map { it + RELEASE_URL + "/" + tag + "/config.json" }

    private fun sigUrls(tag: String): List<String> =
        listOf("$RELEASE_URL/$tag/config.sig") + MIRRORS.map { it + RELEASE_URL + "/" + tag + "/config.sig" }

    /** 指针最多跟着跳几次，防止配置写错绕圈 */
    private const val MAX_HOPS = 8

    /** APK 内置的默认配置（离线兜底） */
    fun builtin(context: Context, appVersionCode: Int): Config =
        parse(context.assets.open(ASSET_NAME).use { it.readBytes() }, appVersionCode)

    /** 手机上缓存的上一次配置；没有或不合法返回 null */
    fun cached(l: RuntimeInstaller.Layout, appVersionCode: Int): Config? {
        val f = File(l.filesDir, CACHE_NAME)
        if (!f.isFile) return null
        return runCatching { parse(f.readBytes(), appVersionCode) }.getOrNull()
    }

    /** 把拉到的配置原文落盘（保留全部字段，下次启动直接解析），并记住它来自哪个 Release */
    fun saveCache(l: RuntimeInstaller.Layout, text: String, release: String) {
        runCatching {
            File(l.filesDir, CACHE_NAME).writeText(text)
            File(l.filesDir, CACHE_URL_NAME).writeText(release)
        }
    }

    /** 上次读到的合法配置所在的 Release；没有记录返回 null（从内置起点开始） */
    fun cachedRelease(l: RuntimeInstaller.Layout): String? =
        runCatching { File(l.filesDir, CACHE_URL_NAME).readText().trim() }.getOrNull()?.takeIf { it.isNotEmpty() }

    /**
     * 本地可用的最新清单（不联网）：缓存与 APK 内置取版本更高的那份。
     * APK 升级常伴随清单新增字段，旧缓存会遮蔽内置的新清单，
     * 只认缓存会让升级后的首次安装拿不到新字段（v104 真机实证）。
     */
    fun local(context: Context, l: RuntimeInstaller.Layout, appVersionCode: Int): Config? {
        val c = cached(l, appVersionCode)
        val b = runCatching { builtin(context, appVersionCode) }.getOrNull()
        if (c == null) return b
        if (b != null && b.configVersion > c.configVersion) return b
        return c
    }

    sealed class FetchResult {
        /** 读到了可用的配置（text 是原文，用于落盘缓存；release 是它所在的 Release） */
        data class Updated(val config: Config, val url: String, val text: String, val release: String) : FetchResult()
        /** 远端版本不高于本地，沿用本地 */
        data class UpToDate(val config: Config) : FetchResult()
        data class Failed(val reason: String) : FetchResult()
    }

    /**
     * 跟着指针把配置读一遍。全程在后台线程调用，等得久只影响页面底部的状态文字。
     */
    suspend fun refresh(context: Context, l: RuntimeInstaller.Layout, local: Config?, appVersionCode: Int): FetchResult =
        withContext(Dispatchers.IO) {
        val localV = local?.configVersion ?: -1
        var tag = cachedRelease(l) ?: CONFIG_RELEASE
        var hops = 0
        while (hops++ < MAX_HOPS) {
            val r = fetchRelease(context, tag, appVersionCode)
            if (r == null) return@withContext FetchResult.Failed("config unavailable at $tag")
            val c = r.config
            if (c.configVersion < localV) return@withContext FetchResult.UpToDate(checkNotNull(local))
            if (c.configRelease == tag) {
                return@withContext if (c.configVersion > localV) FetchResult.Updated(c, r.url, r.text, r.release)
                else FetchResult.UpToDate(c)
            }
            // 指针指向别的 Release：过去接着读
            tag = c.configRelease
        }
        FetchResult.Failed("config pointer did not settle")
    }

    private data class Fetched(val config: Config, val text: String, val release: String, val url: String)

    /**
     * 读某个 Release 里的 config.json + config.sig：直连优先，失败再走镜像。
     * 下载失败、缺签名、验签不过、解析被拒都换下一个来源；全部失败返回 null。
     */
    private fun fetchRelease(context: Context, tag: String, appVersionCode: Int): Fetched? {
        val urls = configUrls(tag)
        val sigs = sigUrls(tag)
        for (i in urls.indices) {
            val r = runCatching {
                val bytes = download(urls[i])
                val sig = download(sigs[i])
                check(verify(context, bytes, sig)) { "bad signature" }
                val cfg = parse(bytes, appVersionCode)
                Fetched(cfg, String(bytes, Charsets.UTF_8), tag, urls[i])
            }.getOrNull()
            if (r != null) return r
        }
        return null
    }

    /** 用内置公钥核对 config.sig（base64 的 SHA256withECDSA 签名，对 config.json 原始字节计算） */
    fun verify(context: Context, bytes: ByteArray, sigB64: ByteArray): Boolean = runCatching {
        val pem = context.assets.open(PUBKEY_ASSET).use { String(it.readBytes(), Charsets.UTF_8) }
        val b64 = pem.lineSequence().filterNot { it.startsWith("-----") }.joinToString("")
        val pub = KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(Base64.getDecoder().decode(b64)))
        val sig = Signature.getInstance("SHA256withECDSA")
        sig.initVerify(pub)
        sig.update(bytes)
        sig.verify(Base64.getDecoder().decode(String(sigB64, Charsets.UTF_8).trim()))
    }.getOrDefault(false)

    fun parse(bytes: ByteArray, appVersionCode: Int): Config {
        val o = JSONObject(String(bytes, Charsets.UTF_8))
        check(o.getInt("schema") == SCHEMA) { "unsupported config schema ${o.getInt("schema")}" }
        val minApp = o.getInt("minAppVersion")
        check(minApp <= appVersionCode) { "config needs app >= $minApp" }
        val release = o.getString("configRelease")
        check(release.matches(Regex("[0-9A-Za-z._-]+"))) { "bad configRelease" }
        val src = o.getJSONObject("sources")
        // 可选数组：字段缺失返回空表
        fun strings(key: String) = src.optJSONArray(key)?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
        val bundleTpl = strings("bundle")
        val n = o.getJSONArray("node").let { a ->
            List(a.length()) { i ->
                val e = a.getJSONObject(i)
                val version = e.getString("version")
                val tag = e.getString("bundleTag")
                NodeEntry(version, tag, bundleTpl.map { it.replace("{tag}", tag).replace("{node}", version) })
            }
        }
        val d = o.getJSONArray("dsh").let { a ->
            List(a.length()) { i ->
                val e = a.getJSONObject(i)
                DshEntry(e.getString("version"), e.optString("published"), e.optString("node"))
            }
        }
        check(n.isNotEmpty() && d.isNotEmpty()) { "config has no versions" }
        val def = o.getJSONObject("default")
        return Config(o.optInt("configVersion", 0), SCHEMA, minApp, release,
            Sources(strings("npmRegistry"), strings("lock")), def.getString("node"), def.getString("dsh"), n, d)
    }

    private fun readText(url: String, timeoutMs: Int = 8_000): String =
        String(download(url, timeoutMs), Charsets.UTF_8)

    /**
     * 连通性探测（DSH-APP 同款）：只请求 1 个字节，返回毫秒数；不通返回 null。
     * npm 源对 Range 可能不理会，但拿到响应码即断开，不会把整个文件读完。
     */
    fun probe(url: String, timeoutMs: Int = 8_000): Long? {
        val started = System.currentTimeMillis()
        return runCatching {
            val conn = URL(url).openConnection() as HttpURLConnection
            try {
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("Range", "bytes=0-0")
                if (conn.responseCode in 200..299) System.currentTimeMillis() - started else null
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }

    /**
     * 安装时的源顺序：用户指定了某个源就它排第一，其余按最近一次测速从快到慢跟上（不通的排最后）；
     * 没指定则纯按测速结果排。顺序即失败回退顺序。
     */
    fun ordered(urls: List<String>, latency: Map<String, Long?>, chosenHost: String?): List<String> {
        val byHost = urls.associateBy { hostOf(it) }
        val picked = chosenHost?.let { byHost[it] }
        val rest = urls.filter { it != picked }
            .sortedBy { latency[it] ?: Long.MAX_VALUE }
        return listOfNotNull(picked) + rest
    }

    fun hostOf(url: String): String =
        runCatching { URL(url).host }.getOrDefault(url)

    /** 源在界面上的名字 */
    fun labelOf(url: String): String = when (hostOf(url)) {
        "github.com", "raw.githubusercontent.com" -> "GitHub 直连"
        "gh-proxy.com" -> "gh-proxy 镜像"
        "ghproxy.net" -> "ghproxy 镜像"
        "cdn.jsdelivr.net" -> "jsDelivr"
        "registry.npmmirror.com" -> "npmmirror"
        "mirrors.huaweicloud.com" -> "华为云"
        "mirrors.cloud.tencent.com" -> "腾讯云"
        "registry.npmjs.org" -> "npm 官方"
        else -> hostOf(url)
    }

    private fun download(url: String, timeoutMs: Int = 8_000): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            check(conn.responseCode in 200..299) { "HTTP ${conn.responseCode}" }
            val out = java.io.ByteArrayOutputStream()
            conn.inputStream.use { it.copyTo(out, 65536) }
            check(out.size() <= 1_000_000) { "config too large" }
            return out.toByteArray()
        } finally {
            conn.disconnect()
        }
    }
}
