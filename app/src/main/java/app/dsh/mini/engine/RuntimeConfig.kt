package app.dsh.mini.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * 远程配置（config.json，挂在 GitHub 仓库）：默认下载配置 + 可选的 Node / DSH 版本清单。
 *
 * 更新方式：启动先读仓库里的版本小文件 config.version，与手机上缓存的版本比较，不同才下载配置；
 * 全部失败用手机上缓存的上一次配置，连缓存也没有就用 APK 内置的默认配置。
 * 配置来源写在这里（配置文件没法描述自己从哪里拉）。
 */
object RuntimeConfig {

    data class NodeEntry(val version: String, val bundleTag: String)
    data class DshEntry(val version: String, val published: String, val node: String)
    /** lock：内核依赖锁文件地址模板（带 {version}），旧配置没有该字段时为空 → 安装时现场解析 */
    data class Sources(val bundle: List<String>, val npmRegistry: List<String>, val lock: List<String> = emptyList())
    data class Config(
        val configVersion: Int,
        val schema: Int,
        val minAppVersion: Int,
        val sources: Sources,
        val defaultNode: String,
        val defaultDsh: String,
        val node: List<NodeEntry>,
        val dsh: List<DshEntry>,
    ) {
        fun nodeEntry(version: String): NodeEntry? = node.firstOrNull { it.version == version }
        fun dshEntry(version: String): DshEntry? = dsh.firstOrNull { it.version == version }
        /** 运行时包地址：配置里的模板带 {tag}，按所选 Node 的包标签替换 */
        fun bundleUrls(tag: String): List<String> =
            sources.bundle.map { it.replace("{tag}", tag) }

        /** 内核依赖锁文件地址：模板带 {version}，按所选 DSH 版本替换 */
        fun lockUrls(version: String): List<String> =
            sources.lock.map { it.replace("{version}", version) }
    }

    private const val SCHEMA = 1
    private const val CACHE_NAME = "runtime-config.json"
    private const val ASSET_NAME = "runtime-default-config.json"

    /**
     * 配置文件的三个来源（2026-12-25 沙箱实测均可用）。不用 jsDelivr：它长期缓存旧内容，
     * 三路竞速时旧配置会因速度快而胜出，把新配置顶掉（v95 真机实证）。
     * 版本小文件 config.version 与 config.json 同目录，按文件名替换得到地址。
     */
    val CONFIG_SOURCES = listOf(
        "https://raw.githubusercontent.com/zhizhicat/DSH-Mini/main/config.json",
        "https://ghproxy.net/https://raw.githubusercontent.com/zhizhicat/DSH-Mini/main/config.json",
        "https://gh-proxy.com/https://raw.githubusercontent.com/zhizhicat/DSH-Mini/main/config.json",
    )

    /** APK 内置的默认配置（离线兜底） */
    fun builtin(context: Context, appVersionCode: Int): Config =
        parse(context.assets.open(ASSET_NAME).use { it.readBytes() }, appVersionCode)

    /** 手机上缓存的上一次配置；没有或不合法返回 null */
    fun cached(l: RuntimeInstaller.Layout, appVersionCode: Int): Config? {
        val f = File(l.filesDir, CACHE_NAME)
        if (!f.isFile) return null
        return runCatching { parse(f.readBytes(), appVersionCode) }.getOrNull()
    }

    /** 把拉到的配置原文落盘（保留全部字段，下次启动直接解析） */
    fun saveCache(l: RuntimeInstaller.Layout, text: String) {
        runCatching { File(l.filesDir, CACHE_NAME).writeText(text) }
    }

    /**
     * 本地可用的最新清单（不联网）：缓存与 APK 内置取版本更高的那份。
     * APK 升级常伴随清单新增字段（如 v104 的锁文件地址），旧缓存会遮蔽内置的新清单，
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
        /** 拉到了更新的配置（text 是原文，用于落盘缓存） */
        data class Updated(val config: Config, val url: String, val text: String) : FetchResult()
        /** 远端版本不高于本地，没下载配置 */
        data class UpToDate(val config: Config) : FetchResult()
        data class Failed(val reason: String) : FetchResult()
    }

    /**
     * 检查并按需更新（思路来自栀栀，2026-12-25）：
     * 1. 先只拉几字节的版本小文件，每个源都问一遍取最大值——某个源若缓存着旧版本号，
     *    「谁先回用谁」会把更新挡住，取最大值才稳；
     * 2. 远端版本不高于本地 → 不下载配置；
     * 3. 需要更新时三路都下载，只接受版本高于本地的，多份里取版本最高的（只升不降）。
     * 全程在后台线程调用，等得久只影响页面底部的状态文字。
     */
    suspend fun refresh(local: Config?, appVersionCode: Int): FetchResult = coroutineScope {
        val localV = local?.configVersion ?: -1
        val pointerJobs = CONFIG_SOURCES.map { url ->
            async(Dispatchers.IO) {
                runCatching { readText(versionUrl(url), 5_000).trim().toInt() }.getOrNull()
            }
        }
        val remote = pointerJobs.awaitAll().filterNotNull().maxOrNull()
            ?: return@coroutineScope FetchResult.Failed("version check failed")
        if (remote <= localV) return@coroutineScope FetchResult.UpToDate(checkNotNull(local))

        val downloads = CONFIG_SOURCES.map { url ->
            async(Dispatchers.IO) {
                url to runCatching { download(url).let { bytes -> String(bytes, Charsets.UTF_8) to parse(bytes, appVersionCode) } }.getOrNull()
            }
        }.awaitAll()
        val best = downloads.mapNotNull { (url, r) -> r?.let { (text, cfg) -> Triple(url, text, cfg) } }
            .filter { it.third.configVersion > localV }
            .maxByOrNull { it.third.configVersion }
            ?: return@coroutineScope FetchResult.Failed("no config newer than local")
        FetchResult.Updated(best.third, best.first, best.second)
    }

    private fun versionUrl(configUrl: String): String =
        configUrl.substringBeforeLast("config.json") + "config.version"

    fun parse(bytes: ByteArray, appVersionCode: Int): Config {
        val o = JSONObject(String(bytes, Charsets.UTF_8))
        check(o.getInt("schema") == SCHEMA) { "unsupported config schema ${o.getInt("schema")}" }
        val minApp = o.getInt("minAppVersion")
        check(minApp <= appVersionCode) { "config needs app >= $minApp" }
        val src = o.getJSONObject("sources")
        // 可选数组：字段缺失返回空表（旧配置没有 lock 字段时不能解析失败）
        fun strings(key: String) = src.optJSONArray(key)?.let { a -> List(a.length()) { a.getString(it) } } ?: emptyList()
        val n = o.getJSONArray("node").let { a ->
            List(a.length()) { i ->
                val e = a.getJSONObject(i)
                NodeEntry(e.getString("version"), e.getString("bundleTag"))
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
        return Config(o.optInt("configVersion", 0), SCHEMA, minApp, Sources(strings("bundle"), strings("npmRegistry"), strings("lock")),
            def.getString("node"), def.getString("dsh"), n, d)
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
