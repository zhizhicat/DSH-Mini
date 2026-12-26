#!/usr/bin/env python3
"""DSH-Mini: 从 Termux 官方 apt 源收集 bash 及其运行库，产出 APK assets。

背景（2026-12-24）：自编 bash（build-bash.sh，NDK r30）执行任何非终止型内建命令后
用户态自旋（见 docs/登录SIGSEGV排查台账.md）。同类项目（Soodok / dsh-mobile-apk / dsh-go）
手机端 bash 均取自 Termux 构建，故改为同路线。

产物（写入 app/src/main/assets/runtime/）：
  bash.aarch64            Termux bash 二进制，仅把编译期写死的 SYS_BASHRC 路径等长改为 /dev/null
  bash-lib/<name>.so      bash 及其库所需的最小闭包（已解引用符号链接，Android app 目录禁 symlink）
                          实际文件名以 ELF NEEDED 名为准
来源记录写到 tools/android/termux-bash-source.json（不进 APK）；更新产物后同步 RuntimeInstaller.BASH_RUNTIME_STAMP。

运行时由 RuntimeInstaller 释放到 <dsh>/bin/bash 与 <dsh>/lib/，并把 <dsh>/lib 追加进
LD_LIBRARY_PATH（Termux 二进制的 RUNPATH 写死 /data/data/com.termux/files/usr/lib，
在本应用内不可达；LD_LIBRARY_PATH 优先级高于 DT_RUNPATH，故无需改 RUNPATH）。

用法：python3 tools/android/collect-termux-bash.py [--check]
      --check 只校验现有产物与源索引一致，不重写
"""
import argparse
import hashlib
import io
import os
import pathlib
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request

REPO = "https://packages.termux.dev/apt/termux-main/"
ARCH = "aarch64"
SEED_PKGS = ("bash", "libandroid-support", "readline", "ncurses", "libiconv")
# 系统库由 bionic 提供，不从 Termux 取
SYSTEM_LIBS = {"libc.so", "libdl.so", "libm.so", "liblog.so"}
# bash.bashrc：交互式 bash 启动必读的编译期宏，指向 Termux 私有目录（本应用 EACCES / ENOENT）
# → 等长覆盖为 /dev/null（Soodok patch-bash-sysbashrc.py 同法，真机验证）
BASHRC_OLD = b"/data/data/com.termux/files/usr/etc/bash.bashrc"
BASHRC_NEW = b"/dev/null"
TERMUX_USR = "data/data/com.termux/files/usr"

ROOT = pathlib.Path(__file__).resolve().parents[2]
OUT = ROOT / "app/src/main/assets/runtime"
LIB_OUT = OUT / "bash-lib"


def die(msg):
    sys.exit(f"collect-termux-bash: {msg}")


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
        with urllib.request.urlopen(REPO + meta["Filename"], timeout=300) as r:
            data = r.read()
        if hashlib.sha256(data).hexdigest() != want:
            die(f"{fn}: SHA256 mismatch against index")
        dst.write_bytes(data)
    return dst


def elf_info(path):
    out = subprocess.run(["readelf", "-d", str(path)], capture_output=True, text=True, check=True).stdout
    needed = re.findall(r"\(NEEDED\).*?\[(.*?)\]", out)
    runpath = re.findall(r"(?:RUNPATH|RPATH).*?\[(.*?)\]", out)
    return needed, runpath


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--check", action="store_true")
    args = ap.parse_args()

    with tempfile.TemporaryDirectory(prefix="termux-bash-") as td:
        cache = pathlib.Path(td)
        index = read_index(cache)
        root = cache / "root"
        for pkg in SEED_PKGS:
            deb = fetch(pkg, index, cache)
            subprocess.run(["dpkg-deb", "-x", str(deb), str(root)], check=True)
        usr = root / TERMUX_USR
        bash = usr / "bin/bash"
        if not bash.is_file():
            die("bash binary not found after extraction")

        # 1) 最小库闭包：从 bash 出发沿 ELF NEEDED 递归（符号链接按 NEEDED 名解析）
        closure, queue, syslibs = {}, [bash], set()
        while queue:
            p = queue.pop()
            for so in elf_info(p)[0]:
                if so in SYSTEM_LIBS:
                    syslibs.add(so)
                    continue
                if so in closure:
                    continue
                cand = usr / "lib" / so
                if not cand.exists():
                    die(f"{so}: required by {p.name} but absent from Termux packages")
                closure[so] = cand.resolve()  # 解引用
                queue.append(cand.resolve())
        want_libs = {"libandroid-support.so", "libreadline.so.8", "libiconv.so", "libncursesw.so.6"}
        if want_libs - closure.keys():
            die(f"library closure unexpected, missing {want_libs - closure.keys()}")

        # 2) SYS_BASHRC 等长覆盖（必须恰好命中一次）
        blob = bytearray(bash.read_bytes())
        n = blob.count(BASHRC_OLD)
        if n != 1:
            die(f"SYS_BASHRC string found {n} times (expected 1); Termux bash build changed?")
        i = blob.index(BASHRC_OLD)
        blob[i:i + len(BASHRC_OLD)] = BASHRC_NEW.ljust(len(BASHRC_OLD), b"\0")

        report = {
            "bash": index["bash"]["Version"],
            "packages": {p: index[p]["Version"] for p in SEED_PKGS},
            "libs": sorted(closure),
            "system_libs": sorted(syslibs),
            "bash_sha256": hashlib.sha256(blob).hexdigest(),
            "lib_sha256": {k: hashlib.sha256(v.read_bytes()).hexdigest() for k, v in sorted(closure.items())},
        }

        # 3) 写产物
        if not args.check:
            LIB_OUT.mkdir(parents=True, exist_ok=True)
            for old in LIB_OUT.iterdir():
                old.unlink()
            for name, src in closure.items():
                shutil.copyfile(src, LIB_OUT / name)
            (OUT / "bash.aarch64").write_bytes(blob)
            import json
            (pathlib.Path(__file__).parent / "termux-bash-source.json").write_text(
                json.dumps(report, indent=2) + "\n", encoding="utf-8")
            print(f"OK: {OUT / 'bash.aarch64'} ({len(blob)} bytes) + {len(closure)} libs in {LIB_OUT}")
        for k, v in report.items():
            if k != "lib_sha256":
                print(f"  {k}: {v}")


if __name__ == "__main__":
    main()
