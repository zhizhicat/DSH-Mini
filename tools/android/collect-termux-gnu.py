#!/usr/bin/env python3
"""DSH-Mini: 从 Termux 官方 apt 源收集 GNU 命令行工具及其运行库，产出 APK assets。

背景（2026-12-30，v120）：安卓自带的 Toybox 缺 12 个 GNU 选项（xargs -I/-L/-d、find -regex、
grep -P、sort -h/--parallel、head -n -N、tail --pid、dd status=progress、du --block-size、
gawk 多维数组/asort），DSH 内的 AI 日常命令频繁踩空。栀栀拍板全部补齐。

取哪些包（栀栀 2026-12-30 定）：coreutils、findutils、grep、gawk。不取 curl / python3
（各自拖一套加解密库，体积大，且 web_fetch 与 node 可替代）。ripgrep 不在此处。

产物（写入 app/src/main/assets/runtime/）：
  gnu/<name>               程序文件。coreutils 是「多调用」二进制（一个文件 100 个命令名），
                           只放一份，命令名由 gnu-names.txt 在释放时用硬链接补齐
  gnu-lib/<name>.so        这些程序所需的最小库闭包（已解引用符号链接，Android app 目录禁 symlink）
                           已随 bash 打包的库（libandroid-support 等）不重复放
  gnu-names.txt            每行「命令名<TAB>实际文件名」，如 sort<TAB>coreutils、awk<TAB>gawk
来源记录写到 tools/android/termux-gnu-source.json（不进 APK）；更新产物后同步 RuntimeInstaller.GNU_RUNTIME_STAMP。

运行时由 RuntimeInstaller.ensureGnuRuntime 释放到 <bash>/bin 与 <bash>/lib（与 bash 同目录，
该目录在 PATH 里排在 /system/bin 之前，故 GNU 版优先于 Toybox；库靠 LD_LIBRARY_PATH 找到）。

用法：python3 tools/android/collect-termux-gnu.py [--check]
      --check 只校验现有产物与源索引一致，不重写
"""
import argparse
import hashlib
import json
import pathlib
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request

REPO = "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main/"
ARCH = "aarch64"
# 取用的软件包。库包由「程序 → ELF NEEDED」自动解析，不必手列
SEED_PKGS = ("coreutils", "findutils", "grep", "gawk")
# 库名不以 lib 开头的库包（按 NEEDED 反查提供者时的候选）
LIB_HINTS = {"pcre2", "openssl", "openssl3", "zlib", "readline", "ncurses", "libiconv"}
# 系统库由 bionic 提供，不从 Termux 取
SYSTEM_LIBS = {"libc.so", "libdl.so", "libm.so", "liblog.so"}
# 已随 bash 打进 APK 的库（collect-termux-bash.py），不重复放
BASH_LIBS = {"libandroid-support.so", "libreadline.so.8", "libiconv.so", "libncursesw.so.6"}
TERMUX_USR = "data/data/com.termux/files/usr"

ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT = ROOT / "app/src/main/assets/runtime"
BIN_OUT = OUT / "gnu"
LIB_OUT = OUT / "gnu-lib"
NAMES_OUT = OUT / "gnu-names.txt"
SOURCE_JSON = ROOT / "tools/android/termux-gnu-source.json"


def die(msg):
    sys.exit(f"collect-termux-gnu: {msg}")


def read_index(cache):
    gz = cache / "Packages.gz"
    if not gz.exists():
        with urllib.request.urlopen(REPO + f"dists/stable/main/binary-{ARCH}/Packages.gz", timeout=120) as r:
            gz.write_bytes(r.read())
    import gzip
    text = gzip.decompress(gz.read_bytes()).decode("utf-8")
    index = {}
    for blk in text.split("\n\n"):
        m = re.search(r"^Package: (.*)$", blk, re.M)
        if m:
            index[m.group(1)] = dict(re.findall(r"^(\w[\w-]*): (.*)$", blk, re.M))
    return index


def fetch(pkg, index, cache):
    meta = index[pkg]
    fn = meta["Filename"].split("/")[-1]
    dst = cache / fn
    want = meta["SHA256"]
    if not (dst.exists() and hashlib.sha256(dst.read_bytes()).hexdigest() == want):
        data = None
    for attempt in range(3):
        try:
            with urllib.request.urlopen(REPO + meta["Filename"], timeout=300) as r:
                data = r.read()
            break
        except OSError as e:
            if attempt == 2:
                die(f"{fn}: download failed: {e}")
            import time
            time.sleep(2)
    if hashlib.sha256(data).hexdigest() != want:
        die(f"{fn}: SHA256 mismatch against index")
    dst.write_bytes(data)
    return dst


def extract(deb, root):
    """解 .deb 到 root（有 dpkg-deb 用之，否则 ar + tar 手解）。"""
    if shutil.which("dpkg-deb"):
        subprocess.run(["dpkg-deb", "-x", str(deb), str(root)], check=True)
        return
    tmp = root.parent / "deb-tmp"
    tmp.mkdir(exist_ok=True)
    subprocess.run(["ar", "x", str(deb)], cwd=tmp, check=True)
    for member in ("data.tar.xz", "data.tar.gz", "data.tar.zst"):
        p = tmp / member
        if p.exists():
            subprocess.run(["tar", "-xf", member, "-C", str(root)], cwd=tmp, check=True)
            break
    else:
        die(f"{deb.name}: no data.tar member")
    shutil.rmtree(tmp)


def lib_candidates(so, index):
    """按库名猜提供它的包，顺序：同名 lib 包（libgmp.so → libgmp）→ 已知库包 → 其他 lib 开头的包。
    只影响解包顺序，正确性仍由「解出后文件是否存在」保证。"""
    stem = re.sub(r"^lib", "", re.sub(r"\.so.*$", "", so))
    exact = [n for n in sorted(index) if n == f"lib{stem}" or n.startswith(f"lib{stem}-")]
    others = [n for n in sorted(index) if n.startswith("lib")]
    return exact + [n for n in sorted(LIB_HINTS) if n not in exact] + [n for n in others if n not in exact]


def elf_needed(path):
    out = subprocess.run(["readelf", "-d", str(path)], capture_output=True, text=True, check=True).stdout
    return re.findall(r"\(NEEDED\).*?\[(.*?)\]", out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--check", action="store_true")
    args = ap.parse_args()

    with tempfile.TemporaryDirectory(prefix="termux-gnu-") as td:
        cache = pathlib.Path(td)
        index = read_index(cache)
        # 1) 解出种子包；库闭包需要的库包按 NEEDED 名反查提供者
        root = cache / "root"
        pkgs = list(SEED_PKGS)
        for pkg in pkgs:
            extract(fetch(pkg, index, cache), root)
        usr = root / TERMUX_USR

        # 2) 程序文件：只收指定名字；多调用二进制的 symlink 解析成「命令名 → 实际文件」
        #    不收：findutils 的 locate/updatedb，grep 的 egrep/fgrep（脚本包装），gawk 以外的 awk 变体
        want_bins = {"coreutils", "find", "xargs", "grep", "gawk"}
        binaries, names = {}, []
        for p in sorted((usr / "bin").iterdir()):
            if p.name not in want_bins and not (p.name == "awk" and "gawk" in want_bins):
                continue
            real = p.resolve()
            if not real.is_file() or real.read_bytes()[:4] != b"\x7fELF":
                die(f"{p.name}: not an ELF file ({real}, {real.read_bytes()[:8]!r}, symlink={p.is_symlink()})")
            binaries[real.name] = real
            if p.name != real.name:
                names.append((p.name, real.name))
        if want_bins - binaries.keys():
            die(f"binaries missing {want_bins - binaries.keys()}; Termux layout changed?")
        # coreutils 的 100 个命令名全部指向同一个文件
        for p in sorted((usr / "bin").iterdir()):
            if p.is_symlink() and p.resolve().name == "coreutils":
                names.append((p.name, "coreutils"))
        # awk 命令默认是 gawk（Termux 的 awk 就是 gawk 的链接；此处显式写一条以防它不存在）
        if not any(n == "awk" for n, _ in names):
            names.append(("awk", "gawk"))
        names = sorted(set(names))

        # 3) 最小库闭包：从程序出发沿 ELF NEEDED 递归；缺库时按名反查库包并解出
        closure, queue, shared, pending = {}, list(binaries.values()), set(), set()
        while queue or pending:
            if not queue:
                so = sorted(pending).pop(0)
                pending.discard(so)
                # 候选只看名字像库的包（lib* 或已知库包），避免为找一个库解遍整个源
                owner = None
                for cand_pkg in lib_candidates(so, index):
                    if cand_pkg in pkgs:
                        continue
                    extract(fetch(cand_pkg, index, cache), root)
                    if (usr / "lib" / so).exists():
                        owner = cand_pkg
                        pkgs.append(cand_pkg)
                        break
                if owner is None:
                    die(f"{so}: not provided by any Termux package")
                closure[so] = (usr / "lib" / so).resolve()
                queue.append(closure[so])
                continue
            p = queue.pop()
            for so in elf_needed(p):
                if so in SYSTEM_LIBS or so in BASH_LIBS:
                    shared.add(so)
                    continue
                if so in closure:
                    continue
                cand = usr / "lib" / so
                if not cand.exists():
                    pending.add(so)
                    continue
                closure[so] = cand.resolve()
                queue.append(closure[so])
        if not closure:
            die("library closure empty; unexpected")

        report = {
            "packages": {p: index[p]["Version"] for p in sorted(pkgs)},
            "binaries": {k: hashlib.sha256(v.read_bytes()).hexdigest() for k, v in sorted(binaries.items())},
            "names": sorted(names),
            "libs": {k: hashlib.sha256(v.read_bytes()).hexdigest() for k, v in sorted(closure.items())},
            "shared_libs": sorted(shared),
            "system_libs": sorted(SYSTEM_LIBS),
        }

        # 4) 写产物
        if not args.check:
            BIN_OUT.mkdir(parents=True, exist_ok=True)
            LIB_OUT.mkdir(parents=True, exist_ok=True)
            for d in (BIN_OUT, LIB_OUT):
                for old in d.iterdir():
                    old.unlink()
            for name, src in binaries.items():
                shutil.copyfile(src, BIN_OUT / name)
            for name, src in closure.items():
                shutil.copyfile(src, LIB_OUT / name)
            NAMES_OUT.write_text("".join(f"{a}\t{b}\n" for a, b in sorted(names)))
            SOURCE_JSON.write_text(json.dumps(report, ensure_ascii=False, indent=2) + "\n")
        else:
            for name, want_sha in report["binaries"].items():
                if hashlib.sha256((BIN_OUT / name).read_bytes()).hexdigest() != want_sha:
                    die(f"{name}: asset differs from source")
            for name, want_sha in report["libs"].items():
                if hashlib.sha256((LIB_OUT / name).read_bytes()).hexdigest() != want_sha:
                    die(f"{name}: asset differs from source")
            if NAMES_OUT.read_text() != "".join(f"{a}\t{b}\n" for a, b in sorted(names)):
                die("gnu-names.txt differs from source")

    raw = sum((BIN_OUT / n).stat().st_size for n in report["binaries"]) + \
        sum((LIB_OUT / n).stat().st_size for n in report["libs"])
    stamp_src = hashlib.sha256(json.dumps(report, sort_keys=True).encode()).hexdigest()[:12]
    print(f"packages: {', '.join(report['packages'])}")
    print(f"binaries: {len(report['binaries'])} 个文件 / {len(report['names'])} 个命令名")
    print(f"libs: {len(report['libs'])} 个（与 bash 共用 {len(report['shared_libs'])} 个）")
    print(f"原始体积: {raw / 1024:.0f} KB    stamp: termux-gnu-{stamp_src}")


if __name__ == "__main__":
    main()
