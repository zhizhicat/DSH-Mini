# 登录 SIGSEGV 排查台账（2026-12-24 v49→v57）

**现象**：引擎正常启动（dsh web: 就绪行出现、Web UI 可用），登录 DSH 账号时引擎 SIGSEGV（code 139）。
每次必现，无任何 stdout/stderr 遗言，--report-on-fatalerror 未生成报告（native 层瞬时崩溃）。

## 已排除（外验证据）

| # | 嫌疑 | 版本 | 证据 |
|---|------|------|------|
| 1 | node 二进制损坏 | v51 | --version OK，稳定启动 |
| 2 | platform 伪装 shim 故障 | v51-v57 | [shim] 行正常，启动全绿 |
| 3 | require_builtin native 加载失败 | v51 stderr | MODULE_NOT_FOUND 已修（v52 双命名落位）；启动时加载 esm_loader 正常 |
| 4 | JS 层错误（必优雅报错） | v53/v57 | stub 缺 internal 模块、koffi 缺失均抛异常非 SIGSEGV |
| 5 | node-pty glibc prebuild | v56 | 禁用（linux-arm64.disabled）后仍崩 |
| 6 | libuv 线程池栈溢出 | v56 | UV_THREADPOOL_STACK_SIZE=16MB 仍崩 |
| 7 | OpenSSL TLS/AES/HTTPS | v57 | preload 冒烟：aes-cbc OK、rootCertificates OK、https baidu 200 |
| 8 | koffi 缺失 | v57 | require 报 "Cannot find the native Koffi module"（优雅异常非崩溃） |

## 已确认事实

- 两个自研 native（require_builtin NDK r30、system.node/flock NDK r27c）在启动路径工作正常
- 登录前引擎完整就绪，Web UI 可操作
- 崩溃点在登录流程中，具体执行路径未知（**盲区**）

## 剩余假设（未测）

| # | 假设 | 测试成本 |
|---|------|---------|
| A | libuv io_uring 在安卓被禁用/不完整，fs 操作初始化崩溃（libuv 1.45+ 行为；UV_USE_IO_URING=0 可关） | 零成本（环境变量） |
| B | V8 后台 worker 线程（1MB 栈）深 native 递归爆栈——threadpool 调大保护不到 V8 自己的线程 | 无直接开关，难测 |
| C | requireBuiltin 加载登录专用 internal 模块触发 native bug | 未知 |
| D | 登录流程的真实执行路径未知——需用户描述操作与崩溃时机 | 问用户 |

## 教训（ER-0048/LR-040 已记）

- v49 platform 伪装与 binding 目录命名打架——改 platform 必须审计所有按 platform 分支的组件
- v51 诊断三件套（node 自检/argv 落盘/stderr 分流）实战一轮定案，常驻保留

## 13:23 事实更新：两个问题分开

| 路径 | 结果 |
|---|---|
| 浏览器跳转登录 | 引擎 SIGSEGV 退出（v52/54/56/57 均复现） |
| 直接填 key | 引擎不退出，可进入对话 |
| 填 key 后对话 | `EACCES … link`，本轮失败（独立问题，原因明确） |

- 崩溃只出现在「浏览器跳转登录」路径；填 key 路径一次未崩
- 会话保存失败原因：安卓不允许 app 创建硬链接，内核用 fs.link 提交会话文件被拒
- 调用 fs.link 的具体包未定位（已排除 dsh-atomic-write / dsh-session / dsh-session-store / dsh-storage，均不含 link 调用）

## v58：会话保存修复（13:32）

- shim 内把 fs.link / fs.linkSync / fs.promises.link 替换为「目标已存在报 EEXIST，否则 copy 到中转名 + rename」（rename 在安卓可用）
- syncBuiltinESMExports() 同步 ESM 命名导出；沙箱验证 4 种调用方式 + EEXIST 均符合预期
- v57 冒烟测试已从 shim 移除（使命完成，避免每次启动对外发请求）
- 首次被调用时 stderr 记录 `[shim] fs.link replaced by copy+rename; first caller via <方式>`
- 真机结果（13:35 截图）：填 key 后发送「你好」，显示「已完成，用时 3 秒」并有回复，未再出现 EACCES link 报错
- 持久化确认（13:36 宝宝实测）：完全关闭 DSH-Mini 后重开，会话仍在 → 会话保存修复闭环
- 遗留：调用 fs.link 的具体包未定位（按行为修复，非改源码）；「新建终端」仍禁用；浏览器跳转登录 SIGSEGV 未动

## 21:16 根因定位（宝宝让 dsh 内的 AI 读日志+源码+子进程实测，我核对了代码证据）

- **根因**：本机 NDK 编译的 node v24.24.0 中 `Intl.Segmenter.prototype.segment()` 必定 SIGSEGV（ICU 78.3；ASCII 也崩；构造器/resolvedOptions/DateTimeFormat/localeCompare 正常；与 platform 伪装无关）
- **触发链**（代码逐行核对一致）：浏览器登录成功 → 拉账号 `/models`（trace 最后一条 13:06:23.933）→ `dsh-llm-deepseek/src/listing.ts` `badgeOf()` → `badgeText()` 第 121 行 `Array.from(GRAPHEMES.segment(text)).length` → 崩
- **为什么填 key 不崩**：走 tierflow（llm-pi-ai），不拉账号模型列表 [推断，未直接验证]
- **为什么没有 report**：线程定向的 SIGSEGV 不进 SignalInspector 的 sigwait [AI 推断，合理但未验证]
- **证据链缺口**：`/models` 响应里「确实有带 badge 的模型条目」没有直接证据（`declared === undefined` 时提前返回，不会走到 segment）——靠时间紧邻推出，修复后登录一次即可闭环
- **内核服务端用法**（全量 665 包 grep）：llm-deepseek / api-terminal-controller 两处真实调用，全部 `granularity: 'grapheme'`；experimental-inspector 里只是 MDN 兼容性数据表的文字；其余在 client-ui（浏览器侧，Chromium 自带 ICU，不受影响）

## v59：字簇切分替换（21:40）

- shim 内保留原生 `Intl.Segmenter` 构造器与 `resolvedOptions`，只把 `prototype.segment` 换成纯 JS 实现
- grapheme 档按 UAX #29 主要规则实现（CRLF/旗帜/emoji 序列/韩文/virama/ZWJ/前置标记/组合标记）；与原生对比：手写 35 例全一致，随机 2 万条约 98% 一致（差异均为冷门文字随机拼接）；20 万字符 77ms
- 踩坑两处：① `\uXXXX` 只认 4 位，超 BMP 码位须写 `\u{…}`（曾把 ASCII 圈进前置标记范围）；② 正则分支顺序决定回溯结果（virama 分支须排在 Extend 之前；`A|B` 接量词须加括号）
- 同时移除运行态右上角「LOG」悬浮按钮（宝宝 21:17 要求；日志文件照常写入）
- 沙箱无法复现原生崩溃，**真机验证是唯一闭环手段**：走浏览器登录不崩且账号正常显示 = 修复成立
- **真机结果（21:31 宝宝实测）：v59 浏览器登录成功** → 浏览器登录崩溃闭环；「响应含 badge」一环仍待取证实验（已给宝宝可粘贴的取证任务）
- 根治方向（未做）：重新交叉编译 node 修 ICU；验证命令 `node -e "new Intl.Segmenter(undefined,{granularity:'grapheme'}).segment('abc')"` 不加载 shim 应退出 0

## 21:34 Intl 体检（宝宝侧 dsh 内 AI 跑 tmp/intl-check.cjs，22 项各一独立子进程、不带 shim）

- **崩溃 4 项，全部是 Intl.Segmenter**：grapheme / word / sentence / containing（containing 内部同样调用 segment）；其余 18 项（Collator、NumberFormat、DateTimeFormat、PluralRules、ListFormat、RelativeTimeFormat、DisplayNames、Locale、normalize、toLocaleString 等）退出码 0
- 判断：坏点只有 Segmenter 一个类 [事实：仅此 4 项崩]；原因可能在该构建的断字/分词数据或代码路径 [推断，无原生栈不可证]
- 结论：v59 的 JS 替代已完整覆盖崩溃面，重编 node 的收益只剩「消除一个已被等价替代的崩溃」，成本为数小时 CI 且不保证修好 → 暂不做；日后升级 node 构建时顺带用上面的验证命令复查，是最省的底层修复路径
- 顺带观察：locale 传 zh-CN 时输出仍为英文（如 `Thursday, December 24, 2026`、`a, b, and c`、DisplayNames 返回 `CN`），说明该 node 的 ICU 只带了英文数据（编译选项所致，不是故障）[推断：基于输出，未核对编译参数]

## 21:45 同类项目的 node 来源对比（宝宝要求；源码浅克隆于 /tmp/cmp）

| | DSH-Mini（我们） | dsh-go（ccch1mneyyy/dsh-Go） | DSH Mobile（kelai141/dsh-mobile-apk） |
|---|---|---|---|
| node 来源 | 自己用 NDK 交叉编译 v24.24.0，CI 未指定 intl 选项（node 默认全量 ICU 内嵌，实测 78.3） | **不编译**：下载官方预编译 `node-v24.22.3-linux-arm64.tar.xz`（SHA256 钉死） | **不编译**：Termux 官方 apt 源的 `nodejs-lts` deb 包 |
| 运行方式 | bionic 原生 | proot 5.1.107 + Ubuntu 24.04 base rootfs，node 是 glibc 版 | bionic 原生，Termux bootstrap 快照解压即跑 |
| ICU | 78.3 内嵌（Segmenter 崩） | 随官方 node | 正式版 24.18.0/ICU 78；24.24.0 候选用 Termux 源 libicu 79.1 + libc++ 30（候选脚本 `scripts/source-build/android-node-candidate.json` 含各包 SHA256） |
| 路径适配 | 无需 | 由 proot 承担 | `LD_LIBRARY_PATH` 指向自身目录 + 前缀残留自检脚本（`scripts/check-prefix-residue.sh`） |

- 宝宝此前报告 dsh-go 与 DSH Mobile 均能浏览器登录成功 → 两者的 node 在同一条账号模型列表路径上未崩 [事实：宝宝实测]
- 新增的第三条修复路径：**直接采用 Termux 官方源的 nodejs-lts 包替换自编 node**（免自编、免 proot、免数小时 CI）；代价=运行时整体替换需真机全量回归 + Termux 二进制的路径/依赖适配 [未验证]

## 21:45 bash 内建命令后自旋（宝宝转来 dsh 内 AI 的报告 upload/…_e.md）

- 现象：自编 `bin/bash`（5.3.20，NDK r30 交叉编译，`tools/android/build-bash.sh`）执行任何非终止型内建命令（echo/printf/cd/: 等）后纯用户态死循环（state=R、utime 涨、stime=0），永不退出；外部命令、`exit`、`--version` 正常；`/system/bin/sh` 正常 [事实：报告复现矩阵 17 项]
- 影响：内核把每条命令交给 PATH 里的 bash，命令串含内建即挂起 → 表现为「bash 用不了/无输出」
- 根因：**未定位**。可疑 configure 项有 `bash_cv_dev_fd=whacky`、`bash_cv_job_control_missing=present` 等，均无证据 [假设]；沙箱无法跑 bionic 二进制，无法本地复现
- 模式观察：bash 自旋与 node ICU 崩溃**都是我们用 NDK r30 自编的 bionic 产物**，而采用现成预编译二进制的两个同类项目均无此二问题 [事实]；是否由 NDK r30 工具链引起 [假设，未验证]
- 方案：A 临时绕行（让内核改用 /system/bin/sh 或只在命令里用外部命令）；B 根治=换用 Termux 官方源的 bash 包（与 node 同一路线，可一并处理）；C 自修编译配置（根因未知，需多轮真机试错，不建议）
- 21:50 补查 DSH Mobile 的 bash（宝宝记忆为其自编）：**arm64 手机上用的是 Termux 官方 bootstrap 自带的 `usr/bin/bash`，不是自编**——bootstrap 取自 `github.com/termux/termux-packages/releases/download/bootstrap-2026.09.20-r1+apt.android-7/bootstrap-aarch64.zip`（`scripts/source-build/prepare-termux-bootstrap.py:21`），其余包取自 `packages.termux.dev/apt/termux-main`（`scripts/build-snapshot-arm64.mjs:10`），`scripts/check-snapshot-packages.mjs:84` 仅校验 `usr/bin/bash` 存在。它自编的是 **x86_64** 线（`scripts/source-build/bionilux/`：Debian glibc 2.41 + node v24.22.0 的 glibc guest，供模拟器/x86_64 设备），与 arm64 手机无关 [事实：源码]
- 与我们的差异：我们的 bash=NDK r30 自编 5.3.20、bionic 动态链接、`--without-bash-malloc --disable-nls --disable-multibyte` + Termux 缓存变量；DSH Mobile=Termux 社区用 termux-packages 配方编译的 bash（配方细节未查）
- 21:55 宝宝指出所指为 `Soodok/Deepseek-Harness-Local-Android`（此前查的 kelai141/dsh-mobile-apk 并非其所说；浅克隆于 /tmp/cmp/soodok）：**该仓库 bash 与 node 同样取自 Termux 官方 apt 源，不自编**——`scripts/collect-termux-runtime.sh`（991 行）用 apt 从 `packages.termux.dev/apt/termux-main` 下载 `nodejs-lts bash readline ncurses libiconv termux-tools ripgrep pcre2 openssl c-ares libicu libsqlite zlib libc++ libandroid-support ca-certificates`，`dpkg-deb -x` 解包后把 `usr/` 平铺到 runtime 根，运行时由 EngineConfig 设 `PATH`(bin)/`LD_LIBRARY_PATH`(lib) [事实：源码]
  - 它已踩过的 Termux 包适配坑（可直接借鉴）：① bash 编译期 `SYS_BASHRC` 写死 `/data/data/com.termux/files/usr/etc/bash.bashrc`、无环境变量旁路 → `scripts/patch-bash-sysbashrc.py` 二进制内等长覆盖为 `/dev/null`（issue #38）；② npm 等脚本 shebang 指向 Termux 绝对路径 → 改写；③ Android SELinux 禁 symlink → `cp` 出普通文件别名；④ 系统命令 wrapper 需 `unset LD_LIBRARY_PATH`，否则系统命令加载错误 libc 崩溃
  - 顺带：它用 Termux 源的 `ripgrep`（bionic 原生）——对应我们「ripgrep 为桌面二进制跑不起来」的问题
- 小结：三个同类项目（dsh-go / dsh-mobile-apk / Soodok）**手机端的 node 与 bash 均非自编**；仅 DSH-Mini 自编，且自编的 bash 与 node 各出一个原生级故障 [事实]
- 21:55 真机佐证（宝宝让 DSH Mobile 内 AI 写的结构报告 upload/…_b.md，包名 `app.dsh.mobile`，即 Soodok 版）：其 `files/engine/bin/bash` = **Termux 版 bash 5.3.20(1)-release，aarch64-unknown-linux-android，NDK r29 编译**，动态链接 bionic + 随包 `libandroid-support.so / libreadline.so.8 / libiconv.so / libncursesw.so.6`（engine/lib 共 75 个库）；与 `bash.bak` 仅差 45 字节（偏移 203919–203963：`/data/data/com.termux/files/usr/etc/bash.bashrc` → `/dev/null`），与 Soodok 的 `patch-bash-sysbashrc.py` 一致；PATH=`engine/bin`→`engine/usr/bin`(空)→`/system/bin`→`/system/xbin`，由 node 引擎逐条 `bash -c` 派生、无状态、无 tty [事实：真机实测]
  - 要点：Termux bash 版本号与我们**同为 5.3.20**，且已在这台手机上正常执行内建命令 → 问题不在 bash 版本，而在我们的构建方式 [事实+推断]；Termux 用 NDK r29、我们用 r30，且 Termux 的 configure/库方案不同（多字节/nls 未禁用、readline 等为动态库），无法单独归因到 NDK 版本 [假设未验证]
  - 对方案 B 的意义：可行性由「源码推断」升级为「同机实测」——适配动作仅需二进制 45 字节路径补丁 + `PATH`/`LD_LIBRARY_PATH`，另有「系统命令前 unset LD_LIBRARY_PATH」的已知坑
- 21:58 换用 Termux 包的范围建议（答宝宝「是否连 node 一起换」）：**一起准备、分两步安装**——bash 先装先验（改动小、验证快），通过后再换 node；理由=一次只换一个变量，出问题能归因。node 侧：Termux 源 `nodejs-lts` 24.24.0（与我们当前版本号相同，DSH Mobile 候选清单为证）+ libicu 79.1；换后先用 `node -e "new Intl.Segmenter(undefined,{granularity:'grapheme'}).segment('abc')"`（不加载 shim）确认退出 0，再撤 shim 的 Segmenter 替代；npm/npx 的 shebang 需改写。沙箱报错（bubblewrap/Landlock）与 node 来源无关，换 node 不会解决。
- 另：dsh 内 AI 的沙箱报错与 v56 无关——内核在 Linux 上要 bubblewrap/Landlock，安卓都没有，内核拒绝无沙箱执行；ripgrep 为桌面二进制跑不起来；读文件失败原因未知

## 22:15 v60：bash 换为 Termux 版（node 未动，留待下一版）

- 做法：新增 `tools/android/collect-termux-bash.py`（从 Termux 官方 apt 源取 bash 5.3.20 + libandroid-support 29-1 + readline 8.3.6 + libiconv 1.19.1 + ncurses，按 ELF NEEDED 递归得 4 个库；SYS_BASHRC 路径等长改 `/dev/null`；符号链接解引用），产物进 `app/src/main/assets/runtime/bash.aarch64` + `bash-lib/`（4 库共 1.81 MB），来源记录 `tools/android/termux-bash-source.json` [事实：脚本输出，--check 复跑一致]
- 二进制核对：与 Termux 原版仅差 45 字节（偏移 0x31c8e–0x31cba）；大小 880416 字节，与真机 DSH Mobile 的 bash 相同 [事实]
- 应用改动（`RuntimeInstaller` / `EngineManager` / `MainActivity`）：`ensureBashRuntime` 按戳文件 `lib/.bash-runtime` 幂等释放 bash 与库（已装旧版的设备升级后自动替换）；`ldLibraryPath()` = `node/lib:dsh/lib`（Termux 二进制 RUNPATH 写死 Termux 目录，靠 LD_LIBRARY_PATH 优先于 DT_RUNPATH 找到库）；诊断头新增带 5s 超时的 `bash --version` 自检；manifest 记 bash 来源
- 构建：本机 `/tmp/gradle-8.13` + `JAVA_HOME=/tmp/jdk-17.0.21.1+2`（系统 Java 21 无 javac，直接编会报 JAVA_COMPILER 缺失）→ `DSH-Mini-0.0.1-v60-termux-bash.apk`；APK 内 bash 与 4 库 SHA256 均与来源记录一致 [事实]
- **未验证（需真机）**：① bash 能否加载 4 个库（诊断头 `bash --version` 应为 5.3.20(1)-release 且 exit 0）；② 内建命令后能否正常退出（`echo a; echo b` 应回显两行并返回）；③ `LD_LIBRARY_PATH` 新增 `dsh/lib` 后系统命令是否仍正常（若系统命令崩溃，首疑此项）；④ 登录/会话保存是否不受影响
- 未处理：`.github/workflows/compile-runtime.yml` 的自编 bash 任务保留未删；node 仍为自编 24.24.0 + Segmenter JS 替代
- 22:33 宝宝反馈 v60「bash 这边几乎没有问题」[事实：宝宝口头]（「几乎」所指的剩余问题未追问）

## 22:50 v61：node 换为 Termux 版（运行时包 runtime-v0.0.2）

- 做法：新增 `tools/android/collect-termux-node.py`（清华镜像优先、官方源兜底，逐包对官方索引 SHA256；取 nodejs-lts 24.24.0-1 + libc++ 30 + openssl 4.1.1 + c-ares + libicu 79.1 + libsqlite + zlib，ELF NEEDED 递归得 9 个库）→ 新包布局同 v0.0.1（`node/bin/node`、`node/bin/corepack`、`node/lib/*.so`、`node/lib/node_modules`、`native/`），npm/corepack/native 原样沿用旧包，不再带 `runtime/bash.aarch64`；产物 39,015,662 字节，sha256 `7c4b1719…288a2296`，来源记录 `build/runtime-bundle/termux-node-source.json`（build/ 不入库）[事实]
- 发布：GitHub Release `runtime-v0.0.2` 新建并上传（runtime-v0.0.1 保留可回退）；三个下载地址均返回 206 [事实]
- node 内写死的 Termux 路径（未改二进制，同 Soodok 用法）：`usr/bin/bash`、`usr/bin/sh`（child_process 默认 shell）、`usr/tmp`、`usr/lib`（RUNPATH）、`usr/include` 等；对策=引擎环境新增 `SHELL=<dsh>/bin/bash`，`TMPDIR`/`LD_LIBRARY_PATH` 原已设置 [假设：默认 shell 场景是否真被触发未验证]
- 应用改动：`BUNDLE_TAG=runtime-v0.0.2`；`needsBundleUpgrade()`（manifest 无该 bundle 标签）→ MainActivity 启动时 `upgradeRuntime()` 只重下并解压运行时包、不重装内核；诊断头新增不加载 shim 的 `Intl.Segmenter` 子进程探针（exit 0=原生可用；139=仍崩）；版本 0.0.1-61
- **未验证（需真机）**：① 升级路径（下载 39MB、解压覆盖、manifest 写入）；② Termux node 能否加载 9 个库并启动内核（`node --version` 行）；③ `Intl.Segmenter 探针` 是否 exit 0——若是，下一版撤除 shim 中的纯 JS 替代；④ 登录、会话保存、`require_builtin.node` 等 NDK r30 编译的原生模块与 Termux libc++ 混用是否正常；⑤ 中文/日期显示是否改善
- 回退：manifest 删去 `bundle` 行不会回退（会再次升级）；真回退=改 `BUNDLE_TAG` 为 v0.0.1 重打包，或手机上「重装运行时」后装回 v60 APK
- 23:00 宝宝反馈 v61「没问题」，并指示撤除字簇切分替代 [事实：宝宝口头]

## 23:02 v62：撤除 Intl.Segmenter 的纯 JS 替代

- 改动仅 `android-compat-shim.cjs`：删除 v59 的 `Intl.Segmenter.prototype.segment` 替换段（约 61 行）；platform 伪装与 v58 的 fs.link 修复保留；文件头补历史说明。启动时 `ensureAndroidCompat` 每次重写该文件，装 v62 即生效，无需重装运行时 [事实：代码]
- 校验：`node --check` 通过；APK 内 shim 不含 segment 替换、含 platform 伪装与 fs.link 修复；bash assets 未变 [事实]
- **未验证（需真机）**：浏览器跳转登录成功后引擎不再 SIGSEGV（走原生 Intl.Segmenter）；登录后模型列表带 badge 的条目显示正常
- 回退：装回 v61 APK 即恢复替代
- 23:12 真机验证通过：宝宝反馈「这回也没有崩溃，正常登陆」[事实：宝宝口头] → v62 关闭此项；自编 node 的 Intl.Segmenter SIGSEGV（2026-12-24 首现）经「换 Termux node + 撤除 JS 替代」解决

## 23:17 v63：设置页运行时版本改为现读本地实际版本

- 问题（宝宝截图）：「Node 运行时」显示 5.3.20（实为 bash 版本）——设置页用 `"version"` 正则取 manifest 第一个命中，v60 起 manifest 里 bash 排在 node 前；「DSH 内核」显示的是安装 spec 常量而非已装版本 [事实：代码]
- 改法：`RuntimeInstaller.localVersions()` 现读——node=`node -p process.versions.node`、bash=`bash --version` 首行取 x.y.z（均带超时与 LD_LIBRARY_PATH）、dsh 读 `dsh/node_modules/@deepseek-ai/dsh/package.json` 的 version；设置页后台读取（读取中/读取失败/未安装三种占位）并新增「Bash 运行时」一行；manifest 的 version 字段改记现读值、dsh 另记 `spec`；删除 `BASH_VERSION`/`NODE_VERSION` 常量
- 设计意图（宝宝要求）：为将来自由选择 node/DSH 运行时版本做准备——显示值只取决于手机上的实际文件
- **未验证（需真机）**：设置页三项显示应为 Node 24.24.0 / Bash 5.3.20 / DSH 内核 0.3.0-rc.4
- 23:59 真机验证通过：宝宝反馈「显示正常」[事实：宝宝口头]

## 2026-12-25 00:01 v64：设置页版本在卸载/安装完成后即时刷新

- 缺口（v63 自查发现）：版本只在进入设置页时读一次（`LaunchedEffect(Unit)`），停留在本页点「卸载运行时」或等安装完成，三项不会跟着变，须退出再进
- 改法：以「已有可用运行时」（`uiState` 既非 NotInstalled 也非 Installing）为重读触发点，切换时先清旧值再后台读；启动/停止引擎不触发重读（避免每次起停都拉起 node/bash 子进程）
- **未验证（需真机）**：设置页内卸载后三项应变为「未安装」；重新安装完成后应自动显示新版本
