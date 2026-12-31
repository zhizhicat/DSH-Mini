package app.dsh.mini

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import app.dsh.mini.engine.RuntimeInstaller
import app.dsh.mini.engine.RuntimePatch
import java.io.File

/**
 * DSH 补丁（v124）自检：补丁状态按手机上的文件判断（没装内核 / 内核没有文档组件 / 没装引擎 / 已装且同系列 / 不同系列）；
 * 补装用的包名按引擎主包的主次版本号选同系列。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class RuntimePatchTest {

    private fun layout() = RuntimeInstaller.layout(File(RuntimeEnvironment.getApplication().cacheDir, "rt-${System.nanoTime()}"))

    private fun put(l: RuntimeInstaller.Layout, name: String, version: String) {
        val dir = File(l.dshDir, "node_modules/$name")
        dir.mkdirs()
        File(dir, "package.json").writeText(JSONObject().put("name", name).put("version", version).toString())
    }

    @Test fun stateFollowsFilesOnPhone() {
        val l = layout()
        // 没装内核
        assertEquals(RuntimePatch.State(applicable = false, installedVersion = null, matchesInstalled = false), RuntimePatch.state(l))
        // 0.2.x 内核：没有引擎主包
        put(l, "@deepseek-ai/dsh", "0.2.2-rc.5")
        assertFalse(RuntimePatch.state(l).applicable)
        // 0.3.x 内核：有主包、没装引擎
        put(l, RuntimePatch.HOST_PACKAGE, "0.2.5")
        val s = RuntimePatch.state(l)
        assertTrue(s.applicable)
        assertNull(s.installedVersion)
        assertFalse(s.upToDate)
        // 装了同系列引擎
        put(l, RuntimePatch.WASM_PACKAGE, "0.2.4")
        assertTrue(RuntimePatch.state(l).upToDate)
        assertEquals("0.2.4", RuntimePatch.state(l).installedVersion)
        // 装的是别的系列：算已装但需要重新下载
        put(l, RuntimePatch.WASM_PACKAGE, "0.3.1")
        val m = RuntimePatch.state(l)
        assertEquals("0.3.1", m.installedVersion)
        assertFalse(m.upToDate)
    }

    @Test fun installSpecPicksSameSeries() {
        assertEquals("@deepseek-ai/libreoffice-kit-wasm@~0.2.0", RuntimePatch.installSpec("0.2.5"))
        assertEquals("@deepseek-ai/libreoffice-kit-wasm@~0.3.0", RuntimePatch.installSpec("0.3.1"))
        assertNull(RuntimePatch.installSpec("rc"))
    }
}
