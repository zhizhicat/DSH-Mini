package app.dsh.mini

import android.Manifest
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.PowerManager
import android.provider.Settings
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.BackHandler
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.foundation.layout.width
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.border
import androidx.compose.animation.core.Animatable
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.runtime.rememberCoroutineScope
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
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
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.zIndex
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
import androidx.compose.material3.LocalMinimumInteractiveComponentSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.RowScope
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
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.lifecycleScope
import app.dsh.mini.engine.EngineManager
import app.dsh.mini.engine.EngineService
import app.dsh.mini.engine.RuntimeConfig
import app.dsh.mini.engine.RuntimeInstaller
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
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
    /** 上次全量安装没装完就退出了 App：首页显示「未完成 / 继续安装运行时」 */
    private var pendingInstall by mutableStateOf(false)
    private var progress by mutableStateOf(0f)
    private var stage by mutableStateOf("")
    private var engineUrl by mutableStateOf<String?>(null)
    private var lastError by mutableStateOf<String?>(null)
    private var showErrDialog by mutableStateOf(false)
    /** 冷启动时发现运行时包需要更新：先弹窗，用户确认后才下载（v110 起）。null = 没有待确认的更新 */
    private var pendingBundleUpgrade by mutableStateOf<RuntimeInstaller.Selection?>(null)
    // 设置项：启动成功后自动进入 DSH 界面（默认开）
    private var autoEnter by mutableStateOf(true)
    // 远程配置（版本清单与下载源）：启动先用缓存/内置，后台三路竞速拉新；origin 记录当前清单的来路（页面底部展示）
    private var appConfig by mutableStateOf<RuntimeConfig.Config?>(null)
    private var configOrigin by mutableStateOf("")
    private var configChecking by mutableStateOf(false)
    // 各下载源的最近一次测速结果（源地址 → 毫秒，null = 不通），与配置里的源一一对应
    private var probeLatency by mutableStateOf<Map<String, Long?>>(emptyMap())
    private var probing by mutableStateOf(false)
    // 「下载源与版本」页选中的版本（内存态，选中即刷新；持久值在 SharedPreferences，启动时读入）
    private var pickedNode by mutableStateOf<String?>(null)
    private var pickedDsh by mutableStateOf<String?>(null)
    // 「下载源与版本」页就地下载：结果状态（成功/失败文案，回到该页可见）。
    // 下载过程本身跳回首页用状态圆环展示（复用 Installing 态的 progress/stage）
    private var dlStatus by mutableStateOf<String?>(null)
    // 自增即请求跳回首页：下载页点「下载」后到主页看圆环进度
    private var jumpToHome by mutableIntStateOf(0)
    // 下载完成后自增，触发设置页重读本地运行时版本
    private var verTick by mutableIntStateOf(0)
    // 主题：light=白色，dark=黑色，system=跟随系统深夜模式
    private var themeMode by mutableStateOf("system")

    private val layout by lazy {
        RuntimeInstaller.layout(filesDir)
    }

    private val notifPermission =
        registerForActivityResult(ActivityResultContracts.RequestPermission()) {}

    // ---- 设置页「权限」：存储 / 所有文件（仅用户点按时申请，启动时不弹） ----
    private val storagePermission =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
            // 被拒且系统不再弹窗（"拒绝且不再询问"）时，改去应用详情页让用户手动开
            val denied = result.filterValues { !it }.keys
            if (denied.isNotEmpty() && denied.none { shouldShowRequestPermissionRationale(it) }) openAppSettings()
        }

    /** 设置页重新可见时自增，权限行据此重查状态（从系统设置返回后立即变成"已开启"） */
    private var permTick by mutableIntStateOf(0)

    // ---- 网页里的文件选择（<input type="file">）：转交系统文件选择器 ----
    private var fileChooserCallback: android.webkit.ValueCallback<Array<Uri>>? = null
    private val fileChooser = registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
        val callback = fileChooserCallback ?: return@registerForActivityResult
        fileChooserCallback = null
        val data = result.data
        val uris = when {
            result.resultCode != RESULT_OK -> null
            // 多选：系统把每个文件放在 clipData 里
            data?.clipData != null -> Array(data.clipData!!.itemCount) { data.clipData!!.getItemAt(it).uri }
            data?.data != null -> arrayOf(data.data!!)
            else -> null
        }
        callback.onReceiveValue(uris)
    }

    override fun onResume() {
        super.onResume()
        permTick++
    }

    private fun hasPermission(p: String) =
        ContextCompat.checkSelfPermission(this, p) == PackageManager.PERMISSION_GRANTED

    /** 存储：Android 13+ 照片视频与音频都要给；更早系统看 READ_EXTERNAL_STORAGE */
    private fun storageGranted(): Boolean =
        if (Build.VERSION.SDK_INT >= 33) {
            hasPermission(Manifest.permission.READ_MEDIA_IMAGES) &&
                hasPermission(Manifest.permission.READ_MEDIA_VIDEO) &&
                hasPermission(Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            hasPermission(Manifest.permission.READ_EXTERNAL_STORAGE)
        }

    /** 所有文件：Android 11+ 的独立开关，不走普通授权弹窗 */
    private fun allFilesGranted(): Boolean =
        Build.VERSION.SDK_INT >= 30 && Environment.isExternalStorageManager()

    private fun startSettings(intent: Intent): Boolean =
        runCatching { startActivity(intent); true }.getOrDefault(false)

    private fun openAppSettings() {
        startSettings(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
    }

    /** 存储权限：先走系统授权弹窗（一次点按即可）；已开启时点按进入应用详情页便于查看或关闭 */
    private fun requestStorage() {
        val wanted = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.READ_MEDIA_IMAGES, Manifest.permission.READ_MEDIA_VIDEO, Manifest.permission.READ_MEDIA_AUDIO)
        } else {
            arrayOf(Manifest.permission.READ_EXTERNAL_STORAGE)
        }
        val missing = wanted.filter { !hasPermission(it) }
        if (missing.isEmpty()) {
            openAppSettings()
            return
        }
        storagePermission.launch(missing.toTypedArray())
    }

    private fun openAllFilesSettings() {
        val appUri = Uri.parse("package:$packageName")
        val opened = startSettings(Intent(Settings.ACTION_MANAGE_APP_ALL_FILES_ACCESS_PERMISSION, appUri)) ||
            startSettings(Intent(Settings.ACTION_MANAGE_ALL_FILES_ACCESS_PERMISSION))
        if (!opened) openAppSettings()
    }

    /** 通知：系统设置里对本应用的通知总开关（API 23+ 可读） */
    private fun notificationsGranted(): Boolean =
        getSystemService(NotificationManager::class.java).areNotificationsEnabled()

    private fun openNotificationSettings() {
        val intent = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
            .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
        if (!startSettings(intent)) openAppSettings()
    }

    /** 后台运行：是否已在电池优化白名单（= 系统不限制后台） */
    private fun batteryIgnored(): Boolean =
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)

    private fun requestIgnoreBattery() {
        val direct = startSettings(
            Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, Uri.parse("package:$packageName"))
        )
        if (!direct && !startSettings(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))) openAppSettings()
    }

    /**
     * 自启动：国产系统的厂商私有开关，安卓没有统一接口——状态读不到，入口也只有厂商页面。
     * 按常见厂商各给一个入口，都打不开就退到应用详情页。各入口是否有效取决于机型，未经真机验证。
     */
    private fun openAutostartSettings() {
        fun page(pkg: String, cls: String) = Intent().setComponent(ComponentName(pkg, cls))
        val candidates = listOf(
            page("com.miui.securitycenter", "com.miui.permcenter.autostart.AutoStartManagementActivity"),
            page("com.huawei.systemmanager", "com.huawei.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            page("com.hihonor.systemmanager", "com.hihonor.systemmanager.startupmgr.ui.StartupNormalAppListActivity"),
            page("com.coloros.safecenter", "com.coloros.safecenter.startupapp.StartupAppListActivity"),
            page("com.oplus.safecenter", "com.oplus.safecenter.startupapp.StartupAppListActivity"),
            page("com.vivo.permissionmanager", "com.vivo.permissionmanager.activity.BgStartUpManagerActivity"),
            page("com.iqoo.secure", "com.iqoo.secure.ui.phoneoptimize.BgStartUpManager"),
        )
        if (candidates.none { startSettings(it) }) openAppSettings()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // edge-to-edge：内容延伸到状态栏/导航栏底下占满全屏
        androidx.core.view.WindowCompat.setDecorFitsSystemWindows(window, false)
        if (Build.VERSION.SDK_INT >= 33) {
            notifPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        uiState = if (RuntimeInstaller.isInstalled(layout)) UiState.IdleReady else UiState.NotInstalled
        // 上次装到一半退出了：首页按钮变「继续安装运行时」，运行时包从断点续传
        pendingInstall = RuntimeInstaller.hasPendingInstall(layout) && uiState == UiState.NotInstalled
        // 版本清单：先用缓存/内置（同步、离线可用），再后台三路竞速拉新
        loadLocalConfig()
        val settingsPrefs = getSharedPreferences("dsh_settings", MODE_PRIVATE)
        pickedNode = settingsPrefs.getString("node_version", null)
        pickedDsh = settingsPrefs.getString("dsh_version", null)
        refreshConfig()
        // 已安装设备的运行时包升级（如自编 node → Termux node）：只换包，内核与数据不动。
        // v110 起不再自动开始：先弹窗说明原因和大小，用户确认才下载
        if (RuntimeInstaller.needsBundleUpgrade(layout, currentSelection().bundleTag)) pendingBundleUpgrade = currentSelection()
        autoEnter = getSharedPreferences("dsh_settings", MODE_PRIVATE).getBoolean("auto_enter_dsh", true)
        themeMode = getSharedPreferences("dsh_settings", MODE_PRIVATE).getString("theme_mode", "system") ?: "system"
        setContent { Home() }
    }

    // ===== 版本清单（远程配置）与下载源 =====

    private fun appVersionCode(): Int = runCatching {
        packageManager.getPackageInfo(packageName, 0).versionCode
    }.getOrDefault(0)

    private fun loadLocalConfig() {
        val vc = appVersionCode()
        val cached = RuntimeConfig.cached(layout, vc)
        appConfig = runCatching { RuntimeConfig.local(this, layout, vc) }.getOrNull()
        configOrigin = if (cached != null) "使用上次缓存的版本清单，正在更新…" else "使用内置的默认版本清单，正在更新…"
    }

    /**
     * 跟着配置里的指针读取最新清单（每份都验签），成功则写缓存并替换当前清单；
     * 失败保留缓存/内置并在来路里说明
     */
    private fun refreshConfig() {
        configChecking = true
        lifecycleScope.launch(Dispatchers.IO) {
            val vc = appVersionCode()
            val cached = RuntimeConfig.cached(layout, vc)
            val local = RuntimeConfig.local(this@MainActivity, layout, vc)
            val r = RuntimeConfig.refresh(this@MainActivity, layout, local, vc)
            configOrigin = when (r) {
                is RuntimeConfig.FetchResult.Updated -> {
                    RuntimeConfig.saveCache(layout, r.text, r.release)
                    appConfig = r.config
                    "版本清单已更新到第 ${r.config.configVersion} 版（来自 ${r.release}）"
                }
                is RuntimeConfig.FetchResult.UpToDate ->
                    "版本清单已是最新（第 ${r.config.configVersion} 版${if (cached == null) "，内置" else ""}）"
                is RuntimeConfig.FetchResult.Failed ->
                    if (cached != null) "版本清单检查失败，使用上次缓存的清单（第 ${cached.configVersion} 版）"
                    else "版本清单检查失败，使用内置的默认清单（第 ${local?.configVersion ?: 0} 版）"
            }
            configChecking = false
        }
    }

    /** 所选 Node 版本（设置里选过且清单里仍有 → 清单默认 → 清单第一项） */
    private fun chosenNode(cfg: RuntimeConfig.Config): RuntimeConfig.NodeEntry? =
        pickedNode?.let { cfg.nodeEntry(it) }
            ?: cfg.nodeEntry(cfg.defaultNode) ?: cfg.node.firstOrNull()

    private fun chosenDsh(cfg: RuntimeConfig.Config): RuntimeConfig.DshEntry? =
        pickedDsh?.let { cfg.dshEntry(it) }
            ?: cfg.dshEntry(cfg.defaultDsh) ?: cfg.dsh.firstOrNull()

    /** 保存所选版本：先写内存态让页面立刻刷新，再落盘 */
    private fun pickNode(version: String) {
        pickedNode = version
        getSharedPreferences("dsh_settings", MODE_PRIVATE).edit().putString("node_version", version).apply()
    }

    private fun pickDsh(version: String) {
        pickedDsh = version
        getSharedPreferences("dsh_settings", MODE_PRIVATE).edit().putString("dsh_version", version).apply()
    }

    /** 用户指定的源（null 或 "auto" = 自动） */
    private fun chosenSourceHost(prefKey: String): String? =
        getSharedPreferences("dsh_settings", MODE_PRIVATE).getString(prefKey, null)?.takeIf { it != "auto" }

    /** 当前选择汇总成安装参数：源顺序按最近一次测速排（没测过就按清单顺序） */
    private fun currentSelection(): RuntimeInstaller.Selection {
        val cfg = appConfig ?: return RuntimeInstaller.defaultSelection()
        val n = chosenNode(cfg) ?: return RuntimeInstaller.defaultSelection()
        val d = chosenDsh(cfg) ?: cfg.dsh.first()
        val registries = RuntimeConfig.ordered(cfg.sources.npmRegistry, probeLatency, chosenSourceHost("npm_source"))
        return RuntimeInstaller.Selection(
            bundleTag = n.bundleTag,
            nodeVersion = n.version,
            dshSpec = "@deepseek-ai/dsh@${d.version}",
            bundleSources = RuntimeConfig.ordered(cfg.bundleUrls(n.bundleTag), probeLatency, chosenSourceHost("bundle_source")),
            npmRegistry = registries.first(),
            // 运行时包的长度与哈希来自已签名的版本清单，下载后核对
            bundleSha256 = n.sha256,
            bundleSize = n.size,
            dshVersion = d.version,
            // 锁文件包的源按主机实测延迟排序（复用 bundle/配置源的测速结果），不通的主机排最后
            locks = cfg.locks?.let { locks ->
                val hostMs = probeLatency.entries
                    .groupBy { RuntimeConfig.hostOf(it.key) }
                    .mapValues { (_, v) -> v.minOf { it.value ?: Long.MAX_VALUE } }
                locks.copy(urls = locks.urls.sortedBy { hostMs[RuntimeConfig.hostOf(it)] ?: Long.MAX_VALUE })
            },
        )
    }

    /** 并发测速所有源（DSH-APP 同款：一字节探测），一次最多等 8 秒 */
    private suspend fun probeAll(urls: List<String>): Map<String, Long?> = coroutineScope {
        urls.distinct().map { url -> async(Dispatchers.IO) { url to RuntimeConfig.probe(url) } }.awaitAll().toMap()
    }

    private fun upgradeRuntime() {
        uiState = UiState.Installing
        progress = 0f
        stage = "升级运行时"
        lastError = null
        lifecycleScope.launch(Dispatchers.IO) {
            val r = RuntimeInstaller.upgradeBundle(
                layout,
                currentSelection(),
                { p -> progress = p.toFloat() },
                { s -> stage = "升级运行时：$s" },
            )
            withContext(Dispatchers.Main) {
                if (r.isSuccess) {
                    uiState = UiState.IdleReady
                } else {
                    // 暂存换入失败会自动回滚旧目录，旧运行时完好，仍可进入
                    uiState = UiState.IdleReady
                    lastError = r.exceptionOrNull()?.message ?: "运行时升级失败"
                }
            }
        }
    }

    /**
     * 「下载源与版本」页的就地下载：点「下载」后切 Installing 态并跳回首页，用状态圆环展示进度；
     * 只换用户选中的组件，失败不动现有运行时。
     */
    private fun downloadFromSettings(which: String) {
        uiState = UiState.Installing
        progress = 0f
        stage = "准备中"
        lastError = null
        jumpToHome++
        lifecycleScope.launch(Dispatchers.IO) {
            val sel = currentSelection()
            val r = when (which) {
                "node" -> RuntimeInstaller.downloadNodeBundle(layout, sel,
                    { f -> progress = f.toFloat() }, { s -> stage = s })
                else -> RuntimeInstaller.installKernelOnly(layout, sel,
                    { f -> progress = f.toFloat() }, { s -> stage = s })
            }
            withContext(Dispatchers.Main) {
                uiState = UiState.IdleReady
                dlStatus = if (r.isSuccess) {
                    verTick++
                    when (which) {
                        "node" -> "Node 运行时已更新到 ${sel.nodeVersion}，旧包残留已清理"
                        else -> "DSH 内核已更新到 ${sel.dshSpec.substringAfterLast('@')}"
                    }
                } else {
                    lastError = r.exceptionOrNull()?.message ?: "更新失败"
                    showErrDialog = true
                    "更新失败：${r.exceptionOrNull()?.message ?: "未知错误"}（原运行时未动）"
                }
            }
        }
    }

    private fun installRuntime() {
        uiState = UiState.Installing
        progress = 0f
        stage = "准备中"
        lastError = null
        lifecycleScope.launch(Dispatchers.IO) {
            // 安装前先并发测一次速，让"自动选择"在没进过下载源页时也按实测快慢排源
            val cfg = appConfig
            if (cfg != null) {
                val n = chosenNode(cfg)
                probeLatency = probeAll(cfg.sources.npmRegistry + (n?.let { cfg.bundleUrls(it.bundleTag) } ?: emptyList()))
            }
            val r = RuntimeInstaller.install(
                this@MainActivity, layout, currentSelection(),
                { p -> progress = p.toFloat() },
                { s -> stage = s },
            )
            withContext(Dispatchers.Main) {
                if (r.isSuccess) {
                    uiState = UiState.IdleReady
                    pendingInstall = false
                } else {
                    uiState = UiState.NotInstalled
                    // 标记仍在：下次进首页仍可「继续安装」
                    pendingInstall = RuntimeInstaller.hasPendingInstall(layout)
                    lastError = r.exceptionOrNull()?.message ?: "安装失败"
                }
            }
        }
    }

    private fun startEngine() {
        uiState = UiState.Starting
        lastError = null
        EngineService.start(this)
        // 同行实证的安卓必配（dsh-Go PerformanceRules）：Node 默认堆按整机内存算，
        // 大内存手机上堆上限巨大，引擎堆一涨就被系统杀——表现为"启动后自动退出"。
        // 上限 = 总内存/4，夹在 512~2048 MiB；线程池照 libuv 默认 4。
        val oldSpace = runCatching {
            val mi = android.app.ActivityManager.MemoryInfo()
            (getSystemService(ACTIVITY_SERVICE) as android.app.ActivityManager).getMemoryInfo(mi)
            ((mi.totalMem / 1024 / 1024 / 4) / 128 * 128).toInt().coerceIn(512, 2048)
        }.getOrDefault(512)
        val engineEnv = mutableMapOf(
            "UV_THREADPOOL_SIZE" to "4",
        )
        // CA 信任库（DSH-Android 实证）：引擎 Node 自带的 OpenSSL 在安卓上无 CA 列表
        //（Linux 路径 /etc/tls/cert.pem 不存在），合并系统 CA 后用双变量指过去
        runCatching {
            RuntimeInstaller.writeSystemCaBundle(layout)?.let { ca ->
                engineEnv["SSL_CERT_FILE"] = ca.absolutePath
                engineEnv["NODE_EXTRA_CA_CERTS"] = ca.absolutePath
            }
        }
        lifecycleScope.launch(Dispatchers.IO) {
            runCatching { RuntimeInstaller.extractNativeBinding(this@MainActivity, layout) }
            // 释放 Termux 版 bash 及其运行库（幂等，按 lib/.bash-runtime 戳文件判断是否重做）
            runCatching { RuntimeInstaller.ensureBashRuntime(this@MainActivity, layout) }
                .onFailure {
                    android.util.Log.w("DSHMini", "bash runtime extract failed", it)
                }
            // Android 兼容注入（幂等）：platform 伪装 shim + bionic flock 插件。
            // 失败不阻塞启动，只会在 flock 报"平台不支持"时回退原状
            runCatching { RuntimeInstaller.ensureAndroidCompat(this@MainActivity, layout) }
                .onFailure {
                    android.util.Log.w("DSHMini", "android compat inject failed", it)
                }
            val compatShim = RuntimeInstaller.androidCompatShimPath(layout)
            val r = EngineManager.start(
                l = layout,
                extraEnv = engineEnv,
                nodeArgs = buildList {
                    add("--max-old-space-size=$oldSpace")
                    if (compatShim.isFile) add("--require=${compatShim.absolutePath}")
                },
                onReady = { url ->
                    runOnUiThread {
                        engineUrl = url
                        uiState = UiState.Running
                        EngineService.update(this@MainActivity)  // v112：通知文字随就绪状态更新
                    }
                },
                onExit = { code ->
                    runOnUiThread {
                        // v112：引擎退出后刷新通知文字（服务若已停止则通知已移除，此处无影响）
                        EngineService.update(this@MainActivity)
                        if (uiState == UiState.Running || uiState == UiState.Starting) {
                            uiState = UiState.IdleReady
                            val engineLog = runCatching {
                                File(layout.tmpDir, "engine.log").readText()
                            }.getOrDefault("")
                            val engineErr = runCatching {
                                File(layout.tmpDir, "engine.err.log").readText()
                            }.getOrDefault("")
                            val reports = runCatching {
                                layout.tmpDir.listFiles { f -> f.name.startsWith("report.") }
                                    ?.sortedByDescending { it.lastModified() }?.map { it.name }
                            }.getOrDefault(emptyList()) ?: emptyList()
                            val oom = engineLog.contains("Allocation failed - JavaScript heap out of memory")
                            val verdict = when {
                                EngineManager.readyRejection() != null -> "就绪地址未通过校验，已主动停止（${EngineManager.readyRejection()}）"
                                oom -> "堆内存耗尽"
                                code == 139 -> "内存耗尽或原生崩溃（SIGSEGV）"
                                else -> null
                            }
                            // 完整报错链路：人话结论 → 环境快照 → 引擎日志尾 → 安装日志尾
                            val caFile = File(layout.tmpDir, "cacert.pem")
                            val installLog = runCatching {
                                File(layout.tmpDir, "npm-install.log").readText()
                            }.getOrDefault("")
                            lastError = buildString {
                                appendLine("【结论】引擎已退出（code $code）" + (verdict?.let { "：$it" } ?: ""))
                                appendLine()
                                appendLine("【环境】")
                                // v113：报告里写实际安装的内核版本；与配置默认值不同时两个都显示
                                val installedKernel = runCatching {
                                    Regex("\"version\"\\s*:\\s*\"([^\"]+)\"")
                                        .find(File(layout.dshDir, "node_modules/@deepseek-ai/dsh/package.json").readText())
                                        ?.groupValues?.get(1)
                                }.getOrNull()
                                val configuredKernel = RuntimeInstaller.DSH_KERNEL_VERSION.removePrefix("@deepseek-ai/dsh@")
                                appendLine(
                                    "内核 ${installedKernel ?: "（未读到）"}" +
                                        if (installedKernel != null && installedKernel != configuredKernel) "（配置默认 $configuredKernel）" else "",
                                )
                                appendLine("堆上限 ${oldSpace}MB（V8 argv 生效）")
                                appendLine("CA 证书 ${if (caFile.isFile) "已生成" else "未生成"}")
                                appendLine()
                                appendLine("【引擎日志（尾部）】")
                                append(engineLog.takeLast(4000).trim().ifEmpty { "(空)" })
                                if (engineErr.isNotEmpty()) {
                                    appendLine()
                                    appendLine()
                                    appendLine("【引擎 stderr（尾部）】")
                                    append(engineErr.takeLast(3000).trim())
                                }
                                if (reports.isNotEmpty()) {
                                    appendLine()
                                    appendLine()
                                    appendLine("【诊断报告】 fatalerror 报告已生成：${reports.joinToString()}")
                                    appendLine("（含 native 堆栈帧，把报告全文发我即可定位崩溃点）")
                                }
                                if (installLog.isNotEmpty()) {
                                    appendLine()
                                    appendLine()
                                    appendLine("【安装日志（尾部）】")
                                    append(installLog.takeLast(1500).trim())
                                }
                            }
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

    /** 清除 DeepSeek 账号凭据（grant）：停引擎后删除 ~/.dsh/.credentials.yaml；
     *  v111 起同时清 WebView 的 Cookie 与网站存储（网页端的登录态），做到名副其实的退出登录 */
    private fun clearAccountCredentials() {
        EngineManager.stop()
        EngineService.stop(this)
        engineUrl = null
        // 与 stopEngine 一致：先把界面改回「已就绪」，否则进程退出回调会把这次主动停止
        // 当成意外退出，生成一份「引擎已退出（code 0）」的报错（v110 即存在，v111 真机复现）
        uiState = UiState.IdleReady
        lastError = null
        // Cookie / 网站存储是应用级存储，与 WebView 实例无关，主线程直接清
        var webDataCleared = false
        runCatching {
            android.webkit.CookieManager.getInstance().removeAllCookies(null)
            android.webkit.CookieManager.getInstance().flush()
            android.webkit.WebStorage.getInstance().deleteAllData()
            webDataCleared = true
        }
        lifecycleScope.launch(Dispatchers.IO) {
            // harness home = DSH_HOME（files/dsh-home），凭据在其根目录；walk 兜底覆盖
            // 一切 .credentials.yaml，避免删错位置
            var removed = 0
            layout.dshHome.walkTopDown().forEach { f ->
                if (f.name == ".credentials.yaml" && f.isFile) { if (f.delete()) removed++ }
            }
            withContext(Dispatchers.Main) {
                val msg = when {
                    removed > 0 && webDataCleared -> "已清除账号凭据和页面登录信息，下次启动为未登录状态"
                    removed > 0 -> "已清除账号凭据；页面登录信息清理失败，下次启动可能仍显示已登录"
                    webDataCleared -> "未发现账号凭据，已清除页面登录信息"
                    else -> "未发现账号凭据；页面登录信息清理失败"
                }
                android.widget.Toast.makeText(
                    this@MainActivity,
                    msg,
                    android.widget.Toast.LENGTH_LONG,
                ).show()
            }
        }
    }

    /** 复制文本到剪贴板（日志取证用） */
    private fun copyToClipboard(ctx: android.content.Context, label: String, text: String) {
        runCatching {
            val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
            cm?.setPrimaryClip(android.content.ClipData.newPlainText(label, text))
            android.widget.Toast.makeText(ctx, "已复制全文", android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * 重装运行时：停引擎 → 回未安装态 → 后台删除运行时与临时目录。
     * 只删 files/runtime 与 files/tmp（及 v68 之前的旧 files/dsh）；账号凭据、会话、
     * 附件在 files/dsh-home，工作区在 files/workspace，均保留。
     */
    private fun uninstallRuntime() {
        EngineManager.stop()
        EngineService.stop(this)
        engineUrl = null
        lastError = null
        uiState = UiState.NotInstalled
        pendingInstall = false
        lifecycleScope.launch(Dispatchers.IO) {
            layout.runtimeDir.deleteRecursively()
            layout.tmpDir.deleteRecursively()
            layout.legacyDshDir.deleteRecursively()
        }
    }

    /** 当前是否深色：白色/黑色由设置直接决定，跟随系统时才读系统深夜模式状态 */
    @Composable
    private fun appIsDark(): Boolean = when (themeMode) {
        "light" -> false
        "dark" -> true
        else -> isSystemInDarkTheme()
    }

    private fun themeLabel(mode: String): String = when (mode) {
        "light" -> "白色"
        "dark" -> "黑色"
        else -> "跟随系统"
    }

    @Composable
    private fun Home() {
        val dark = appIsDark()
        val bg = if (dark) Color(0xFF000000) else Color(0xFFFFFFFF)
        val fg = if (dark) Color(0xFFFFFFFF) else Color(0xFF000000)
        val card = if (dark) Color(0xFF141414) else Color(0xFFF5F5F5)
        val sub = if (dark) Color(0xFF8A8A8A) else Color(0xFF6E6E6E)
        val btnBg = if (dark) Color(0xFFFFFFFF) else Color(0xFF000000)
        val btnFg = if (dark) Color(0xFF000000) else Color(0xFFFFFFFF)
        var page by remember { mutableIntStateOf(0) }
        // 页面切换动画（0.25 秒）：三个页面始终都在（DSH 网页不被销毁），但不是固定长条——
        // 移动用 graphicsLayer 位移：页面内容只画一次，之后只移动图层，不每帧重排重画（防卡顿）
        // 每次切换只动两页：旧页滑向一侧，新页从另一侧滑入；第三页原地留在屏幕外，
        // 这样首页↔设置直接相邻切换，中间不会露出 DSH 页
        val pageDensity = LocalDensity.current
        val pageStripW = LocalConfiguration.current.screenWidthDp
        val pageWpx = with(pageDensity) { pageStripW.dp.toPx() }
        val pageX = remember { List(3) { Animatable(it * pageWpx) } }          // 各页横向偏移（px），初始按序号排在右侧屏幕外
        // 每次点击都按三个页面的「实际位置」重新安排，不依赖「上一次切到哪」的记录——
        // 快速连点时某次切换可能还没执行就被下一次点击取消，靠记录会漏掉停在半路的页面
        LaunchedEffect(page) {
            // 旧页 = 除新页外离屏幕最近的一页（三页都在屏幕外时结果不影响画面）
            val a = (0..2).filter { it != page }.minByOrNull { kotlin.math.abs(pageX[it].value) }!!
            val dir = if (page > a) 1f else -1f                                  // 新页从哪侧来
            val from = pageX[page].value
            // 新页不在来向一侧（或在更远处）→ 先瞬移到屏幕外（看不见，无感）
            if (from * dir < 0f || kotlin.math.abs(from) > pageWpx) pageX[page].snapTo(dir * pageWpx)
            coroutineScope {
                for (p in 0..2) {
                    val pos = pageX[p].value
                    val target = when {
                        p == page -> 0f
                        p == a && kotlin.math.abs(pos) < pageWpx -> -dir * pageWpx       // 正在离场的旧页
                        kotlin.math.abs(pos) >= pageWpx -> pos                            // 已在屏幕外：原地不动
                        else -> if (pos < 0f) -pageWpx else pageWpx                      // 被打断停在屏幕内的页：就近退出
                    }
                    if (target != pos) launch { pageX[p].animateTo(target, tween(250, easing = FastOutSlowInEasing)) }
                }
            }
        }
        val ctx = LocalContext.current

        // 引擎启动成功自动进 DSH 页（受设置开关控制）；引擎退出后从 DSH 页回落首页
        LaunchedEffect(uiState, engineUrl, autoEnter) {
            if (uiState == UiState.Running && engineUrl != null) {
                if (autoEnter) page = 1
            } else if (page == 1) {
                page = 0
            }
        }

        // 下载页点「下载」后跳回首页：圆环以 Installing 态展示下载进度
        LaunchedEffect(jumpToHome) {
            if (jumpToHome > 0) page = 0
        }

        // 底栏收起状态（提前到这里声明：网页层要用它决定底部留白）
        var barShrunk by remember { mutableStateOf(false) }
        var barHidden by remember { mutableStateOf(false) }
        Box(Modifier.fillMaxSize().background(bg)) {
        // DSH WebView 常驻层：不随页签切换销毁重建（切走仅隐藏，回来原样恢复，
        // 避免 WebUI 每次进入都重载刷新）。层随引擎生命周期存在。
        if (uiState == UiState.Running && engineUrl != null) {
            Box(Modifier.fillMaxSize().graphicsLayer { translationX = pageX[1].value }) { WebScreen(engineUrl!!) }
        }
        // 设置页：整页常驻不重建，子页位置原样保留（与首页、DSH 页行为一致）
        Box(Modifier.fillMaxSize().graphicsLayer { translationX = pageX[2].value }) { SettingsPage(dark, jumpToHome) }
        // 首页
        Box(Modifier.fillMaxSize().graphicsLayer { translationX = pageX[0].value }) {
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
                UiState.NotInstalled -> if (pendingInstall) "未完成" else "未安装"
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

            // 安装中：环下一行阶段文字——百分比只说走到哪，这行说现在在干什么
            if (uiState == UiState.Installing) {
                Spacer(Modifier.height(14.dp))
                Text(
                    stage,
                    color = sub,
                    fontSize = 12.sp,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.fillMaxWidth(0.86f),
                )
            }

            // 异常时环下一句人话提示，点击看完整报错链路
            if (lastError != null && uiState != UiState.Installing && uiState != UiState.Starting) {
                Spacer(Modifier.height(14.dp))
                Text(
                    lastError!!,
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
                UiState.NotInstalled -> (if (pendingInstall) "继续安装运行时" else "安装运行时") to { installRuntime() }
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
        pendingBundleUpgrade?.let { sel ->
            AlertDialog(
                containerColor = bg,
                titleContentColor = fg,
                textContentColor = fg,
                onDismissRequest = { pendingBundleUpgrade = null },
                title = { Text("运行时需要更新") },
                text = {
                    Text(
                        "版本清单里的 Node 运行时（${sel.nodeVersion}）和手机上已安装的不是同一份。\n\n" +
                            "更新只替换 Node 和原生模块，下载约 ${sel.bundleSize / 1024 / 1024} MB；" +
                            "DSH 内核、账号和工作区文件都不会动。下载完成后会先核对文件，核对通过才安装。\n\n现在更新吗？"
                    )
                },
                confirmButton = {
                    Row {
                        TextButton(onClick = { pendingBundleUpgrade = null }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("稍后") }
                        TextButton(onClick = { pendingBundleUpgrade = null; upgradeRuntime() }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("更新") }
                    }
                },
            )
        }
        if (showErrDialog && lastError != null) {
            AlertDialog(
                containerColor = bg,
                titleContentColor = fg,
                textContentColor = fg,
                onDismissRequest = { showErrDialog = false },
                confirmButton = {
                    Row {
                        TextButton(onClick = { copyToClipboard(ctx, "报错链路", lastError ?: "") }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("复制") }
                        TextButton(onClick = { showErrDialog = false }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("关闭") }
                    }
                },
                title = { Text("报错链路") },
                text = {
                    Text(
                        lastError!!,
                        fontSize = 11.sp,
                        modifier = Modifier.verticalScroll(rememberScrollState()).height(340.dp),
                    )
                },
            )
        }
        }

        // 底部导航：胶囊容器居中，四按钮等距，左右间隔严格对称（zIndex 压过常驻 WebView 层）
        // 隐藏底栏动效分两段：① 两侧向内收拢，在中间收成圆环 ② 圆环向左滑动停靠；点圆环反向恢复
        var barFullW by remember { mutableStateOf(0) }   // 未收起时的自然宽度（px）
        var barH by remember { mutableStateOf(0) }        // 容器高度（px），圆环直径取它
        // 两段动效用可取消的任务接力：动画中途点击不会被旧的延时覆盖掉
        val barScope = rememberCoroutineScope()
        var barJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
        fun hideBar() {
            if (barShrunk) return
            barShrunk = true
            barJob?.cancel()
            barJob = barScope.launch { delay(250); barHidden = true }          // 阶段一收拢完成 → 阶段二左移
        }
        fun showBar() {
            if (!barShrunk) return
            barJob?.cancel()
            barHidden = false                                                    // 先滑回中间
            barJob = barScope.launch { delay(250); barShrunk = false }          // 再展开
        }
        // 进入 DSH 页自动收起底栏（网页铺满）；离开 DSH 页自动展开
        LaunchedEffect(page) {
            if (page == 1) hideBar() else showBar()
        }
        val screenW = LocalConfiguration.current.screenWidthDp
        val density = LocalDensity.current
        val ringDp = with(density) { barH.toDp() }
        val capsule = if (dark) Color(0xF217181B) else Color(0xF2F2F2F2)
        // 宽度动画：只在量到自然宽度之后才启用，起始值直接取满宽（避免从 0 起播）；
        // 自然宽度只在第一次测量时记录一次，否则「约束后的宽度」会被反复当成自然宽度，越量越窄
        val wMod = if (barFullW > 0) {
            val barW by animateDpAsState(
                targetValue = if (barShrunk) ringDp else with(density) { barFullW.toDp() },
                animationSpec = tween(250, easing = FastOutSlowInEasing),
                label = "barW",
            )
            Modifier.width(barW)
        } else Modifier
        val slideX by animateDpAsState(
            targetValue = if (barHidden) ((screenW / 2) - 20 - (ringDp.value / 2)).dp else 0.dp,   // 收起后停在右下角
            animationSpec = tween(250, easing = FastOutSlowInEasing),
            label = "slideX",
        )
        val barBg by animateColorAsState(if (barShrunk) bg else capsule, tween(250), label = "barBg")
        // 淡入淡出互相错开：收起时按钮先退、三条杠后进；展开时三条杠先退、按钮后进，二者不同屏
        val itemsA by animateFloatAsState(
            if (barShrunk) 0f else 1f,
            tween(120, delayMillis = if (barShrunk) 0 else 110),
            label = "itemsA",
        )
        val ringA by animateFloatAsState(
            if (barShrunk) 1f else 0f,
            tween(100, delayMillis = if (barShrunk) 150 else 0),
            label = "ringA",
        )
        Box(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .zIndex(2f)
                .navigationBarsPadding()
                .padding(bottom = 12.dp)
                .graphicsLayer { translationX = slideX.toPx() }
                .onSizeChanged { if (barFullW == 0 && it.width > 0) { barFullW = it.width; barH = it.height } }
                .then(wMod)
                .clipToBounds()
                .background(barBg, RoundedCornerShape(999.dp))
                .border(1.dp, if (barShrunk) sub else Color.Transparent, RoundedCornerShape(999.dp)),
            contentAlignment = Alignment.Center,
        ) {
            Row(
                modifier = Modifier
                    .let { if (barFullW > 0) it.requiredWidth(with(density) { barFullW.toDp() }) else it }
                    .alpha(itemsA)
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
            NavItem(0, "首页", NavIcon.Home, page == 0 && !barShrunk, dark) { p ->
                if (!barShrunk) page = p
            }
            NavItem(1, "DSH", NavIcon.Term, page == 1 && !barShrunk, dark) { p ->
                if (barShrunk) return@NavItem
                if (uiState != UiState.Running || engineUrl == null) {
                    android.widget.Toast.makeText(ctx, "引擎未启动 · 请先在首页启动", android.widget.Toast.LENGTH_SHORT).show()
                } else {
                    page = p
                }
            }
            NavItem(2, "设置", NavIcon.Tune, page == 2 && !barShrunk, dark) { p ->
                if (!barShrunk) page = p
            }
            NavItem(3, "隐藏底栏", NavIcon.Hide, false, dark) { _ ->
                hideBar()
            }
            }
            // 收起后原按钮仍留在原位会抢点击（透明≠不可点），盖一层全尺寸点击层把点击交给圆环
            if (barShrunk) {
                Box(
                    modifier = Modifier
                        .matchParentSize()
                        .clickable { showBar() },
                )
            }
            // 圆环里的图标：三条横线，收拢完成后出现
            Canvas(Modifier.size(18.dp).alpha(ringA)) {
                val w = size.width
                val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round)
                drawLine(fg, Offset(0f, w * 0.2f), Offset(w, w * 0.2f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(fg, Offset(0f, w * 0.5f), Offset(w, w * 0.5f), strokeWidth = stroke.width, cap = StrokeCap.Round)
                drawLine(fg, Offset(0f, w * 0.8f), Offset(w, w * 0.8f), strokeWidth = stroke.width, cap = StrokeCap.Round)
            }
        }
        }
    }

    private enum class NavIcon { Home, Term, Tune, Hide }

    // ===== 设置页：极简黑白分组骨架，功能只放当前真实可用的 =====

    @Composable
    private fun SettingsPage(dark: Boolean, closeTick: Int) {
        val ctx = LocalContext.current
        val bg = if (dark) Color(0xFF000000) else Color(0xFFFFFFFF)
        val fg = if (dark) Color(0xFFFFFFFF) else Color(0xFF000000)
        val sub = if (dark) Color(0xFF8A8A8A) else Color(0xFF6E6E6E)

        val prefs = remember { ctx.getSharedPreferences("dsh_settings", MODE_PRIVATE) }
        var showReinstallDialog by remember { mutableStateOf(false) }
        var showClearCredDialog by remember { mutableStateOf(false) }
        var showThemeDialog by remember { mutableStateOf(false) }
        var showLogDialog by remember { mutableStateOf(false) }
        // 二级页面：null = 设置首页（各入口），否则为当前分类名；sectionBack = 返回键要回到的上一层
        var section by remember { mutableStateOf<String?>(null) }
        var sectionBack by remember { mutableStateOf<String?>(null) }
        // closeTick 变化 = 外部请求收起子页（下载页点「下载」后跳回首页，设置页退回根页等用户回来）
        LaunchedEffect(closeTick) {
            if (closeTick > 0) {
                section = null
                sectionBack = null
            }
        }
        fun openSection(name: String, back: String? = null) {
            sectionBack = back
            section = name
        }
        // 返回上一层，同时把「上一层是谁」清掉：回退后的页面若自己没有上一层，下次返回就该回设置首页
        // （v96 及之前没清，从「下载源与版本」回到「运行时」后再按返回会原地不动）
        fun closeSection() {
            section = sectionBack
            sectionBack = null
        }
        BackHandler(enabled = section != null) { closeSection() }
        var logTitle by remember { mutableStateOf("") }
        var logBody by remember { mutableStateOf("") }
        var logFiles by remember { mutableStateOf<List<File>>(emptyList()) }
        var logLive by remember { mutableStateOf(false) }
        // 下载源与版本页：选了比已安装更旧的 DSH 版本时先确认卸载
        var showDowngradeDialog by remember { mutableStateOf(false) }
        var pendingDowngrade by remember { mutableStateOf<String?>(null) }

        // 运行时版本：从手机上实际装的二进制/文件现读（后台读取，读的过程中先显示占位）。
        // 以"是否已有可用运行时"为重新读取的触发点：在本页卸载/安装完成后立即刷新，
        // 不必退出设置页再进；启动/停止引擎不触发重读
        val rtReady = uiState != UiState.NotInstalled && uiState != UiState.Installing
        var rtVersions by remember { mutableStateOf<RuntimeInstaller.LocalVersions?>(null) }
        LaunchedEffect(rtReady, verTick) {
            // 先清旧值再读，卸载后不会残留上一版的版本号
            rtVersions = null
            rtVersions = withContext(Dispatchers.IO) {
                if (rtReady && RuntimeInstaller.isInstalled(layout)) RuntimeInstaller.localVersions(layout)
                else RuntimeInstaller.LocalVersions(null, null, null)
            }
        }
        fun shown(v: String?, fail: String) = v ?: if (rtVersions == null) "读取中…" else fail
        val nodeVer = shown(rtVersions?.node, if (rtReady) "读取失败" else "未安装")
        val bashVer = shown(rtVersions?.bash, if (rtReady) "读取失败" else "未安装")
        val dshVer = shown(rtVersions?.dsh, if (rtReady) "读取失败" else "未安装")
        val appVer = remember {
            runCatching {
                ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName
            }.getOrNull() ?: "0.0.1"
        }

        fun renderLogs(files: List<File>): String {
            val head = if (logLive) {
                "阶段：$stage    进度：${(progress * 100).toInt()}%\n" +
                    "npm 段：${RuntimeInstaller.npmPhase}    已下载：${RuntimeInstaller.npmFetched}    已解包/总数：${RuntimeInstaller.npmAdded}/${RuntimeInstaller.npmTotal}\n\n"
            } else ""
            return head + files.joinToString("\n\n") { f ->
                "==== ${f.name} ====\n" + runCatching {
                    f.readText().trim().takeLast(3000).ifBlank { "(空)" }
                }.getOrDefault("(不存在)")
            }
        }

        fun openLog(title: String, files: List<File>, live: Boolean = false) {
            logTitle = title
            logFiles = files
            logLive = live
            logBody = renderLogs(files)
            showLogDialog = true
        }

        // 实时日志：弹窗打开期间每秒重读文件与 npm 实时计数（复制按钮拿到的也是当下快照）
        LaunchedEffect(showLogDialog, logLive) {
            while (showLogDialog && logLive) {
                delay(1000)
                logBody = renderLogs(logFiles)
            }
        }

        Column(
            modifier = Modifier
                .fillMaxSize()
                .background(bg)
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(20.dp)
                .padding(bottom = 96.dp)
                .verticalScroll(rememberScrollState()),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Spacer(Modifier.height(10.dp))
            // 标题行：与首页标题同一排法（顶部对齐，不做垂直居中，避免观感下沉）。
            // 首页居中显示"设置"；分类页左上角是返回箭头 + 分类名，靠左不居中
            Box(Modifier.fillMaxWidth()) {
                if (section == null) {
                    Text("设置", color = fg, fontSize = 18.sp, fontWeight = FontWeight.Bold, modifier = Modifier.align(Alignment.TopCenter))
                } else {
                    Row(
                        modifier = Modifier
                            .align(Alignment.TopStart)
                            .clip(RoundedCornerShape(8.dp))
                            .clickable { closeSection() }
                            .padding(end = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        ArrowIcon(left = true, color = fg, size = 18)
                        Spacer(Modifier.width(8.dp))
                        Text(section ?: "", color = fg, fontSize = 18.sp, fontWeight = FontWeight.Bold)
                    }
                }
            }
            Spacer(Modifier.height(28.dp))

            if (section == null) {
                // 设置首页：各入口，点整行进入对应分类页
                for (name in listOf("通用", "主题", "权限", "运行时", "诊断", "关于")) {
                    SettingRow(fg = fg, onClick = { openSection(name) }) {
                        Text(name, color = fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
                        ArrowIcon(left = false, color = sub, size = 14)
                    }
                }
            } else {
                if (section == "通用") SettingGroup {
                SettingRow(fg = fg) {
                    Text("启动成功后自动进入 DSH 界面", color = fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    // 开关配色：轨道始终是灰色（黑底/白底各一档），开启=圆钮在右且为绿色，关闭=圆钮在左且为白色。
                    // 取消开关自带的最小点击区域，避免把这一行撑得比其他页的卡片高
                    val track = if (appIsDark()) Color(0xFF39393D) else Color(0xFFD1D1D6)
                    CompositionLocalProvider(LocalMinimumInteractiveComponentSize provides 0.dp) {
                        Switch(
                            modifier = Modifier.scale(0.85f),
                            checked = autoEnter,
                            onCheckedChange = {
                                autoEnter = it
                                prefs.edit().putBoolean("auto_enter_dsh", it).apply()
                            },
                            colors = SwitchDefaults.colors(
                                checkedTrackColor = track,
                                uncheckedTrackColor = track,
                                checkedThumbColor = Color(0xFF34C759),
                                uncheckedThumbColor = Color(0xFFFFFFFF),
                            ),
                        )
                    }
                }
            }

                if (section == "主题") SettingGroup {
                SettingRow(fg = fg, onClick = { showThemeDialog = true }) {
                    Text("外观", color = fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text(themeLabel(themeMode), color = sub, fontSize = 12.sp)
                }
                }
                if (section == "权限") SettingGroup {
                // permTick 变化（从系统设置/授权弹窗返回）时重查，状态随之刷新
                val tick = permTick
                val notifOn = remember(tick) { notificationsGranted() }
                val batteryOn = remember(tick) { batteryIgnored() }
                val storageOn = remember(tick) { storageGranted() }
                val allFilesOn = remember(tick) { allFilesGranted() }
                SettingPermRow(fg, sub, "通知", "允许 DSH-Mini 发送通知", notifOn) { openNotificationSettings() }
                // 自启动是厂商私有开关，安卓读不到状态，只提供入口
                SettingPermRow(fg, sub, "自启动", "允许应用开机或后台自动启动", null) { openAutostartSettings() }
                SettingPermRow(fg, sub, "后台运行", "不受电池优化限制，保持引擎在后台运行", batteryOn) { requestIgnoreBattery() }
                SettingPermRow(fg, sub, "存储", "读取照片、视频与音频", storageOn) { requestStorage() }
                if (Build.VERSION.SDK_INT >= 30) {
                    SettingPermRow(fg, sub, "所有文件", "管理手机存储中的全部文件。开启后 AI 执行的命令可以读写整个共享存储（下载、文档等），建议只在需要时开启", allFilesOn) { openAllFilesSettings() }
                }
            }

                if (section == "运行时") SettingGroup {
                SettingRow(fg = fg, onClick = { openSection("下载源与版本", "运行时") }) {
                    Text("下载源与版本", color = fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    ArrowIcon(left = false, color = sub, size = 14)
                }
                SettingInfoRow(fg, sub, "Node 运行时", nodeVer)
                SettingInfoRow(fg, sub, "Bash 运行时", bashVer)
                SettingInfoRow(fg, sub, "DSH 内核", dshVer)
                SettingRow(fg = fg, onClick = { showReinstallDialog = true }) {
                    Text("卸载运行时", color = fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text("移除内核与运行时", color = sub, fontSize = 12.sp)
                }
            }

                if (section == "下载源与版本") {
                    val cfg = appConfig
                    if (cfg == null) {
                        SettingGroup { SettingInfoRow(fg, sub, "版本清单", "读取失败") }
                    } else {
                        val nSel = chosenNode(cfg) ?: cfg.node.first()
                        val dSel = chosenDsh(cfg) ?: cfg.dsh.first()
                        val bundleUrls = cfg.bundleUrls(nSel.bundleTag)
                        val npmUrls = cfg.sources.npmRegistry
                        // 进页（或换了 Node 版本导致运行时包地址变化）即并发测速
                        LaunchedEffect(bundleUrls, npmUrls) {
                            probing = true
                            probeLatency = probeAll(bundleUrls + npmUrls)
                            probing = false
                        }
                        // 进页自动查一次版本清单更新（只在远端比本地新时才拉完整 config）
                        LaunchedEffect(Unit) { if (!configChecking) refreshConfig() }
                        val installedNode = if (rtReady) rtVersions?.node else null
                        val installedDsh = if (rtReady) rtVersions?.dsh else null
                        // 引擎运行中或下载进行中禁止就地下载：换 node 是动引擎脚下的地板，必须先停
                        val engineBlocked = when (uiState) {
                            UiState.Starting, UiState.Running -> "引擎运行中，停止后可下载"
                            UiState.Installing -> "下载进行中"
                            else -> null
                        }
                        val dlBlocked = engineBlocked != null
                        Text(
                            "选择从哪里下载、要哪一版运行环境。所选版本与已安装不同时，可在卡片里直接下载。",
                            color = sub, fontSize = 12.sp, modifier = Modifier.fillMaxWidth(),
                        )
                        Spacer(Modifier.height(12.dp))
                        DownloadCard(
                            bg = bg, fg = fg, sub = sub,
                            title = "Node.js",
                            version = nSel.version, versions = cfg.node.map { it.version },
                            sources = bundleUrls, prefKey = "bundle_source",
                            installed = installedNode, blocked = engineBlocked,
                            onPickVersion = { v -> pickNode(v) },
                            onDownload = if (dlBlocked) null else ({ downloadFromSettings("node") }),
                        )
                        Spacer(Modifier.height(12.dp))
                        DownloadCard(
                            bg = bg, fg = fg, sub = sub,
                            title = "DSH 内核",
                            version = dSel.version, versions = cfg.dsh.map { it.version },
                            sources = npmUrls, prefKey = "npm_source",
                            installed = installedDsh, blocked = engineBlocked,
                            onPickVersion = { v ->
                                // 降级防护：选了比已安装更旧的版本，先确认并卸载运行时，卸载后回首页重装
                                if (installedDsh != null && RuntimeInstaller.compareVersions(installedDsh, v) > 0) {
                                    pendingDowngrade = v
                                    showDowngradeDialog = true
                                } else {
                                    pickDsh(v)
                                }
                            },
                            onDownload = if (dlBlocked) null else ({
                                if (installedDsh != null &&
                                    RuntimeInstaller.compareVersions(installedDsh, dSel.version) > 0
                                ) {
                                    // 点下载时选的仍是比已装更旧的版本：走降级防护
                                    pendingDowngrade = dSel.version
                                    showDowngradeDialog = true
                                } else {
                                    downloadFromSettings("dsh")
                                }
                            }),
                        )
                        Spacer(Modifier.height(12.dp))
                        Text(configOrigin, color = sub, fontSize = 12.sp, modifier = Modifier.fillMaxWidth())
                        dlStatus?.let {
                            Spacer(Modifier.height(6.dp))
                            Text(it, color = sub, fontSize = 12.sp, modifier = Modifier.fillMaxWidth())
                        }
                    }
                }

                if (section == "诊断") SettingGroup {
                SettingRow(fg = fg, onClick = {
                    openLog("安装日志（实时）", listOf(
                        File(layout.tmpDir, "npm-dryrun.log"),
                        File(layout.tmpDir, "npm-dryrun.err"),
                        File(layout.tmpDir, "npm-install.log"),
                        File(layout.tmpDir, "npm-install.err"),
                    ), live = true)
                }) {
                    Text("安装日志", color = fg, fontSize = 14.sp)
                }
                SettingRow(fg = fg, onClick = {
                    openLog("引擎日志", listOf(File(layout.tmpDir, "engine.log")))
                }) {
                    Text("引擎日志", color = fg, fontSize = 14.sp)
                }
                SettingRow(fg = fg, onClick = { showClearCredDialog = true }) {
                    Text("清除账号凭据", color = fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    Text("退出 DeepSeek 登录", color = sub, fontSize = 12.sp)
                }
            }

                if (section == "关于") SettingGroup {
                SettingInfoRow(fg, sub, "应用版本", appVer)
                SettingRow(fg = fg, onClick = { openInBrowser(ctx, "https://github.com/zhizhicat/DSH-Mini") }) {
                    Text("项目地址", color = fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
                    ArrowIcon(left = false, color = sub, size = 14)
                }
                }
                }
        }

        if (showThemeDialog) {
            AlertDialog(
                containerColor = bg,
                titleContentColor = fg,
                textContentColor = fg,
                onDismissRequest = { showThemeDialog = false },
                title = { Text("主题设置") },
                text = {
                    Column {
                        for ((mode, label) in listOf("light" to "白色", "dark" to "黑色", "system" to "跟随系统")) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        themeMode = mode
                                        prefs.edit().putString("theme_mode", mode).apply()
                                        showThemeDialog = false
                                    }
                                    .padding(vertical = 4.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = themeMode == mode,
                                    colors = RadioButtonDefaults.colors(selectedColor = fg, unselectedColor = sub),
                                    onClick = {
                                    themeMode = mode
                                    prefs.edit().putString("theme_mode", mode).apply()
                                    showThemeDialog = false
                                })
                                Spacer(Modifier.width(8.dp))
                                Text(label, color = fg, fontSize = 14.sp)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showThemeDialog = false }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("关闭") }
                },
            )
        }
        if (showReinstallDialog) {
            AlertDialog(
                containerColor = bg,
                titleContentColor = fg,
                textContentColor = fg,
                onDismissRequest = { showReinstallDialog = false },
                title = { Text("卸载运行时") },
                text = { Text("将停止引擎并删除已安装的运行时与内核。卸载后可重新安装，继续吗？") },
                confirmButton = {
                    TextButton(onClick = { showReinstallDialog = false; uninstallRuntime() }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("卸载") }
                },
                dismissButton = {
                    TextButton(onClick = { showReinstallDialog = false }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("取消") }
                },
            )
        }
        if (showDowngradeDialog) {
            AlertDialog(
                containerColor = bg,
                titleContentColor = fg,
                textContentColor = fg,
                onDismissRequest = { showDowngradeDialog = false },
                title = { Text("降级 DSH 内核") },
                text = { Text("${pendingDowngrade ?: ""} 比当前已安装的 ${rtVersions?.dsh ?: ""} 旧。降级前需要先卸载运行时：引擎与内核会被删除，账号、会话和附件会保留。卸载后回到首页重新安装即可。") },
                confirmButton = {
                    TextButton(onClick = {
                        showDowngradeDialog = false
                        pendingDowngrade?.let { pickDsh(it) }
                        uninstallRuntime()
                    }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("卸载并选用此版本") }
                },
                dismissButton = {
                    TextButton(onClick = { showDowngradeDialog = false }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("取消") }
                },
            )
        }
        if (showClearCredDialog) {
            AlertDialog(
                containerColor = bg,
                titleContentColor = fg,
                textContentColor = fg,
                onDismissRequest = { showClearCredDialog = false },
                title = { Text("清除账号凭据") },
                text = { Text("将停止引擎，并删除 DeepSeek 登录凭据和页面保存的登录信息（Cookie 与网站数据）。清除后可重新登录，继续吗？") },
                confirmButton = {
                    TextButton(onClick = { showClearCredDialog = false; clearAccountCredentials() }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("清除") }
                },
                dismissButton = {
                    TextButton(onClick = { showClearCredDialog = false }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("取消") }
                },
            )
        }
        if (showLogDialog) {
            AlertDialog(
                containerColor = bg,
                titleContentColor = fg,
                textContentColor = fg,
                onDismissRequest = { showLogDialog = false },
                confirmButton = {
                    Row {
                        TextButton(onClick = { copyToClipboard(ctx, logTitle, logBody) }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("复制全文") }
                        TextButton(onClick = { showLogDialog = false }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("关闭") }
                    }
                },
                title = { Text(logTitle) },
                text = {
                    Text(
                        logBody,
                        fontSize = 11.sp,
                        modifier = Modifier.verticalScroll(rememberScrollState()).height(320.dp),
                    )
                },
            )
        }
    }

    /** 箭头图标（向左=返回，向右=进入）：Canvas 画两段线，不依赖图标库 */
    @Composable
    private fun ArrowIcon(left: Boolean, color: Color, size: Int = 14) {
        Canvas(Modifier.size(size.dp)) {
            val w = this.size.width
            val h = this.size.height
            val stroke = Stroke(width = 1.8.dp.toPx(), cap = StrokeCap.Round, join = StrokeJoin.Round)
            val tipX = if (left) w * 0.3f else w * 0.7f
            val tailX = if (left) w * 0.7f else w * 0.3f
            val path = Path().apply {
                moveTo(tailX, h * 0.15f)
                lineTo(tipX, h * 0.5f)
                lineTo(tailX, h * 0.85f)
            }
            drawPath(path, color, style = stroke)
        }
    }

    /** 分类页里的设置项容器（分类名已在页头显示，不再重复标题） */
    @Composable
    private fun SettingGroup(content: @Composable ColumnScope.() -> Unit) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Transparent, RoundedCornerShape(12.dp)),
            content = content,
        )
        Spacer(Modifier.height(18.dp))
    }

    /**
     * 「下载源与版本」页的一张卡片：左上角粗体名称，右上角版本选择框（同一行、垂直居中对齐），
     * 下面一排源标签：「自动选择」+ 各源及其最近一次测速；点标签即保存为该类的源偏好。
     */
    @OptIn(ExperimentalLayoutApi::class)
    @Composable
    private fun DownloadCard(
        bg: Color, fg: Color, sub: Color,
        title: String,
        version: String, versions: List<String>,
        sources: List<String>, prefKey: String,
        installed: String?, blocked: String?,
        onPickVersion: (String) -> Unit,
        onDownload: (() -> Unit)?,
    ) {
        val cardBg = if (appIsDark()) Color(0xFF141414) else Color(0xFFF5F5F5)
        val line = sub.copy(alpha = 0.35f)
        val prefs = getSharedPreferences("dsh_settings", MODE_PRIVATE)
        var showDialog by remember { mutableStateOf(false) }
        var chosenHost by remember(prefKey) { mutableStateOf(chosenSourceHost(prefKey)) }

        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(cardBg, RoundedCornerShape(12.dp))
                .padding(start = 14.dp, end = 14.dp, top = 10.dp, bottom = 14.dp),
        ) {
            // 名称与版本框放在同一行里垂直居中，两者的中线自然对齐（不靠固定高度去凑）
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, color = fg, fontSize = 14.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                Box(
                    modifier = Modifier
                        .height(20.dp)
                        .border(1.dp, line, RoundedCornerShape(6.dp))
                        .clip(RoundedCornerShape(6.dp))
                        .clickable { showDialog = true }
                        .padding(horizontal = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(version, color = fg, fontSize = 12.sp, maxLines = 1)
                }
            }
            Spacer(Modifier.height(12.dp))
            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                SourceChip(fg, sub, "自动选择", null, chosenHost == null) {
                    chosenHost = null
                    prefs.edit().putString(prefKey, "auto").apply()
                }
                for (url in sources) {
                    val host = RuntimeConfig.hostOf(url)
                    val ms = probeLatency[url]
                    val state = when {
                        ms != null -> "$ms ms"
                        probing -> "测速中…"
                        else -> "不通"
                    }
                    SourceChip(fg, sub, RuntimeConfig.labelOf(url), state, chosenHost == host) {
                        chosenHost = host
                        prefs.edit().putString(prefKey, host).apply()
                    }
                }
            }
            // 就地下载区：所选版本与已安装不同时出现；点击后跳回首页看圆环进度
            if (installed != null && installed != version) {
                Spacer(Modifier.height(10.dp))
                if (onDownload != null) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("本地 $installed", color = sub, fontSize = 12.sp, modifier = Modifier.weight(1f))
                        TextButton(onClick = onDownload, colors = ButtonDefaults.textButtonColors(contentColor = fg)) {
                            Text("下载 $version", color = fg, fontSize = 13.sp)
                        }
                    }
                } else {
                    Text("本地 $installed · ${blocked ?: "暂不可下载"}", color = sub, fontSize = 12.sp)
                }
            }
        }

        if (showDialog) {
            AlertDialog(
                containerColor = bg,
                titleContentColor = fg,
                textContentColor = fg,
                onDismissRequest = { showDialog = false },
                title = { Text(title) },
                text = {
                    // 先限高再挂滚动：限高要作用在滚动框上，写在滚动后面会落到内容上，结果是被裁掉却滚不动
                    Column(Modifier.heightIn(max = 360.dp).verticalScroll(rememberScrollState())) {
                        for (v in versions) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(8.dp))
                                    .clickable {
                                        onPickVersion(v)
                                        showDialog = false
                                    }
                                    .padding(vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                RadioButton(
                                    selected = v == version,
                                    colors = RadioButtonDefaults.colors(selectedColor = fg, unselectedColor = sub),
                                    onClick = {
                                        onPickVersion(v)
                                        showDialog = false
                                    },
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(v, color = fg, fontSize = 14.sp)
                            }
                        }
                    }
                },
                confirmButton = {
                    TextButton(onClick = { showDialog = false }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("关闭") }
                },
            )
        }
    }

    /** 源标签：选中=绿底白字（与开关的绿同色），未选中=描边；右侧的 state 是延迟或测速状态 */
    @Composable
    private fun SourceChip(fg: Color, sub: Color, name: String, state: String?, selected: Boolean, onClick: () -> Unit) {
        val shape = RoundedCornerShape(50)
        val body = if (selected) Color.White else fg
        Row(
            modifier = Modifier
                .clip(shape)
                .background(if (selected) Color(0xFF34C759) else Color.Transparent, shape)
                .then(if (selected) Modifier else Modifier.border(1.dp, sub.copy(alpha = 0.35f), shape))
                .clickable(onClick = onClick)
                .padding(horizontal = 10.dp, vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(name, color = body, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
            if (state != null) {
                Spacer(Modifier.width(5.dp))
                Text(state, color = if (selected) Color.White else sub, fontSize = 12.sp)
            }
        }
    }

    @Composable
    private fun SettingRow(fg: Color, onClick: (() -> Unit)? = null, content: @Composable RowScope.() -> Unit) {
        val cardBg = if (appIsDark()) Color(0xFF141414) else Color(0xFFF5F5F5)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(cardBg, RoundedCornerShape(12.dp))
                .let { if (onClick != null) it.clickable(onClick = onClick) else it }
                .padding(horizontal = 14.dp, vertical = 13.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = content,
        )
        Spacer(Modifier.height(8.dp))
    }

    // 用系统浏览器打开外部链接；没有能打开的应用时静默忽略，不让 App 崩溃
    private fun openInBrowser(ctx: android.content.Context, url: String) {
        runCatching {
            android.content.Intent(android.content.Intent.ACTION_VIEW, android.net.Uri.parse(url)).let {
                it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(it)
            }
        }
    }

    @Composable
    private fun SettingInfoRow(fg: Color, sub: Color, label: String, value: String) {
        SettingRow(fg = fg) {
            Text(label, color = fg, fontSize = 14.sp, modifier = Modifier.weight(1f))
            Text(value, color = sub, fontSize = 12.sp)
        }
    }


    /** granted = null 表示该开关的状态读不到（厂商私有），只显示入口文案 */
    @Composable
    private fun SettingPermRow(fg: Color, sub: Color, label: String, desc: String, granted: Boolean?, onClick: () -> Unit) {
        SettingRow(fg = fg, onClick = onClick) {
            Column(Modifier.weight(1f)) {
                Text(label, color = fg, fontSize = 14.sp)
                // 名称与说明之间留一点间距，不贴在一起
                Spacer(Modifier.height(4.dp))
                Text(desc, color = sub, fontSize = 12.sp)
            }
            val text = when (granted) {
                true -> "已开启"
                false -> "未开启"
                null -> "去设置"
            }
            // 未开启用主色提醒去开，已开启/仅入口用次要色
            Text(text, color = if (granted == false) fg else sub, fontSize = 12.sp)
        }
    }

    @Composable
    private fun NavItem(idx: Int, label: String, icon: NavIcon, selected: Boolean, dark: Boolean, onClick: (Int) -> Unit) {
        val sub = if (dark) Color(0xFF8A8A8A) else Color(0xFF6E6E6E)
        val selBg = if (dark) Color.White else Color.Black
        val selFg = if (dark) Color.Black else Color.White
        val stroke = if (selected) selFg else sub
        Column(
            modifier = Modifier
                .width(58.dp)   // 四个按钮等宽，底栏中点才落在正中
                .clip(RoundedCornerShape(999.dp))
                .background(if (selected) selBg else Color.Transparent)
                .clickable { onClick(idx) }
                .padding(horizontal = 8.dp, vertical = 6.dp),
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
                    NavIcon.Hide -> {
                        // 圆角框 + 中间一横：收起底栏
                        val rRect = RoundRect(rect = Rect(4f * s, 5.5f * s, 20f * s, 18.5f * s), cornerRadius = CornerRadius(2.5f * s, 2.5f * s))
                        drawPath(Path().apply { addRoundRect(rRect) }, stroke, style = Stroke(width = 2.dp.toPx()))
                        drawLine(stroke, pt(9f, 12f), pt(15f, 12f), strokeWidth = 2.dp.toPx())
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
            Text(label, fontSize = 9.sp, color = if (selected) selFg else sub, maxLines = 1, softWrap = false)
        }
    }

    @Composable
    private fun WebScreen(url: String) {
        val ctx = LocalContext.current
        // 弹窗配色跟随应用主题
        val dark = appIsDark()
        val bg = if (dark) Color(0xFF000000) else Color(0xFFFFFFFF)
        val fg = if (dark) Color(0xFFFFFFFF) else Color(0xFF000000)
        var showLog by remember { mutableStateOf(false) }
        var logText by remember { mutableStateOf("") }
        val consoleErrors = remember { mutableListOf<String>() }
        var webViewRef by remember { mutableStateOf<WebView?>(null) }
        // 布局坏道自愈：页面加载后 html 高度仍为 0（本机 WebView 初始包含块
        // 卡死）→ 通知 Kotlin 整个销毁重建 WebView 并重载（Soodok 自愈思路）
        var recreateKey by remember { mutableStateOf(0) }
        fun refreshLog() {
            val tail = runCatching {
                File(layout.tmpDir, "engine.log").readText().takeLast(2000)
            }.getOrDefault("(无输出)")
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
                        // 新窗口请求（target="_blank" / window.open）走 onCreateWindow，
                        // 不装这个通道点登录类链接会被 WebView 吞掉直接白屏
                        settings.setSupportMultipleWindows(true)
                        // v112：页面不得打开本地文件与内容提供器；不允许 https 页面混入 http 资源
                        settings.allowFileAccess = false
                        settings.allowContentAccess = false
                        settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
                        addJavascriptInterface(object {
                            @android.webkit.JavascriptInterface
                            fun onLayoutBroken() {
                                // 上限 2 次重建，防无限循环
                                post { if (recreateKey < 2) recreateKey++ }
                            }
                        }, "DshMini")
                        webViewClient = object : WebViewClient() {
                            // 非 WebUI 域名的 http(s) 链接（如登录 DeepSeek 官网）跳系统浏览器
                            override fun shouldOverrideUrlLoading(view: WebView, request: android.webkit.WebResourceRequest): Boolean {
                                val u = request.url
                                // v111：导航记录只留协议/主机/端口/路径，查询串里可能有访问令牌
                                consoleErrors.add("nav: " + app.dsh.mini.engine.Redactor.url(u))
                                // v112：本地来源须同时满足主机与端口（只认引擎自己的那个端口）
                                val isLocal = (u.host == "127.0.0.1" || u.host == "localhost") &&
                                    u.port == EngineManager.DEFAULT_PORT
                                if (!isLocal && (u.scheme == "http" || u.scheme == "https")) {
                                    runCatching {
                                        android.content.Intent(android.content.Intent.ACTION_VIEW, u).let {
                                            it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                            ctx.startActivity(it)
                                        }
                                    }
                                    return true
                                }
                                return false
                            }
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
                                consoleErrors.add("load: ${err.description} " + app.dsh.mini.engine.Redactor.url(req.url))
                            }
                        }
                        var toastCount = 0
                        webChromeClient = object : WebChromeClient() {
                            // 网页请求选择文件（输入框的「文件」入口）：默认实现直接返回 false，
                            // 系统选择器不会被调起，表现为"点了没反应"
                            override fun onShowFileChooser(
                                webView: WebView,
                                filePathCallback: android.webkit.ValueCallback<Array<Uri>>,
                                fileChooserParams: FileChooserParams,
                            ): Boolean {
                                // 上一次还没回调的先收尾，避免网页一直等
                                fileChooserCallback?.onReceiveValue(null)
                                fileChooserCallback = filePathCallback
                                val intent = fileChooserParams.createIntent()
                                    .addCategory(Intent.CATEGORY_OPENABLE)
                                    .putExtra(Intent.EXTRA_ALLOW_MULTIPLE, fileChooserParams.mode == FileChooserParams.MODE_OPEN_MULTIPLE)
                                runCatching { fileChooser.launch(intent) }
                                    .onFailure {
                                        fileChooserCallback = null
                                        filePathCallback.onReceiveValue(null)
                                    }
                                return true
                            }
                            // target="_blank" / window.open：用临时 WebView 接住首次导航
                            // 拿到目标 URL 后转系统浏览器（吃掉新窗口，不留在容器内）
                            override fun onCreateWindow(
                                view: WebView, isDialog: Boolean, isUserGesture: Boolean, resultMsg: android.os.Message,
                            ): Boolean {
                                val tmp = WebView(view.context)
                                // v112：临时 WebView 只用来接住一次导航，交出去之后立即销毁
                                var disposed = false
                                fun dispose(w: WebView) {
                                    if (disposed) return
                                    disposed = true
                                    w.post { runCatching { w.destroy() } }
                                }
                                tmp.webViewClient = object : WebViewClient() {
                                    override fun shouldOverrideUrlLoading(v: WebView, request: android.webkit.WebResourceRequest): Boolean {
                                        val u = request.url
                                        if (u.scheme == "http" || u.scheme == "https") {
                                            runCatching {
                                                android.content.Intent(android.content.Intent.ACTION_VIEW, u).let {
                                                    it.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                                                    ctx.startActivity(it)
                                                }
                                            }
                                        }
                                        dispose(v)
                                        return true  // 一律吞掉：外部浏览器已接手 / 本地链接不另开窗口
                                    }
                                }
                                // 新窗口没有发生导航时（如 about:blank）上面不会触发，兜底定时销毁
                                tmp.postDelayed({ dispose(tmp) }, 5000)
                                (resultMsg.obj as WebView.WebViewTransport).webView = tmp
                                resultMsg.sendToTarget()
                                return true
                            }
                            override fun onConsoleMessage(message: ConsoleMessage): Boolean {
                                if (message.messageLevel() == ConsoleMessage.MessageLevel.ERROR) {
                                    val msg = message.message()
                                    consoleErrors.add("js: ${msg.take(300)}")
                                    // 上游 deepseek-account 已知 bug：平台 WAF 403 拦 GET
                                    // （官方仓库 #11601 未修），只影响账号面板，不影响推理。
                                    // 纯噪音不弹 toast，只留 LOG 供诊断。
                                    val noise = msg.startsWith("[deepseek-account]") || msg.contains("account read failed")
                                    if (!noise && toastCount < 3) {
                                        toastCount++
                                        android.widget.Toast.makeText(
                                            ctx,
                                            "web: ${msg.take(180)}",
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
            // 网页始终铺满整屏，不留底栏位置：底栏层级高于网页，展开时直接盖在网页上
            modifier = Modifier.fillMaxSize(),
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
        // v59：运行态右上角的「LOG」悬浮按钮按宝宝要求移除（遮挡 dsh 界面）。
        // 引擎日志仍照常写入 engine.err.log / engine.out.log，需要时由 dsh 内的 AI 读取。
        // 日志对话框本身保留，便于日后换个入口再接。
        }
        if (showLog) {
            AlertDialog(
                containerColor = bg,
                titleContentColor = fg,
                textContentColor = fg,
                onDismissRequest = { showLog = false },
                confirmButton = {
                    Row {
                        TextButton(onClick = { copyToClipboard(ctx, "引擎日志", logText) }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("复制全文") }
                        TextButton(onClick = { showLog = false }, colors = ButtonDefaults.textButtonColors(contentColor = fg)) { Text("关闭") }
                    }
                },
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
