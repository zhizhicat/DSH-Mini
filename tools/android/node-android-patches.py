#!/usr/bin/env python3
"""DSH-Mini: patch node 24 source for android cross-compile.
zlib 的 arm CRC32 检测宏 android 分支改走 linux 路径（getauxval，bionic 原生支持），
绕开 NDK cpufeatures 链接缺口与 gyp 绝对路径 sources 的 make 拼接 bug。"""
import sys, pathlib

SRC = pathlib.Path(sys.argv[1])  # node source root
ok = []

def patch(path, old, new, count=1):
    p = SRC / path
    t = p.read_text()
    n = t.count(old)
    assert n == count, f"{path}: 锚点出现 {n} 次(期望 {count})"
    p.write_text(t.replace(old, new))
    ok.append(path)

# zlib.gyp：ARMV8_OS_ANDROID → ARMV8_OS_LINUX（target 条件 + dependent_settings 两处）
patch("deps/zlib/zlib.gyp", "'ARMV8_OS_ANDROID'", "'ARMV8_OS_LINUX'", count=2)

print("PATCH OK:", len(ok), "项全部命中")
