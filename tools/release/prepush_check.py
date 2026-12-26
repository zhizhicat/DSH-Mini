#!/usr/bin/env python3
"""推送前的脱敏检查（PROJECT-RULES 第 2 节）。

用法：在仓库任意位置执行  python3 tools/release/prepush_check.py
检查范围：已暂存的改动文件；没有暂存内容时检查全部被跟踪的文件。
命中固定清单里任何一项就列出并返回 1；确认是误报的行写进 tools/release/prepush-allowlist
（每行：文件路径|整行正则），下次放行。
"""
import pathlib
import re
import subprocess
import sys

ROOT = pathlib.Path(__file__).resolve().parents[2]
ALLOW = ROOT / "tools" / "release" / "prepush-allowlist"

PATTERNS = [
    r"keystore", r"storePassword", r"keyPassword", r"PRIVATE KEY",
    r"ghp_[A-Za-z0-9]", r"github_pat_", r"/home/z",
    r"(?<![0-9])1[3-9][0-9]{9}(?![0-9])",   # 11 位手机号
]


def git(*args: str) -> str:
    return subprocess.run(["git", *args], cwd=ROOT, capture_output=True, text=True, check=True).stdout


def main() -> int:
    staged = git("diff", "--cached", "--name-only", "--diff-filter=ACMR").split("\n")
    files = [f for f in staged if f] or [f for f in git("ls-files").split("\n") if f]
    allow: dict[str, list[re.Pattern]] = {}
    if ALLOW.is_file():
        for line in ALLOW.read_text(encoding="utf-8").splitlines():
            if "|" in line and not line.startswith("#"):
                path, pat = line.split("|", 1)
                allow.setdefault(path, []).append(re.compile(pat))
    hits = []
    for f in files:
        p = ROOT / f
        if not p.is_file():
            continue
        try:
            text = p.read_text(encoding="utf-8")
        except (UnicodeDecodeError, OSError):
            continue
        for n, line in enumerate(text.splitlines(), 1):
            if any(re.search(pt, line) for pt in PATTERNS):
                if not any(a.search(line) for a in allow.get(f, [])):
                    hits.append(f"{f}:{n}: {line.strip()[:160]}")
    if hits:
        print(f"脱敏检查未通过，以下 {len(hits)} 行需要处理（确认是误报才可加入 {ALLOW.relative_to(ROOT)}）：")
        print("\n".join(hits))
        return 1
    print(f"脱敏检查通过（{len(files)} 个文件）")
    return 0


if __name__ == "__main__":
    sys.exit(main())
