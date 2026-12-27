#!/usr/bin/env python3
"""把 locks/ 目录里的全部锁文件打成一个压缩包 dsh-locks.tar.gz（PROJECT-RULES 第 4、7 节，v110 起）。

用法（在仓库根目录执行）：
    python3 tools/release/pack-locks.py 输出路径/dsh-locks.tar.gz

打包是可复现的：文件名排序、固定 mtime/uid/gid、gzip 不带时间戳。同样的 locks/ 目录在任何机器上
打出来的包字节完全相同，所以配置里写的 SHA-256 可以提前算好。压缩包里的条目名就是 locks/ 下的文件名
（dsh-<版本>.package-lock.json），APK 按所选 DSH 版本取出对应的一份。
"""
import gzip
import hashlib
import io
import pathlib
import sys
import tarfile

ROOT = pathlib.Path(__file__).resolve().parent.parent.parent
LOCK_RE = r"dsh-[0-9]+\.[0-9]+\.[0-9]+(-[0-9A-Za-z.]+)?\.package-lock\.json"


def build(out: pathlib.Path) -> None:
    locks = sorted((ROOT / "locks").glob("dsh-*.package-lock.json"))
    if not locks:
        sys.exit("locks/ 下没有锁文件")
    import re
    for p in locks:
        if not re.fullmatch(LOCK_RE, p.name):
            sys.exit(f"锁文件名不合规：{p.name}")
    buf = io.BytesIO()
    with tarfile.open(fileobj=buf, mode="w", format=tarfile.USTAR_FORMAT) as tar:
        for p in locks:
            data = p.read_bytes()
            info = tarfile.TarInfo(p.name)
            info.size = len(data)
            info.mtime = 0
            info.mode = 0o644
            info.uid = info.gid = 0
            info.uname = info.gname = ""
            tar.addfile(info, io.BytesIO(data))
    raw = buf.getvalue()
    gz = io.BytesIO()
    with gzip.GzipFile(fileobj=gz, mode="wb", compresslevel=9, mtime=0, filename="") as g:
        g.write(raw)
    out.parent.mkdir(parents=True, exist_ok=True)
    out.write_bytes(gz.getvalue())
    print(f"{out}  {len(gz.getvalue())} 字节  {len(locks)} 份锁文件  sha256 {hashlib.sha256(gz.getvalue()).hexdigest()}")


if __name__ == "__main__":
    if len(sys.argv) != 2:
        sys.exit(__doc__)
    build(pathlib.Path(sys.argv[1]))
