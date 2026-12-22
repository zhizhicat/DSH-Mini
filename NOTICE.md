# NOTICE — 第三方组件分发义务

本仓库（DSH-Mini）为 MIT 许可的独立壳应用，不包含、不修改以下组件的代码；
组件在用户设备上安装运行时，各自遵守其原许可证：

- **bash**：APK 内置的 bash 二进制基于 GNU Bash 上游源码编译（GPL-3.0）。
  分发即履行 GPL 义务：源码可于 https://ftp.gnu.org/gnu/bash/ 获取。
- **Node.js**：在线安装的 bionic node 二进制，版权归 Node.js 贡献者（MIT 为主），
  源码见 https://github.com/nodejs/node 。
- **DSH 内核**：经 npm 正常安装的 DeepSeek Harness 包（**MIT**，据 npm manifest），
  壳不链接、不修改其内容，版权归其上游所有。

DSH-Mini 是非官方第三方项目，与 DeepSeek 官方无关。
架构思路致谢：Soodok 项目（MIT）的启发，未使用其任何代码。
