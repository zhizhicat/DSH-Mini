package app.dsh.mini

import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.util.Random
import org.json.JSONObject
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import app.dsh.mini.engine.RangeConnector
import app.dsh.mini.engine.RangeResponse
import app.dsh.mini.engine.SegmentedDownload

/**
 * 分段下载（v116）自检：四段拼接、按段续传、不认分段的源回退单连接、起点对不上的源被拒、小文件单段。
 * 全部用内存数据冒充服务器，不碰网络。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class SegmentedDownloadTest {

    /** 冒充服务器：按请求的区间切 [data]；[honorRange]=false 时无视区间回 200 给整个文件 */
    private class Fake(
        private val data: ByteArray,
        private val honorRange: Boolean = true,
        /** 返回 true 的请求会被截断（只给一半数据），模拟中途断线 */
        private val truncate: ((start: Long) -> Boolean)? = null,
        /** 返回的 Content-Range 起点偏移量，用来模拟起点对不上 */
        private val lieAboutStart: Long = 0,
    ) : RangeConnector {
        val requests = java.util.Collections.synchronizedList(mutableListOf<Pair<Long, Long?>>())
        override fun connect(url: String, start: Long, end: Long?): RangeResponse {
            requests.add(start to end)
            if (!honorRange) return RangeResponse(200, null) { ByteArrayInputStream(data) }
            val from = start.toInt()
            val to = (end ?: (data.size - 1L)).toInt()
            var slice = data.copyOfRange(from, to + 1)
            if (truncate?.invoke(start) == true) slice = slice.copyOf(slice.size / 2)
            val s = if (from == 0) 0L else from + lieAboutStart
            return RangeResponse(206, "bytes $s-$to/${data.size}") { ByteArrayInputStream(slice) }
        }
    }

    private fun tmp(name: String) = File(RuntimeEnvironment.getApplication().filesDir, "segtest/$name").apply { parentFile!!.mkdirs() }

    private fun data(size: Int, seed: Long = 1): ByteArray = ByteArray(size).also { Random(seed).nextBytes(it) }

    /** [fresh]=false：保留上一轮的 .part 与断点记录，用来测续传 */
    private fun run(data: ByteArray, fake: Fake, part: File, meta: File, expected: Long = data.size.toLong(), segments: Int = 4, minSeg: Long = 1024, fresh: Boolean = true): Boolean {
        if (fresh) { part.delete(); meta.delete() }
        return SegmentedDownload(segments, minSeg, fake).download("https://x/y", part, meta, "t", expected, 1L shl 30, {})
    }

    @Test
    fun fourSegmentsAreJoinedIntoTheWholeFile() {
        val d = data(400_000)
        val fake = Fake(d)
        val part = tmp("a.part"); val meta = File(part.parentFile, "a.json")
        assertFalse(run(d, fake, part, meta))
        assertArrayEquals(d, part.readBytes())
        // 第一个请求是开区间的探测（当作第 0 段），其余三段各一次有界请求，起点正好接在前一段末尾。
        // 三段是并发发出的，到达顺序不固定，所以只比对「这三次请求的集合」，不比对下标
        // （2026-12-30：按下标比对时在完整构建里偶发失败，单独重跑通过）
        assertEquals(4, fake.requests.size)
        assertEquals(0L to null, fake.requests[0])
        val seg = 400_000L / 4
        assertEquals(
            setOf(seg to (2 * seg - 1), 2 * seg to (3 * seg - 1), 3 * seg to (400_000L - 1)),
            fake.requests.drop(1).toSet(),
        )
        assertFalse("下完断点记录应删除", meta.exists())
    }

    @Test
    fun interruptedDownloadResumesPerSegment() {
        val d = data(400_000)
        val seg = 400_000L / 4
        val part = tmp("b.part"); val meta = File(part.parentFile, "b.json")
        // 第 2 段中途断线：这一轮应当失败，并保留各段进度
        val broken = Fake(d, truncate = { it == 2 * seg })
        try {
            run(d, broken, part, meta)
            fail("截断的段应当报错")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("segment 2"))
        }
        val saved = JSONObject(meta.readText())
        val segs = (0 until 4).map { saved.getJSONArray("segs").getLong(it) }
        assertTrue(segs[2] in 1 until seg)          // 第 2 段只下了一部分
        assertEquals(listOf(seg, seg, seg), listOf(segs[0], segs[1], segs[3]))  // 其余三段已完整
        assertEquals(400_000L, saved.getLong("length"))
        assertEquals(400_000L, part.length())      // 文件已预分配到总长

        // 第二轮只补第 2 段剩下的部分
        val good = Fake(d)
        assertTrue("应当用到续传数据", run(d, good, part, meta, fresh = false))
        assertEquals(listOf(2 * seg + segs[2] to (3 * seg - 1)), good.requests)
        assertArrayEquals(d, part.readBytes())
        assertFalse(meta.exists())
    }

    @Test
    fun sourceIgnoringRangeFallsBackToSingleStream() {
        val d = data(300_000)
        val fake = Fake(d, honorRange = false)
        val part = tmp("c.part"); val meta = File(part.parentFile, "c.json")
        assertFalse(run(d, fake, part, meta))
        assertArrayEquals(d, part.readBytes())
        assertEquals(1, fake.requests.size)
        assertFalse(meta.exists())
    }

    @Test
    fun wrongRangeStartIsRejectedAndProgressKept() {
        val d = data(400_000)
        val fake = Fake(d, lieAboutStart = 7)
        val part = tmp("d.part"); val meta = File(part.parentFile, "d.json")
        try {
            run(d, fake, part, meta)
            fail("起点对不上的源应当被拒")
        } catch (e: SegmentedDownload.RangeRejected) {
            assertTrue(e.message!!.contains("want"))
        }
        // 进度留在记录里，换源可以接着下
        val saved = JSONObject(meta.readText())
        assertEquals(4, saved.getJSONArray("segs").length())
        assertEquals(4, saved.getJSONArray("segs").length())
    }

    @Test
    fun smallFileUsesASingleConnection() {
        val d = data(100_000)
        val fake = Fake(d)
        val part = tmp("e.part"); val meta = File(part.parentFile, "e.json")
        assertFalse(run(d, fake, part, meta, segments = 4, minSeg = 4L * 1024 * 1024))
        assertArrayEquals(d, part.readBytes())
        assertEquals(listOf(0L to null), fake.requests)
    }

    @Test
    fun sizeMismatchIsRejectedBeforeDownloading() {
        val d = data(200_000)
        val fake = Fake(d)
        val part = tmp("f.part"); val meta = File(part.parentFile, "f.json")
        try {
            run(d, fake, part, meta, expected = d.size + 1L)
            fail("长度对不上应当中止")
        } catch (e: IllegalStateException) {
            assertTrue(e.message!!.contains("mismatch"))
        }
        assertEquals(1, fake.requests.size)
        assertFalse(meta.exists())
    }

    @Test
    fun connectionFailureInOneSegmentStopsTheOthers() {
        val d = data(400_000)
        val seg = 400_000L / 4
        val fake = object : RangeConnector {
            val requests = mutableListOf<Long>()
            override fun connect(url: String, start: Long, end: Long?): RangeResponse {
                requests.add(start)
                if (start == seg) throw IOException("connection reset")
                val to = (end ?: (d.size - 1L)).toInt()
                return RangeResponse(206, "bytes $start-$to/${d.size}") { ByteArrayInputStream(d.copyOfRange(start.toInt(), to + 1)) }
            }
        }
        val part = tmp("g.part"); val meta = File(part.parentFile, "g.json")
        try {
            SegmentedDownload(4, 1024, fake).download("https://x/y", part, meta, "t", d.size.toLong(), 1L shl 30, {})
            fail("某一段连不上应当整体报错")
        } catch (e: IOException) {
            assertEquals("connection reset", e.message)
        }
        assertTrue("整体没下完，记录要留着续传", meta.exists())
        val segs = JSONObject(meta.readText()).getJSONArray("segs")
        assertTrue(segs.getLong(1) == 0L)
    }
}
