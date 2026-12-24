// DSH-Mini Android 兼容 shim —— 由引擎启动时以 --require 最先加载。
//
// 背景：内核 JS（如 @deepseek-ai/node-addon-system/flock 的平台白名单）
// 只认 process.platform 为 linux/darwin/win32，NDK 编译的 node 上报
// 'android' 会被直接拒绝（flock is not supported on android-arm64）。
// 安卓 bionic 提供相同 POSIX 语义（flock(2) 等系统调用齐全），故在进程
// 最早阶段把 platform 伪装为 linux，让内核走 linux 路径；配套由壳侧把
// bionic 编译的 system.node 注入 node-addon-system-linux-arm64 包位置。
//
// 仅当运行在 android 上才生效；对 linux/macOS 等真实平台无任何影响。
'use strict';
if (process.platform === 'android') {
  Object.defineProperty(process, 'platform', { value: 'linux' });

  // process.report 在部分 bionic 构建上可能不可用；flock 加载器只读
  // report.header.glibcVersionRuntime（bionic 下应为 falsy → 选 musl 目录）。
  // 防御性包装：原生 getReport 抛错时回退最小结构。
  try {
    if (process.report && typeof process.report.getReport === 'function') {
      const orig = process.report.getReport.bind(process.report);
      process.report.getReport = function () {
        try {
          return orig();
        } catch (e) {
          return { header: { glibcVersionRuntime: undefined, osName: 'android' } };
        }
      };
    }
  } catch (e) { /* report 完全不可用时静默跳过，加载器自行处理 */ }
}
