# NOTICE — 第三方组件分发义务

本仓库（DSH-Mini）为 MIT 许可的独立壳应用，不包含、不修改以下组件的代码；
APK 内置的组件在安装时释放到应用自己的目录，其余组件在用户设备上安装运行时，各自遵守其原许可证：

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
- **GNU 命令行工具及其运行库**（v120 起内置）：APK 内置的 `coreutils`、`findutils`、`grep`、`gawk`
  取自 Termux 官方软件源（`packages.termux.dev/apt/termux-main`，由 termux-packages 构建系统编译），
  二进制未改动；`ls`、`sort`、`awk` 等命令名在安装时以硬链接指向对应的程序文件（`coreutils`
  是多调用二进制，按命令名决定执行哪个功能）。版本与各包 SHA256 记录于 `tools/android/termux-gnu-source.json`
  （脚本 `tools/android/collect-termux-gnu.py`）。
  - GNU coreutils 9.13（GPL-3.0-or-later）：源码 https://ftp.gnu.org/gnu/coreutils/ ，构建配方
    https://github.com/termux/termux-packages/tree/master/packages/coreutils
  - GNU findutils 4.11.0（GPL-3.0-or-later）：源码 https://ftp.gnu.org/gnu/findutils/ ，构建配方
    https://github.com/termux/termux-packages/tree/master/packages/findutils
  - GNU grep 3.12（GPL-3.0-or-later）：源码 https://ftp.gnu.org/gnu/grep/ ，构建配方
    https://github.com/termux/termux-packages/tree/master/packages/grep
  - GNU gawk 5.4.2（GPL-3.0-or-later）：源码 https://ftp.gnu.org/gnu/gawk/ ，构建配方
    https://github.com/termux/termux-packages/tree/master/packages/gawk
  - 以上工具依赖的运行库（同样来自 Termux 源，二进制未改动）：
    libandroid-selinux 14.0.0.11（Public Domain，AOSP 版 libselinux，其源码目录自带的 LICENSE 写明「public domain software」）、
    OpenSSL 4.1.1（Apache-2.0）、libgmp 6.3.0（LGPL-3.0 / GPL-2.0 双许可，此处按 LGPL 使用）、
    libmpfr 4.2.2（LGPL-3.0-or-later）、PCRE2 10.50（BSD-3-Clause）。
- **node-pty 原生文件**（v119 起内置，终端用）：APK 内置的 `pty.node` 由本仓库用 Android NDK 从
  node-pty 1.2.0-beta.15 的源码（npm 包自带）编译，版权归 Microsoft 贡献者（MIT），
  源码 https://github.com/microsoft/node-pty 。上游源码未改动；其中 `openpty`、`forkpty`、`<pty.h>`
  是桌面 Linux 特有的接口，本仓库另写了一份 `tools/pty-android/pty.h` 提供安卓上的等价实现，
  编译时优先使用它（脚本 `tools/pty-android/build.sh`）。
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
