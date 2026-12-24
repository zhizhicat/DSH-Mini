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

// ---- v59 字簇切分替换：修复浏览器登录后引擎崩溃 ----
// 现象（宝宝侧实测，v52~v57 复现）：走「浏览器跳转登录」时引擎以 SIGSEGV（139）退出。
// 根因（设备上子进程实测）：本机 NDK 编译的 node v24.24.0 里，
//   new Intl.Segmenter(...).segment('abc')  必定 SIGSEGV（与输入无关，ICU 78.3）。
// 触发链：登录成功 -> 拉取账号的模型列表 -> 处理带 badge 的模型条目 ->
//   dsh-llm-deepseek 用 Intl.Segmenter 数 badge 字数 -> 原生 ICU 崩溃。
//   直接填 API key 不走账号模型发现，所以不崩。
// 修法：保留原生 Intl.Segmenter 构造器与 resolvedOptions（它们不崩），只把
//   prototype.segment 换成纯 JS 实现。内核服务端用到它的地方全部是
//   granularity: 'grapheme'（llm-deepseek / api-terminal-controller；实验检查器里
//   只是兼容性数据表的文字，不是调用），这一档按 UAX #29 主要规则实现，
//   已与原生实现在手写用例上完全一致、随机 2 万条文本上约 98% 一致
//   （差异集中在冷门文字的随机拼接）。word / sentence 两档内核未使用，只给粗略近似。
if (isAndroid && typeof Intl?.Segmenter === 'function') {
  const PREPEND = '\\u0600-\\u0605\\u06dd\\u070f\\u0890-\\u0891\\u08e2\\u{110bd}\\u{110cd}\\u{111c2}-\\u{111c3}\\u{1193f}\\u{11941}\\u{11a3a}\\u{11a84}-\\u{11a89}\\u{11d46}\\u{11f02}';
  const H_L = '\\u1100-\\u115f\\ua960-\\ua97c', H_V = '\\u1160-\\u11a7\\ud7b0-\\ud7c6', H_T = '\\u11a8-\\u11ff\\ud7cb-\\ud7fb';
  const HANGUL = '(?:[' + H_L + ']*(?:[' + H_V + ']+[' + H_T + ']*|[\\uac00-\\ud7a3][' + H_T + ']*)|[' + H_L + ']+|[' + H_T + ']+)';
  const VIRAMA = '\\u094d\\u09cd\\u0a4d\\u0acd\\u0b4d\\u0c4d\\u0ccd\\u0d4d\\u0dca\\u0e3a\\u0f84\\u103a\\u1714\\u1734\\u17d2\\u1a60\\u1b44\\u1baa\\u1bab\\u2d3b\\ua806\\ua8c4';
  const COMBINING = '(?:\\p{Grapheme_Extend}|\\p{Spacing_Mark})*';
  const CJK = '\\u3040-\\u30ff\\u3400-\\u4dbf\\u4e00-\\u9fff\\uf900-\\ufaff\\uac00-\\ud7af';
  const RES = {
    grapheme: new RegExp(
      '\\r\\n|\\p{Regional_Indicator}{2}'
      + '|\\p{Extended_Pictographic}(?:\\uFE0F\\u20E3?|\\p{Emoji_Modifier})?(?:\\u200D\\p{Extended_Pictographic}(?:\\uFE0F\\u20E3?|\\p{Emoji_Modifier})?)*' + COMBINING
      + '|' + HANGUL + COMBINING
      + '|[' + PREPEND + ']*(?:[\\s\\S](?:[' + VIRAMA + ']\\p{Lo}|\\p{Grapheme_Extend}|\\p{Spacing_Mark}|\\u200D|\\u0e33|[\\u{E0020}-\\u{E007F}]+\\u{E007F})*)',
      'gu'),
    word: new RegExp('[' + CJK + ']|[^\\s' + CJK + '\\p{P}\\p{S}]+|[\\p{P}\\p{S}]+|\\s+', 'gu'),
    sentence: /[^.!?。！？…]+[.!?。！？…]+["'”’」』）)\]]*|\s+|./gu,
  };

  function splitInto(text, granularity) {
    const re = RES[granularity];
    const list = [];
    re.lastIndex = 0;
    let index = 0, m;
    while ((m = re.exec(text)) !== null) {
      if (m[0].length === 0) { re.lastIndex++; continue; }
      const part = { segment: m[0], index, input: text };
      index += m[0].length;
      if (granularity === 'word') part.isWordLike = !/^[\s\p{P}\p{S}]+$/u.test(m[0]);
      list.push(part);
    }
    return list;
  }

  Intl.Segmenter.prototype.segment = function segment(input) {
    const text = String(input);
    const granularity = this.resolvedOptions().granularity;
    const list = splitInto(text, granularity);
    return {
      [Symbol.iterator]() { return list[Symbol.iterator](); },
      containing(index) {
        const i = Math.trunc(Number(index));
        if (!(i >= 0 && i < text.length)) return undefined;
        return list.find((s) => i >= s.index && i < s.index + s.segment.length);
      },
    };
  };
  console.error('[shim] Intl.Segmenter.prototype.segment replaced by pure-JS implementation');
}
