#!/usr/bin/env python3
"""DSH-Mini: patch node 24 source for android cross-compile.
zlib 的 arm CRC32 检测引用 NDK cpufeatures，上游 gyp 未把实现编入链接。"""
import sys, pathlib

SRC = pathlib.Path(sys.argv[1])  # node source root
ok = []

def patch(path, old, new):
    p = SRC / path
    t = p.read_text()
    n = t.count(old)
    assert n == 1, f"{path}: 锚点出现 {n} 次(期望 1)"
    p.write_text(t.replace(old, new))
    ok.append(path)

# zlib.gyp：OS=="android" 的 arm crc32 target 补编 NDK cpu-features.c
# 锚含 cflags 行与下一条件行，保证唯一（第二处 ARMV8_OS_ANDROID 在 dependent_settings 里）
patch("deps/zlib/zlib.gyp",
      """                ['OS=="android"', {
                  'defines': [ 'ARMV8_OS_ANDROID' ],
                }],
                ['OS=="linux" or OS=="openharmony"', {""",
      """                ['OS=="android"', {
                  'defines': [ 'ARMV8_OS_ANDROID' ],
                  'sources': [ '<(android_ndk_path)/sources/android/cpufeatures/cpu-features.c' ],
                }],
                ['OS=="linux" or OS=="openharmony"', {""")

print("PATCH OK:", len(ok), "项全部命中")
