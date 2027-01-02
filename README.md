# DSH-Mini

DSH-Mini 是一个安卓壳应用，让 DSH（`@deepseek-ai/dsh`）能在手机上本地运行。
它自带 bash 和一套 GNU 命令行工具，首次启动时从网上安装 Node.js 和 DSH 内核，然后用应用内的 WebView 打开 DSH 的页面。
要求 Android 8.0 及以上，不需要 root。

## 当前状态

**测试阶段。** 当前版本 `0.0.1-v127`。

- 能做什么：安装运行时、启动 DSH、登录、对话、上传附件、在终端里执行命令、读写手机上的文件。
- 已知限制：DSH 的沙箱在安卓上不存在，命令直接在应用的工作区里执行，没有额外的隔离。
- 测试方式：从 [Releases](https://github.com/zhizhicat/DSH-Mini/releases) 下载 APK 安装。
- 安装包有两种：文件名带 `-debug` 的是调试包（约 11.8 MB），另一个是正式包（约 10.5 MB）。两者签名不同，**不能互相覆盖安装**，一台手机选定一种就一直用它。
- 证书说明：v109 起换了新的签名，从 v108 或更早的版本升级需要先卸载旧版。卸载会清掉应用数据，需要先备份工作区文件。

## 内置的命令行工具

APK 里自带 Termux 编译的 bash，以及 `coreutils`、`findutils`、`grep`、`gawk` 和它们需要的运行库。
安装后它们和 bash 放在同一个目录，这个目录排在系统目录之前，所以 `ls`、`sort`、`find`、`grep`、`awk` 等命令用的是这里的版本，而不是安卓自带的精简版。

这样做的目的是补上安卓自带工具缺失的常用选项：`sort -h`、`sort --parallel`、`head -n -N`、`xargs -I`、`xargs -L`、`xargs -d`、`grep -P`、`awk` 多维数组和 `asort`、`find -regex`、`du --block-size`、`dd status=progress`、`tail --pid`。

没有内置的工具：`curl`、`wget`、`python3`。联网可以用 DSH 自带的网页抓取，脚本可以用内置的 node。

## 源码目录

```
DSH-Mini/
├── app/                        安卓应用
│   ├── src/main/
│   │   ├── AndroidManifest.xml
│   │   ├── assets/             随 APK 打包的文件
│   │   │   ├── runtime/
│   │   │   │   ├── bash.aarch64        内置的 bash（Termux 版）
│   │   │   │   ├── bash-lib/           bash 的运行库
│   │   │   │   ├── gnu/                coreutils、findutils、grep、gawk 的程序文件
│   │   │   │   ├── gnu-lib/            上面这些工具的运行库
│   │   │   │   ├── gnu-names.txt       命令名与程序文件的对应表（如 sort → coreutils）
│   │   │   │   ├── pty/                为安卓编译的 node-pty 原生文件（终端用）
│   │   │   │   ├── android-compat-shim.cjs   安卓兼容层脚本
│   │   │   │   ├── require_builtin.node        内置的原生模块（文件读写等）
│   │   │   │   └── system-android-arm64.node   同上，按系统架构分的那份
│   │   │   ├── runtime-default-config.json   内置的默认配置（离线兜底）
│   │   │   └── config-pubkey.pem        验证配置签名用的公钥
│   │   ├── res/                界面布局与样式（安卓系统的 View + XML）
│   │   └── java/app/dsh/mini/
│   │       ├── MainActivity.kt          首页、设置页、各页面
│   │       ├── ui/                      自绘的界面控件
│   │       └── engine/
│   │           ├── DshApp.kt             应用入口，崩溃记录
│   │           ├── CrashLog.kt           崩溃记录的收集与脱敏
│   │           ├── EngineManager.kt      引擎的启动与停止
│   │           ├── EngineService.kt      前台服务，保持引擎在后台运行
│   │           ├── InstallService.kt     运行时的下载与安装（含分段下载、崩溃后继续安装）
│   │           ├── SegmentedDownload.kt  大文件的分段下载
│   │           ├── RuntimeInstaller.kt   释放内置的 bash 与 GNU 工具，安装、升级、卸载运行时
│   │           ├── RuntimeConfig.kt      读取并验证远程配置
│   │           └── Redactor.kt           日志脱敏
│   └── src/test/               自检用例（在电脑上模拟启动与安装流程）
├── locks/                      每个 DSH 版本的依赖锁文件（安装内核时使用）
├── tools/
│   ├── android/                从 Termux 源收集 bash、GNU 工具、Node 运行时包的脚本
│   ├── pty-android/            为安卓编译 node-pty 的脚本
│   ├── release/                发布工具（给配置签名、发布 Release 等）
│   └── genlocks.sh             批量生成锁文件
├── config.json                 远程配置：下载源与可选的 Node、DSH 版本清单
├── config.sig                  config.json 的签名
├── NOTICE.md                   第三方组件的来源与许可证
└── LICENSE                     MIT
```

## 应用数据目录

安装后，应用的数据都在 `/data/user/0/app.dsh.mini/` 下（不需要 root 的应用无法查看其他应用的这个目录）。

```
app.dsh.mini/
├── files/                      应用文件（卸载运行时不会动这里除 runtime/ 外的内容）
│   ├── runtime/                运行时，升级或重装时整体替换，不放用户数据
│   │   ├── bash/               bin/ 是 bash 与 GNU 命令行工具，lib/ 是它们的运行库
│   │   ├── node/               bin/node，lib/ 是 Node 的库和 npm
│   │   ├── dsh/                DSH 内核的安装目录（package.json 与 node_modules）
│   │   ├── native/             原生模块（文件读写等）
│   │   ├── compat/             安卓兼容层
│   │   └── manifest.json       已安装组件的版本清单
│   ├── dsh-home/               DSH 的主目录：账号凭据、会话记录、附件、配置
│   ├── workspace/              默认工作区，引擎在这里执行命令
│   ├── tmp/                    临时文件与安装日志（未完成的安装记录也在这里）
│   ├── cache/npm/              npm 下载缓存（安装成功后清空，失败时保留供续传）
│   ├── runtime-config.json     缓存的远程配置
│   └── runtime-config.url      上面那份配置所在的 Release
├── app_webview/                WebView 的数据（页面缓存、登录状态）
├── cache/                      系统分配给应用的一般缓存
└── shared_prefs/               应用设置（主题、选择的下载源与版本等）
```

在应用的「设置 → 运行时」里可以卸载运行时：会删除 `files/runtime/`，保留 `dsh-home/` 与 `workspace/`。

## 配置与更新

APK 通过固定地址读取 GitHub Release 里的 `config.json`，每份配置都带签名，APK 验证通过才会使用。
配置里有一个指针，指向最新配置所在的 Release；只发 APK 的新版本不需要重新上传配置。

`config.json` 的 `sources` 从 v121 起是这样写的：

```json
"sources": {
  "githubMirrors": ["https://gh-proxy.com/", "..."],
  "npmRegistry": ["https://registry.npmmirror.com", "..."],
  "bundle": "https://github.com/zhizhicat/DSH-Mini/releases/download/{tag}/runtime-bundle-node-{node}-aarch64.tar.gz",
  "locks": "https://github.com/zhizhicat/DSH-Mini/releases/download/{tag}/dsh-locks.tar.gz"
}
```

仓库类文件只写一条 GitHub 直连地址，镜像只写前缀。App 下载时先把直连地址排在第一位，再把每个镜像前缀拼在同一个地址前面，得到全部可用的下载地址。
所以新增一个镜像只需要改配置，不需要发新版 App。
配置文件自己也是按这份镜像清单去下载的。

这份配置的格式编号是 4。v121 只认编号 3，v120 及更早的版本只认编号 2；它们读到这份配置会改用安装包里自带的那份旧配置，能继续使用，但看不到新配置里的内容。

`dshVersions` 是可选的 DSH 内核版本号列表，写成字符串数组；`default.dsh` 指定其中默认使用的那一个：

```json
"default": { "node": "24.24.0", "dsh": "0.3.0-rc.4" },
"dshVersions": ["0.2.0-rc.1", "0.3.0-rc.4", "0.3.0-rc.5"]
```

列表里的每个版本都必须在仓库的 `locks/` 目录下有对应的锁文件，发布前的检查脚本会逐个核对。

## 构建

源码只在本机构建，仓库不提供在线构建。

```bash
# 签名信息放在仓库同级的 DSH-Mini-signing/signing.properties
# 需要 JDK 17 与 Gradle 9.9.4（仓库不含 gradlew；8.13 仍可构建，作为回退通道）
gradle testDebugUnitTest   # 自检
gradle assembleDebug       # 调试包
gradle assembleRelease     # 正式包
# 产物在 app/build/outputs/apk/
```

## 许可证

MIT，见 [LICENSE](LICENSE)。第三方组件的来源与许可证见 [NOTICE.md](NOTICE.md)。
