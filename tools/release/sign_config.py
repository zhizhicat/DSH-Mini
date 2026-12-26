#!/usr/bin/env python3
"""DSH-Mini 发布工具：给 config.json 签名，并把配置与公钥同步到 APK 的 assets。

用法（在仓库根目录执行）：
    python3 tools/release/sign_config.py            # 签名根目录 config.json → config.sig，并同步 assets
    python3 tools/release/sign_config.py --check    # 只验签，不写文件

私钥在仓库同级的 DSH-Mini-signing/config-signing.pem（永不进仓库）；公钥 config-pubkey.pem 复制到
app/src/main/assets/，APK 用它核对下载到的每一份配置。签名算法：SHA256withECDSA（P-256），对 config.json
的原始字节计算，结果 base64 存为 config.sig。改了配置的任何内容都要重新运行本脚本（PROJECT-RULES 第 5 节）。
"""
import argparse
import base64
import hashlib
import pathlib
import shutil
import sys

from cryptography.hazmat.primitives import hashes, serialization
from cryptography.hazmat.primitives.asymmetric import ec

ROOT = pathlib.Path(__file__).resolve().parents[2]
KEY_DIR = ROOT.parent / "DSH-Mini-signing"
PRIV = KEY_DIR / "config-signing.pem"
PUB = KEY_DIR / "config-pubkey.pem"
CONFIG = ROOT / "config.json"
SIG = ROOT / "config.sig"
ASSETS = ROOT / "app" / "src" / "main" / "assets"


def sign(data: bytes) -> bytes:
    key = serialization.load_pem_private_key(PRIV.read_bytes(), password=None)
    return key.sign(data, ec.ECDSA(hashes.SHA256()))


def verify(data: bytes, sig: bytes) -> bool:
    pub = serialization.load_pem_public_key(PUB.read_bytes())
    try:
        pub.verify(sig, data, ec.ECDSA(hashes.SHA256()))
        return True
    except Exception:
        return False


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument("--check", action="store_true", help="只验签，不写文件")
    a = ap.parse_args()
    if not PRIV.is_file() or not PUB.is_file():
        print(f"密钥缺失：{KEY_DIR}（见 PROJECT-RULES 第 3 节）", file=sys.stderr)
        return 2
    data = CONFIG.read_bytes()
    sig_b64 = base64.b64encode(sign(data))
    if a.check:
        ok = SIG.is_file() and verify(data, base64.b64decode(SIG.read_text().strip()))
        print("config.sig 校验", "通过" if ok else "失败")
        return 0 if ok else 1
    SIG.write_text(sig_b64.decode() + "\n")
    # APK 内置的默认配置 = 这份配置的原文；公钥一并放进 assets
    shutil.copyfile(CONFIG, ASSETS / "runtime-default-config.json")
    shutil.copyfile(PUB, ASSETS / "config-pubkey.pem")
    print(f"已签名 {CONFIG.name}（sha256 {hashlib.sha256(data).hexdigest()[:16]}…），"
          f"同步到 assets：runtime-default-config.json、config-pubkey.pem")
    return 0


if __name__ == "__main__":
    sys.exit(main())
