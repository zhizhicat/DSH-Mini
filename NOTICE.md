# NOTICE — 第三方组件分发义务

本仓库（DSH-Mini）为 MIT 许可的独立壳应用，不包含、不修改以下组件的代码；
组件在用户设备上安装运行时，各自遵守其原许可证：

- **bash 及其运行库**：APK 内置的 bash 取自 Termux 官方软件源（`packages.termux.dev/apt/termux-main`，
  由 termux-packages 构建系统编译），版本与各包 SHA256 记录于 `tools/android/termux-bash-source.json`。
  相对上游二进制的唯一改动：把编译期内嵌的 `bash.bashrc` 路径字符串等长改为 `/dev/null`
  （45 字节，脚本 `tools/android/collect-termux-bash.py`）。
  - GNU Bash（GPL-3.0）：源码 https://ftp.gnu.org/gnu/bash/ ，构建配方
    https://github.com/termux/termux-packages/tree/master/packages/bash
  - Readline（GPL-3.0）：源码 https://ftp.gnu.org/gnu/readline/ ，构建配方同上仓库 `packages/readline`
  - libiconv（LGPL-2.1）：源码 https://ftp.gnu.org/pub/gnu/libiconv/ ，构建配方 `packages/libiconv`
  - ncurses（X11 许可）：源码 https://invisible-island.net/ncurses/ ，构建配方 `packages/ncurses`
  - libandroid-support（Apache-2.0 / MIT）：源码 https://github.com/termux/libandroid-support
- **Node.js 及其运行库**：在线安装的运行时包 `runtime-v0.0.2` 内的 node 取自 Termux 官方软件源
  （`nodejs-lts` 24.24.0，termux-packages 构建，二进制未改动），版权归 Node.js 贡献者（MIT 为主），
  源码见 https://github.com/nodejs/node 。随包的运行库同样来自 Termux 源：
  libc++（Apache-2.0 with LLVM Exception）、OpenSSL（Apache-2.0）、c-ares（MIT）、
  ICU（Unicode License）、SQLite（Public Domain）、zlib（Zlib）。
  各包版本与 SHA256 见构建产物目录中的 `termux-node-source.json`（由 `tools/android/collect-termux-node.py` 生成）。
  运行时包内的 npm / corepack 来自 npm 官方发布包（Artistic-2.0 / MIT）。
- **DSH 内核**：经 npm 正常安装的 DeepSeek Harness 包（**MIT**，据 npm manifest），
  壳不链接、不修改其内容，版权归其上游所有。

DSH-Mini 是非官方第三方项目，与 DeepSeek 官方无关。
架构思路致谢：Soodok 项目（MIT）的启发，未使用其任何代码。
