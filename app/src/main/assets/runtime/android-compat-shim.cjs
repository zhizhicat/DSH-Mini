// DSH-Mini Android 兼容 shim —— 由引擎启动时以 --require 最先加载。
//
// 背景：内核 JS（如 @deepseek-ai/node-addon-system/flock 的平台白名单）
// 只认 process.platform 为 linux/darwin/win32，NDK 编译的 node 上报
// 'android' 会被直接拒绝。安卓 bionic 提供相同 POSIX 语义，故在进程最早
// 阶段把 platform 伪装为 linux；配套由壳侧把 bionic 编译的 system.node
// 注入 node-addon-system-linux-arm64 包位置。
//
// 仅当运行在 android 上才生效；对 linux/macOS 等真实平台无任何影响。
'use strict';
console.error('[shim] preload entered, real platform=' + process.platform);
if (process.platform === 'android') {
  Object.defineProperty(process, 'platform', { value: 'linux' });
  console.error('[shim] platform now=' + process.platform);
}
