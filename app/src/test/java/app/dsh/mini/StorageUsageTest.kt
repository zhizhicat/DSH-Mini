package app.dsh.mini

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import app.dsh.mini.engine.RuntimeInstaller
import java.io.File
import java.nio.file.Files

/**
 * 存储占用明细（v125）自检：按目录归类；硬链接只算一次；不存在的目录算 0。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class StorageUsageTest {

    @Test fun sizesAreGroupedAndHardLinksCountedOnce() {
        val l = RuntimeInstaller.layout(File(RuntimeEnvironment.getApplication().cacheDir, "st-${System.nanoTime()}"))
        // 内核 1 MB；bash 里一个 100KB 的程序加 3 个硬链接别名；npm 缓存 2 个各 10KB
        File(l.dshDir, "node_modules/x").mkdirs()
        File(l.dshDir, "node_modules/x/a.js").writeBytes(ByteArray(1 shl 20))
        l.binDir.mkdirs()
        val core = File(l.binDir, "coreutils").apply { writeBytes(ByteArray(100_000)) }
        for (alias in listOf("ls", "cp", "sort")) Files.createLink(File(l.binDir, alias).toPath(), core.toPath())
        l.npmCacheDir.mkdirs()
        repeat(2) { File(l.npmCacheDir, "c$it.tgz").writeBytes(ByteArray(10_000)) }

        val u = RuntimeInstaller.storageUsage(l)
        fun bytes(label: String) = u.items.first { it.label == label }.bytes
        assertEquals(1 shl 20, bytes("DSH 内核"))
        assertEquals(100_000L, bytes("Bash、命令行工具与兼容层"))
        assertEquals(20_000L, bytes("下载缓存（npm、锁文件包）"))
        assertEquals(0L, bytes("工作区"))
        assertEquals(u.items.sumOf { it.bytes }, u.filesTotal)
        assertEquals("1.0 MB", RuntimeInstaller.StorageUsage.mb(1 shl 20))
        assertTrue(RuntimeInstaller.StorageUsage.mb(500) == "0.0 MB")
    }
}
