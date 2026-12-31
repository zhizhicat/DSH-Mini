package app.dsh.mini

import android.Manifest
import android.app.AlertDialog
import android.app.NotificationManager
import android.content.ComponentName
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.animation.ArgbEvaluator
import android.graphics.drawable.GradientDrawable
import android.graphics.Typeface
import android.net.Uri
import android.animation.ValueAnimator
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.provider.Settings
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewPropertyAnimator
import android.view.animation.PathInterpolator
import android.webkit.ConsoleMessage
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import app.dsh.mini.engine.CrashLog
import app.dsh.mini.engine.EngineManager
import app.dsh.mini.engine.EngineService
import app.dsh.mini.engine.InstallBus
import app.dsh.mini.engine.InstallService
import app.dsh.mini.engine.RuntimeConfig
import app.dsh.mini.engine.RuntimeInstaller
import app.dsh.mini.engine.RuntimePatch
import app.dsh.mini.ui.FlowLayout
import app.dsh.mini.ui.IconView
import app.dsh.mini.ui.StatusRingView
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
 * 界面层：安卓系统 View + XML（本分支由 Compose 版 v113 改写而来，行为逐项对照 v113）。
 */
class MainActivity : ComponentActivity() {

    private enum class UiState {
        NotInstalled, Installing, IdleReady, Starting, Running
    }

    private var uiState by render(UiState.NotInstalled)
    /** 上次全量安装没装完就退出了 App：首页显示「未完成 / 继续安装运行时」 */
    private var pendingInstall by render(false)
    private var progress by render(0f)
    private var stage by render("")
    private var engineUrl by render<String?>(null)
    private var lastError by render<String?>(null)
    private var showErrDialog by render(false)
    /** 上次运行留下的崩溃记录（未读过的那份）；null = 没有。启动时读出，用户看过即标为已读 */
    private var crashNotice by render<File?>(null)
    /** 冷启动时发现运行时包需要更新：先弹窗，用户确认后才下载（v110 起）。null = 没有待确认的更新 */
    private var pendingBundleUpgrade by render<RuntimeInstaller.Selection?>(null)
    // 设置项：启动成功后自动进入 DSH 界面（默认开）
    private var autoEnter by render(true)
    // 远程配置（版本清单与下载源）：启动先用缓存/内置，后台三路竞速拉新；origin 记录当前清单的来路（页面底部展示）
    private var appConfig by render<RuntimeConfig.Config?>(null)
    private var configOrigin by render("")
    private var configChecking by render(false)
    // 各下载源的最近一次测速结果（源地址 → 毫秒，null = 不通），与配置里的源一一对应
    private var probeLatency by render<Map<String, Long?>>(emptyMap())
    private var probing by render(false)
    // 「下载源与版本」页选中的版本（内存态，选中即刷新；持久值在 SharedPreferences，启动时读入）
    private var pickedNode by render<String?>(null)
    private var pickedDsh by render<String?>(null)
    // 「下载源与版本」页就地下载：结果状态（成功/失败文案，回到该页可见）。
    // 下载过程本身跳回首页用状态圆环展示（复用 Installing 态的 progress/stage）
    private var dlStatus by render<String?>(null)
    // 自增即请求跳回首页：下载页点「下载」后到主页看圆环进度
    private var jumpToHome by render(0)
    // 下载完成后自增，触发设置页重读本地运行时版本
    private var verTick by render(0)
    // 主题：light=白色，dark=黑色，system=跟随系统深夜模式
    private var themeMode by render("system")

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
    private var permTick by render(0)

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

    override fun onStart() {
        super.onStart()
        InstallBus.listener = ::onInstallEvent
        // 界面重建（转屏、被系统回收后重开）时安装还在后台跑：接回进度
        if (InstallBus.running && uiState != UiState.Installing) {
            uiState = UiState.Installing
            progress = InstallBus.progress
            stage = InstallBus.stage
        }
    }

    override fun onStop() {
        if (InstallBus.listener == ::onInstallEvent) InstallBus.listener = null
        super.onStop()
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
        if (RuntimeInstaller.needsBundleUpgrade(layout, currentSelection().bundleTag, currentSelection().nodeVersion)) pendingBundleUpgrade = currentSelection()
        autoEnter = getSharedPreferences("dsh_settings", MODE_PRIVATE).getBoolean("auto_enter_dsh", true)
        themeMode = getSharedPreferences("dsh_settings", MODE_PRIVATE).getString("theme_mode", "system") ?: "system"
        crashNotice = CrashLog.unread(this)
        setContentView(R.layout.activity_main)
        bindViews()
        setupViews()
        renderNow()
    }

    // ===== 版本清单（远程配置）与下载源 =====

    /** 安装过程里进度暂时不走的阶段（按阶段文字前缀判断） */
    private fun quietInstallStage(stage: String): Boolean =
        stage.startsWith("探测") || stage.startsWith("读取版本清单") || stage.startsWith("核对") ||
            stage.startsWith("解析内核依赖") || stage.startsWith("清理 npm 缓存") || stage.startsWith("检查")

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

    private fun chosenDsh(cfg: RuntimeConfig.Config): String? =
        pickedDsh?.takeIf { cfg.hasDsh(it) } ?: cfg.defaultDsh.takeIf { cfg.hasDsh(it) } ?: cfg.dsh.firstOrNull()

    /** 保存所选版本：先写内存态让页面立刻刷新，再落盘 */
    private fun pickNode(version: String) {
        pickedNode = version
        getSharedPreferences("dsh_settings", MODE_PRIVATE).edit().putString("node_version", version).apply()
    }

    private fun pickDsh(version: String) {
        pickedDsh = version
        getSharedPreferences("dsh_settings", MODE_PRIVATE).edit().putString("dsh_version", version).apply()
    }

    /**
     * 用户指定的源组（null 或 "auto" = 自动）。v115 起存的是组名（github / mirror 或某个 npm 域名）；
     * 旧版本存的是具体域名或「gh-proxy」，这里按当前配置的分组归到它所在的组，用户之前的选择不丢。
     */
    private fun chosenSourceGroup(cfg: RuntimeConfig.Config, prefKey: String): String? =
        getSharedPreferences("dsh_settings", MODE_PRIVATE).getString(prefKey, null)
            ?.takeIf { it != "auto" }?.let { RuntimeConfig.groupIdOfChoice(it, cfg.sources.githubMirrors) }
            ?.let { choice -> cfg.repoGroups.firstOrNull { choice in it.hosts }?.id ?: choice }

    /** 源所属的组：有配置按配置的分组，没有配置时只认直连 */
    private fun groupIdOfHost(host: String): String =
        appConfig?.groupIdOfHost(host) ?: if (host == RuntimeConfig.hostOf(RuntimeConfig.DEFAULT_DIRECT_URL)) RuntimeConfig.ID_GITHUB else host

    /** 当前选择汇总成安装参数：源全集交给安装链路，由竞速探测决定先用哪个；用户点选的源主机随带 */
    private fun currentSelection(): RuntimeInstaller.Selection {
        val cfg = appConfig ?: return RuntimeInstaller.defaultSelection()
        val n = chosenNode(cfg) ?: return RuntimeInstaller.defaultSelection()
        val d = chosenDsh(cfg) ?: cfg.dsh.first()
        return RuntimeInstaller.Selection(
            bundleTag = n.bundleTag,
            nodeVersion = n.version,
            dshSpec = "@deepseek-ai/dsh@$d",
            bundleSources = cfg.bundleUrls(n.bundleTag, n.version),
            npmRegistry = cfg.sources.npmRegistry.first(),
            npmRegistries = cfg.sources.npmRegistry,
            githubMirrors = cfg.sources.githubMirrors,
            pinnedBundleHosts = chosenSourceGroup(cfg, "bundle_source")?.let { cfg.groupById(it)?.hosts?.toSet() },
            pinnedNpmHosts = chosenSourceGroup(cfg, "npm_source")?.let { setOf(it) },
            // 运行时包的长度与哈希来自已签名的版本清单，下载后核对
            bundleSha256 = n.sha256,
            bundleSize = n.size,
            dshVersion = d,
            locks = cfg.locks,
        )
    }

    /** 并发测速所有源（DSH-APP 同款：一字节探测），一次最多等 8 秒 */
    private suspend fun probeAll(urls: List<String>): Map<String, Long?> = coroutineScope {
        urls.distinct().map { url -> async(Dispatchers.IO) { url to RuntimeConfig.probe(url) } }.awaitAll().toMap()
    }

    // ---- 安装/更新全部在 InstallService（前台服务）里跑，息屏或退后台不被系统掐断；
    //      进度与结果经 InstallBus 回到界面（onStart 挂监听，onStop 摘掉） ----

    private fun beginInstall(kind: String) {
        uiState = UiState.Installing
        progress = 0f
        stage = "准备中"
        lastError = null
        InstallService.start(this, kind, currentSelection())
    }

    private fun upgradeRuntime() = beginInstall(InstallService.KIND_UPGRADE)

    private fun installRuntime() = beginInstall(InstallService.KIND_INSTALL)

    /**
     * 安装进度的界面刷新（v115 修）：下载每收一个数据块就回调一次，若每次都整套刷新，主线程会被刷屏，
     * 圆环显示的是积压的旧值，攒够了一下跳过去。这里只记最新值，最多每 100ms 刷一次，且只改有变化的字段。
     */
    private val installRefresh = Runnable {
        if (uiState != UiState.Installing) uiState = UiState.Installing
        val p = InstallBus.progress
        if (kotlin.math.abs(p - progress) >= 0.001f) progress = p
        val s = InstallBus.stage
        if (s.isNotEmpty() && s != stage) stage = s
    }

    private fun scheduleInstallRefresh() {
        mainHandler.removeCallbacks(installRefresh)
        mainHandler.postDelayed(installRefresh, 100)
    }

    /** 安装服务的事件：进度刷圆环与阶段文字；结束按类型回到对应状态 */
    private fun onInstallEvent(ev: InstallBus.Event) {
        when (ev) {
            is InstallBus.Event.Update -> scheduleInstallRefresh()
            is InstallBus.Event.Done -> when (ev.kind) {
                InstallService.KIND_INSTALL -> {
                    val r = ev.result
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
                InstallService.KIND_UPGRADE -> {
                    // 暂存换入失败会自动回滚旧目录，旧运行时完好，仍可进入
                    uiState = UiState.IdleReady
                    val r = ev.result
                    if (r.isFailure) lastError = r.exceptionOrNull()?.message ?: "运行时升级失败"
                }
                // v124：补丁补装只动可选组件，成功失败都回到就绪态，结果文字显示在补丁页
                InstallService.KIND_PATCH -> {
                    uiState = UiState.IdleReady
                    verTick++
                    val r = ev.result
                    dlStatus = if (r.isSuccess) "${RuntimePatch.TITLE}已安装；文档预览仍不可用时，停止引擎后再启动一次"
                    else {
                        val msg = r.exceptionOrNull()?.message ?: "未知错误"
                        lastError = msg
                        showErrDialog = true
                        "补丁安装失败：$msg（内核未动）"
                    }
                }
                else -> {
                    uiState = UiState.IdleReady
                    verTick++
                    val r = ev.result
                    val sel = ev.selection
                    dlStatus = if (r.isSuccess) {
                        when (ev.kind) {
                            InstallService.KIND_NODE -> "Node 运行时已更新到 ${sel.nodeVersion}，旧包残留已清理"
                            else -> "DSH 内核已更新到 ${sel.dshVersion}"
                        }
                    } else {
                        val msg = r.exceptionOrNull()?.message ?: "未知错误"
                        lastError = msg
                        showErrDialog = true
                        "更新失败：$msg（原运行时未动）"
                    }
                }
            }
        }
    }

    /**
     * 「下载源与版本」页的就地下载：点「下载」后切 Installing 态并跳回首页，用状态圆环展示进度；
     * 只换用户选中的组件，失败不动现有运行时。
     */
    private fun downloadFromSettings(which: String) {
        jumpToHome++
        beginInstall(if (which == "node") InstallService.KIND_NODE else if (which == "patch") InstallService.KIND_PATCH else InstallService.KIND_DSH)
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
            runCatching { RuntimeInstaller.ensureGnuRuntime(this@MainActivity, layout) }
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
                        // 启动成功自动进 DSH 页（受设置开关控制）：在这里直接翻页，
                        // 不依赖刷新流程里的联动判断，避免状态先后顺序导致漏跳
                        if (autoEnter) page = 1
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
    }    // ====================================================================
    //  界面层（安卓系统 View + XML，替代 v113 的 Compose）
    //  原则与 Compose 版一致：界面是「状态的函数」——任何状态字段被赋值都会触发
    //  renderNow()，由它把全部状态重新刷到控件上；动画（翻页、底栏收放）另行驱动。
    // ====================================================================

    private fun themeLabel(mode: String): String = when (mode) {
        "light" -> "白色"
        "dark" -> "黑色"
        else -> "跟随系统"
    }

    private fun <T> render(initial: T) = Rendered(this, initial)

    /** 主题配色（与 v113 逐色一致） */
    private class Pal(dark: Boolean) {
        val bg = if (dark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        val fg = if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        val card = if (dark) 0xFF141414.toInt() else 0xFFF5F5F5.toInt()
        val sub = if (dark) 0xFF8A8A8A.toInt() else 0xFF6E6E6E.toInt()
        val btnBg = if (dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
        val btnFg = if (dark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
        val ringBg = if (dark) 0xFF26282C.toInt() else 0xFFE3E3E3.toInt()
        val capsule = if (dark) 0xF217181B.toInt() else 0xF2F2F2F2.toInt()
        val track = if (dark) 0xFF39393D.toInt() else 0xFFD1D1D6.toInt()
        val dark = dark
    }

    /** 状态字段委托：赋值即在主线程触发一次全量刷新（后台线程赋值则投递到主线程） */
    private class Rendered<T>(private val act: MainActivity, initial: T) : kotlin.properties.ReadWriteProperty<Any?, T> {
        private var v = initial
        override fun getValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>): T = v
        override fun setValue(thisRef: Any?, property: kotlin.reflect.KProperty<*>, value: T) {
            v = value
            act.requestRender()
        }
    }

    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    private fun requestRender() {
        if (Looper.myLooper() == Looper.getMainLooper()) renderNow() else mainHandler.post { renderNow() }
    }

    /** 当前是否深色：白色/黑色由设置直接决定，跟随系统时才读系统深夜模式状态 */
    private fun appIsDark(): Boolean = when (themeMode) {
        "light" -> false
        "dark" -> true
        else -> (resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()
    private fun dp(v: Int): Int = dp(v.toFloat())
    private fun dpF(v: Float): Float = v * resources.displayMetrics.density
    private fun argb(alpha: Float, color: Int) = (color and 0x00FFFFFF) or ((alpha * 255).toInt() shl 24)

    /** 圆角矩形背景（可带描边） */
    private fun rounded(color: Int, radiusDp: Float, strokeColor: Int = 0, strokeWidthDp: Float = 0f): GradientDrawable =
        GradientDrawable().apply {
            setColor(color)
            cornerRadius = dpF(radiusDp)
            if (strokeWidthDp > 0f) setStroke(dp(strokeWidthDp).coerceAtLeast(1), strokeColor)
        }

    private fun space(h: Float): View = View(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(h)) }

    private fun text(s: String, sp: Float, color: Int, bold: Boolean = false): TextView = TextView(this).apply {
        text = s; textSize = sp; setTextColor(color)
        if (bold) typeface = Typeface.DEFAULT_BOLD
    }

    // ---- 控件引用 ----
    private lateinit var root: FrameLayout
    private lateinit var webFrame: FrameLayout
    private lateinit var settingsScroll: ScrollView
    private lateinit var settingsRoot: LinearLayout
    private lateinit var homeRoot: LinearLayout
    private lateinit var homeTitle: TextView
    private lateinit var ring: StatusRingView
    private lateinit var ringLabel: TextView
    private lateinit var ringSub: TextView
    private lateinit var stageText: TextView
    private lateinit var errorText: TextView
    private lateinit var primaryBtn: TextView
    private lateinit var navBar: FrameLayout
    private lateinit var navItems: LinearLayout
    private lateinit var navCover: View
    private lateinit var navBurger: IconView
    private val navSlots = ArrayList<Pair<LinearLayout, Pair<IconView, TextView>>>()

    // ---- 页面与底栏的动画状态 ----
    private val pages = ArrayList<View>()                  // [首页, 网页, 设置]
    private var screenWpx = 0
    private var pageAnim: ArrayList<ViewPropertyAnimator>? = null
    private var barFullW = 0
    private var barH = 0
    private var barShrunk = false
    private var barHidden = false
    private var barJob: kotlinx.coroutines.Job? = null
    private var barBgDrawable: GradientDrawable? = null
    private val fastSlow by lazy { PathInterpolator(0.4f, 0f, 0.2f, 1f) }
    private var lastPage = -1
    private var pageInit = false

    // ---- 设置页状态（v113 中为 remember 状态，这里同为字段） ----
    private var section: String? = null
    private var sectionBack: String? = null
    private var lastSection: String? = null
    private var lastCloseTick = 0
    private var logTitle = ""
    private var logBody = ""
    private var logFiles: List<File> = emptyList()
    private var logLive = false
    private var logJob: kotlinx.coroutines.Job? = null
    private var pendingDowngrade: String? = null
    private var versionPicker by render<String?>(null)
    private val dialogs = HashMap<String, AlertDialog>()
    private var rtKey = ""
    private var probeKey = ""
    private var autoKey = ""
    private var lastJump = 0
    private var rtVersions by render<RuntimeInstaller.LocalVersions?>(null)

    // ---- 存储占用（v125）----
    private var storageUsage by render<RuntimeInstaller.StorageUsage?>(null)
    private var storageTick by render(0)
    private var storageKey = ""

    // ---- 网页层 ----
    private var webView: WebView? = null
    private var webUrl: String? = null
    private var webRecreate = 0
    private val consoleErrors = ArrayList<String>()

    // ---- 其余界面状态 ----
    private var showReinstallDialog by render(false)
    private var showClearCredDialog by render(false)
    private var showThemeDialog by render(false)
    private var showLogDialog by render(false)
    private var showDowngradeDialog by render(false)
    private var page by render(0)

    private val backCallback = object : androidx.activity.OnBackPressedCallback(false) {
        override fun handleOnBackPressed() = closeSection()
    }

    private fun bindViews() {
        root = findViewById(R.id.root)
        webFrame = findViewById(R.id.web_frame)
        settingsScroll = findViewById(R.id.settings_scroll)
        settingsRoot = findViewById(R.id.settings_root)
        homeRoot = findViewById(R.id.home_root)
        homeTitle = findViewById(R.id.home_title)
        ring = findViewById(R.id.ring)
        ringLabel = findViewById(R.id.ring_label)
        ringSub = findViewById(R.id.ring_sub)
        stageText = findViewById(R.id.stage_text)
        errorText = findViewById(R.id.error_text)
        primaryBtn = findViewById(R.id.primary_btn)
        navBar = findViewById(R.id.nav_bar)
        navItems = findViewById(R.id.nav_items)
        navCover = findViewById(R.id.nav_cover)
        navBurger = findViewById(R.id.nav_burger)
        pages.add(homeRoot); pages.add(webFrame); pages.add(settingsScroll)
        listOf(R.id.nav_home, R.id.nav_dsh, R.id.nav_settings, R.id.nav_hide).forEach { id ->
            val box = findViewById<LinearLayout>(id)
            navSlots.add(box to (box.getChildAt(0) as IconView to box.getChildAt(1) as TextView))
        }
    }

    private fun setupViews() {
        val kinds = listOf(IconView.Kind.Home, IconView.Kind.Term, IconView.Kind.Tune, IconView.Kind.Hide)
        navSlots.forEachIndexed { i, (box, pair) ->
            pair.first.kind = kinds[i]
            box.background = rounded(0, 999f)
            box.setOnClickListener {
                when (i) {
                    0 -> if (!barShrunk) page = 0
                    1 -> {
                        if (barShrunk) return@setOnClickListener
                        if (uiState != UiState.Running || engineUrl == null) {
                            Toast.makeText(this, "引擎未启动 · 请先在首页启动", Toast.LENGTH_SHORT).show()
                        } else page = 1
                    }
                    2 -> if (!barShrunk) page = 2
                    3 -> hideBar()
                }
            }
        }
        navBurger.kind = IconView.Kind.Burger
        navCover.setOnClickListener { showBar() }
        barBgDrawable = rounded(0, 999f)
        navBar.background = barBgDrawable
        navBar.clipToOutline = true
        errorText.setOnClickListener { showErrDialog = true }
        primaryBtn.setOnClickListener {
            when (uiState) {
                UiState.NotInstalled -> installRuntime()
                UiState.IdleReady -> startEngine()
                UiState.Running -> stopEngine()
                else -> {}
            }
        }
        // 主按钮宽度占屏幕三分之二；环下文字最宽 86%
        root.post {
            val w = root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
            screenWpx = w
            primaryBtn.layoutParams = primaryBtn.layoutParams.apply { width = (w * 2f / 3f).toInt() }
            for (v in listOf<View>(stageText, errorText)) v.layoutParams = v.layoutParams.apply { width = (w * 0.86f).toInt() }
        }
        // 首次量到自然宽度后固定下来：之后收放只改容器宽度，不重新挤压内容
        navBar.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ ->
            if (barFullW == 0 && navItems.width > 0 && !barShrunk) {
                barFullW = navItems.width
                barH = v.height
                navItems.layoutParams = navItems.layoutParams.apply { width = barFullW }
            }
        }
        onBackPressedDispatcher.addCallback(this, backCallback)
    }

    // ================= 全量刷新 =================

    private var rendering = false
    private var rerender = false

    private fun renderNow() {
        if (!::root.isInitialized) return
        if (rendering) { rerender = true; return }
        rendering = true
        try { renderOnce() } finally { rendering = false }
        if (rerender) { rerender = false; renderNow() }
    }

    private fun renderOnce() {
        val pal = Pal(appIsDark())
        applyWindowBars(pal)
        root.setBackgroundColor(pal.bg)
        renderHome(pal)
        renderWeb()
        renderSettings(pal)
        renderDialogs(pal)
        // 页面切换放在最后：首次进入 DSH 页时网页层已经建好
        renderPages()
        renderNav(pal)
    }

    /** 系统栏与页面同色；浅色主题下状态栏/导航栏图标用深色 */
    private fun applyWindowBars(pal: Pal) {
        window.statusBarColor = pal.bg
        window.navigationBarColor = pal.bg
        val mask = View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR or View.SYSTEM_UI_FLAG_LIGHT_NAVIGATION_BAR
        val flags = window.decorView.systemUiVisibility and mask.inv()
        window.decorView.systemUiVisibility = if (pal.dark) flags else flags or mask
    }

    // ================= 首页 =================

    private fun renderHome(pal: Pal) {
        homeRoot.setBackgroundColor(pal.bg)
        homeTitle.setTextColor(pal.fg)
        val okColor = 0xFF61AB83.toInt()
        val badColor = 0xFFE0524D.toInt()
        val runColor = 0xFF5C7C99.toInt()
        val label = when (uiState) {
            UiState.NotInstalled -> if (pendingInstall) "未完成" else "未安装"
            UiState.Installing -> "安装中"
            UiState.Starting -> "启动中"
            UiState.Running -> "运行中"
            else -> if (lastError != null) "异常" else "未启动"
        }
        ringLabel.text = label
        ringLabel.setTextColor(pal.fg)
        if (uiState == UiState.Installing) {
            ringSub.visibility = View.VISIBLE
            ringSub.text = "${(progress * 100).toInt()}%"
        } else ringSub.visibility = View.GONE
        ringSub.setTextColor(pal.sub)
        ring.trackColor = pal.ringBg
        ring.progress = progress
        ring.mode = when (uiState) {
            UiState.NotInstalled -> StatusRingView.Mode.Empty
            // 安装中：进度在走就显示进度弧；处于进度不走的阶段（探测、核对、解析依赖）改为流动，表示仍在干活
            UiState.Installing -> if (quietInstallStage(stage)) StatusRingView.Mode.Flow else StatusRingView.Mode.Progress
            UiState.Starting -> StatusRingView.Mode.Spin
            else -> StatusRingView.Mode.Full
        }
        ring.ringColor = when (uiState) {
            UiState.NotInstalled -> pal.ringBg
            UiState.Installing -> runColor
            UiState.Starting, UiState.Running -> okColor
            else -> if (lastError != null) badColor else okColor
        }

        if (uiState == UiState.Installing) {
            stageText.visibility = View.VISIBLE
            stageText.text = stage
            stageText.setTextColor(pal.sub)
        } else stageText.visibility = View.GONE

        val showErr = lastError != null && uiState != UiState.Installing && uiState != UiState.Starting
        if (showErr) {
            errorText.visibility = View.VISIBLE
            errorText.text = lastError
            errorText.setTextColor(pal.sub)
        } else errorText.visibility = View.GONE

        val (btnText, enabled) = when (uiState) {
            UiState.NotInstalled -> (if (pendingInstall) "继续安装运行时" else "安装运行时") to true
            UiState.IdleReady -> "启动引擎" to true
            UiState.Running -> "关闭引擎" to true
            UiState.Installing -> "安装运行时" to false
            UiState.Starting -> "启动引擎" to false
        }
        primaryBtn.text = btnText
        primaryBtn.isEnabled = enabled
        primaryBtn.background = rounded(if (enabled) pal.btnBg else argb(0.12f, pal.fg), 999f)
        primaryBtn.setTextColor(if (enabled) pal.btnFg else argb(0.38f, pal.fg))
    }

    // ================= 页面切换（与 v113 同一套调度：按三页实际位置安排，每次只动两页） =================

    private fun renderPages() {
        // 引擎启动成功自动进 DSH 页（受设置开关控制）；引擎退出后从 DSH 页回落首页
        val k = "$uiState|$engineUrl|$autoEnter"
        if (k != autoKey) {
            autoKey = k
            if (uiState == UiState.Running && engineUrl != null) {
                if (autoEnter) page = 1
            } else if (page == 1) page = 0
        }
        // 下载页点「下载」后跳回首页
        if (jumpToHome != lastJump) {
            lastJump = jumpToHome
            if (jumpToHome > 0) page = 0
        }
        if (screenWpx == 0) screenWpx = root.width.takeIf { it > 0 } ?: resources.displayMetrics.widthPixels
        val w = screenWpx.toFloat()
        if (w <= 0f) return
        if (!pageInit) {
            // 首次：三页按序号排到右侧屏幕外，首页在屏内
            pageInit = true
            for (i in 0..2) pages[i].translationX = i * w
        }
        // 位置一律读「页面此刻实际在哪」（动画进行中就是中途位置），与 v113 的 Animatable.value 同义；
        // 曾经用「目标位置」记账，刷新打断动画后会把页面错当成已到位，结果不再补动画（自动进 DSH 页失灵的根因）
        pageAnim?.forEach { it.cancel() }
        val anims = ArrayList<ViewPropertyAnimator>()
        fun pos(p: Int): Float {
            val x = pages[p].translationX
            return if (x.isNaN()) 0f else x
        }
        val a = (0..2).filter { it != page }.minByOrNull { kotlin.math.abs(pos(it)) }!!
        val dir = if (page > a) 1f else -1f
        val from = pos(page)
        // 新页不在来向一侧（或在更远处）→ 先瞬移到屏幕外（看不见，无感）
        if (from * dir < 0f || kotlin.math.abs(from) > w) pages[page].translationX = dir * w
        for (p in 0..2) {
            val cur = pos(p)
            val target = when {
                p == page -> 0f
                p == a && kotlin.math.abs(cur) < w -> -dir * w       // 正在离场的旧页
                kotlin.math.abs(cur) >= w -> cur                      // 已在屏幕外：原地不动
                else -> if (cur < 0f) -w else w                       // 被打断停在屏幕内的页：就近退出
            }
            if (target != cur) anims.add(pages[p].animate().translationX(target).setDuration(250).setInterpolator(fastSlow))
        }
        pageAnim = anims
        // 进入 DSH 页自动收起底栏；离开自动展开
        if (page != lastPage) {
            lastPage = page
            if (page == 1) hideBar() else showBar()
        }
    }

    // ================= 底部导航：收起两段（收拢成圆环 → 滑到右下角），展开反向 =================

    private fun hideBar() {
        if (barShrunk) return
        barShrunk = true
        barJob?.cancel()
        animateBarWidth(barFullW, barH)
        navItems.animate().alpha(0f).setDuration(120).setInterpolator(fastSlow)
        navBurger.animate().alpha(1f).setDuration(100).setStartDelay(150).setInterpolator(fastSlow)
        val pal = Pal(appIsDark())
        animateBarColor(pal.bg)
        barBgDrawable?.setStroke(dp(1f), pal.sub)
        // 点击层固定为底栏原始尺寸：不能用 match_parent，那会把收起后的底栏撑到整屏高
        navCover.layoutParams = navCover.layoutParams.apply { width = barFullW; height = barH }
        navCover.visibility = View.VISIBLE
        navCover.isClickable = false   // 收拢期间先不接点击，滑到位后可点开
        barJob = lifecycleScope.launch {
            delay(250)
            barHidden = true
            navCover.isClickable = true
            navBar.animate().translationX(screenWpx / 2f - dpF(20f) - barH / 2f).setDuration(250).setInterpolator(fastSlow)
        }
        renderNav(pal)
    }

    private fun showBar() {
        if (!barShrunk) return
        barJob?.cancel()
        barHidden = false
        navCover.isClickable = false
        navBar.animate().translationX(0f).setDuration(250).setInterpolator(fastSlow)
        barJob = lifecycleScope.launch {
            delay(250)
            barShrunk = false
            animateBarWidth(barH, barFullW)
            navItems.animate().alpha(1f).setDuration(120).setStartDelay(110).setInterpolator(fastSlow)
            navBurger.animate().alpha(0f).setDuration(100).setInterpolator(fastSlow)
            val pal = Pal(appIsDark())
            animateBarColor(pal.capsule)
            barBgDrawable?.setStroke(0, 0)
            navCover.visibility = View.GONE
            renderNav(pal)
        }
    }

    private fun animateBarWidth(from: Int, to: Int) {
        if (from <= 0 || to <= 0) return
        ValueAnimator.ofInt(from, to).apply {
            duration = 250
            interpolator = fastSlow
            addUpdateListener {
                navBar.layoutParams = navBar.layoutParams.apply { width = it.animatedValue as Int }
            }
            start()
        }
    }

    private fun animateBarColor(to: Int) {
        val from = barBgDrawable?.color?.defaultColor ?: to
        if (from == to) { barBgDrawable?.setColor(to); return }
        ValueAnimator.ofInt(from, to).apply {
            duration = 250
            interpolator = fastSlow
            setEvaluator(ArgbEvaluator())
            addUpdateListener { barBgDrawable?.setColor(it.animatedValue as Int) }
            start()
        }
    }

    private fun renderNav(pal: Pal) {
        val labels = listOf("首页", "DSH", "设置", "隐藏底栏")
        navSlots.forEachIndexed { i, (box, pair) ->
            val selected = page == i && !barShrunk
            val selBg = if (pal.dark) 0xFFFFFFFF.toInt() else 0xFF000000.toInt()
            val selFg = if (pal.dark) 0xFF000000.toInt() else 0xFFFFFFFF.toInt()
            box.background = rounded(if (selected) selBg else 0, 999f)
            pair.first.color = if (selected) selFg else pal.sub
            pair.second.text = labels[i]
            pair.second.setTextColor(if (selected) selFg else pal.sub)
        }
        navBurger.color = pal.fg
        if (!barShrunk) {
            barBgDrawable?.setColor(pal.capsule)
            barBgDrawable?.setStroke(0, 0)
        }
    }

    // ================= 网页层：引擎运行时常驻，切走只隐藏不销毁 =================

    private fun renderWeb() {
        val url = engineUrl
        if (uiState == UiState.Running && url != null) {
            if (webView == null || webUrl != url) createWebView(url)
            // 每个目标地址只主动加载一次（加载后由页面自己导航）。
            // v113 用「当前地址是否以目标地址开头」判断，页面一改写地址（去掉 token、路由变化）就会被判成未加载
            // 而反复重载；这里改为按「是否已对这个地址发起过加载」判断，切回 DSH 页不再刷新
            val wv = webView ?: return
            if (webLoadedFor != url && wv.height > 0) loadWebTarget(wv, url)
        } else if (webView != null) {
            webFrame.removeAllViews()
            runCatching { webView?.destroy() }
            webView = null
            webUrl = null
            webLoadedFor = null
            webRecreate = 0
        }
    }

    private var webLoadedFor: String? = null

    /** 对目标地址发起一次加载并记账（预热与兜底两条路径共用，保证只加载一次） */
    private fun loadWebTarget(w: WebView, target: String) {
        if (webLoadedFor == target) return
        webLoadedFor = target
        w.loadUrl(target)
    }

    /** 布局坏道自愈：整个销毁重建 WebView 并重载（上限 2 次） */
    private fun recreateWebView() {
        val url = webUrl ?: return
        webFrame.removeAllViews()
        runCatching { webView?.destroy() }
        webView = null
        webLoadedFor = null   // 新建的 WebView 要重新加载一次
        createWebView(url)
    }

    private fun createWebView(url: String) {
        webUrl = url
        val ctx: android.content.Context = this
        // WebView 直接铺满网页层（底栏层级更高，展开时盖在网页上）
        val wv = WebView(ctx)
        webFrame.addView(wv, FrameLayout.LayoutParams(MATCH_PARENT, MATCH_PARENT))
        webView = wv
        wv.settings.javaScriptEnabled = true
        wv.settings.domStorageEnabled = true
        wv.settings.useWideViewPort = false
        wv.settings.loadWithOverviewMode = false
        wv.settings.builtInZoomControls = true
        wv.settings.displayZoomControls = false
        // 新窗口请求（target="_blank" / window.open）走 onCreateWindow，
        // 不装这个通道点登录类链接会被 WebView 吞掉直接白屏
        wv.settings.setSupportMultipleWindows(true)
        // v112：页面不得打开本地文件与内容提供器；不允许 https 页面混入 http 资源
        wv.settings.allowFileAccess = false
        wv.settings.allowContentAccess = false
        wv.settings.mixedContentMode = android.webkit.WebSettings.MIXED_CONTENT_NEVER_ALLOW
        wv.addJavascriptInterface(object {
            @android.webkit.JavascriptInterface
            fun onLayoutBroken() {
                // 上限 2 次重建，防无限循环
                wv.post { if (webRecreate < 2) { webRecreate++; recreateWebView() } }
            }
        }, "DshMini")
        wv.webViewClient = object : WebViewClient() {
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
                        Intent(Intent.ACTION_VIEW, u).let {
                            it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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
        wv.webChromeClient = object : WebChromeClient() {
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
                                Intent(Intent.ACTION_VIEW, u).let {
                                    it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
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
                        Toast.makeText(ctx, "web: ${msg.take(180)}", Toast.LENGTH_LONG).show()
                    }
                }
                return true
            }
        }
        // Soodok 式预热：用真实尺寸的占位页（about:blank 不走正常
        // 视口初始化），让 Blink 在正确尺寸下完成 ICB 初始化
        wv.loadData(
            "<!DOCTYPE html><html><body style='height:100vh;margin:0'>warmup</body></html>",
            "text/html", "utf-8",
        )
        // 等 View 有尺寸且预热完成后加载真正的 WebUI
        fun loadWhenSized(w: WebView, target: String, tries: Int) {
            if (w.height > 0) {
                w.postDelayed({ loadWebTarget(w, target) }, 120)
                return
            }
            if (tries <= 0) { loadWebTarget(w, target); return }
            w.postDelayed({ loadWhenSized(w, target, tries - 1) }, 60)
        }
        wv.post { loadWhenSized(wv, url, 50) }
    }

    // ================= 设置页 =================

    private fun openSection(name: String, back: String? = null) {
        sectionBack = back
        section = name
        renderNow()
    }

    /** 返回上一层，同时把「上一层是谁」清掉（v96 及之前没清，返回会原地不动） */
    private fun closeSection() {
        section = sectionBack
        sectionBack = null
        renderNow()
    }

    private fun renderSettings(pal: Pal) {
        // closeTick 变化 = 外部请求收起子页（下载页点「下载」后跳回首页）
        if (jumpToHome != lastCloseTick) {
            lastCloseTick = jumpToHome
            if (jumpToHome > 0) { section = null; sectionBack = null }
        }
        // 进「下载源与版本」页自动查一次版本清单更新（只在远端比本地新时才拉完整 config）
        if (section == "下载源与版本" && lastSection != "下载源与版本" && !configChecking) refreshConfig()
        lastSection = section
        backCallback.isEnabled = section != null

        // 运行时版本：以"是否已有可用运行时"为重新读取的触发点
        val rtReady = uiState != UiState.NotInstalled && uiState != UiState.Installing
        val key = "$rtReady|$verTick"
        if (key != rtKey) {
            rtKey = key
            rtVersions = null
            lifecycleScope.launch(Dispatchers.IO) {
                rtVersions = if (rtReady && RuntimeInstaller.isInstalled(layout)) RuntimeInstaller.localVersions(layout)
                else RuntimeInstaller.LocalVersions(null, null, null)
            }
        }
        // v125：进诊断页（或装完、手动刷新）时量一次存储占用；文件多，放后台线程量
        if (section == "诊断") {
            val key = "$rtReady|$verTick|$storageTick"
            if (key != storageKey) {
                storageKey = key
                storageUsage = null
                lifecycleScope.launch(Dispatchers.IO) {
                    storageUsage = runCatching { RuntimeInstaller.storageUsage(layout) }.getOrNull()
                }
            }
        }
        fun shown(v: String?, fail: String) = v ?: if (rtVersions == null) "读取中…" else fail
        val nodeVer = shown(rtVersions?.node, if (rtReady) "读取失败" else "未安装")
        val bashVer = shown(rtVersions?.bash, if (rtReady) "读取失败" else "未安装")
        val dshVer = shown(rtVersions?.dsh, if (rtReady) "读取失败" else "未安装")
        val appVer = runCatching { packageManager.getPackageInfo(packageName, 0).versionName }.getOrNull() ?: "0.0.1"

        val keepY = settingsScroll.scrollY
        settingsRoot.removeAllViews()
        settingsRoot.setBackgroundColor(pal.bg)
        settingsRoot.addView(space(10f))
        // 标题行：设置首页居中显示"设置"；分类页左上角是返回箭头 + 分类名
        val titleRow = FrameLayout(this).apply { layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT) }
        if (section == null) {
            titleRow.addView(text("设置", 18f, pal.fg, bold = true), FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.CENTER_HORIZONTAL))
        } else {
            val back = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(0, 0, dp(12f), 0)
                layoutParams = FrameLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT, Gravity.TOP or Gravity.START)
                setOnClickListener { closeSection() }
            }
            back.addView(IconView(this@MainActivity).apply { kind = IconView.Kind.ArrowLeft; color = pal.fg }, LinearLayout.LayoutParams(dp(18f), dp(18f)))
            back.addView(View(this), LinearLayout.LayoutParams(dp(8f), 1))
            back.addView(text(section ?: "", 18f, pal.fg, bold = true))
            titleRow.addView(back)
        }
        settingsRoot.addView(titleRow)
        settingsRoot.addView(space(28f))

        /** 分类页里的设置项容器（容器后留 18dp） */
        fun group(build: LinearLayout.() -> Unit) {
            val g = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
            }
            g.build()
            settingsRoot.addView(g)
            settingsRoot.addView(space(18f))
        }
        /** 一行设置项：左名称、右值/箭头；整行可点（行后留 8dp） */
        fun LinearLayout.row(label: String, value: String? = null, arrow: Boolean = false, onClick: (() -> Unit)? = null): LinearLayout {
            val r = LinearLayout(this@MainActivity).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(14f), dp(13f), dp(14f), dp(13f))
                background = rounded(pal.card, 12f)
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                if (onClick != null) {
                    isClickable = true
                    setOnClickListener { onClick() }
                }
            }
            r.addView(text(label, 14f, pal.fg), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            if (value != null) r.addView(text(value, 12f, pal.sub), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8f) })
            if (arrow) r.addView(IconView(this@MainActivity).apply { kind = IconView.Kind.ArrowRight; color = pal.sub }, LinearLayout.LayoutParams(dp(14f), dp(14f)))
            addView(r)
            addView(space(8f))
            return r
        }
        fun LinearLayout.info(label: String, value: String) = row(label, value)
        /** 权限行：名称 + 说明在左，状态在右；granted=null 表示状态读不到（厂商私有） */
        fun LinearLayout.perm(label: String, desc: String, granted: Boolean?, onClick: () -> Unit) {
            val r = row(label, onClick = onClick)
            r.removeAllViews()
            val col = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
            col.addView(text(label, 14f, pal.fg))
            col.addView(text(desc, 12f, pal.sub), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4f) })
            r.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
            val t = when (granted) { true -> "已开启"; false -> "未开启"; null -> "去设置" }
            // 未开启用主色提醒去开，已开启/仅入口用次要色
            r.addView(text(t, 12f, if (granted == false) pal.fg else pal.sub))
        }

        when (section) {
            null -> for (name in listOf("通用", "主题", "权限", "运行时", "诊断", "关于")) {
                // 设置首页六行直接排列、行距 8dp（与 v113 一致：首页不套分组容器，分组容器会多出 18dp）
                settingsRoot.row(name, arrow = true) { openSection(name) }
            }
            "通用" -> group {
                val r = row("启动成功后自动进入 DSH 界面")
                // 开关配色：轨道始终是灰色，开启=圆钮在右且为绿色，关闭=圆钮在左且为白色
                val sw = Switch(this@MainActivity).apply {
                    scaleX = 0.85f; scaleY = 0.85f
                    isChecked = autoEnter
                    trackTintList = ColorStateList.valueOf(pal.track)
                    thumbTintList = ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(0xFF34C759.toInt(), 0xFFFFFFFF.toInt()),
                    )
                    setOnCheckedChangeListener { _, b ->
                        autoEnter = b
                        getSharedPreferences("dsh_settings", MODE_PRIVATE).edit().putBoolean("auto_enter_dsh", b).apply()
                    }
                }
                r.addView(sw)
            }
            "主题" -> group { row("外观", themeLabel(themeMode), onClick = { showThemeDialog = true }) }
            "权限" -> group {
                // 从系统设置/授权弹窗返回时 permTick 变化 → 触发重绘，状态随之刷新
                perm("通知", "允许 DSH-Mini 发送通知", notificationsGranted()) { openNotificationSettings() }
                // 自启动是厂商私有开关，安卓读不到状态，只提供入口
                perm("自启动", "允许应用开机或后台自动启动", null) { openAutostartSettings() }
                perm("后台运行", "不受电池优化限制，保持引擎在后台运行", batteryIgnored()) { requestIgnoreBattery() }
                perm("存储", "读取照片、视频与音频", storageGranted()) { requestStorage() }
                if (Build.VERSION.SDK_INT >= 30) {
                    perm("所有文件", "管理手机存储中的全部文件。开启后 AI 执行的命令可以读写整个共享存储（下载、文档等），建议只在需要时开启", allFilesGranted()) { openAllFilesSettings() }
                }
            }
            "运行时" -> group {
                row("下载源与版本", arrow = true) { openSection("下载源与版本", "运行时") }
                row("DSH 补丁", arrow = true) { openSection("DSH 补丁", "运行时") }
                info("Node 运行时", nodeVer)
                info("Bash 运行时", bashVer)
                info("DSH 内核", dshVer)
                row("卸载运行时", "移除内核与运行时") { showReinstallDialog = true }
            }
            "下载源与版本" -> {
                val cfg = appConfig
                if (cfg == null) {
                    group { info("版本清单", "读取失败") }
                } else {
                    val nSel = chosenNode(cfg) ?: cfg.node.first()
                    val dSel = chosenDsh(cfg) ?: cfg.dsh.first()
                    val bundleUrls = cfg.bundleUrls(nSel.bundleTag, nSel.version)
                    val npmUrls = cfg.sources.npmRegistry
                    // 进页（或换了 Node 版本导致运行时包地址变化）即并发测速
                    val pk = (bundleUrls + npmUrls).joinToString("|")
                    if (pk != probeKey) {
                        probeKey = pk
                        probing = true
                        lifecycleScope.launch(Dispatchers.IO) {
                            probeLatency = probeAll(bundleUrls + npmUrls)
                            probing = false
                        }
                    }
                    val installedNode = if (rtReady) rtVersions?.node else null
                    val installedDsh = if (rtReady) rtVersions?.dsh else null
                    // 引擎运行中或下载进行中禁止就地下载：换 node 是动引擎脚下的地板，必须先停
                    val engineBlocked = when (uiState) {
                        UiState.Starting, UiState.Running -> "引擎运行中，停止后可下载"
                        UiState.Installing -> "下载进行中"
                        else -> null
                    }
                    settingsRoot.addView(text("选择从哪里下载、要哪一版运行环境。所选版本与已安装不同时，可在卡片里直接下载。", 12f, pal.sub), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    settingsRoot.addView(space(12f))
                    downloadCard(pal, "Node.js", nSel.version, cfg.node.map { it.version }, bundleUrls, "bundle_source", installedNode, engineBlocked,
                        onPickVersion = { pickNode(it) },
                        onDownload = if (engineBlocked != null) null else ({ downloadFromSettings("node") }))
                    settingsRoot.addView(space(12f))
                    downloadCard(pal, "DSH 内核", dSel, cfg.dsh, npmUrls, "npm_source", installedDsh, engineBlocked,
                        onPickVersion = { v ->
                            // 降级防护：选了比已安装更旧的版本，先确认并卸载运行时，卸载后回首页重装
                            if (installedDsh != null && RuntimeInstaller.compareVersions(installedDsh, v) > 0) {
                                pendingDowngrade = v
                                showDowngradeDialog = true
                            } else pickDsh(v)
                        },
                        onDownload = if (engineBlocked != null) null else ({
                            if (installedDsh != null && RuntimeInstaller.compareVersions(installedDsh, dSel) > 0) {
                                // 点下载时选的仍是比已装更旧的版本：走降级防护
                                pendingDowngrade = dSel
                                showDowngradeDialog = true
                            } else downloadFromSettings("dsh")
                        }))
                    settingsRoot.addView(space(12f))
                    settingsRoot.addView(text(configOrigin, 12f, pal.sub), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    dlStatus?.let {
                        settingsRoot.addView(space(6f))
                        settingsRoot.addView(text(it, 12f, pal.sub), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                    }
                }
            }
            // v124：补丁页——可选组件一行一项，文字在左（名称+状态）、下载或 ✓ 在右
            "DSH 补丁" -> {
                settingsRoot.addView(text("可选组件不随内核一起安装，需要时在这里单独下载。", 12f, pal.sub), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                settingsRoot.addView(space(12f))
                val engineBlocked = when (uiState) {
                    UiState.Starting, UiState.Running -> "引擎运行中，停止后可下载"
                    UiState.Installing -> "下载进行中"
                    else -> null
                }
                group {
                    val st = rtVersions?.patch
                    val installed = st?.installedVersion
                    val sub = when {
                        !rtReady -> "未安装内核"
                        rtVersions == null -> "读取中…"
                        st == null -> "读取失败"
                        st.upToDate -> "已安装 $installed"
                        st.applicable.not() -> "当前内核版本没有文档预览组件，无法补装"
                        installed != null -> "已安装 $installed，与当前内核不匹配 · ${RuntimePatch.SIZE_NOTE}"
                        else -> "未安装 · ${RuntimePatch.SIZE_NOTE}"
                    }
                    val r = row(RuntimePatch.TITLE)
                    r.removeAllViews()
                    val col = LinearLayout(this@MainActivity).apply { orientation = LinearLayout.VERTICAL }
                    col.addView(text(RuntimePatch.TITLE, 14f, pal.fg))
                    col.addView(text(sub, 12f, pal.sub), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { topMargin = dp(4f) })
                    r.addView(col, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                    val right = when {
                        !rtReady || st?.applicable == false -> text("—", 12f, pal.sub)
                        st != null && st.upToDate -> text("✓ 已安装", 13f, pal.fg)
                        engineBlocked != null -> text(engineBlocked, 12f, pal.sub)
                        // 状态还没读出来时不给按钮，避免在不知道有没有补丁的情况下误下
                        rtVersions == null || st == null -> text("读取中…", 12f, pal.sub)
                        else -> text(if (installed != null) "重新下载" else "下载", 13f, pal.fg).apply {
                            isClickable = true
                            setPadding(dp(8f), dp(4f), dp(0f), dp(4f))
                            setOnClickListener { downloadFromSettings("patch") }
                        }
                    }
                    r.addView(right)
                }
                dlStatus?.let {
                    settingsRoot.addView(text(it, 12f, pal.sub), LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
                }
            }
            "诊断" -> group {
                row("安装日志") {
                    openLog("安装日志（实时）", listOf(
                        File(layout.tmpDir, "npm-dryrun.log"),
                        File(layout.tmpDir, "npm-dryrun.err"),
                        File(layout.tmpDir, "npm-install.log"),
                        File(layout.tmpDir, "npm-install.err"),
                    ), live = true)
                }
                row("引擎日志") { openLog("引擎日志", listOf(File(layout.tmpDir, "engine.log"))) }
                row("崩溃记录") { openLog("崩溃记录", CrashLog.all(this@MainActivity)) }
                // v125：存储占用明细——进诊断页或装完后量一次，点标题行可手动刷新
                row("存储占用", storageUsage?.let { "合计 ${RuntimeInstaller.StorageUsage.mb(it.filesTotal)}" } ?: "读取中…") { storageTick++ }
                storageUsage?.let { u ->
                    for (item in u.items) info(item.label, RuntimeInstaller.StorageUsage.mb(item.bytes))
                    val rest = u.filesTotal - u.items.sumOf { it.bytes }
                    if (rest > 0) info("其他文件", RuntimeInstaller.StorageUsage.mb(rest))
                }
                row("清除账号凭据", "退出 DeepSeek 登录") { showClearCredDialog = true }
            }
            "关于" -> group {
                info("应用版本", appVer)
                row("项目地址", arrow = true) { openInBrowser(this@MainActivity, "https://github.com/zhizhicat/DSH-Mini") }
            }
        }
        settingsScroll.setBackgroundColor(pal.bg)
        settingsScroll.post { settingsScroll.scrollTo(0, keepY) }
    }

    /** 「下载源与版本」页的一张卡片：名称 + 版本选择框，下面一排源标签，再下是就地下载区 */
    private fun downloadCard(
        pal: Pal, title: String, version: String, versions: List<String>, sources: List<String>, prefKey: String,
        installed: String?, blocked: String?,
        onPickVersion: (String) -> Unit, onDownload: (() -> Unit)?,
    ) {
        val prefs = getSharedPreferences("dsh_settings", MODE_PRIVATE)
        val chosenGroup = appConfig?.let { chosenSourceGroup(it, prefKey) }
        val line = argb(0.35f, pal.sub)
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14f), dp(10f), dp(14f), dp(14f))
            background = rounded(pal.card, 12f)
            layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
        }
        // 名称与版本框同一行、垂直居中
        val head = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        head.addView(text(title, 14f, pal.fg, bold = true), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
        head.addView(text(version, 12f, pal.fg).apply {
            background = rounded(0, 6f, line, 1f)
            setPadding(dp(8f), 0, dp(8f), 0)
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener { versionPicker = title }
        }, LinearLayout.LayoutParams(WRAP_CONTENT, dp(20f)))
        card.addView(head)
        card.addView(space(12f))
        val flow = FlowLayout(this)
        fun chip(name: String, state: String?, selected: Boolean, onClick: () -> Unit) {
            val ch = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(10f), dp(5f), dp(10f), dp(5f))
                background = if (selected) rounded(0xFF34C759.toInt(), 50f) else rounded(0, 50f, line, 1f)
                isClickable = true
                setOnClickListener { onClick(); renderNow() }
            }
            ch.addView(text(name, 12f, if (selected) 0xFFFFFFFF.toInt() else pal.fg, bold = true))
            if (state != null) ch.addView(text(state, 12f, if (selected) 0xFFFFFFFF.toInt() else pal.sub), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(5f) })
            flow.addView(ch)
        }
        chip("自动选择", null, chosenGroup == null) {
            prefs.edit().putString(prefKey, "auto").apply()
        }
        // 源按组显示：同组的几个域名算一项，状态取组内最快的那个；点选记组名，组内谁先响应用谁
        val groups: Map<String, List<String>> = sources.groupBy { groupIdOfHost(RuntimeConfig.hostOf(it)) }
        for ((groupId, groupUrls) in groups) {
            val ms = groupUrls.mapNotNull { probeLatency[it] }.minOrNull()
            val state = when {
                ms != null -> "$ms ms"
                probing -> "测速中…"
                else -> "不通"
            }
            val name = appConfig?.labelOf(groupUrls.first()) ?: RuntimeConfig.labelOf(groupUrls.first(), emptyList())
            chip(name, state, chosenGroup == groupId) {
                prefs.edit().putString(prefKey, groupId).apply()
            }
        }
        card.addView(flow)
        // 就地下载区：所选版本与已安装不同时出现；点击后跳回首页看圆环进度
        if (installed != null && installed != version) {
            card.addView(space(10f))
            if (onDownload != null) {
                val dl = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
                dl.addView(text("本地 $installed", 12f, pal.sub), LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
                dl.addView(text("下载 $version", 13f, pal.fg).apply {
                    isClickable = true
                    setOnClickListener { onDownload() }
                    setPadding(dp(8f), dp(4f), dp(0f), dp(4f))
                })
                card.addView(dl)
            } else {
                card.addView(text("本地 $installed · ${blocked ?: "暂不可下载"}", 12f, pal.sub))
            }
        }
        settingsRoot.addView(card)
    }

    private fun renderLogs(files: List<File>): String {
        val head = if (logLive) {
            "阶段：$stage    进度：${(progress * 100).toInt()}%\n" +
                "npm 段：${RuntimeInstaller.npmPhase}    已下载：${RuntimeInstaller.npmFetched}    已解包/总数：${RuntimeInstaller.npmAdded}/${RuntimeInstaller.npmTotal}\n\n"
        } else ""
        return head + stageTiming() + files.joinToString("\n\n") { f ->
            "==== ${f.name} ====\n" + runCatching {
                f.readText().trim().takeLast(3000).ifBlank { "(空)" }
            }.getOrDefault("(不存在)")
        }
    }

    /** 阶段耗时（v116-beta2）：安装报告里每次安装各用了几秒；运行时包下载一行附分段数与平均速度 */
    private fun stageTiming(): String {
        val marks = InstallBus.stageMarks()
        if (marks.isEmpty()) return ""
        val lines = marks.map { m ->
            val sec = m.ms / 1000.0
            val extra = if (m.name.startsWith("下载运行时") && RuntimeInstaller.bundleBytes > 0 && m.ms > 0) {
                val mbps = RuntimeInstaller.bundleBytes / 1048576.0 / sec
                "    ${RuntimeInstaller.bundleSegments} 段，平均 ${"%.1f".format(mbps)} MB/s"
            } else ""
            "${m.name}    ${"%.1f".format(sec)}s$extra"
        }
        return "==== 阶段耗时 ====\n" + lines.joinToString("\n") + "\n\n"
    }

    private fun openLog(title: String, files: List<File>, live: Boolean = false) {
        logTitle = title
        logFiles = files
        logLive = live
        logBody = renderLogs(files)
        showLogDialog = true
    }

    // ================= 对话框：由状态标志驱动，标志为真即显示、为假即关闭 =================

    private fun renderDialogs(pal: Pal) {
        // 运行时包需要更新
        val sel = pendingBundleUpgrade
        if (sel != null) {
            dlg("upgrade", pal, "运行时需要更新",
                "版本清单里的 Node 运行时（${sel.nodeVersion}）和手机上已安装的不是同一份。\n\n" +
                    "更新只替换 Node 和原生模块，下载约 ${sel.bundleSize / 1024 / 1024} MB；" +
                    "DSH 内核、账号和工作区文件都不会动。下载完成后会先核对文件，核对通过才安装。\n\n现在更新吗？",
                negative = "稍后" to { pendingBundleUpgrade = null },
                positive = "更新" to { pendingBundleUpgrade = null; upgradeRuntime() })
        } else dismiss("upgrade")
        // 报错链路
        val err = lastError
        if (err != null && showErrDialog) {
            dlg("err", pal, "报错链路", err, small = true,
                negative = "复制" to { copyToClipboard(this, "报错链路", err) },
                positive = "关闭" to { showErrDialog = false })
        } else dismiss("err")
        // 主题
        if (showThemeDialog) {
            val d = dlg("theme", pal, "主题设置", null, positive = "关闭" to { showThemeDialog = false })
            val list = d.findViewById<LinearLayout>(R.id.dialog_list) ?: return
            // 每次刷新都重建列表（先清空），否则会在同一个列表里不断追加
            list.removeAllViews()
            for ((mode, label) in listOf("light" to "白色", "dark" to "黑色", "system" to "跟随系统")) {
                val choose = {
                    themeMode = mode
                    getSharedPreferences("dsh_settings", MODE_PRIVATE).edit().putString("theme_mode", mode).apply()
                    showThemeDialog = false
                }
                val r = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(4f), 0, dp(4f))
                    isClickable = true
                    setOnClickListener { choose() }
                }
                // 圆钮自己也要响应点击（与整行同一动作）
                r.addView(RadioButton(this).apply {
                    buttonTintList = ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(pal.fg, pal.sub),
                    )
                    isChecked = themeMode == mode
                    setOnClickListener { choose() }
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                r.addView(text(label, 14f, pal.fg), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8f) })
                list.addView(r)
            }
        } else dismiss("theme")
        // 卸载运行时
        if (showReinstallDialog) {
            dlg("reinstall", pal, "卸载运行时", "将停止引擎并删除已安装的运行时与内核。卸载后可重新安装，继续吗？",
                positive = "卸载" to { showReinstallDialog = false; uninstallRuntime() },
                negative = "取消" to { showReinstallDialog = false })
        } else dismiss("reinstall")
        // 降级内核
        if (showDowngradeDialog) {
            dlg("downgrade", pal, "降级 DSH 内核",
                "${pendingDowngrade ?: ""} 比当前已安装的 ${rtVersions?.dsh ?: ""} 旧。降级前需要先卸载运行时：引擎与内核会被删除，账号、会话和附件会保留。卸载后回到首页重新安装即可。",
                positive = "卸载并选用此版本" to {
                    showDowngradeDialog = false
                    pendingDowngrade?.let { pickDsh(it) }
                    uninstallRuntime()
                },
                negative = "取消" to { showDowngradeDialog = false })
        } else dismiss("downgrade")
        // 上次运行崩溃：启动即提示（内容是崩溃现场的开头），看过标为已读；全文在「诊断 → 崩溃记录」
        val crash = crashNotice
        if (crash != null) {
            val head = runCatching { crash.readText() }.getOrDefault("").take(900)
            dlg("crash", pal, "上次运行时发生了崩溃",
                "App 上次意外退出了，崩溃现场已保存。\n\n$head",
                positive = "知道了" to { CrashLog.markRead(crash); crashNotice = null },
                negative = "稍后" to { crashNotice = null })
        } else dismiss("crash")
        // 清除账号凭据
        if (showClearCredDialog) {
            dlg("clearcred", pal, "清除账号凭据",
                "将停止引擎，并删除 DeepSeek 登录凭据和页面保存的登录信息（Cookie 与网站数据）。清除后可重新登录，继续吗？",
                positive = "清除" to { showClearCredDialog = false; clearAccountCredentials() },
                negative = "取消" to { showClearCredDialog = false })
        } else dismiss("clearcred")
        // 日志查看（实时日志每秒重读）
        if (showLogDialog) {
            val d = dlg("log", pal, logTitle, logBody, small = true,
                negative = "复制全文" to { copyToClipboard(this, logTitle, logBody) },
                positive = "关闭" to { showLogDialog = false })
            d.findViewById<TextView>(R.id.dialog_message)?.text = logBody
            if (logJob == null) logJob = lifecycleScope.launch {
                while (showLogDialog) {
                    delay(1000)
                    logBody = renderLogs(logFiles)
                    dialogs["log"]?.findViewById<TextView>(R.id.dialog_message)?.text = logBody
                }
                logJob = null
            }
        } else { logJob?.cancel(); logJob = null; dismiss("log") }
        // 版本选择（Node.js / DSH 内核两张卡片各一个）
        val which = versionPicker
        if (which != null) {
            val cfg = appConfig
            if (cfg == null) { versionPicker = null; return }
            val versions = if (which == "Node.js") cfg.node.map { it.version } else cfg.dsh
            val current = if (which == "Node.js") (chosenNode(cfg) ?: cfg.node.first()).version else (chosenDsh(cfg) ?: cfg.dsh.first())
            val d = dlg("picker", pal, which, null, positive = "关闭" to { versionPicker = null }, listMaxDp = 360f)
            val list = d.findViewById<LinearLayout>(R.id.dialog_list) ?: return
            // 每次刷新都重建列表（先清空），否则会在同一个列表里不断追加
            list.removeAllViews()
            for (v in versions) {
                val choose = {
                    if (which == "Node.js") pickNode(v) else {
                        val rtReady = uiState != UiState.NotInstalled && uiState != UiState.Installing
                        val installedDsh = if (rtReady) rtVersions?.dsh else null
                        if (installedDsh != null && RuntimeInstaller.compareVersions(installedDsh, v) > 0) {
                            pendingDowngrade = v
                            showDowngradeDialog = true
                        } else pickDsh(v)
                    }
                    versionPicker = null
                }
                val r = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(0, dp(2f), 0, dp(2f))
                    isClickable = true
                    setOnClickListener { choose() }
                }
                // 圆钮自己也要响应点击（与整行同一动作）：否则点圆钮只是勾选，不选中也不关闭
                r.addView(RadioButton(this).apply {
                    buttonTintList = ColorStateList(
                        arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf()),
                        intArrayOf(pal.fg, pal.sub),
                    )
                    isChecked = v == current
                    setOnClickListener { choose() }
                }, LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT))
                r.addView(text(v, 14f, pal.fg), LinearLayout.LayoutParams(WRAP_CONTENT, WRAP_CONTENT).apply { marginStart = dp(8f) })
                list.addView(r)
            }
        } else dismiss("picker")
    }

    /** 标志为真时创建并显示（已显示则沿用）。用户自行关掉时由 reset 把标志清回，避免下次刷新又弹出 */
    private fun dlg(
        key: String, pal: Pal, title: String, message: String?, small: Boolean = false, listMaxDp: Float = 0f,
        positive: Pair<String, () -> Unit>? = null, negative: Pair<String, () -> Unit>? = null,
    ): AlertDialog {
        var d = dialogs[key]
        if (d == null || !d.isShowing) {
            val b = AlertDialog.Builder(this)
            b.setCustomTitle(FrameLayout(this).apply {
                setPadding(dp(24f), dp(20f), dp(24f), 0)
                addView(text(title, 18f, pal.fg, bold = true))
            })
            val content = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                setPadding(dp(24f), dp(8f), dp(24f), dp(8f))
            }
            if (message != null) {
                val tv = text(message, if (small) 11f else 14f, pal.fg).apply { id = R.id.dialog_message }
                val sv = ScrollView(this).apply {
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(if (key == "log") 320 else 340))
                    addView(tv)
                }
                content.addView(sv)
            } else {
                val sv = ScrollView(this).apply {
                    isVerticalScrollBarEnabled = false
                    layoutParams = if (listMaxDp > 0f) LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                    else LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                }
                if (listMaxDp > 0f) {
                    // 限高要作用在滚动框上：列表超过高度才可滚
                    sv.layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, dp(listMaxDp).coerceAtMost(resources.displayMetrics.heightPixels * 2 / 3))
                }
                sv.addView(LinearLayout(this).apply {
                    id = R.id.dialog_list
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT)
                })
                content.addView(sv)
            }
            b.setView(content)
            if (positive != null) b.setPositiveButton(positive.first) { _, _ -> positive.second() }
            if (negative != null) b.setNegativeButton(negative.first) { _, _ -> negative.second() }
            d = b.create()
            val dd = d
            dd.setOnDismissListener {
                if (dialogs[key] === dd) {
                    dialogs.remove(key)
                    when (key) {
                        "upgrade" -> pendingBundleUpgrade = null
                        "err" -> showErrDialog = false
                        "theme" -> showThemeDialog = false
                        "reinstall" -> showReinstallDialog = false
                        "downgrade" -> showDowngradeDialog = false
                        "clearcred" -> showClearCredDialog = false
                        "log" -> showLogDialog = false
                        "picker" -> versionPicker = null
                        "crash" -> crashNotice = null
                    }
                }
            }
            dialogs[key] = dd
            dd.show()
            dd.window?.setBackgroundDrawable(rounded(pal.bg, 28f))
            for (w in listOf(AlertDialog.BUTTON_POSITIVE, AlertDialog.BUTTON_NEGATIVE, AlertDialog.BUTTON_NEUTRAL)) {
                dd.getButton(w)?.setTextColor(pal.fg)
            }
        }
        return d
    }

    private fun dismiss(key: String) {
        val d = dialogs.remove(key) ?: return
        if (d.isShowing) d.dismiss()
    }

    // 用系统浏览器打开外部链接；没有能打开的应用时静默忽略，不让 App 崩溃
    private fun openInBrowser(ctx: android.content.Context, url: String) {
        runCatching {
            Intent(Intent.ACTION_VIEW, Uri.parse(url)).let {
                it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(it)
            }
        }
    }

    companion object {
        private const val MATCH_PARENT = ViewGroup.LayoutParams.MATCH_PARENT
        private const val WRAP_CONTENT = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}
