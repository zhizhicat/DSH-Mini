package app.dsh.mini

import android.Manifest
import android.os.Build
import android.os.Bundle
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import app.dsh.mini.engine.EngineManager
import app.dsh.mini.engine.EngineService
import app.dsh.mini.engine.RuntimeInstaller
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * DSH-Mini 主页（方案 B 状态卡 · 极简黑白 · 跟随系统）。
 * 三态流转：未安装 → 安装中 → 就绪 → 运行中（WebView）。
 */
class MainActivity : ComponentActivity() {

    private enum class UiState {
        NotInstalled, Installing, IdleReady, Starting, Running
    }

    private var uiState by mutableStateOf(UiState.NotInstalled)
    private var progress by mutableStateOf(0f)
    private var stage by mutableStateOf("")
    private var engineUrl by mutableStateOf<String?>(null)
    private var lastError by mutableStateOf<String?>(null)

    private val layout by lazy {
        RuntimeInstaller.layout(File(filesDir, "dsh"))
    }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (Build.VERSION.SDK_INT >= 33) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        uiState = if (RuntimeInstaller.isInstalled(layout)) UiState.IdleReady else UiState.NotInstalled
        setContent { Home() }
    }

    private fun installRuntime() {
        uiState = UiState.Installing
        progress = 0f
        stage = "准备中"
        lastError = null
        lifecycleScope.launch(Dispatchers.IO) {
            val r = RuntimeInstaller.install(
                this@MainActivity, layout,
                { p -> progress = p.toFloat() },
                { s -> stage = s },
            )
            withContext(Dispatchers.Main) {
                if (r.isSuccess) {
                    uiState = UiState.IdleReady
                } else {
                    uiState = UiState.NotInstalled
                    lastError = r.exceptionOrNull()?.message ?: "安装失败"
                }
            }
        }
    }

    private fun startEngine() {
        uiState = UiState.Starting
        lastError = null
        EngineService.start(this)
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { RuntimeInstaller.extractNativeBinding(this@MainActivity, layout) }
            val r = EngineManager.start(
                dshHome = layout.dshHome,
                nodeBin = layout.nodeBin,
                bashBin = layout.bashBin,
                onReady = { url ->
                    runOnUiThread {
                        engineUrl = url
                        uiState = UiState.Running
                    }
                },
                onExit = { code ->
                    runOnUiThread {
                        if (uiState == UiState.Running || uiState == UiState.Starting) {
                            uiState = UiState.IdleReady
                            val errTail = runCatching {
                                File(filesDir, "dsh/tmp/engine.err").readText().trim().takeLast(500)
                            }.getOrDefault("")
                            lastError = "引擎已退出（code $code）" +
                                (if (errTail.isNotEmpty()) "\n----\n$errTail" else "")
                        }
                    }
                },
            )
            if (r.isFailure) {
                withContext(Dispatchers.Main) {
                    uiState = UiState.IdleReady
                    lastError = r.exceptionOrNull()?.message ?: "启动失败"
                }
            }
        }
    }

    private fun stopEngine() {
        EngineManager.stop()
        EngineService.stop(this)
        engineUrl = null
        uiState = UiState.IdleReady
    }

    @Composable
    private fun Home() {
        val dark = isSystemInDarkTheme()
        val bg = if (dark) Color(0xFF000000) else Color(0xFFFFFFFF)
        val fg = if (dark) Color(0xFFFFFFFF) else Color(0xFF000000)
        val card = if (dark) Color(0xFF141414) else Color(0xFFF5F5F5)
        val sub = if (dark) Color(0xFF8A8A8A) else Color(0xFF6E6E6E)
        val btnBg = if (dark) Color(0xFFFFFFFF) else Color(0xFF000000)
        val btnFg = if (dark) Color(0xFF000000) else Color(0xFFFFFFFF)

        if (uiState == UiState.Running && engineUrl != null) {
            WebScreen(engineUrl!!)
            return
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(bg)
                .padding(20.dp),
            verticalArrangement = Arrangement.Top
        ) {
            Text(
                text = "DSH-Mini",
                color = fg,
                fontSize = 26.sp,
                fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 24.dp)
            )
            Spacer(Modifier.height(24.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .background(card, RoundedCornerShape(16.dp))
                    .padding(20.dp)
            ) {
                Column {
                    Text("引擎状态", color = fg, fontSize = 16.sp, fontWeight = FontWeight.Medium)
                    Spacer(Modifier.height(6.dp))
                    val line = when (uiState) {
                        UiState.NotInstalled -> "未安装 · 首次使用需下载运行时"
                        UiState.Installing -> "安装中 · $stage（${(progress * 100).toInt()}%）"
                        UiState.IdleReady -> "就绪 · 点击启动"
                        UiState.Starting -> "启动中…"
                        UiState.Running -> "运行中"
                    }
                    Text(line, color = sub, fontSize = 13.sp)
                    if (uiState == UiState.Installing) {
                        Spacer(Modifier.height(10.dp))
                        LinearProgressIndicator(
                            progress = { progress },
                            modifier = Modifier.fillMaxWidth(),
                            color = fg,
                            trackColor = card,
                        )
                    }
                    if (lastError != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(lastError!!, color = sub, fontSize = 12.sp)
                    }
                }
            }

            Spacer(Modifier.height(16.dp))

            val primary: Pair<String, () -> Unit>? = when (uiState) {
                UiState.NotInstalled -> "安装运行时" to { installRuntime() }
                UiState.IdleReady -> "启动引擎" to { startEngine() }
                UiState.Running -> "回到主界面" to { uiState = UiState.Running }
                else -> null
            }
            if (primary != null) {
                Button(
                    onClick = { primary.second() },
                    enabled = uiState != UiState.Installing && uiState != UiState.Starting,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = btnBg,
                        contentColor = btnFg,
                    ),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(primary.first, fontSize = 15.sp)
                }
            }
            if (uiState == UiState.Running) {
                Spacer(Modifier.height(8.dp))
                Button(
                    onClick = { stopEngine() },
                    colors = ButtonDefaults.buttonColors(containerColor = card, contentColor = sub),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text("停止引擎", fontSize = 15.sp)
                }
            }

            Spacer(Modifier.height(16.dp))
            Text(
                "免 root · 零容器 · 版本自由\n非官方第三方壳 · MIT",
                color = sub,
                fontSize = 12.sp,
                lineHeight = 18.sp
            )
        }
    }

    @Composable
    private fun WebScreen(url: String) {
        var showLog by remember { mutableStateOf(false) }
        var logText by remember { mutableStateOf("") }
        val consoleErrors = remember { mutableListOf<String>() }
        var webViewRef by remember { mutableStateOf<WebView?>(null) }
        fun refreshLog() {
            val tail = runCatching {
                File(layout.dshHome, "tmp/engine.err").readText().takeLast(2000)
            }.getOrDefault("(无 stderr)")
            val jsPart = if (consoleErrors.isEmpty()) "" else "\n==== web console ====\n" + consoleErrors.takeLast(15).joinToString("\n")
            logText = (tail + jsPart).ifBlank { "(空)" }
            logText = "==== 浏览器对照地址（复制到浏览器打开，和 WebView 对照）====\n" + url + "\n\n" + logText
            // WebView View 层物理高度（区分 View 0 高 vs 页面布局塌陷）
            webViewRef?.let {
                logText = "==== View 层 ====\nview.height=${it.height}px view.width=${it.width}px contentHeight=${it.contentHeight}px\n\n" + logText
            }
            // 现场实验：读 dsh 的高度声明 → 注入 100% 链 → 即时回读高度变化
            webViewRef?.evaluateJavascript(
                """
                (function(){
                  var out = {};
                  try {
                    out.htmlInline = document.documentElement.getAttribute('style') || '(无内联style)';
                    out.bodyInline = document.body ? (document.body.getAttribute('style') || '(无内联style)') : '(无body)';
                    out.htmlH = getComputedStyle(document.documentElement).height;
                    out.bodyH = document.body ? getComputedStyle(document.body).height : '?';
                    var root = document.getElementById('root') || document.getElementById('app');
                    out.rootH = root ? getComputedStyle(root).height : '(无root)';
                    var st = document.createElement('style');
                    st.textContent = 'html,body{height:100%!important;min-height:100%!important}'
                      + '#root,#app{height:100%!important;min-height:100%!important}'
                      + 'html{height:100vh!important}';
                    document.head.appendChild(st);
                    out.after = 'html:' + document.documentElement.offsetHeight
                      + ' body:' + (document.body ? document.body.offsetHeight : -1)
                      + ' root:' + (root ? root.offsetHeight : -1);
                    var frame = root && root.querySelector('[class*="frame"]');
                    if (frame) { var r = frame.getBoundingClientRect(); out.frame = Math.round(r.width) + 'x' + Math.round(r.height); }
                  } catch (e) { out.err = String(e); }
                  return JSON.stringify(out);
                })();
                """.trimIndent(),
            ) { v -> logText = logText + "\n==== 注入实验 ====\n" + v }
        }
        Box(Modifier.fillMaxSize()) {
        AndroidView(
            factory = { ctx ->
                WebView(ctx).apply {
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    // 不开 wide viewport：wide + 无原生 meta 的组合会让 WebView 的
                    // 初始包含块（ICB）高度计算异常（vh/100% 全解析为 0）
                    settings.useWideViewPort = false
                    settings.loadWithOverviewMode = false
                    settings.builtInZoomControls = true
                    settings.displayZoomControls = false
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            // 视口注入 + 延迟深度诊断：UI 文本/结构/可见性/视口
                            view.evaluateJavascript(
                                """
                                (function(){
                                  try {
                                    var m = document.querySelector('meta[name="viewport"]');
                                    if (!m) {
                                      m = document.createElement('meta');
                                      m.name = 'viewport';
                                      m.content = 'width=device-width, initial-scale=1';
                                      (document.head || document.documentElement).appendChild(m);
                                    }
                                    // 修复高度链兜底（标准 100% 链）
                                    var st = document.createElement('style');
                                    st.textContent = 'html,body,#root,#app{height:100%!important;min-height:100%!important}';
                                    (document.head || document.documentElement).appendChild(st);
                                    // 核心补丁：本机 WebView 的样式表视口单位求值异常
                                    // （100vh/100% 解析为 0，v24-v25 实验定案），但内联 px
                                    // 完全正常（色块实验）。用 JS 直接写内联 px 高度，
                                    // 顶层有了具体高度后，下方所有 height:100% 链自然恢复。
                                    window.__dshFixH = function(){
                                      try {
                                        var h = window.innerHeight;
                                        if (!h || h < 100) return;
                                        var root = document.getElementById('root') || document.getElementById('app');
                                        if (!root) return;
                                        document.documentElement.style.setProperty('height', h + 'px', 'important');
                                        if (document.body) document.body.style.setProperty('height', h + 'px', 'important');
                                        root.style.setProperty('height', h + 'px', 'important');
                                        root.style.setProperty('min-height', h + 'px', 'important');
                                        // 主 frame 兜底：若其 height:100% 仍解析为 0，直接内联 px
                                        var f = root.querySelector('[class*="frame"]');
                                        if (f && f.offsetHeight < 10) {
                                          f.style.setProperty('height', h + 'px', 'important');
                                        }
                                      } catch (e) {}
                                    };
                                    window.__dshFixH();
                                    window.addEventListener('resize', function(){ setTimeout(window.__dshFixH, 60); });
                                    setTimeout(window.__dshFixH, 2000);
                                    setTimeout(window.__dshFixH, 6000);
                                    // ICB 卡死保险：页面加载完但 html 高度仍为 0 且物理视口正常
                                    // → 自动重载一次（localStorage 防循环）
                                    setTimeout(function(){
                                      try {
                                        if (document.documentElement.offsetHeight === 0 && window.innerHeight > 0
                                            && !window.localStorage.getItem('dshIcbReload')) {
                                          window.localStorage.setItem('dshIcbReload', '1');
                                          window.location.reload();
                                        }
                                      } catch (e) {}
                                    }, 1500);
                                  } catch (e) {}
                                  setTimeout(function(){
                                    var out = {};
                                    try {
                                      out.vw = window.innerWidth + 'x' + window.innerHeight;
                                      var root = document.getElementById('root') || document.getElementById('app') || document.body;
                                      out.rootKids = root ? root.children.length : -1;
                                      // 主界面可见元素的几何信息（找排版塌陷层）
                                      var vis = [];
                                      var els = root.querySelectorAll('*');
                                      for (var i = 0; i < els.length && vis.length < 14; i++) {
                                        var el = els[i];
                                        var r = el.getBoundingClientRect();
                                        if (r.width < 2 && r.height < 2) continue;
                                        var cs = getComputedStyle(el);
                                        vis.push(el.tagName + '.' + String(el.className || '').split(' ')[0].slice(0, 24)
                                          + ' [' + Math.round(r.x) + ',' + Math.round(r.y) + ' ' + Math.round(r.width) + 'x' + Math.round(r.height) + ']'
                                          + ' ' + cs.position + ' fz=' + cs.fontSize);
                                      }
                                      out.vis = vis.length ? vis.join(' | ') : '(无可见元素)';
                                      // html/body/#root 高度链
                                      out.chain = ['html:' + document.documentElement.offsetHeight,
                                        'body:' + (document.body ? document.body.offsetHeight : -1),
                                        'root:' + (root ? root.offsetHeight : -1)].join(' ');
                                      var main = root && root.firstElementChild;
                                      if (main) {
                                        var cs = getComputedStyle(main);
                                        out.main = main.tagName + ' display=' + cs.display + ' h=' + main.offsetHeight;
                                      }
                                    } catch (e) { out.err = String(e); }
                                    window.AndroidDiag = JSON.stringify(out);
                                  }, 4000);
                                })();
                                """.trimIndent(),
                                null,
                            )
                        }
                        override fun onReceivedError(view: WebView, req: android.webkit.WebResourceRequest, err: android.webkit.WebResourceError) {
                            consoleErrors.add("load: ${err.description} ${req.url}")
                        }
                    }
                    // 页面 JS 报错收集 + Toast（诊断用）
                    var toastCount = 0
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                            if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                consoleErrors.add("js: ${message.message().take(300)}")
                                if (toastCount < 3) {
                                    toastCount++
                                    android.widget.Toast.makeText(
                                        ctx,
                                        "web: ${message.message().take(180)}",
                                        android.widget.Toast.LENGTH_LONG,
                                    ).show()
                                }
                            }
                            return true
                        }
                    }
                    // 关键修复：等 View 有尺寸后再首次加载。WebView 在 0 高时加载页面
                    // 会把内部视口（ICB）高度卡死在 0，之后即使 View 撑起来也不刷新，
                    // 导致 html 的 height:100% 一路解析为 0（v24 实验定案）。
                    fun loadWhenSized(w: WebView, target: String, tries: Int) {
                        if (w.height > 0) { w.loadUrl(target); return }
                        if (tries <= 0) { w.loadUrl(target); return }
                        w.postDelayed({ loadWhenSized(w, target, tries - 1) }, 60)
                    }
                    post { loadWhenSized(this, url, 50) }
                    webViewRef = this
                }
            },
            modifier = Modifier.fillMaxSize(),
            // 只在页面不在目标地址时加载：Compose 重组时反复 loadUrl 会把
            // dsh 界面重置回 "Loading plugins…" 加载画面（v15 黑屏卡死的根源）
            update = { w ->
                val cur = w.url
                val notLoaded = cur == null || cur == "about:blank" || !cur.startsWith(url.substringBefore("&token="))
                if (w.height > 0 && notLoaded) {
                    w.loadUrl(url)
                }
            }
        )
        // 引擎日志入口：运行态右上角小按钮
        Button(
            onClick = { refreshLog(); showLog = true },
            modifier = Modifier.align(Alignment.TopEnd).padding(8.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = Color(0x66000000),
                contentColor = Color(0xFFFFFFFF),
            ),
            contentPadding = androidx.compose.foundation.layout.PaddingValues(horizontal = 12.dp, vertical = 4.dp),
        ) { Text("LOG", fontSize = 12.sp) }
        }
        if (showLog) {
            AlertDialog(
                onDismissRequest = { showLog = false },
                confirmButton = { TextButton(onClick = { showLog = false }) { Text("关闭") } },
                title = { Text("引擎日志") },
                text = {
                    Text(
                        logText,
                        fontSize = 11.sp,
                        modifier = Modifier.verticalScroll(rememberScrollState()).height(420.dp),
                    )
                },
            )
        }
    }
}
