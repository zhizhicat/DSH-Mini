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
                // 进入运行态（按真实先后：先拿到地址，再切到运行中）。
                // 不经过「启动中」：那会让圆环进入无限旋转动画，模拟环境里的帧循环停不下来
                set(act, "engineUrl", "http://127.0.0.1:8787/?token=abc")
                set(act, "uiState", uiState("Running"))
                val webFrame = act.findViewById<android.widget.FrameLayout>(R.id.web_frame)
                val wv = webFrame.getChildAt(0) as android.webkit.WebView
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofMillis(800))
                // 模拟环境不会自动给新加进来的网页排布局，手动量一遍，网页有了尺寸才会真正加载
                val rootView = act.findViewById<View>(R.id.root)
                rootView.measure(
                    View.MeasureSpec.makeMeasureSpec(rootView.width, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(rootView.height, View.MeasureSpec.EXACTLY),
                )
                rootView.layout(0, 0, rootView.width, rootView.height)
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(2))
                val screenW = act.findViewById<View>(R.id.root).width
                assertEquals("运行中应自动跳到 DSH 页：网页层应在屏内", 0f, webFrame.translationX)
                assertEquals("运行中首页应滑出屏幕", -screenW.toFloat(), act.findViewById<View>(R.id.home_root).translationX)
                // 预热后的正式加载恰好发生一次；之后页面自己改写地址（去 token、路由变化）再刷新界面，不得被重载回目标地址
                shadowOf(Looper.getMainLooper()).idleFor(java.time.Duration.ofSeconds(1))
                val loads = { (webFrame.getChildAt(0) as android.webkit.WebView).url }
                assertTrue("预热后应已加载目标地址", loads()!!.startsWith("http://127.0.0.1:8787/"))
                (webFrame.getChildAt(0) as android.webkit.WebView).loadUrl("http://127.0.0.1:8787/#/chat")
                set(act, "permTick", 1)
                set(act, "configOrigin", "版本清单已更新")
                assertEquals("页面改写地址后，刷新界面不得把网页重载回目标地址", "http://127.0.0.1:8787/#/chat", loads())
                // 关闭引擎：网页层销毁、回首页
                set(act, "uiState", uiState("IdleReady"))
                set(act, "engineUrl", null)
                assertEquals(0, webFrame.childCount)
                assertEquals("引擎退出后应回到首页", 0f, act.findViewById<View>(R.id.home_root).translationX)

                // 各类弹窗开关一次：能弹出、能关闭
                for (flag in listOf("showThemeDialog", "showReinstallDialog", "showClearCredDialog", "showLogDialog", "showDowngradeDialog")) {
                    set(act, flag, true)
                    set(act, flag, false)
                }
                set(act, "lastError", "测试报错")
                set(act, "showErrDialog", true)
                set(act, "showErrDialog", false)
                set(act, "lastError", null)

                // 版本选择弹窗：刷新多次列表不得变长；只能有一个圆钮选中；点圆钮=选中并关闭
                set(act, "versionPicker", "DSH 内核")
                val picker = org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
                assertNotNull("版本选择弹窗应能弹出（版本清单应已加载）", picker)
                assertTrue(picker!!.isShowing)
                run {
                    val list = picker.findViewById<LinearLayout>(R.id.dialog_list)!!
                    val n = list.childCount
                    assertTrue("版本列表应有内容", n > 0)
                    set(act, "permTick", 2)
                    set(act, "configOrigin", "再次刷新")
                    assertEquals("刷新后版本列表不得变长", n, org.robolectric.shadows.ShadowAlertDialog.getLatestAlertDialog()
                        .findViewById<LinearLayout>(R.id.dialog_list)!!.childCount)
                    val radios = (0 until n).map { (list.getChildAt(it) as LinearLayout).getChildAt(0) as android.widget.RadioButton }
                    assertEquals("只能有一项选中", 1, radios.count { it.isChecked })
                    radios[n - 1].performClick()
                    idle()
                    assertTrue("点圆钮后弹窗应关闭", !picker.isShowing)
                }
        }
        controller.pause().stop().destroy()
    }
}
