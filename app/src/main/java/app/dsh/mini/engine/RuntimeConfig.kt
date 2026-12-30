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

    /** sha256 / size：运行时包下载后必须核对（v110 起，配置里必填） */
    data class NodeEntry(val version: String, val bundleTag: String, val bundleUrls: List<String>, val sha256: String, val size: Long)
    data class DshEntry(val version: String, val published: String, val node: String)
    /** lock：单个锁文件的地址模板（带 {version}）。v109 专用；v110 起改用打包的 locks（见下），不再读这里 */
    data class Sources(val npmRegistry: List<String>, val lock: List<String> = emptyList())
    /**
     * 全部 DSH 版本的锁文件打成的一个压缩包（v110 起）：每个版本一个文件，按所选版本取出一份。
     * 下载后先核对 sha256 与 size（都来自已签名的配置），对不上就不使用。
     */
    data class Locks(val urls: List<String>, val sha256: String, val size: Long) {
        /** 压缩包里某个版本对应的条目名 */
        fun entryName(version: String): String = "dsh-$version.package-lock.json"
    }
    data class Config(
        val configVersion: Int,
        val schema: Int,
        val minAppVersion: Int,
        /** 指针：最新配置所在的 Release 标签；最新那份配置的指针指向它自己 */
        val configRelease: String,
        val sources: Sources,
        /** 打包的锁文件；旧配置没有该字段时为 null → 安装时现场解析（慢路），不使用未核对的锁 */
        val locks: Locks?,
        val defaultNode: String,
        val defaultDsh: String,
        val node: List<NodeEntry>,
        val dsh: List<DshEntry>,
    ) {
        fun nodeEntry(version: String): NodeEntry? = node.firstOrNull { it.version == version }
        fun dshEntry(version: String): DshEntry? = dsh.firstOrNull { it.version == version }
        /** 运行时包地址列表（按 Node 包所在的 Release 标签查找；解析配置时已按模板填好） */
        /** 运行时包地址按「Release 标签 + Node 版本」一起找（v117）：同一个 Release 里可以放多个 Node 版本的包，只按标签会取错 */
        fun bundleUrls(tag: String, nodeVersion: String): List<String> =
            node.firstOrNull { it.bundleTag == tag && it.version == nodeVersion }?.bundleUrls ?: emptyList()

        /** v109 及以前用的单个锁文件地址：模板带 {version}，按所选 DSH 版本替换 */
        fun lockUrls(version: String): List<String> =
            sources.lock.map { it.replace("{version}", version) }
    }

    private const val SCHEMA = 2

    /** 版本号只允许「数字.数字.数字」加可选的预发布后缀（如 0.3.0-rc.4）；不允许 npm:、URL、空格等 */
    val VERSION_RE = Regex("[0-9]+\\.[0-9]+\\.[0-9]+(-[0-9A-Za-z]+(\\.[0-9A-Za-z]+)*)?")
    private val SHA256_RE = Regex("[0-9a-f]{64}")
    private val TAG_RE = Regex("[0-9A-Za-z._-]+")
    private const val MAX_CONFIG_BYTES = 1_000_000
    private const val CACHE_NAME = "runtime-config.json"
    private const val CACHE_URL_NAME = "runtime-config.url"
    private const val ASSET_NAME = "runtime-default-config.json"
    private const val PUBKEY_ASSET = "config-pubkey.pem"

    /** 这份配置所在的 Release（发新版若带了新配置，改成新的标签；APK 内置的默认配置也来自这个 Release） */
    const val CONFIG_RELEASE = "0.0.1-v116"

    private const val RELEASE_URL = "https://github.com/zhizhicat/DSH-Mini/releases/download"
    /** 加速镜像（前缀 + 原地址）：读配置时直连在前、镜像在后依次尝试 */
    private val MIRRORS = listOf("https://gh-proxy.com/", "https://cdn.gh-proxy.org/", "https://v4.gh-proxy.org/", "https://v6.gh-proxy.org/", "https://ghproxy.net/")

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

    /** 读到的一份配置：解析结果、原文、所在 Release、来路地址 */
    data class Fetched(val config: Config, val text: String, val release: String, val url: String)

    /**
     * 读某个 Release 里的 config.json + config.sig：直连优先，失败再走镜像。
     * 下载失败、缺签名、验签不过、解析被拒都换下一个来源；全部失败返回 null。
     */
    private fun fetchRelease(context: Context, tag: String, appVersionCode: Int): Fetched? =
        fetchConfig(context, configUrls(tag), sigUrls(tag), appVersionCode, tag)

    /** 某个 Release 的配置与签名地址（直连在前、镜像在后）；安装链路按先锋源主机从中取一个 */
    fun configUrlsFor(tag: String): List<String> = configUrls(tag)
    fun sigUrlsFor(tag: String): List<String> = sigUrls(tag)

    /**
     * 按给定顺序读配置 + 签名：每份先验签再解析，任一步不过换下一个地址；有一份通过即返回它。
     * [release] 是这份配置所在的 Release 标签（调用方已知）。
     */
    fun fetchConfig(context: Context, urls: List<String>, sigs: List<String>, appVersionCode: Int, release: String): Fetched? {
        for (i in urls.indices) {
            val r = runCatching {
                val bytes = download(urls[i])
                val sig = download(sigs[i])
                check(verify(context, bytes, sig)) { "bad signature" }
                Fetched(parse(bytes, appVersionCode), String(bytes, Charsets.UTF_8), release, urls[i])
            }.getOrNull()
            if (r != null) return r
        }
        return null
    }

    /** 同一主机下，一组地址里对应的那一个（配置、锁文件包、运行时包共用同样的几个主机） */
    fun byHost(urls: List<String>, host: String): List<String> =
        urls.filter { hostOf(it) == host }.ifEmpty { urls }

    /**
     * 竞速探测（v115）：同时向各源发一字节请求，谁先响应谁就是先锋，立即返回并取消其余探测，
     * 下载开始的时间只取决于最快的那个源。全部无响应返回 null。
     * [exclude] 里的地址不参与：刚失败的源在重新探测时剔除，否则它多半还是第一个响应。
     */
    fun race(urls: List<String>, exclude: Set<String> = emptySet(), timeoutMs: Int = 8_000): String? {
        val candidates = urls.distinct().filter { it !in exclude }
        if (candidates.isEmpty()) return null
        val pool = java.util.concurrent.Executors.newFixedThreadPool(candidates.size)
        val live = java.util.concurrent.ConcurrentHashMap<String, HttpURLConnection>()
        val cs = java.util.concurrent.ExecutorCompletionService<Pair<String, Long?>>(pool)
        try {
            for (u in candidates) cs.submit { u to probeLive(u, live, timeoutMs) }
            repeat(candidates.size) {
                val (url, ms) = cs.take().get()
                if (ms != null) {
                    pool.shutdownNow()
                    live.values.forEach { runCatching { it.disconnect() } }
                    return url
                }
            }
            return null
        } finally {
            pool.shutdownNow()
            live.values.forEach { runCatching { it.disconnect() } }
        }
    }

    private fun probeLive(url: String, live: MutableMap<String, HttpURLConnection>, timeoutMs: Int): Long? {
        val started = System.currentTimeMillis()
        return runCatching {
            val conn = URL(url).openConnection() as HttpURLConnection
            live[url] = conn
            try {
                conn.connectTimeout = timeoutMs
                conn.readTimeout = timeoutMs
                conn.instanceFollowRedirects = true
                conn.setRequestProperty("Range", "bytes=0-0")
                if (conn.responseCode in 200..299) System.currentTimeMillis() - started else null
            } finally {
                live.remove(url)
                conn.disconnect()
            }
        }.getOrNull()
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
        check(TAG_RE.matches(release)) { "bad configRelease" }
        val src = o.getJSONObject("sources")
        // 可选数组：字段缺失返回空表
        fun strings(key: String) = src.optJSONArray(key)?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
        fun sha256(where: String, s: String): String {
            check(SHA256_RE.matches(s)) { "bad sha256 for $where" }
            return s
        }
        fun size(where: String, n: Long): Long {
            check(n in 1..MAX_DOWNLOAD_BYTES) { "bad size for $where" }
            return n
        }
        val bundleTpl = strings("bundle")
        check(bundleTpl.isNotEmpty()) { "config has no bundle sources" }
        val n = o.getJSONArray("node").let { a ->
            List(a.length()) { i ->
                val e = a.getJSONObject(i)
                val version = e.getString("version")
                check(VERSION_RE.matches(version)) { "bad node version $version" }
                val tag = e.getString("bundleTag")
                check(TAG_RE.matches(tag)) { "bad bundleTag $tag" }
                NodeEntry(version, tag, bundleTpl.map { it.replace("{tag}", tag).replace("{node}", version) },
                    sha256("node $version", e.getString("sha256")), size("node $version", e.getLong("size")))
            }
        }
        val d = o.getJSONArray("dsh").let { a ->
            List(a.length()) { i ->
                val e = a.getJSONObject(i)
                val version = e.getString("version")
                check(VERSION_RE.matches(version)) { "bad dsh version $version" }
                DshEntry(version, e.optString("published"), e.optString("node"))
            }
        }
        check(n.isNotEmpty() && d.isNotEmpty()) { "config has no versions" }
        // 打包的锁文件（v110 起）。模板地址与哈希必须成对出现
        val locksTpl = strings("locks")
        val locksObj = o.optJSONObject("locks")
        val locks = if (locksObj == null && locksTpl.isEmpty()) null else {
            check(locksObj != null && locksTpl.isNotEmpty()) { "config locks incomplete" }
            val ltag = locksObj.getString("tag")
            check(TAG_RE.matches(ltag)) { "bad locks tag" }
            Locks(locksTpl.map { it.replace("{tag}", ltag) },
                sha256("locks", locksObj.getString("sha256")), size("locks", locksObj.getLong("size")))
        }
        val def = o.getJSONObject("default")
        check(VERSION_RE.matches(def.getString("node")) && VERSION_RE.matches(def.getString("dsh"))) { "bad default versions" }
        return Config(o.optInt("configVersion", 0), SCHEMA, minApp, release,
            Sources(strings("npmRegistry"), strings("lock")), locks, def.getString("node"), def.getString("dsh"), n, d)
    }

    /** 下载类文件（运行时包、锁文件包）的体积硬上限；配置里写的 size 另行逐个限制 */
    const val MAX_DOWNLOAD_BYTES = 400L * 1024 * 1024

    /** 运行时包分段下载（v116）：同时下载的段数；文件小于 段数×最小段长 时只分 1 段（单连接） */
    const val DOWNLOAD_SEGMENTS = 4
    const val DOWNLOAD_MIN_SEGMENT_BYTES = 4L * 1024 * 1024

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

    /**
     * 仓库源分组（v115）：界面上只显示组，探测与失败剔除仍按域名进行。
     * 具体有哪些域名以线上清单为准；这里只回答「某个域名属于哪一组、这一组叫什么」。
     */
    data class SourceGroup(val id: String, val label: String, val hosts: List<String>)

    val REPO_GROUPS = listOf(
        SourceGroup("github", "GitHub 直连", listOf("github.com", "raw.githubusercontent.com")),
        SourceGroup("gh-proxy", "gh-proxy 镜像", listOf("gh-proxy.com", "cdn.gh-proxy.org", "v4.gh-proxy.org", "v6.gh-proxy.org", "ghproxy.net")),
    )

    fun groupById(id: String): SourceGroup? = REPO_GROUPS.firstOrNull { it.id == id }

    /** 域名所属的组；不属于任何组时返回域名本身（npm 源等按域名各自成组） */
    fun groupIdOfHost(host: String): String = REPO_GROUPS.firstOrNull { host in it.hosts }?.id ?: host

    /** 源在界面上的名字：有组的写组名，其余按域名 */
    fun labelOf(url: String): String = when (val g = REPO_GROUPS.firstOrNull { hostOf(url) in it.hosts }) {
        null -> labelOfHost(hostOf(url))
        else -> g.label
    }

    private fun labelOfHost(host: String): String = when (host) {
        "github.com", "raw.githubusercontent.com" -> "GitHub 直连"
        "gh-proxy.com", "cdn.gh-proxy.org", "v4.gh-proxy.org", "v6.gh-proxy.org", "ghproxy.net" -> "gh-proxy 镜像"
        "cdn.jsdelivr.net" -> "jsDelivr"
        "registry.npmmirror.com" -> "npmmirror"
        "mirrors.huaweicloud.com" -> "华为云"
        "mirrors.cloud.tencent.com" -> "腾讯云"
        "registry.npmjs.org" -> "npm 官方"
        else -> host
    }

    private fun download(url: String, timeoutMs: Int = 8_000): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.instanceFollowRedirects = true
            check(conn.responseCode in 200..299) { "HTTP ${conn.responseCode}" }
            // 边读边限长：超过上限立即中止，不先把整份读进内存再判断
            val out = java.io.ByteArrayOutputStream()
            conn.inputStream.use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    check(out.size() + n <= MAX_CONFIG_BYTES) { "config too large" }
                    out.write(buf, 0, n)
                }
            }
            return out.toByteArray()
        } finally {
            conn.disconnect()
        }
    }
}
