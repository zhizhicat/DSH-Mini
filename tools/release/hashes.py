#!/usr/bin/env python3
"""把运行时包、锁文件包的 SHA-256 与长度写进 config.json；并做发布前的一致性检查（PROJECT-RULES 第 5、7、8 节）。

用法（在仓库根目录执行）：
    python3 tools/release/hashes.py --bundle 文件 runtime-bundle-node-24.24.0-aarch64.tar.gz
    python3 tools/release/hashes.py --locks 文件 dsh-locks.tar.gz --locks-tag 0.0.1-v110
    python3 tools/release/hashes.py --check [--assets 目录]

  --bundle     按文件名里的 node 版本找到 node 列表里的那一项，写入 sha256 与 size
  --locks      写入打包锁文件的地址模板、所在 Release 标签、sha256 与 size
  --check      核对配置里的每条版本号、哈希格式；--assets 指向本地发布文件目录时，再逐个比对实际文件；
               同时确认每个 DSH 版本在 locks/ 下都有锁文件。任何一项不对就以非 0 退出，不允许发布
哈希不手填，只由这个脚本算。写完记得重新签名：python3 tools/release/sign_config.py
"""
import argparse
import hashlib
import json
import pathlib
import re
import sys

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
CONFIG = ROOT / "config.json"
VERSION_RE = re.compile(r"[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z]+(\.[0-9A-Za-z]+)*)?")
TAG_RE = re.compile(r"[0-9A-Za-z._-]+")
SHA_RE = re.compile(r"[0-9a-f]{64}")
BUNDLE_RE = re.compile(r"runtime-bundle-node-([0-9.]+)-aarch64\.tar\.gz")
RELEASE_URL = "https://github.com/zhizhicat/DSH-Mini/releases/download"
MIRROR_RE = re.compile(r"https://[A-Za-z0-9.-]+/")
SCHEMA = 4


def sha256(p: pathlib.Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def url(name: str) -> str:
    """仓库类文件的直连地址模板（v121 起）：镜像前缀在 App 里由 githubMirrors 拼上，这里不再展开"""
    return f"{RELEASE_URL}/{{tag}}/{name}"


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--bundle", type=pathlib.Path)
    ap.add_argument("--locks", type=pathlib.Path)
    ap.add_argument("--locks-tag")
    ap.add_argument("--check", action="store_true")
    ap.add_argument("--assets", type=pathlib.Path)
    a = ap.parse_args()
    cfg = json.loads(CONFIG.read_text(encoding="utf-8"))
    problems: list[str] = []

    if a.bundle:
        m = BUNDLE_RE.fullmatch(a.bundle.name)
        if not m:
            sys.exit(f"运行时包文件名不合规：{a.bundle.name}")
        entry = next((e for e in cfg["node"] if e["version"] == m.group(1)), None)
        if entry is None:
            sys.exit(f"config.json 的 node 列表里没有 {m.group(1)}")
        entry["sha256"], entry["size"] = sha256(a.bundle), a.bundle.stat().st_size
        print(f"已写入 node {entry['version']}  {entry['sha256']}  {entry['size']} 字节")

    if a.locks:
        if not a.locks_tag or not TAG_RE.fullmatch(a.locks_tag):
            sys.exit("--locks 必须同时给出合规的 --locks-tag")
        cfg["sources"]["locks"] = url(a.locks.name)
        cfg["locks"] = {"tag": a.locks_tag, "sha256": sha256(a.locks), "size": a.locks.stat().st_size}
        print(f"已写入 locks  {cfg['locks']}")

    if not a.check:
        CONFIG.write_text(json.dumps(cfg, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
        print("config.json 已更新。下一步：python3 tools/release/sign_config.py")
        return 0

    # ---- 一致性检查 ----
    if cfg.get("schema") != SCHEMA:
        problems.append(f"schema 应为 {SCHEMA}（v121 起的「镜像前缀 + 单条模板」格式），现在是 {cfg.get('schema')}")
    src = cfg["sources"]
    for k in ("githubMirrors", "npmRegistry"):
        v = src.get(k)
        if not isinstance(v, list) or not v:
            problems.append(f"sources.{k} 必须是非空数组")
        elif k == "githubMirrors" and not all(MIRROR_RE.fullmatch(m) for m in v):
            problems.append("sources.githubMirrors 里有不是「https://主机名/」形式的前缀")
    for k in ("bundle", "locks"):
        if not isinstance(src.get(k), str) or not src[k].startswith(RELEASE_URL + "/{tag}/"):
            problems.append(f"sources.{k} 必须是以 {RELEASE_URL}/{{tag}}/ 开头的单条直连地址模板")
    if src.get("lock") is not None:
        problems.append("sources.lock 已废弃（v110 起不用），请删除")
    for e in cfg["node"]:
        if not VERSION_RE.fullmatch(e["version"]):
            problems.append(f"node 版本号不合规：{e['version']}")
        if not TAG_RE.fullmatch(e["bundleTag"]):
            problems.append(f"bundleTag 不合规：{e['bundleTag']}")
        if not SHA_RE.fullmatch(str(e.get("sha256", ""))) or not isinstance(e.get("size"), int) or e["size"] <= 0:
            problems.append(f"node {e['version']} 缺少合规的 sha256/size")
    lock_names = {p.name for p in (ROOT / "locks").glob("*.json")}
    # v122 起 dsh 清单是字符串数组 dshVersions；旧的 dsh 对象数组只是兼容，发布用的配置不应再带它
    dsh = cfg.get("dshVersions")
    if dsh is None:
        problems.append("缺少 dshVersions（DSH 内核版本清单，字符串数组）")
        dsh = [e.get("version", "") for e in cfg.get("dsh", [])]
    for v in dsh:
        if not isinstance(v, str) or not VERSION_RE.fullmatch(v):
            problems.append(f"dsh 版本号不合规：{v!r}")
        elif f"dsh-{v}.package-lock.json" not in lock_names:
            problems.append(f"dsh {v} 在 locks/ 下没有锁文件")
    if "dsh" in cfg:
        problems.append("dsh 对象数组已废弃（v122 起用 dshVersions），请删除")
    for k in ("node", "dsh"):
        if not VERSION_RE.fullmatch(cfg["default"][k]):
            problems.append(f"default.{k} 版本号不合规：{cfg['default'][k]}")
    if cfg["default"]["node"] not in {e["version"] for e in cfg["node"]} or cfg["default"]["dsh"] not in set(dsh):
        problems.append("default 里的版本不在清单中")
    if not TAG_RE.fullmatch(cfg["configRelease"]):
        problems.append("configRelease 不合规")
    locks = cfg.get("locks")
    if not locks or not SHA_RE.fullmatch(str(locks.get("sha256", ""))) or not isinstance(locks.get("size"), int):
        problems.append("缺少打包锁文件的 sha256/size")
    elif not cfg["sources"].get("locks"):
        problems.append("缺少打包锁文件的地址模板")
    elif a.assets:
        p = a.assets / "dsh-locks.tar.gz"
        if not p.is_file():
            problems.append(f"本地找不到 {p}")
        elif sha256(p) != locks["sha256"] or p.stat().st_size != locks["size"]:
            problems.append("dsh-locks.tar.gz 与配置里写的不一致")
    if a.assets:
        for e in cfg["node"]:
            p = a.assets / f"runtime-bundle-node-{e['version']}-aarch64.tar.gz"
            if p.is_file() and (sha256(p) != e["sha256"] or p.stat().st_size != e["size"]):
                problems.append(f"运行时包 {p.name} 与配置里写的不一致")

    builtin = ROOT / "app/src/main/assets/runtime-default-config.json"
    if builtin.is_file():
        b = json.loads(builtin.read_text(encoding="utf-8"))
        if a.check and not (a.bundle or a.locks) and b != cfg:
            problems.append("内置配置 runtime-default-config.json 与 config.json 不一致（先运行 sign_config.py 同步）")

    if problems:
        print("一致性检查未通过：")
        for s in problems:
            print("  -", s)
        return 1
    print("一致性检查通过")
    return 0


if __name__ == "__main__":
    sys.exit(main())
