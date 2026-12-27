#!/usr/bin/env python3
"""DSH-Mini: 从 Termux 官方 apt 源收集 node 及其运行库，组装在线运行时包 runtime-bundle-aarch64.tar.gz。

背景（2026-12-24）：自编 node（build-node.sh，NDK r30）的 Intl.Segmenter 必 SIGSEGV，
靠 android-compat-shim.cjs 的纯 JS 替代绕行。同类项目手机端 node 均取自 Termux 构建，故改为同路线。

包内布局（与 runtime-v0.0.1 保持一致，RuntimeInstaller 解压到 <dsh>/）：
  node/bin/node, node/bin/corepack        来自 Termux nodejs-lts
  node/lib/<name>.so                       node 的最小库闭包（ELF NEEDED 递归，符号链接已解引用）
  node/lib/node_modules/                   npm / corepack（沿用 runtime-v0.0.1 内的原样内容，减少变量）
  native/napi-v9-android-arm64/…           沿用 runtime-v0.0.1
不再包含 runtime/bash.aarch64（bash 已改由 APK assets 释放，见 collect-termux-bash.py）。

Termux 二进制的 RUNPATH 写死 /data/data/com.termux/files/usr/lib（本应用不可达），
运行时靠 LD_LIBRARY_PATH=<dsh>/node/lib 找库（应用已有该设置）。

用法：python3 tools/android/collect-termux-node.py --old-bundle <runtime-v0.0.1 的 tar.gz> [--out-dir DIR]
"""
import argparse
import gzip
import hashlib
import io
import json
import pathlib
import re
import shutil
import subprocess
import sys
import tarfile
import tempfile
import urllib.request

REPOS = (
    "https://mirrors.tuna.tsinghua.edu.cn/termux/apt/termux-main/",  # 国内镜像，快
    "https://packages.termux.dev/apt/termux-main/",                  # 官方源，兜底
)
ARCH = "aarch64"
SEED_PKGS = ("nodejs-lts", "libc++", "openssl", "c-ares", "libicu", "libsqlite", "zlib", "libffi")
SYSTEM_LIBS = {"libc.so", "libdl.so", "libm.so", "liblog.so"}
TERMUX_USR = "data/data/com.termux/files/usr"
ROOT = pathlib.Path(__file__).resolve().parents[2]


def die(msg):
    sys.exit(f"collect-termux-node: {msg}")

def safe_name(name: str) -> bool:
    """压缩包条目名能否安全落盘：相对路径、不含反斜杠/空字节、每一段都不是空串或 . 或 .."""
    if not name or len(name) > 4096 or "\\" in name or "\x00" in name or name.startswith("/"):
        return False
    clean = name.removesuffix("/")
    return bool(clean) and all(p not in ("", ".", "..") for p in clean.split("/"))



def fetch(path, cache):
    """按 REPOS 顺序下载相对路径，返回字节。"""
    dst = cache / path.replace("/", "_")
    if dst.exists():
        return dst.read_bytes()
    last = None
    for repo in REPOS:
        try:
            with urllib.request.urlopen(repo + path, timeout=600) as r:
                data = r.read()
            dst.write_bytes(data)
            return data
        except Exception as e:  # noqa: BLE001
            last = e
    die(f"download failed for {path}: {last}")


def read_index(cache):
    text = gzip.decompress(fetch(f"dists/stable/main/binary-{ARCH}/Packages.gz", cache)).decode("utf-8")
    index = {}
    for blk in text.split("\n\n"):
        m = re.search(r"^Package: (.*)$", blk, re.M)
        if m:
            index[m.group(1)] = dict(re.findall(r"^([\w-]+): (.*)$", blk, re.M))
    return index


def elf_needed(path):
    out = subprocess.run(["readelf", "-d", str(path)], capture_output=True, text=True, check=True).stdout
    return re.findall(r"\(NEEDED\).*?\[(.*?)\]", out), re.findall(r"(?:RUNPATH|RPATH).*?\[(.*?)\]", out)


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--old-bundle", required=True, type=pathlib.Path)
    ap.add_argument("--out-dir", type=pathlib.Path, default=ROOT / "build/runtime-bundle")
    ap.add_argument("--node-pkg", default="nodejs-lts",
                    help="Termux node 包名：nodejs-lts（24 LTS 线）或 nodejs（26 现行线）")
    args = ap.parse_args()

    with tempfile.TemporaryDirectory(prefix="termux-node-") as td:
        cache = pathlib.Path(td) / "cache"
        cache.mkdir()
        root = pathlib.Path(td) / "root"
        index = read_index(cache)
        versions = {}
        seed_pkgs = (args.node_pkg,) + SEED_PKGS[1:]
        for pkg in seed_pkgs:
            meta = index.get(pkg) or die(f"{pkg} not in index")
            data = fetch(meta["Filename"], cache)
            if hashlib.sha256(data).hexdigest() != meta["SHA256"]:
                die(f"{pkg}: SHA256 mismatch against index")
            deb = cache / pathlib.Path(meta["Filename"]).name
            deb.write_bytes(data)
            subprocess.run(["dpkg-deb", "-x", str(deb), str(root)], check=True)
            versions[pkg] = meta["Version"]
        usr = root / TERMUX_USR
        node = usr / "bin/node"
        if not node.is_file():
            die("node binary not found after extraction")

        # 1) 最小库闭包
        closure, queue, syslibs, missing = {}, [node], set(), []
        while queue:
            p = queue.pop()
            for so in elf_needed(p)[0]:
                if so in SYSTEM_LIBS:
                    syslibs.add(so)
                    continue
                if so in closure:
                    continue
                cand = usr / "lib" / so
                if not cand.exists():
                    missing.append(f"{so} (needed by {p.name})")
                    continue
                closure[so] = cand.resolve()
                queue.append(cand.resolve())
        if missing:
            die(f"library closure incomplete: {missing}")

        # 2) 写死的 Termux 路径（仅供审阅，不改二进制）
        strings = subprocess.run(["strings", "-n", "20", str(node)], capture_output=True, text=True, check=True).stdout
        hardcoded = sorted(set(re.findall(r"/data/data/com\.termux/[^\s\x00]+", strings)))

        # 3) 组装：新 node + 新库 + 旧包的 npm/corepack/native
        out_dir = args.out_dir
        if out_dir.exists():
            shutil.rmtree(out_dir)
        stage = out_dir / "stage"
        (stage / "node/bin").mkdir(parents=True)
        (stage / "node/lib").mkdir(parents=True)
        shutil.copy2(node, stage / "node/bin/node")
        for name, src in closure.items():
            shutil.copy2(src, stage / "node/lib" / name)
        kept = []
        with tarfile.open(args.old_bundle, "r:gz") as old:
            for m in old.getmembers():
                if not m.isfile():
                    continue
                # 与 APK 侧的解压检查同规则（PROJECT-RULES 第 7 节）：相对路径、无 ..、无反斜杠、无空段，且必须落在 stage 内
                if not safe_name(m.name):
                    die(f"old bundle has unsafe path: {m.name!r}")
                if m.name.startswith(("node/lib/node_modules/", "native/")) or m.name == "node/bin/corepack":
                    f = old.extractfile(m)
                    dst = (stage / m.name).resolve()
                    if not dst.is_relative_to(stage.resolve()):
                        die(f"old bundle entry escapes stage: {m.name!r}")
                    dst.parent.mkdir(parents=True, exist_ok=True)
                    dst.write_bytes(f.read())
                    dst.chmod(0o755 if m.name == "node/bin/corepack" else 0o644)
                    kept.append(m.name)
        if "node/lib/node_modules/npm/bin/npm-cli.js" not in kept:
            die("old bundle has no npm at node/lib/node_modules/npm/bin/npm-cli.js")

        out_dir.mkdir(parents=True, exist_ok=True)
        # 文件名带 node 版本号（PROJECT-RULES 第 4 节），不同版本的包不会同名
        tar_path = out_dir / f"runtime-bundle-node-{versions[args.node_pkg]}-aarch64.tar.gz"
        with tarfile.open(tar_path, "w:gz", compresslevel=6) as tar:
            for p in sorted(stage.rglob("*")):
                if p.is_file():
                    ti = tar.gettarinfo(str(p), arcname=str(p.relative_to(stage)))
                    ti.uid = ti.gid = 0
                    ti.uname = ti.gname = ""
                    with p.open("rb") as fh:
                        tar.addfile(ti, fh)
        shutil.rmtree(stage)
        shutil.copy2(node, out_dir / "node.aarch64")

        node_ver = subprocess.run(["strings", str(node)], capture_output=True, text=True, check=True).stdout
        v8 = re.search(r"v8_version[^\n]*|(\d+\.\d+\.\d+\.\d+-node\.\d+)", node_ver)
        report = {
            "packages": versions,
            "libs": sorted(closure),
            "system_libs": sorted(syslibs),
            "hardcoded_termux_paths_in_node": hardcoded,
            "node_sha256": hashlib.sha256(node.read_bytes()).hexdigest(),
            "lib_sha256": {k: hashlib.sha256(v.read_bytes()).hexdigest() for k, v in sorted(closure.items())},
            "bundle_sha256": hashlib.sha256(tar_path.read_bytes()).hexdigest(),
            "bundle_bytes": tar_path.stat().st_size,
            "kept_from_old_bundle": len(kept),
        }
        (out_dir / "termux-node-source.json").write_text(json.dumps(report, indent=2) + "\n", encoding="utf-8")
        print(f"OK: {tar_path} ({report['bundle_bytes']} bytes)")
        for k, v in report.items():
            if k not in ("lib_sha256", "bundle_sha256"):
                print(f"  {k}: {v}")
        print(f"  bundle_sha256: {report['bundle_sha256']}")


if __name__ == "__main__":
    main()
