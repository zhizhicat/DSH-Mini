#!/usr/bin/env python3
"""DSH-Mini 发布工具：建草稿 Release → 上传文件 → 写 SHA256SUMS → 公开发布 → 回读校验。

用法（在仓库根目录执行，文件放在一个目录里）：
    python3 tools/release/publish.py --tag 0.0.1-v109 --dir /路径/发布文件 --notes 更新说明.md
    加 --draft-only 只建草稿并上传，不公开发布。

规则见 PROJECT-RULES 第 4、8 节。令牌从 ~/.git-credentials 读取，不写在任何文件里。
"""
import argparse
import hashlib
import json
import pathlib
import re
import sys
import time
import urllib.request

REPO = "zhizhicat/DSH-Mini"


def token() -> str:
    for line in (pathlib.Path.home() / ".git-credentials").read_text().splitlines():
        m = re.match(r"https://[^:]+:([^@]+)@github\.com", line)
        if m:
            return m.group(1)
    sys.exit("找不到 GitHub 令牌")


TOK = token()


def api(method: str, url: str, data: bytes | None = None, ctype: str = "application/json"):
    req = urllib.request.Request(url, data=data, method=method, headers={
        "Authorization": f"Bearer {TOK}", "Accept": "application/vnd.github+json", "Content-Type": ctype})
    with urllib.request.urlopen(req, timeout=600) as r:
        return json.loads(r.read() or b"{}") if r.status != 204 else {}


def sha256(p: pathlib.Path) -> str:
    h = hashlib.sha256()
    with p.open("rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--tag", required=True)
    ap.add_argument("--dir", required=True)
    ap.add_argument("--notes", required=True)
    ap.add_argument("--draft-only", action="store_true")
    a = ap.parse_args()
    d = pathlib.Path(a.dir)
    # 更新说明只作为 Release 正文，不作为文件上传（文件名含中文，也不能放进下载地址）
    notes_path = pathlib.Path(a.notes).resolve()
    files = sorted(p for p in d.iterdir() if p.is_file() and p.name != "SHA256SUMS" and p.resolve() != notes_path)
    (d / "SHA256SUMS").write_text("".join(f"{sha256(p)}  {p.name}\n" for p in files))
    body = notes_path.read_text(encoding="utf-8")
    rel = api("POST", f"https://api.github.com/repos/{REPO}/releases", json.dumps({
        "tag_name": a.tag, "target_commitish": "main", "name": a.tag, "body": body, "draft": True}).encode())
    up = rel["upload_url"].split("{")[0]
    print(f"草稿 Release {a.tag} 已创建（id {rel['id']}）")
    for p in files + [d / "SHA256SUMS"]:
        api("POST", f"{up}?name={p.name}", p.read_bytes(), "application/octet-stream")
        print("  已上传", p.name)
    if a.draft_only:
        print("草稿已就绪，未公开发布")
        return 0
    api("PATCH", f"https://api.github.com/repos/{REPO}/releases/{rel['id']}", json.dumps({"draft": False}).encode())
    print("已公开发布")
    # 回读校验：按固定地址逐个下载，比对哈希
    time.sleep(5)
    bad = 0
    for p in files:
        url = f"https://github.com/{REPO}/releases/download/{a.tag}/{p.name}"
        for _ in range(3):
            try:
                with urllib.request.urlopen(urllib.request.Request(url, headers={"User-Agent": "curl/8"}), timeout=300) as r:
                    got = hashlib.sha256(r.read()).hexdigest()
                break
            except Exception as e:
                got = f"error {e}"
                time.sleep(5)
        ok = got == sha256(p)
        bad += not ok
        print("  回读", "一致" if ok else "不一致", p.name)
    return 1 if bad else 0


if __name__ == "__main__":
    sys.exit(main())
