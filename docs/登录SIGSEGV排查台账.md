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

## 当前状态（13:12）

- v57 引擎可启动可登录尝试，登录即崩，暂停迭代（宝宝拍板：先停，复盘再定）
- 待确认：宝宝登录的具体操作（token 粘贴/账号密码？）与崩溃精确时机（点按钮瞬间/输入中/登录成功后 UI 刷新）
