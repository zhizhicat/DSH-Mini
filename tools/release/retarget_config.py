#!/usr/bin/env python3
"""发布新配置之后，把上一份配置的指针改到新 Release（PROJECT-RULES 第 8 节第 5 步）。

用法（在仓库根目录执行，新 Release 已公开发布之后）：
    python3 tools/release/retarget_config.py --from 0.0.1-v109 --to 0.0.1-v110

做的事：从旧 Release 下载 config.json → 只把 configRelease 改成新标签 → 重新签名 → 替换旧 Release 里的
config.json、config.sig，并重写该 Release 的 SHA256SUMS → 回读核对。这是整个发布流程里唯一回头修改旧 Release 的动作。
configVersion 不变（只改指针）。其余内容逐字不动，脚本会核对。
"""
import argparse
import base64
import hashlib
import json
import pathlib
import sys
import time
import urllib.request

sys.path.insert(0, str(pathlib.Path(__file__).resolve().parent))
import publish  # noqa: E402  （令牌与 api() 复用）
import sign_config  # noqa: E402  （sign / verify 复用）


def fetch_asset(asset: dict) -> bytes:
    last = None
    for url, auth in ((asset["browser_download_url"], True),
                      ("https://gh-proxy.com/" + asset["browser_download_url"], False)):
        try:
            headers = {"User-Agent": "curl/8"}
            if auth:
                headers["Authorization"] = f"Bearer {publish.TOK}"
            req = urllib.request.Request(url, headers=headers)
            with urllib.request.urlopen(req, timeout=120) as r:
                return r.read()
        except Exception as e:  # 换下一个来源
            last = e
    raise SystemExit(f"下载 {asset['name']} 失败：{last}")


def replace_asset(rel: dict, old: dict, data: bytes, ctype: str) -> dict:
    publish.api("DELETE", f"https://api.github.com/repos/{publish.REPO}/releases/assets/{old['id']}")
    up = rel["upload_url"].split("{")[0]
    return publish.api("POST", f"{up}?name={old['name']}", data, ctype)


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--from", dest="old_tag", required=True)
    ap.add_argument("--to", dest="new_tag", required=True)
    a = ap.parse_args()
    rel = publish.api("GET", f"https://api.github.com/repos/{publish.REPO}/releases/tags/{a.old_tag}")
    assets = {x["name"]: x for x in rel["assets"]}
    for n in ("config.json", "config.sig", "SHA256SUMS"):
        if n not in assets:
            raise SystemExit(f"{a.old_tag} 里没有 {n}")
    old_bytes = fetch_asset(assets["config.json"])
    if not sign_config.verify(old_bytes, base64.b64decode(fetch_asset(assets["config.sig"]).strip())):
        raise SystemExit("旧 Release 里的 config.json 验签不通过，不改动")
    old_cfg = json.loads(old_bytes)
    if old_cfg.get("configRelease") == a.new_tag:
        print("指针已经指向", a.new_tag, "无需改动")
        return 0
    new_cfg = dict(old_cfg)
    new_cfg["configRelease"] = a.new_tag
    new_bytes = (json.dumps(new_cfg, ensure_ascii=False, indent=2) + "\n").encode()
    # 除了指针，其余字段必须逐项相同
    diff = [k for k in set(old_cfg) | set(new_cfg) if k != "configRelease" and old_cfg.get(k) != new_cfg.get(k)]
    if diff:
        raise SystemExit(f"出现了指针以外的改动：{diff}")
    sig = base64.b64encode(sign_config.sign(new_bytes)) + b"\n"
    assert sign_config.verify(new_bytes, base64.b64decode(sig.strip()))
    replace_asset(rel, assets["config.json"], new_bytes, "application/json")
    replace_asset(rel, assets["config.sig"], sig, "application/octet-stream")
    sums = fetch_asset(assets["SHA256SUMS"]).decode().splitlines()
    sums = [l for l in sums if l.split("  ")[-1] not in ("config.json", "config.sig")]
    sums += [f"{hashlib.sha256(new_bytes).hexdigest()}  config.json", f"{hashlib.sha256(sig).hexdigest()}  config.sig"]
    replace_asset(rel, assets["SHA256SUMS"], ("\n".join(sorted(sums)) + "\n").encode(), "text/plain")
    print(f"已把 {a.old_tag} 的 configRelease 改为 {a.new_tag}（configVersion {old_cfg['configVersion']} 不变），重新签名并替换 3 个文件")
    time.sleep(5)
    rel2 = publish.api("GET", f"https://api.github.com/repos/{publish.REPO}/releases/tags/{a.old_tag}")
    now = {x["name"]: x for x in rel2["assets"]}
    ok = now["config.json"]["digest"] == "sha256:" + hashlib.sha256(new_bytes).hexdigest() and \
        now["config.sig"]["digest"] == "sha256:" + hashlib.sha256(sig).hexdigest()
    print("回读", "一致" if ok else "不一致")
    return 0 if ok else 1


if __name__ == "__main__":
    sys.exit(main())
