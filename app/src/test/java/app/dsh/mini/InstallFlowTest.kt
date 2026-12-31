package app.dsh.mini

import android.content.Context
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import app.dsh.mini.engine.CrashLog
import app.dsh.mini.engine.InstallBus
import app.dsh.mini.engine.RuntimeConfig
import app.dsh.mini.engine.RuntimeInstaller

/**
 * 下载链路（v115）自检：先锋源竞速与失败剔除、崩溃记录落盘。全部用假的探测结果，不碰网络。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class InstallFlowTest {

    private val urls = listOf(
        "https://github.com/a/bundle.tar.gz",
        "https://gh-proxy.com/https://github.com/a/bundle.tar.gz",
        "https://cdn.gh-proxy.org/https://github.com/a/bundle.tar.gz",
        "https://v4.gh-proxy.org/https://github.com/a/bundle.tar.gz",
        "https://v6.gh-proxy.org/https://github.com/a/bundle.tar.gz",
        "https://ghproxy.net/https://github.com/a/bundle.tar.gz",
    )

    /** 假探测：按调用方给的「谁先响应」返回；没给就返回传入列表的第一个 */
    private fun racer(first: String) = { candidates: List<String> -> candidates.firstOrNull { it == first } ?: candidates.firstOrNull() }

    @Test
    fun firstResponderWinsAndFailureExcludesIt() {
        val order = RuntimeInstaller.SourceOrder(urls, null, racer("https://ghproxy.net/https://github.com/a/bundle.tar.gz"))
        assertEquals("ghproxy.net", order.next()?.let { RuntimeConfig.hostOf(it) })
        // 再调 next() 不重新探测，仍是当前源
        assertEquals("ghproxy.net", order.next()?.let { RuntimeConfig.hostOf(it) })

        // 先锋失败：剔除它，重新探测剩下的，不会再选到它
        order.fail()
        assertEquals("ghproxy.net", order.failedHosts.single())
        val second = order.next()!!
        assertTrue(RuntimeConfig.hostOf(second) !in order.failedHosts)

        // 后面的源一个个失败，每次都换到一个还没失败过的
        while (true) {
            order.fail()
            val next = order.next() ?: break
            assertTrue(RuntimeConfig.hostOf(next) !in order.failedHosts)
        }

        // 全部失败：没有源可用
        order.fail()
        assertNull(order.next())
        assertEquals(urls.size, order.failedHosts.size)
    }

    @Test
    fun pinnedGroupRacesOnlyInsideTheGroup() {
        val gh = setOf("gh-proxy.com", "cdn.gh-proxy.org", "v4.gh-proxy.org", "v6.gh-proxy.org", "ghproxy.net")
        // 组内三个域名、竞速总是返回最后一个：选到的只能是镜像，不会是 GitHub 直连
        val order = RuntimeInstaller.SourceOrder(urls, gh) { it.last() }
        val first = order.next()!!
        assertTrue(RuntimeConfig.hostOf(first) in gh)
        // 镜像一个个失败后被剔除，仍在组内换下一个；组全失败就不再有源
        repeat(gh.size) { order.next()?.let { assertTrue(RuntimeConfig.hostOf(it) in gh) }; order.fail() }
        assertNull(order.next())
        assertEquals(gh, order.failedHosts)
    }

    @Test
    fun pinnedNpmHostSkipsTheRace() {
        var raced = 0
        val reg = listOf("https://registry.npmmirror.com", "https://registry.npmjs.org")
        val order = RuntimeInstaller.SourceOrder(reg, setOf("registry.npmjs.org")) { raced++; it.first() }
        assertEquals("https://registry.npmjs.org", order.next())
        assertEquals(0, raced)
        // 唯一候选失败后没有别的源：不越界去用别的 npm 源
        order.fail()
        assertNull(order.next())
    }

    /** 内置配置解析一次，下面几个用例共用 */
    private val cfg by lazy { RuntimeConfig.parse(File("src/main/assets/runtime-default-config.json").readBytes(), 999) }

    /** 分组由配置推出：直连一组、镜像一组；旧版存下的「gh-proxy」归到镜像组；npm 源按域名各自成组 */
    @Test
    fun groupsComeFromConfigAndOldChoicesMapOver() {
        val groups = cfg.repoGroups
        assertEquals(listOf("github", "mirror"), groups.map { it.id })
        assertEquals(listOf("github.com"), groups[0].hosts)
        val mirrorHosts = cfg.sources.githubMirrors.map { RuntimeConfig.hostOf(it) }
        assertEquals(mirrorHosts, groups[1].hosts)
        assertTrue("ghproxy.net" in mirrorHosts)
        assertEquals("GitHub 直连", cfg.labelOf("https://github.com/x/y"))
        assertEquals("GitHub 镜像", cfg.labelOf("https://ghproxy.net/https://github.com/x/y"))
        assertEquals("mirror", RuntimeConfig.groupIdOfChoice("gh-proxy", cfg.sources.githubMirrors))
        assertEquals("mirror", RuntimeConfig.groupIdOfChoice("ghproxy.net", cfg.sources.githubMirrors))
        assertEquals("github", RuntimeConfig.groupIdOfChoice("github.com", cfg.sources.githubMirrors))
        // npm 源没有分组：按域名各自成组，名字不变
        assertEquals("registry.npmmirror.com", cfg.groupIdOfHost("registry.npmmirror.com"))
        assertEquals("npmmirror", cfg.labelOf("https://registry.npmmirror.com"))
        // 代码里不再写死镜像：清单里没有的域名不会被认成镜像
        assertEquals("example.com", RuntimeConfig.groupIdOfChoice("example.com", cfg.sources.githubMirrors))
    }

    /** v121 的拼法：直连地址本身排第一，每个镜像前缀原样拼在它前面 */
    @Test
    fun templateExpandsToDirectFirstThenMirrors() {
        val tpl = "https://github.com/x/{tag}/{node}.tar.gz"
        val urls = cfg.sources.expand(tpl)
        assertEquals(1 + cfg.sources.githubMirrors.size, urls.size)
        assertEquals(tpl, urls.first())
        assertEquals(cfg.sources.githubMirrors.map { it + tpl }, urls.drop(1))
        assertEquals(urls, cfg.sources.expand(tpl).distinct())
        // 运行时包与锁文件包用的是同一拼法
        val v24 = cfg.bundleUrls(cfg.node.first().bundleTag, "24.24.0")
        assertEquals(cfg.sources.githubMirrors.map { it + v24.first() }, v24.drop(1))
        val locks = checkNotNull(cfg.locks)
        assertEquals("https://gh-proxy.com/" + locks.urls.first(), locks.urls[1])
        // 读配置文件自己的地址也按同一份镜像清单拼
        val cu = RuntimeConfig.configUrlsFor("0.0.1-v121", cfg.sources.githubMirrors)
        assertEquals(1 + cfg.sources.githubMirrors.size, cu.size)
        assertTrue(cu.first().endsWith("/0.0.1-v121/config.json"))
        assertTrue(cu[1].startsWith("https://gh-proxy.com/https://github.com/"))
        assertEquals(1, RuntimeConfig.configUrlsFor("0.0.1-v121", emptyList()).size)
    }

    /** 旧格式（schema 2：bundle 是数组、没有 githubMirrors）与写错的镜像前缀都必须被拒绝 */
    @Test
    fun oldSchemaAndBadMirrorsAreRejected() {
        val text = File("src/main/assets/runtime-default-config.json").readText()
        fun rejected(t: String): Boolean = runCatching { RuntimeConfig.parse(t.toByteArray(), 999) }.isFailure
        assertTrue(rejected(text.replace("\"schema\": 4", "\"schema\": 3")))
        // dsh 清单：新写法是字符串数组；旧的对象数组仍认；两项都写以新的为准
        fun dshOf(t: String) = RuntimeConfig.parse(t.toByteArray(), 999).dsh
        fun withoutDshVersions(t: String, replacement: String): String =
            Regex("\"dshVersions\": \\[.*?\\]", RegexOption.DOT_MATCHES_ALL).replaceFirst(t, replacement)
        val legacy = "\"dsh\": [{\"version\": \"0.3.0-rc.4\", \"published\": \"2026-12-17\", \"node\": \"\"}]"
        val modern = "\"dshVersions\": [\"0.3.0-rc.5\"]"
        assertEquals(17, dshOf(text).size)
        assertTrue(dshOf(text).none { it.contains("-alpha.") })
        assertEquals("0.3.0-rc.5", dshOf(text).last())
        assertEquals(listOf("0.3.0-rc.5"), dshOf(withoutDshVersions(text, modern)))
        assertEquals(listOf("0.3.0-rc.4"), dshOf(withoutDshVersions(text, legacy)))
        assertEquals(listOf("0.3.0-rc.5"), dshOf(withoutDshVersions(text, legacy + ", " + modern)))
        assertTrue(rejected(withoutDshVersions(text, "\"dshVersions\": [\"latest\"]")))
        assertTrue(rejected(withoutDshVersions(text, "\"dshVersions\": []")))
        assertTrue(!rejected(text))
    }

    @Test
    fun raceWithEverythingExcludedIsNull() {
        // 全部被排除：不发起任何探测，直接返回 null
        assertNull(RuntimeConfig.race(urls, exclude = urls.toSet()))
    }

    /** 阶段耗时（v116-beta2）：括号里的计数变化并入同一阶段；换阶段时结清上一段 */
    @Test
    fun stageMarksMergeCountersAndCloseOnSwitch() {
        InstallBus.resetStages()
        InstallBus.markStage("准备中", now = 0)
        InstallBus.markStage("下载运行时（gh-proxy.com）", now = 1000)
        InstallBus.markStage("下载运行时（gh-proxy.com，4 段同时）", now = 2000)
        InstallBus.markStage("解压运行时", now = 5000)
        InstallBus.markStage("解压运行时（12 个文件）", now = 6000)
        val marks = InstallBus.stageMarks(now = 9000)
        assertEquals(
            listOf("准备中" to 1000L, "下载运行时（gh-proxy.com，4 段同时）" to 4000L, "解压运行时（12 个文件）" to 4000L),
            marks.map { it.name to it.ms },
        )
    }

    /** v124 修：安装结束后最后一个阶段定格，诊断页不再一直往上跳秒 */
    @Test
    fun stageMarksFreezeAfterFinish() {
        InstallBus.resetStages()
        InstallBus.markStage("清理 npm 缓存", now = 1000)
        InstallBus.finishStages(now = 3000)
        assertEquals(listOf("清理 npm 缓存" to 2000L), InstallBus.stageMarks(now = 3000).map { it.name to it.ms })
        // 过了很久再读，耗时不变
        assertEquals(listOf("清理 npm 缓存" to 2000L), InstallBus.stageMarks(now = 600_000).map { it.name to it.ms })
        InstallBus.resetStages()
    }

    /** 预解析总包数（v116-beta3）：换版本的 change 行也要数，总结行不能数 */
    @Test
    fun npmChangeLinesCountTowardTotal() {
        val lines = listOf(
            "add @deepseek-ai/dsh 0.3.0-rc.5",
            "change @deepseek-ai/dsh-base 0.3.0-rc.4 => 0.3.0-rc.5",
            "added 1 package, and changed 1 package in 2s",
            "changed 1 package in 2s",
            "up to date in 2s",
            "[dry-run 退出码 0] 总包数 2",
        )
        assertEquals(2, lines.count { RuntimeInstaller.NPM_CHANGE_LINE.containsMatchIn(it) })
    }

    /** 运行时包地址（v117）：同一个 Release 里的两个 Node 包要按版本取，不能只按标签取第一个 */
    @Test
    fun bundleUrlsDistinguishNodeVersionsInOneRelease() {
        val cfg = this.cfg
        val tags = cfg.node.map { it.bundleTag }.distinct()
        assertEquals(1, tags.size)
        val tag = tags.single()
        val v24 = cfg.bundleUrls(tag, "24.24.0")
        val v26 = cfg.bundleUrls(tag, "26.15.1")
        assertTrue(v24.isNotEmpty() && v24.all { it.contains("node-24.24.0-") })
        assertTrue(v26.isNotEmpty() && v26.all { it.contains("node-26.15.1-") })
        assertTrue(cfg.bundleUrls(tag, "99.0.0").isEmpty())
    }

    @Test
    fun crashRecordIsWrittenAndMarkedRead() {
        val ctx: Context = RuntimeEnvironment.getApplication()
        val dir = CrashLog.dir(ctx.filesDir).apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        try {
            // 别的测试类若先启动过界面，已经装了一个崩溃记录器；不摘掉会连环写两份
            Thread.setDefaultUncaughtExceptionHandler(null)
            CrashLog.install(RuntimeEnvironment.getApplication())
            Thread.getDefaultUncaughtExceptionHandler()!!.uncaughtException(Thread.currentThread(), IllegalStateException("boom"))
        } finally {
            Thread.setDefaultUncaughtExceptionHandler(previous)
        }
        val f = CrashLog.unread(ctx)
        assertNotNull(f)
        val text = f!!.readText()
        assertTrue(text.contains("IllegalStateException"))
        assertTrue(text.contains("boom"))
        assertEquals(CrashLog.all(ctx).joinToString(" || ") { it.name + ": " + it.readLines().take(4).joinToString(" / ") }, 1, CrashLog.all(ctx).size)
        CrashLog.markRead(f)
        assertNull(CrashLog.unread(ctx))
    }
}
