package app.dsh.mini

import android.os.Looper
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import org.robolectric.Robolectric
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

/**
 * 启动冒烟测试：在电脑上模拟安卓把 MainActivity 真正跑起来（加载布局、首轮刷新、翻页、
 * 进入运行态建网页层、弹窗、退出运行态），任何一步抛异常都算失败。
 * 目的：没有真机时，交付前至少确认「打开不闪退、主流程不崩」。
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class LaunchSmokeTest {

    private fun idle() = shadowOf(Looper.getMainLooper()).idle()

    /** 界面状态字段是委托属性：取到字段上的委托对象，直接调用它的 setValue（与真实赋值走同一条路：赋值即刷新） */
    private fun set(act: MainActivity, name: String, value: Any?) {
        val f = MainActivity::class.java.getDeclaredField(name + "\$delegate").apply { isAccessible = true }
        val delegate = f.get(act)!!
        val m = delegate.javaClass.getDeclaredMethod("setValue", Any::class.java, kotlin.reflect.KProperty::class.java, Any::class.java)
            .apply { isAccessible = true }
        val anyProperty = object : Any() { val p = 0 }::p
        m.invoke(delegate, act, anyProperty, value)
        idle()
    }

    private fun uiState(name: String): Any =
        MainActivity::class.java.getDeclaredClasses().first { it.simpleName == "UiState" }.enumConstants.first { (it as Enum<*>).name == name }

    private fun text(act: MainActivity, id: Int) = act.findViewById<TextView>(id).text.toString()

    @Test
    fun launchNavigateRunAndDialogs() {
        val controller = Robolectric.buildActivity(MainActivity::class.java).setup()
        run {
            val act = controller.get()
                idle()
                // 启动：标题、圆环文字、主按钮、底栏四个按钮都在
                assertEquals("首页", text(act, R.id.home_title))
                assertNotNull(act.findViewById<View>(R.id.ring))
                assertTrue(text(act, R.id.primary_btn).isNotEmpty())
                assertEquals(listOf("首页", "DSH", "设置", "隐藏底栏"),
                    listOf(R.id.nav_home_label, R.id.nav_dsh_label, R.id.nav_settings_label, R.id.nav_hide_label).map { text(act, it) })

                // 底栏：引擎未启动时点 DSH 只提示，不翻页
                act.findViewById<View>(R.id.nav_dsh).performClick(); idle()
                // 翻到设置页：六个入口
                act.findViewById<View>(R.id.nav_settings).performClick(); idle()
                val root = act.findViewById<LinearLayout>(R.id.settings_root)
                val labels = ArrayList<String>()
                fun walk(v: View) {
                    if (v is TextView) labels.add(v.text.toString())
                    if (v is android.view.ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
                }
                walk(root)
                assertTrue(labels.containsAll(listOf("通用", "主题", "权限", "运行时", "诊断", "关于")))

                // 收起底栏：收起后高度不变、宽度缩成与高度相等（圆环）；点圆环展开后宽度恢复
                val bar = act.findViewById<View>(R.id.nav_bar)
                val h0 = bar.height
                val w0 = bar.width
                assertTrue(h0 > 0 && w0 > h0)
                act.findViewById<View>(R.id.nav_hide).performClick()
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(800))
                assertEquals("收起后高度不应变化", h0, bar.height)
                assertEquals("收起后应为圆环", h0, bar.layoutParams.width)
                act.findViewById<View>(R.id.nav_cover).performClick()
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(800))
                assertEquals("展开后宽度应恢复", w0, bar.layoutParams.width)

                // 进入运行态：建网页层、自动跳到 DSH 页、底栏收起
                set(act, "uiState", uiState("Running"))
                set(act, "engineUrl", "http://127.0.0.1:8787/?token=abc")
                assertNotNull(act.findViewById<android.widget.FrameLayout>(R.id.web_frame).getChildAt(0))
                idle()
                // 关闭引擎：网页层销毁、回首页
                set(act, "uiState", uiState("IdleReady"))
                set(act, "engineUrl", null)
                assertEquals(0, act.findViewById<android.widget.FrameLayout>(R.id.web_frame).childCount)

                // 各类弹窗开关一次：能弹出、能关闭
                for (flag in listOf("showThemeDialog", "showReinstallDialog", "showClearCredDialog", "showLogDialog", "showDowngradeDialog")) {
                    set(act, flag, true)
                    set(act, flag, false)
                }
                set(act, "lastError", "测试报错")
                set(act, "showErrDialog", true)
                set(act, "showErrDialog", false)
                set(act, "lastError", null)
        }
        controller.pause().stop().destroy()
    }
}
