package app.dsh.mini.engine

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import org.json.JSONObject
import java.io.File
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL

/**
 * 远程配置（config.json，挂在 GitHub 仓库）：默认下载配置 + 可选的 Node / DSH 版本清单。
 *
 * 拉取方式沿用 DSH-APP 的做法：三个来源同时拉，谁先返回合法配置用谁，其余取消；
 * 全部失败用手机上缓存的上一次配置，连缓存也没有就用 APK 内置的默认配置。
 * 配置来源写在这里（配置文件没法描述自己从哪里拉）。
 */
object RuntimeConfig {

    data class NodeEntry(val version: String, val bundleTag: String)
    data class DshEntry(val version: String, val published: String, val node: String)
    data class Sources(val bundle: List<String>, val npmRegistry: List<String>)
    data class Config(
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
    }

    private const val SCHEMA = 1
    private const val CACHE_NAME = "runtime-config.json"
    private const val ASSET_NAME = "runtime-default-config.json"

    /** 配置文件的三个来源（2026-12-25 沙箱实测均可用；ghfast.top 已超时，不列入） */
    val CONFIG_SOURCES = listOf(
        "https://raw.githubusercontent.com/zhizhicat/DSH-Mini/main/config.json",
        "https://cdn.jsdelivr.net/gh/zhizhicat/DSH-Mini@main/config.json",
        "https://ghproxy.net/https://raw.githubusercontent.com/zhizhicat/DSH-Mini/main/config.json",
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

    fun saveCache(l: RuntimeInstaller.Layout, cfg: Config) {
        runCatching { File(l.filesDir, CACHE_NAME).writeText(cfg.toJson()) }
    }

    /** 不联网：缓存优先，其次内置默认 */
    fun local(context: Context, l: RuntimeInstaller.Layout, appVersionCode: Int): Config =
        cached(l, appVersionCode) ?: builtin(context, appVersionCode)

    /**
     * 三路竞速拉远程配置。@return 配置与获胜来源
     * @throws IOException 三个来源全部失败
     */
    suspend fun fetchRemote(appVersionCode: Int): Pair<Config, String> = coroutineScope {
        val results = Channel<Pair<String, Result<Config>>>(CONFIG_SOURCES.size)
        val jobs = CONFIG_SOURCES.map { url ->
            async(Dispatchers.IO) {
                val r = runCatching { parse(download(url), appVersionCode) }
                results.send(url to r)
            }
        }
        var failures = 0
        var winner: Pair<Config, String>? = null
        while (failures < CONFIG_SOURCES.size) {
            val (url, r) = results.receive()
            if (r.isSuccess) {
                winner = r.getOrThrow() to url
                break
            }
            failures++
        }
        jobs.forEach { it.cancel() }
        winner ?: throw IOException("all config sources failed")
    }

    fun parse(bytes: ByteArray, appVersionCode: Int): Config {
        val o = JSONObject(String(bytes, Charsets.UTF_8))
        check(o.getInt("schema") == SCHEMA) { "unsupported config schema ${o.getInt("schema")}" }
        val minApp = o.getInt("minAppVersion")
        check(minApp <= appVersionCode) { "config needs app >= $minApp" }
        val src = o.getJSONObject("sources")
        fun strings(key: String) = src.getJSONArray(key).let { a -> List(a.length()) { a.getString(it) } }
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
        return Config(SCHEMA, minApp, Sources(strings("bundle"), strings("npmRegistry")),
            def.getString("node"), def.getString("dsh"), n, d)
    }

    /** 只取配置里安装用得着的字段写回缓存（去掉发布日期等展示信息） */
    private fun Config.toJson(): String = JSONObject().apply {
        put("schema", schema)
        put("minAppVersion", minAppVersion)
        put("sources", JSONObject().apply {
            put("bundle", org.json.JSONArray(sources.bundle))
            put("npmRegistry", org.json.JSONArray(sources.npmRegistry))
        })
        put("default", JSONObject().apply { put("node", defaultNode); put("dsh", defaultDsh) })
        put("node", org.json.JSONArray().apply { node.forEach { put(JSONObject().apply { put("version", it.version); put("bundleTag", it.bundleTag) }) } })
        put("dsh", org.json.JSONArray().apply { dsh.forEach { put(JSONObject().apply { put("version", it.version); put("node", it.node) }) } })
    }.toString(2)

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

    private fun download(url: String): ByteArray {
        val conn = URL(url).openConnection() as HttpURLConnection
        try {
            conn.connectTimeout = 8_000
            conn.readTimeout = 8_000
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
