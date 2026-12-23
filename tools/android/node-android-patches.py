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

# v8.gyp：trap handler OS 列表加 android（共 6 处）。
# host x64 交叉编 mksnapshot 时头文件判定 V8_TRAP_HANDLER_SUPPORTED=true
# （V8_HOST_ARCH_X64 + V8_TARGET_ARCH_ARM64 + V8_OS_LINUX 走 simulator 分支），
# 但 gyp 条件 OS 列表不含 android → handler-outside-simulator.cc /
# handler-inside|outside-posix.cc 不编 → mksnapshot 链接 undefined：
# v8_internal_simulator_ProbeMemory / TryHandleSignal / RegisterDefaultTrapHandler。
# 真机 target 侧宏判定为 false 不引用符号，多编源文件无害。
patch(
    "tools/v8_gypfiles/v8.gyp",
    'OS in "linux mac ios openharmony"',
    'OS in "linux mac ios openharmony android"',
)
patch(
    "tools/v8_gypfiles/v8.gyp",
    'OS in "linux mac openharmony"',
    'OS in "linux mac openharmony android"',
    count=3,
)
patch(
    "tools/v8_gypfiles/v8.gyp",
    'OS in "linux mac win openharmony"',
    'OS in "linux mac win openharmony android"',
    count=2,
)

print("PATCH OK:", len(ok), "项全部命中")
