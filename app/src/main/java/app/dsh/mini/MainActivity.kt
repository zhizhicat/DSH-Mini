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
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.heightIn
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.withStyle
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.clickable
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.layout.size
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
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.key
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
import kotlinx.coroutines.delay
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
        // edge-to-edge：内容延伸到状态栏/导航栏底下占满全屏
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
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
        // npm install 段无真实进度信号（--loglevel error 不输出进度）：
        // 从 60% 起按时间渐近爬向 95%，完成时由 install 回调精确置 100%
        lifecycleScope.launch(Dispatchers.Main) {
            while (uiState == UiState.Installing) {
                if (stage.startsWith("安装 DSH 内核") && progress < 0.95f) {
                    progress += (0.95f - progress) * 0.02f
                }
                delay(150)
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
        var page by remember { mutableIntStateOf(0) }
        val ctx = LocalContext.current

        // 引擎启动成功自动进 DSH 页；引擎退出后从 DSH 页回落首页
        LaunchedEffect(uiState, engineUrl) {
            if (uiState == UiState.Running && engineUrl != null) {
                page = 1
            } else if (page == 1) {
                page = 0
            }
        }

        Box(Modifier.fillMaxSize().background(bg)) {
        when (page) {
            1 -> if (uiState == UiState.Running && engineUrl != null) {
                WebScreen(engineUrl!!)
            }
            2 -> {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .statusBarsPadding()
                        .navigationBarsPadding()
                        .padding(20.dp)
                        .padding(bottom = 96.dp),
                    verticalArrangement = Arrangement.Top
                ) {
                    Text("设置", color = fg, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "占位中——未来功能在这里生长：\n\n主题与外观\n引擎行为（自动重启 / 启动直达）\n运行时管理（node / dsh 版本）\n日志与诊断\n关于",
                        color = sub,
                        fontSize = 13.sp,
                        lineHeight = 22.sp
                    )
                }
            }
            else -> {
        var showErrDialog by remember { mutableStateOf(false) }
        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(bg)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(20.dp)
                .padding(bottom = 96.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Spacer(Modifier.height(10.dp))
            // 标题：顶部水平居中、加粗、离顶部留一点间距
            Text("首页", color = fg, fontSize = 18.sp, fontWeight = FontWeight.Bold)
            // 环+按钮组整体偏上：标题下方间距明显但不突兀
            Spacer(Modifier.height(26.dp))

            val ringBg = if (dark) Color(0xFF26282C) else Color(0xFFE3E3E3)
            val okColor = Color(0xFF61AB83)
            val badColor = Color(0xFFE0524D)
            val runColor = Color(0xFF5C7C99)

            // 环心主文本 / 副文本（安装中为灰色小字百分比）/ 环颜色
            val ringLabel = when (uiState) {
                UiState.NotInstalled -> "未安装"
                UiState.Installing -> "安装中"
                UiState.Starting -> "启动中"
                UiState.Running -> "运行中"
                else -> if (lastError != null) "异常" else "未启动"
            }
            val ringSub: String? = if (uiState == UiState.Installing) "${(progress * 100).toInt()}%" else null
            val ringColor = when (uiState) {
                UiState.NotInstalled -> ringBg
                UiState.Installing -> runColor
                UiState.Starting, UiState.Running -> okColor
                else -> if (lastError != null) badColor else okColor
            }

            // 状态圆环：120dp，环厚 10dp
            val spin = rememberInfiniteTransition(label = "spin").animateFloat(
                initialValue = 0f,
                targetValue = 360f,
                animationSpec = infiniteRepeatable(tween(1100, easing = LinearEasing)),
                label = "spinAngle",
            )
            Box(contentAlignment = Alignment.Center) {
                Canvas(Modifier.size(120.dp)) {
                    val strokeW = 10.dp.toPx()
                    val topLeft = Offset(strokeW / 2, strokeW / 2)
                    val arcSize = Size(size.width - strokeW, size.height - strokeW)
                    // 底环
                    drawArc(
                        ringBg, 0f, 360f, false, topLeft, arcSize,
                        style = Stroke(strokeW, cap = StrokeCap.Round),
                    )
                    when {
                        // 安装中：弧随真实进度填充
                        uiState == UiState.Installing -> drawArc(
                            ringColor, -90f, 360f * progress.coerceIn(0f, 1f), false, topLeft, arcSize,
                            style = Stroke(strokeW, cap = StrokeCap.Round),
                        )
                        // 启动中：旋转弧
                        uiState == UiState.Starting -> rotate(spin.value) {
                            drawArc(
                                okColor, -90f, 90f, false, topLeft, arcSize,
                                style = Stroke(strokeW, cap = StrokeCap.Round),
                            )
                        }
                        // 其余静态色环（未安装为空灰环）
                        uiState != UiState.NotInstalled -> drawArc(
                            ringColor, 0f, 360f, false, topLeft, arcSize,
                            style = Stroke(strokeW, cap = StrokeCap.Round),
                        )
                    }
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text(ringLabel, color = fg, fontSize = 15.sp)
                    if (ringSub != null) {
                        Spacer(Modifier.height(2.dp))
                        Text(ringSub, color = sub, fontSize = 12.sp)
                    }
                }
            }

            // 异常时环下小字提示，点击看详情
            if (lastError != null && uiState != UiState.Installing && uiState != UiState.Starting) {
                Spacer(Modifier.height(14.dp))
                Text(
                    lastError!!.lineSequence().firstOrNull() ?: "",
                    color = sub,
                    fontSize = 12.sp,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth(0.86f)
                        .clip(RoundedCornerShape(8.dp))
                        .clickable { showErrDialog = true },
                )
            }

            Spacer(Modifier.height(22.dp))

            val primary: Pair<String, () -> Unit> = when (uiState) {
                UiState.NotInstalled -> "安装运行时" to { installRuntime() }
                UiState.IdleReady -> "启动引擎" to { startEngine() }
                UiState.Running -> "关闭引擎" to { stopEngine() }
                UiState.Installing -> "安装运行时" to { }
                UiState.Starting -> "启动引擎" to { }
            }
            Button(
                onClick = { primary.second() },
                enabled = uiState != UiState.Installing && uiState != UiState.Starting,
                colors = ButtonDefaults.buttonColors(
                    containerColor = btnBg,
                    contentColor = btnFg,
                ),
                modifier = Modifier
                    .fillMaxWidth(2f / 3f)
            ) {
                Text(primary.first, fontSize = 15.sp)
            }
        }
        if (showErrDialog && lastError != null) {
            AlertDialog(
                onDismissRequest = { showErrDialog = false },
                confirmButton = { TextButton(onClick = { showErrDialog = false }) { Text("关闭") } },
                title = { Text("异常详情") },
                text = {
                    Text(
                        lastError!!,
                        fontSize = 11.sp,
                        modifier = Modifier.verticalScroll(rememberScrollState()).height(320.dp),
                    )
                },
            )
        }
        }
        }

        // 底部导航：胶囊容器居中，三按钮等距，左右间隔严格对称
        Row(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .navigationBarsPadding()
                .padding(bottom = 12.dp)
                .background(if (dark) Color(0xF217181B) else Color(0xF2F2F2F2), RoundedCornerShape(999.dp))
                .padding(horizontal = 10.dp, vertical = 6.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            NavItem(0, "首页", NavIcon.Home, page == 0, dark) { p ->
                page = p
            }
            NavItem(1, "DSH", NavIcon.Term, page == 1, dark) { p ->
                if (uiState != UiState.Running || engineUrl == null) {
                    android.widget.Toast.makeText(ctx, "引擎未启动 · 请先在首页启动", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    page = p
                }
            }
            NavItem(2, "设置", NavIcon.Tune, page == 2, dark) { p ->
                page = p
            }
        }
        }
    }

    private enum class NavIcon { Home, Term, Tune }

    @Composable
    private fun NavItem(idx: Int, label: String, icon: NavIcon, selected: Boolean, dark: Boolean, onClick: (Int) -> Unit) {
        val sub = if (dark) Color(0xFF8A8A8A) else Color(0xFF6E6E6E)
        val selBg = if (dark) Color.White else Color.Black
        val selFg = if (dark) Color.Black else Color.White
        val stroke = if (selected) selFg else sub
        Column(
            modifier = Modifier
                .clip(RoundedCornerShape(999.dp))
                .background(if (selected) selBg else Color.Transparent)
                .clickable { onClick(idx) }
                .padding(horizontal = 16.dp, vertical = 6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Canvas(Modifier.size(17.dp)) {
                val s = size.width / 24f
                fun pt(x: Float, y: Float) = Offset(x * s, y * s)
                when (icon) {
                    NavIcon.Home -> {
                        // 房子
                        val path = Path().apply {
                            moveTo(3f * s, 10.5f * s)
                            lineTo(12f * s, 3f * s)
                            lineTo(21f * s, 10.5f * s)
                            lineTo(21f * s, 21f * s)
                            lineTo(3f * s, 21f * s)
                            close()
                        }
                        drawPath(path, stroke, style = Stroke(width = 2.dp.toPx()))
                    }
                    NavIcon.Term -> {
                        // 终端
                        val rRect = RoundRect(rect = Rect(3f * s, 4f * s, 21f * s, 20f * s), cornerRadius = CornerRadius(2f * s, 2f * s))
                        drawPath(Path().apply { addRoundRect(rRect) }, stroke, style = Stroke(width = 2.dp.toPx()))
                        drawPath(Path().apply {
                            moveTo(7f * s, 9f * s); lineTo(11f * s, 12f * s); lineTo(7f * s, 15f * s)
                        }, stroke, style = Stroke(width = 2.dp.toPx()))
                        drawLine(stroke, pt(13f, 15f), pt(17f, 15f), strokeWidth = 2.dp.toPx())
                    }
                    NavIcon.Tune -> {
                        // 滑杆
                        drawLine(stroke, pt(4f, 8f), pt(14f, 8f), strokeWidth = 2.dp.toPx())
                        drawLine(stroke, pt(18f, 8f), pt(20f, 8f), strokeWidth = 2.dp.toPx())
                        drawCircle(stroke, radius = 2f * s, center = Offset(16f * s, 8f * s), style = Stroke(width = 2.dp.toPx()))
                        drawLine(stroke, pt(4f, 16f), pt(6f, 16f), strokeWidth = 2.dp.toPx())
                        drawLine(stroke, pt(10f, 16f), pt(20f, 16f), strokeWidth = 2.dp.toPx())
                        drawCircle(stroke, radius = 2f * s, center = Offset(8f * s, 16f * s), style = Stroke(width = 2.dp.toPx()))
                    }
                }
            }
            Text(label, fontSize = 9.sp, color = if (selected) selFg else sub)
        }
    }

    @Composable
    private fun WebScreen(url: String) {
        var showLog by remember { mutableStateOf(false) }
        var logText by remember { mutableStateOf("") }
        val consoleErrors = remember { mutableListOf<String>() }
        var webViewRef by remember { mutableStateOf<WebView?>(null) }
        // 布局坏道自愈：页面加载后 html 高度仍为 0（本机 WebView 初始包含块
        // 卡死）→ 通知 Kotlin 整个销毁重建 WebView 并重载（Soodok 自愈思路）
        var recreateKey by remember { mutableStateOf(0) }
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
            // 只读诊断：不动 CSS、不动 DOM
            webViewRef?.evaluateJavascript(
                """
                (function(){
                  var out = {};
                  try {
                    var root = document.getElementById('root') || document.getElementById('app');
                    out.chain = 'html:' + document.documentElement.offsetHeight
                      + ' body:' + (document.body ? document.body.offsetHeight : -1)
                      + ' root:' + (root ? root.offsetHeight : -1);
                    var frame = root && root.querySelector('[class*="frame"]');
                    if (frame) { var r = frame.getBoundingClientRect(); out.frame = Math.round(r.width) + 'x' + Math.round(r.height); }
                  } catch (e) { out.err = String(e); }
                  return JSON.stringify(out);
                })();
                """.trimIndent(),
            ) { v -> logText = logText + "\n==== 实时高度 ====\n" + v }
        }
        Box(
            Modifier
                .fillMaxSize()
                .background(Color(0xFF000000))
                .statusBarsPadding()
                .navigationBarsPadding()
        ) {
        key(recreateKey) {
        AndroidView(
            factory = { ctx ->
                // 原生 FrameLayout 包裹：不让 WebView 直接暴露在 Compose 测量下。
                // 已知问题类别：WebView 测量高度链路异常时，Android 给页面的
                // 布局视口高度为 0（CSS 100%/vh 全解析为 0，JS innerHeight 正常），
                // 与 Soodok（纯原生 View 层级）的差异点即在此。
                android.widget.FrameLayout(ctx).apply {
                    layoutParams = android.view.ViewGroup.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    val wv = WebView(ctx).apply {
                        settings.javaScriptEnabled = true
                        settings.domStorageEnabled = true
                        settings.useWideViewPort = false
                        settings.loadWithOverviewMode = false
                        settings.builtInZoomControls = true
                        settings.displayZoomControls = false
                        addJavascriptInterface(object {
                            @android.webkit.JavascriptInterface
                            fun onLayoutBroken() {
                                // 上限 2 次重建，防无限循环
                                post { if (recreateKey < 2) recreateKey++ }
                            }
                        }, "DshMini")
                        webViewClient = object : WebViewClient() {
                            override fun onPageFinished(view: WebView, url: String) {
                                if (url.startsWith("data:")) return  // 预热页不算
                                // 零注入原则：不动 CSS、不动 DOM。仅读取诊断 + 坏道检测。
                                view.evaluateJavascript(
                                    """
                                    (function(){
                                      setTimeout(function(){
                                        var out = {};
                                        try {
                                          out.vw = window.innerWidth + 'x' + window.innerHeight;
                                          var root = document.getElementById('root') || document.getElementById('app') || document.body;
                                          out.rootKids = root ? root.children.length : -1;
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
                                          out.chain = ['html:' + document.documentElement.offsetHeight,
                                            'body:' + (document.body ? document.body.offsetHeight : -1),
                                            'root:' + (root ? root.offsetHeight : -1)].join(' ');
                                          if (document.documentElement.offsetHeight === 0
                                              && window.innerHeight > 0 && window.DshMini) {
                                            window.DshMini.onLayoutBroken();
                                          }
                                        } catch (e) { out.err = String(e); }
                                        window.AndroidDiag = JSON.stringify(out);
                                      }, 2500);
                                    })();
                                    """.trimIndent(),
                                    null,
                                )
                            }
                            override fun onReceivedError(view: WebView, req: android.webkit.WebResourceRequest, err: android.webkit.WebResourceError) {
                                consoleErrors.add("load: ${err.description} ${req.url}")
                            }
                        }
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
                        // Soodok 式预热：用真实尺寸的占位页（about:blank 不走正常
                        // 视口初始化），让 Blink 在正确尺寸下完成 ICB 初始化
                        loadData(
                            "<!DOCTYPE html><html><body style='height:100vh;margin:0'>warmup</body></html>",
                            "text/html", "utf-8",
                        )
                        // 等 View 有尺寸且预热完成后加载真正的 WebUI
                        fun loadWhenSized(w: WebView, target: String, tries: Int) {
                            if (w.height > 0) {
                                // 显式把测得的物理高度钉死到 WebView 的布局参数上，
                                // 绕开 Compose 测量链对 WebView 的间接影响
                                (w.layoutParams as? android.widget.FrameLayout.LayoutParams)?.let { lp ->
                                    if (lp.height != w.height) lp.height = w.height
                                }
                                w.requestLayout()
                                w.postDelayed({ w.loadUrl(target) }, 120)
                                return
                            }
                            if (tries <= 0) { w.loadUrl(target); return }
                            w.postDelayed({ loadWhenSized(w, target, tries - 1) }, 60)
                        }
                        post { loadWhenSized(this, url, 50) }
                        webViewRef = this
                    }
                    addView(wv, android.widget.FrameLayout.LayoutParams(
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                        android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                    ))
                }
            },
            modifier = Modifier.fillMaxSize().padding(bottom = 68.dp),
            // 只在页面不在目标地址时加载：Compose 重组时反复 loadUrl 会把
            // dsh 界面重置回 "Loading plugins…" 加载画面（v15 黑屏卡死的根源）
            update = { _ ->
                // factory 的顶层 View 是 FrameLayout，真正的加载都走 webViewRef
                val wv = webViewRef
                if (wv != null) {
                    val cur = wv.url
                    val notLoaded = cur == null || cur.startsWith("data:") || cur == "about:blank" ||
                        !cur.startsWith(url.substringBefore("&token="))
                    if (wv.height > 0 && notLoaded) {
                        wv.loadUrl(url)
                    }
                }
            }
        )
        }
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
