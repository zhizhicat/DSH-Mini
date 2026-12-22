#!/usr/bin/env bash
# DSH-Mini P0-3: cross-compile GNU bash 5.3 for Android (aarch64, bionic, static)
# 产物：单文件静态 bash，随 APK assets 分发
set -euo pipefail

ROOT="$PWD"
WORK="$ROOT/work-bash"
mkdir -p "$WORK" && cd "$WORK"

echo "== 1/4 下载 NDK r30 =="
if [ ! -d ndk ]; then
  curl -sSLo ndk.zip "https://dl.google.com/android/repository/android-ndk-r30-linux.zip"
  unzip -q ndk.zip && mv android-ndk-* ndk
fi
TOOLCHAIN="$PWD/ndk/toolchains/llvm/prebuilt/linux-x86_64"
CC="$TOOLCHAIN/bin/aarch64-linux-android24-clang"

echo "== 2/4 下载 bash 5.3 源码 =="
if [ ! -d bash-5.3 ]; then
  curl -sSLo bash.tar.gz "https://ftp.gnu.org/gnu/bash/bash-5.3.tar.gz"
  tar xf bash.tar.gz
fi
cd bash-5.3

echo "== 3/4 configure (bionic static, 交叉编译判定修复) =="
# 关键：必须显式 --build，否则 autoconf 视 build=host → cross_compiling=no
# → host 工具（mkbuiltins 等）误用 NDK clang 编译而失败
export CC_FOR_BUILD=gcc
# host gcc 15+ 默认 gnu23（bool 为关键字），bash 的 typedef bool 需要 gnu17
export CFLAGS_FOR_BUILD="-std=gnu17"
./configure \
  --build=x86_64-pc-linux-gnu \
  --host=aarch64-linux-android \
  CC="$CC" \
  --prefix=/data/user/0/app.dsh.mini/files/dsh \
  --without-bash-malloc \
  --disable-nls \
  --enable-multibyte \
  LDFLAGS="-static"

echo "== 4/4 make =="
make -j"$(nproc)" bash

echo "== 产物校验 =="
file bash
"$TOOLCHAIN/bin/llvm-strip" bash
ls -lh bash
mkdir -p "$ROOT/artifacts"
cp bash "$ROOT/artifacts/bash.aarch64"
echo "OK: artifacts/bash.aarch64"
