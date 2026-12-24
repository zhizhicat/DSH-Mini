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

// ---- v57 冒烟测试：定位登录 SIGSEGV（启动后首次 TLS 是最强嫌疑）----
// 原理：在 preload 阶段提前执行登录时会跑的原生路径，崩在哪一步，
// engine.err.log 里最后一条 [smoke] 行就是真凶现场。均为异步/捕获，不打断启动。
try {
  require('node:crypto').createCipheriv(
    'aes-128-cbc', Buffer.alloc(16, 1), Buffer.alloc(16, 2),
  ).update(Buffer.alloc(32, 3));
  console.error('[smoke] crypto aes-cbc: OK');
} catch (e) {
  console.error('[smoke] crypto aes-cbc error: ' + e.message);
}
try {
  require('node:tls').rootCertificates; // 触发内置 CA 加载路径
  console.error('[smoke] tls rootCertificates: OK (' + require('node:tls').rootCertificates.length + 'B)');
} catch (e) {
  console.error('[smoke] tls rootCertificates error: ' + e.message);
}
try {
  require('node:https').get('https://www.baidu.com', { timeout: 10000 }, function (res) {
    console.error('[smoke] https baidu: status=' + res.statusCode);
    res.resume();
  }).on('error', function (e) {
    console.error('[smoke] https baidu error: ' + e.message);
  });
  console.error('[smoke] https baidu: request dispatched');
} catch (e) {
  console.error('[smoke] https baidu sync error: ' + e.message);
}
try {
  require('/data/user/0/app.dsh.mini/files/dsh/dsh/node_modules/koffi');
  console.error('[smoke] koffi require: OK');
} catch (e) {
  console.error('[smoke] koffi require error: ' + e.message);
}
console.error('[smoke] all dispatched');
