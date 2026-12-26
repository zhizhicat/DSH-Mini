#!/usr/bin/env bash
# DSH-Mini P0-2: cross-compile Node.js v24.24.0 (LTS Krypton) for Android aarch64 (bionic)
# 产物：node 二进制（动态链接系统 libc）+ deps/npm 树（运行时装 dsh 内核用）
set -euo pipefail

ROOT="$PWD"
WORK="$ROOT/work-node"
NODE_VER="v24.24.0"
mkdir -p "$WORK" && cd "$WORK"

echo "== 1/4 下载 NDK r30 =="
if [ ! -d ndk ]; then
  curl -sSLo ndk.zip "https://dl.google.com/android/repository/android-ndk-r30-linux.zip"
  unzip -q ndk.zip && mv android-ndk-* ndk
fi
TOOLCHAIN="$PWD/ndk/toolchains/llvm/prebuilt/linux-x86_64"
export CC="$TOOLCHAIN/bin/aarch64-linux-android30-clang"
export CXX="$TOOLCHAIN/bin/aarch64-linux-android30-clang++"
# 关键：gyp 生成器读 CC_host/CXX_host 决定 host 工具（icupkg 等），
# 缺省回退到 CC 会把 host 工具交叉编成 ARM 二进制（Exec format error）
export CC_host=cc
export CXX_host=c++

echo "== 2/4 下载 node $NODE_VER 源码 =="
if [ ! -d "node-$NODE_VER" ]; then
  curl -sSLo node.tar.xz "https://nodejs.org/dist/$NODE_VER/node-$NODE_VER.tar.xz"
  tar xf node.tar.xz
fi
cd "node-$NODE_VER"
python3 "$ROOT/tools/android/node-android-patches.py" "$PWD"

echo "== 3/4 configure (android arm64, small-icu, 带 npm) =="
./configure \
  --dest-cpu=arm64 \
  --dest-os=android \
  --with-intl=small-icu \
  --without-corepack \
  --prefix=/data/user/0/app.dsh.mini/files/dsh/node \
  --openssl-no-asm \
  --without-node-snapshot \
  -Dandroid_ndk_path="$WORK/ndk" \
  -Dhost_os=linux

echo "== 4/4 make（约 30-60 分钟）=="
make -j"$(nproc)"

echo "== 产物校验 =="
file ./node
"$TOOLCHAIN/bin/llvm-strip" ./node
ls -lh ./node

mkdir -p "$ROOT/artifacts/node.aarch64"
cp ./node "$ROOT/artifacts/node.aarch64/node"
# npm 树随包分发（装 dsh 内核必需）
cp -r deps/npm "$ROOT/artifacts/node.aarch64/npm"
cp -r deps/corepack "$ROOT/artifacts/node.aarch64/corepack" 2>/dev/null || true
cp LICENSE "$ROOT/artifacts/node.aarch64/LICENSE.node"
du -sh "$ROOT/artifacts/node.aarch64"
echo "OK: artifacts/node.aarch64/"
