// DSH-Mini Android 兼容 shim —— 由引擎启动时以 --require 最先加载。
//
// 背景：内核 JS（如 @deepseek-ai/node-addon-system/flock 的平台白名单）
// 只认 process.platform 为 linux/darwin/win32，NDK 编译的 node 上报
// 'android' 会被直接拒绝。安卓 bionic 提供相同 POSIX 语义，故在进程最早
// 阶段把 platform 伪装为 linux；配套由壳侧把 bionic 编译的 system.node
// 注入 node-addon-system-linux-arm64 包位置。
//
// 仅当运行在 android 上才生效；对 linux/macOS 等真实平台无任何影响。
//
// 历史：v59~v61 曾在此替换 Intl.Segmenter.prototype.segment（自编 node 的
// ICU 在 segment() 上必 SIGSEGV）。v61 起改用 Termux 构建的 node，原生
// Intl.Segmenter 正常（真机探针 exit 0），该替换已于 v62 撤除。
'use strict';
console.error('[shim] preload entered, real platform=' + process.platform);
const isAndroid = process.platform === 'android';
if (isAndroid) {
  Object.defineProperty(process, 'platform', { value: 'linux' });
  console.error('[shim] platform now=' + process.platform);
}

// ---- v58 硬链接替换：修复会话保存失败 ----
// 现象（v57 实测）：对话时报
//   EACCES: permission denied, link '…/session.v4.jsonl.zstd.<rand>.tmp' -> '…/session.v4.jsonl.zstd'
// 原因：安卓系统不允许 app 在自己的数据目录创建硬链接，内核用 fs.link 把写好的
// 临时文件提交为正式文件时被系统拒绝，导致每一轮对话都无法保存。
// 修法：在进程内把 fs.link / fs.linkSync / fs.promises.link 换成等价实现——
//   目标已存在 -> 报 EEXIST（与 link 一致）
//   否则先把源文件复制到同目录中转名，再 rename 成目标（rename 在安卓可用，
//   且目标文件是完整内容一次性出现的）
// 与 link 的差别：源和目标不再是同一个文件的两份名字（各是一份内容），
// 对"写临时文件 -> 提交 -> 删除临时文件"的用法没有影响。
if (isAndroid) {
  const fs = require('node:fs');
  const { syncBuiltinESMExports } = require('node:module');

  function linkReplaceSync(src, dst) {
    let exists = true;
    try { fs.lstatSync(dst); } catch (e) { if (e.code === 'ENOENT') exists = false; else throw e; }
    if (exists) {
      const e = new Error(`EEXIST: file already exists, link '${src}' -> '${dst}'`);
      e.code = 'EEXIST'; e.errno = -17; e.syscall = 'link'; e.path = dst; e.dest = src;
      throw e;
    }
    const staging = `${dst}.linkshim-${process.pid}-${Date.now()}`;
    fs.copyFileSync(src, staging);
    try { fs.renameSync(staging, dst); } catch (e) { try { fs.unlinkSync(staging); } catch {} throw e; }
  }

  let reported = false;
  function noteOnce(where) {
    if (reported) return;
    reported = true;
    console.error('[shim] fs.link replaced by copy+rename; first caller via ' + where);
  }

  fs.linkSync = function linkSync(src, dst) { noteOnce('linkSync'); return linkReplaceSync(src, dst); };
  fs.link = function link(src, dst, callback) {
    noteOnce('link');
    if (typeof callback !== 'function') throw new TypeError('Callback must be a function');
    try { linkReplaceSync(src, dst); callback(null); } catch (e) { callback(e); }
  };
  fs.promises.link = async function link(src, dst) { noteOnce('promises.link'); return linkReplaceSync(src, dst); };
  // 内核是 ESM 打包，命名导出取的是补丁前的值，这里同步一次
  syncBuiltinESMExports();
  console.error('[shim] fs.link replacement installed');
}

// ---- v68 上级目录 fsync 跳过：修复附件上传失败 ----
// 现象（v67 真机诊断报告）：网页里选完文件后提示"上传失败，点击重试"；服务端返回
//   failed to store file upload: Error: EACCES: permission denied, open '/data/user/0'
// 原因：内核保存附件前（dsh-attachment-local 的 ensureDurableHome ->
//   ensureDurableDirectory(home, parse(home).root)）会从 DSH_HOME 逐级向上，
//   对每一级父目录执行 open(O_RDONLY) + fsync，一直走到 "/"。安卓不允许 app
//   打开 /data/user/0 及其上级目录，第一步 open 就被拒绝，上传随之中止。
// 修法：上级目录打不开（EACCES / EPERM）时不报错，返回一个 sync/close 都为空操作的
//   句柄，让流程继续。代价只是沙箱外的目录项不做 fsync（那部分本就由系统负责）。
// 仅对"位于 DSH_HOME 之上、只读打开"的情况生效，其它打开失败照常抛出。
if (isAndroid) {
  const fs = require('node:fs');
  const pathMod = require('node:path');
  const { syncBuiltinESMExports } = require('node:module');

  const home = (process.env.DSH_HOME || process.cwd()).replace(/\/+$/, '');
  let syncReported = false;
  function noopDirHandle(p) {
    if (!syncReported) {
      syncReported = true;
      console.error('[shim] open(dir) denied above DSH_HOME, fsync skipped; first path=' + p);
    }
    return {
      sync: async () => {},
      datasync: async () => {},
      close: async () => {},
      [Symbol.asyncDispose]: async () => {},
    };
  }
  function shouldSkip(e, p, flags) {
    if (!e || (e.code !== 'EACCES' && e.code !== 'EPERM')) return false;
    if (!(flags === 0 || flags === 'r' || flags === fs.constants.O_RDONLY)) return false;
    if (typeof p !== 'string' || !p.startsWith('/')) return false;
    const abs = pathMod.resolve(p).replace(/\/+$/, '');
    // 只放行 DSH_HOME 自身或它的上级目录
    return home === abs || home.startsWith(abs + '/');
  }

  const realOpen = fs.promises.open;
  fs.promises.open = async function open(p, flags, mode) {
    try {
      return await realOpen.call(fs.promises, p, flags, mode);
    } catch (e) {
      if (shouldSkip(e, p, flags)) return noopDirHandle(String(p));
      throw e;
    }
  };
  const realOpenCb = fs.open;
  fs.open = function open(p, flags, mode, callback) {
    // fs.open(path, flags, callback) 这种省略 mode 的写法：把参数位置理顺再转交
    let m = mode;
    if (typeof m === 'function') { callback = m; m = undefined; }
    const cb = (err, fd) => {
      if (!err) return callback(null, fd);
      if (shouldSkip(err, p, flags)) return callback(null, noopDirHandle(String(p)));
      callback(err);
    };
    return realOpenCb.call(fs, p, flags, m, cb);
  };
  syncBuiltinESMExports();
  console.error('[shim] fs.open dir-fsync tolerance installed');
}
