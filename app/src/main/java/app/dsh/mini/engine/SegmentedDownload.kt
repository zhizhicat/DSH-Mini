package app.dsh.mini.engine

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.io.RandomAccessFile
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicLongArray
import java.util.concurrent.atomic.AtomicReference
import org.json.JSONArray
import org.json.JSONObject

/** 一次 Range 请求的应答。生产环境由 [HttpRangeConnector] 包 HttpURLConnection；测试里直接给内存数据。 */
internal class RangeResponse(
    val code: Int,
    val contentRange: String?,
    private val open: () -> InputStream,
) {
    /** Content-Range: bytes 100-999/1000 → 起点与总长 */
    fun range(): Pair<Long, Long>? {
        val m = Regex("bytes\\s+(\\d+)-(\\d+)/(\\d+)\\s*$").find(contentRange ?: "") ?: return null
        return m.groupValues[1].toLong() to m.groupValues[3].toLong()
    }

    fun stream(): InputStream = open()
}

internal fun interface RangeConnector {
    /** 请求 [start, end]（[end] 为 null 表示到文件末尾） */
    fun connect(url: String, start: Long, end: Long?): RangeResponse
}

internal object HttpRangeConnector : RangeConnector {
    override fun connect(url: String, start: Long, end: Long?): RangeResponse {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.connectTimeout = 15000
        conn.readTimeout = 30000
        conn.instanceFollowRedirects = true
        conn.setRequestProperty("Range", if (end == null) "bytes=$start-" else "bytes=$start-$end")
        return RangeResponse(conn.responseCode, conn.getHeaderField("Content-Range")) { conn.inputStream }
    }
}

/**
 * 运行时包的分段下载（v116）。
 *
 * 流程：
 * 1. 先发一个 Range: bytes=0- 请求。回 200 说明源不认分段，就用这条连接单连接下完；
 *    回 206 则从 Content-Range 拿到总长，这条连接直接当作第 0 段，不再多发一次请求。
 * 2. 文件按 [segments] 等分成段（文件太小时只分 1 段），各段同时下载，写入同一个预分配到总长的文件。
 * 3. 每段的已完成字节数记在断点记录文件里（[metaFile] 的 "segs" 数组）；中途退出或换源，下次按段续传。
 * 4. 任一段出错，其余段停下，已完成的进度保留，异常抛给调用方换源重试。
 *
 * 整体 SHA-256 由调用方在下完后校验，这里只保证长度与每段的起点。
 */
internal class SegmentedDownload(
    private val segments: Int = RuntimeConfig.DOWNLOAD_SEGMENTS,
    private val minSegmentBytes: Long = RuntimeConfig.DOWNLOAD_MIN_SEGMENT_BYTES,
    private val connect: RangeConnector = HttpRangeConnector,
) {
    /** 源不接受分段请求（应答码或 Content-Range 不对）：按源失败处理，调用方换源 */
    class RangeRejected(message: String) : IOException(message)

    private val progress = AtomicLong()
    private val failed = AtomicBoolean(false)
    private val firstError = AtomicReference<Exception?>()
    private val lock = Any()

    /**
     * 下载 [url] 到 [part]。[expected]：清单写明的长度（>0 时必须一致）；[cap]：硬上限。
     * 返回是否用到了续传数据（调用方据此在解压失败时判断坏段）。
     */
    fun download(
        url: String, part: File, metaFile: File, tag: String, expected: Long, cap: Long,
        onFraction: (Double) -> Unit,
        /** 定下总长与分段数后回调一次（源不认分段时段数为 1） */
        onStart: (total: Long, segments: Int) -> Unit = { _, _ -> },
    ): Boolean {
        val saved = readMeta(metaFile, tag, part)
        val total: Long
        var segs: LongArray
        var resumed = false
        var first: RangeResponse? = null

        if (saved != null) {
            total = saved.getLong("length")
            val arr = saved.getJSONArray("segs")
            segs = LongArray(arr.length()) { arr.getLong(it) }
            resumed = segs.any { it > 0 }
        } else {
            part.delete()
            metaFile.delete()
            val resp = connect.connect(url, 0, null)
            if (resp.code == 200) {
                // 源不认 Range：单连接从头下
                onStart(expected, 1)
                return singleStream(resp, part, expected, cap, onFraction)
            }
            if (resp.code != 206) throw IOException("download failed: HTTP ${resp.code}")
            val r = resp.range() ?: throw RangeRejected("no Content-Range")
            if (r.first != 0L) throw RangeRejected("Content-Range starts at ${r.first}")
            total = r.second
            segs = LongArray(0)  // 段数等总长定了再算
            first = resp
        }
        check(total > 0) { "download failed: no length" }
        check(expected <= 0 || total == expected) { "download size mismatch: $total，清单写的是 $expected" }
        check(total <= cap) { "download too large: $total" }

        val n = if (total < segments * minSegmentBytes) 1 else segments
        if (segs.isNotEmpty() && segs.size != n) {
            // 分段数对不上（理论上是同一文件不会发生）：记录作废，从头下
            part.delete(); metaFile.delete()
            return download(url, part, metaFile, tag, expected, cap, onFraction)
        }
        if (segs.isEmpty()) segs = LongArray(n)
        onStart(total, n)
        val done = AtomicLongArray(segs)
        val state = JSONArray().apply { segs.forEach { put(it) } }
        progress.set(segs.sum())
        writeMeta(metaFile, tag, total, url, state)
        if (segs.indices.all { done.get(it) >= segLen(total, n, it) }) return resumed  // 已完整，交给校验

        RandomAccessFile(part, "rw").use { raf ->
            raf.setLength(total)
            val pool: ExecutorService = Executors.newFixedThreadPool(n)
            try {
                for (i in 0 until n) {
                    if (done.get(i) >= segLen(total, n, i)) continue
                    val head = if (i == 0 && done.get(i) == 0L) first else null
                    pool.execute { runSegment(url, i, n, total, done, raf, metaFile, tag, state, head, onFraction) }
                }
            } finally {
                pool.shutdown()
                pool.awaitTermination(1, TimeUnit.HOURS)
            }
            firstError.get()?.let { throw it }
            for (i in 0 until n) {
                check(done.get(i) == segLen(total, n, i)) { "download incomplete: segment $i ${done.get(i)}/${segLen(total, n, i)}" }
            }
        }
        check(part.length() == total) { "download incomplete: ${part.length()}/$total" }
        metaFile.delete()
        return resumed
    }

    /** 第 [i] 段的起点与长度（[n] 段等分） */
    private fun segStart(total: Long, n: Int, i: Int) = total * i / n
    private fun segLen(total: Long, n: Int, i: Int) = segStart(total, n, i + 1) - segStart(total, n, i)

    private fun runSegment(
        url: String, i: Int, n: Int, total: Long, done: AtomicLongArray, raf: RandomAccessFile,
        metaFile: File, tag: String, state: JSONArray, head: RangeResponse?, onFraction: (Double) -> Unit,
    ) {
        var unreported = 0L
        try {
            if (failed.get()) return
            val len = segLen(total, n, i)
            val start = segStart(total, n, i)
            val from = start + done.get(i)
            val resp = head ?: connect.connect(url, from, start + len - 1)
            if (resp.code != 206) throw RangeRejected("HTTP ${resp.code} for range request")
            val r = resp.range() ?: throw RangeRejected("no Content-Range")
            if (r.first != from || r.second != total) throw RangeRejected("Content-Range ${r.first}/${r.second}, want $from/$total")
            resp.stream().use { input ->
                val buf = ByteArray(65536)
                while (true) {
                    if (failed.get()) return
                    val remain = len - done.get(i)
                    if (remain <= 0) break  // 第 0 段复用的是开区间请求，流里有整个文件，读到段尾就停
                    val rd = input.read(buf, 0, minOf(buf.size.toLong(), remain).toInt())
                    if (rd < 0) break
                    synchronized(raf) { raf.seek(start + done.get(i)); raf.write(buf, 0, rd) }
                    val now = done.addAndGet(i, rd.toLong())
                    check(now <= len) { "download exceeds declared length" }
                    val p = progress.addAndGet(rd.toLong())
                    unreported += rd
                    // 按量节流：每 256 KB 落一次盘并上报一次进度
                    if (unreported >= 262144) {
                        unreported = 0
                        persist(metaFile, tag, total, url, state, i, now)
                        // 取上报那一刻的总进度，避免较早的回调把进度写小
                        synchronized(lock) { onFraction((progress.get().toDouble() / total).coerceIn(0.0, 1.0)) }
                    }
                }
            }
            persist(metaFile, tag, total, url, state, i, done.get(i))
        } catch (e: Exception) {
            failed.set(true)
            firstError.compareAndSet(null, e)
        }
    }

    private fun persist(metaFile: File, tag: String, total: Long, url: String, state: JSONArray, i: Int, now: Long) {
        synchronized(lock) {
            state.put(i, now)
            writeMeta(metaFile, tag, total, url, state)
        }
    }

    /** 单连接（源不认 Range）：从 [resp] 顺序写到文件末尾，不做断点 */
    private fun singleStream(resp: RangeResponse, part: File, expected: Long, cap: Long, onFraction: (Double) -> Unit): Boolean {
        var read = 0L
        resp.stream().use { input ->
            FileOutputStream(part).use { out ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    read += n
                    check(read <= cap) { "download too large: > $cap" }
                    onFraction(if (expected > 0) (read.toDouble() / expected).coerceIn(0.0, 1.0) else 0.0)
                }
            }
        }
        check(expected <= 0 || read == expected) { "download size mismatch: $read，清单写的是 $expected" }
        return false
    }

    /** 读断点记录：标签不同、没有分段数组（旧格式）或与文件长度对不上都视为没有 */
    private fun readMeta(metaFile: File, tag: String, part: File): JSONObject? {
        if (!metaFile.isFile || !part.isFile) return null
        return runCatching {
            val o = JSONObject(metaFile.readText())
            if (o.getString("tag") == tag && o.has("segs") && o.getLong("length") == part.length()) o else null
        }.getOrNull()
    }

    private fun writeMeta(metaFile: File, tag: String, total: Long, url: String, state: JSONArray) {
        val tmp = File(metaFile.parentFile, metaFile.name + ".tmp")
        tmp.writeText(JSONObject().put("tag", tag).put("length", total).put("url", url).put("segs", state).toString())
        check(tmp.renameTo(metaFile)) { "断点记录写入失败" }
    }
}
