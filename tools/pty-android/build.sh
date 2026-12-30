#!/usr/bin/env bash
# 为安卓 arm64 编译 node-pty 的原生文件 pty.node（DSH-Mini 终端功能用）。
#
# 为什么需要：npm 包 node-pty 自带的 prebuilds/linux-arm64/pty.node 是 glibc 编译的，
# 安卓缺 libutil.so.1 等系统库，加载失败。本脚本用 NDK 按同一版本源码重编一份。
#
# 用法：NDK_DIR=/path/to/android-ndk-r28c ./tools/pty-android/build.sh
# 产物：app/src/main/assets/runtime/pty/android-arm64/pty.node
#
# ⚠️ node-pty 版本变了要同步改 NODE_PTY_VERSION（看 locks/*.package-lock.json），
#    不同版本的 JS 与原生接口可能不匹配。
set -euo pipefail
NODE_PTY_VERSION=1.2.0-beta.15
: "${NDK_DIR:?请先设置 NDK_DIR}"
ROOT=$(cd "$(dirname "$0")/../.." && pwd)
OUT="$ROOT/app/src/main/assets/runtime/pty/android-arm64/pty.node"
CXX="$NDK_DIR"/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android24-clang++
[ -x "$CXX" ] || { echo "找不到编译器: $CXX" >&2; exit 1; }
W=$(mktemp -d)
trap 'rm -rf "$W"' EXIT
cd "$W"
get() { # get <包名> <目录>
  v=$(curl -sL -m 30 "https://registry.npmmirror.com/$1/latest" | python3 -c 'import json,sys;print(json.load(sys.stdin)["version"])')
  mkdir -p "$2" && curl -sL -m 120 -o "$2.tgz" "https://registry.npmmirror.com/$1/-/$1-$v.tgz" && tar xzf "$2.tgz" -C "$2"
}
curl -sL -m 120 -o src.tgz "https://registry.npmmirror.com/node-pty/-/node-pty-$NODE_PTY_VERSION.tgz" && tar xzf src.tgz
get node-addon-api napi
get node-api-headers nh
"$CXX" -O2 -std=c++17 -fPIC -shared -fvisibility=hidden -DNAPI_CPP_EXCEPTIONS -DNAPI_VERSION=8 \
  -I"$ROOT/tools/pty-android" -I"$W/napi/package" -I"$W/nh/package/include" \
  package/src/unix/pty.cc -o "$OUT" -llog -Wl,-z,max-page-size=16384
echo "已生成: $OUT ($(du -k "$OUT" | cut -f1) KB)"
