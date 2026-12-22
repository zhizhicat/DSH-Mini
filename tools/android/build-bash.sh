#!/usr/bin/env bash
# DSH-Mini P0-3: cross-compile GNU bash 5.3 for Android (aarch64, bionic, static)
# 组成：libandroid-support 垫片（mblen 等 multibyte 缺口）+ bionic 定点补丁 + 静态 bash
# 产物：单文件静态 bash，随 APK assets 分发
set -euo pipefail

ROOT="$PWD"
WORK="$ROOT/work-bash"
PREFIX="/data/user/0/app.dsh.mini/files/dsh"
mkdir -p "$WORK" && cd "$WORK"

echo "== 1/5 下载 NDK r30 =="
if [ ! -d ndk ]; then
  curl -sSLo ndk.zip "https://dl.google.com/android/repository/android-ndk-r30-linux.zip"
  unzip -q ndk.zip && mv android-ndk-* ndk
fi
TOOLCHAIN="$PWD/ndk/toolchains/llvm/prebuilt/linux-x86_64"
CC="$TOOLCHAIN/bin/aarch64-linux-android24-clang"

echo "== 2/5 编译 libandroid-support 垫片（Termux 方案，Apache-2.0/MIT）=="
if [ ! -f support/libandroid-support.a ]; then
  mkdir -p support && cd support
  curl -sSLo las.tar.gz "https://github.com/termux/libandroid-support/archive/refs/tags/v29.tar.gz"
  echo "8f74ce0f9cf70ec29f548696c248cac0ba560a2d8916a0fe1cf9316d5f167a80  las.tar.gz" | sha256sum -c - >/dev/null
  curl -sSLo wcw.tar.gz "https://github.com/termux/wcwidth/archive/refs/tags/v4.tar.gz"
  echo "08489e00f797ffb3b71f9c1894c83e5ebe12c90a2ee0e1f9dc7c6eb29a2ff1a8  wcw.tar.gz" | sha256sum -c - >/dev/null
  tar xf las.tar.gz && tar xf wcw.tar.gz
  cp wcwidth-4/wcwidth.c libandroid-support-29/src/wcwidth.c
  cd libandroid-support-29
  mkdir -p include objects
  cat > include/mbcompat.h << 'EOF'
/* DSH-Mini: declarations for functions provided by libandroid-support shim,
   absent from bionic's stdlib.h (Android 16 sysroot). */
#ifndef DSH_MINI_MBCOMPAT_H
#define DSH_MINI_MBCOMPAT_H
#include <stddef.h>
int mblen(const char *s, size_t n);
size_t mbsnrtowcs(wchar_t *dst, const char **src, size_t nms, size_t len, mbstate_t *ps);
size_t mbsrtowcs(wchar_t *dst, const char **src, size_t len, mbstate_t *ps);
#endif
EOF
  for f in $(find src -type f -iname '*.c'); do
    "$CC" -std=c99 -fPIC -Iinclude -c "$f" -o "objects/$(basename "$f").o"
  done
  ar rcu libandroid-support.a objects/*.o
  cp libandroid-support.a ../
  cd "$WORK"
fi
SUPPORT="$PWD/support"

echo "== 3/5 下载 bash 5.3 源码并打 bionic 补丁 =="
if [ ! -d bash-5.3 ]; then
  curl -sSLo bash.tar.gz "https://ftp.gnu.org/gnu/bash/bash-5.3.tar.gz"
  tar xf bash.tar.gz
fi
python3 "$ROOT/tools/android/bash-bionic-patches.py" "$PWD/bash-5.3"
cd bash-5.3

echo "== 4/5 configure (bionic static, Termux 缓存变量) =="
export CC_FOR_BUILD=gcc
# host gcc 15+ 默认 gnu23（bool 为关键字），bash 的 typedef bool 需要 gnu17
export CFLAGS_FOR_BUILD="-std=gnu17"
./configure \
  --build=x86_64-pc-linux-gnu \
  --host=aarch64-linux-android \
  CC="$CC" \
  CPPFLAGS="-I$SUPPORT/libandroid-support-29/include" \
  LIBS="$SUPPORT/libandroid-support.a" \
  --prefix="$PREFIX" \
  --without-bash-malloc \
  --disable-nls \
  --enable-multibyte \
  bash_cv_job_control_missing=present \
  bash_cv_sys_siglist=yes \
  bash_cv_func_sigsetjmp=present \
  bash_cv_unusable_rtsigs=no \
  ac_cv_func_mbsnrtowcs=yes \
  bash_cv_dev_fd=whacky \
  bash_cv_getcwd_malloc=yes \
  LDFLAGS="-static"

echo "== 5/5 make =="
make -j"$(nproc)" bash

echo "== 产物校验 =="
file bash
"$TOOLCHAIN/bin/llvm-strip" bash
ls -lh bash
mkdir -p "$ROOT/artifacts"
cp bash "$ROOT/artifacts/bash.aarch64"
echo "OK: artifacts/bash.aarch64"
