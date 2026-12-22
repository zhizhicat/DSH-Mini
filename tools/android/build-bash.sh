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
CC="$TOOLCHAIN/bin/aarch64-linux-android30-clang"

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
   absent from bionic's headers (Android 16 sysroot). */
#ifndef DSH_MINI_MBCOMPAT_H
#define DSH_MINI_MBCOMPAT_H
#include <stddef.h>
#include <wchar.h>
int mblen(const char *s, size_t n);
size_t mbsnrtowcs(wchar_t *dst, const char **src, size_t nms, size_t len, mbstate_t *ps);
size_t mbsrtowcs(wchar_t *dst, const char **src, size_t len, mbstate_t *ps);
/* memfd_create: bionic API 30+; declaration injected globally because
   anonfile.c calls it without including <sys/mman.h>. Signature matches bionic. */
int memfd_create(const char *name, unsigned int flags);
/* user/group database stubs: Android has no /etc/passwd or /etc/group.
   NULL return = empty database (bash username/group completion degrades harmlessly). */
struct passwd;
struct group;
struct passwd *getpwent(void);
void setpwent(void);
void endpwent(void);
struct group *getgrent(void);
void setgrent(void);
void endgrent(void);
#endif
EOF
  # pwent/grent stub 实现（并入垫片静态库）
  cat > src/dshmini-pwent-stub.c << 'EOF'
/* DSH-Mini: Android has no user/group databases. */
#include <pwd.h>
#include <grp.h>
struct passwd *getpwent(void) { return 0; }
void setpwent(void) {}
void endpwent(void) {}
struct group *getgrent(void) { return 0; }
void setgrent(void) {}
void endgrent(void) {}
EOF
  for f in $(find src -type f -iname '*.c'); do
    "$CC" -std=c99 -fPIC -Iinclude -c "$f" -o "objects/$(basename "$f").o"
  done
  ar rcu libandroid-support.a objects/*.o
  cp libandroid-support.a ../
  cd "$WORK"
fi
SUPPORT="$PWD/support"

echo "== 3/5 下载 bash 5.3 源码，打官方补丁 001-020（上游 tarball 有语法错误，官方补丁修复），再打 bionic 补丁 =="
if [ ! -d bash-5.3 ]; then
  curl -sSLo bash.tar.gz "https://ftp.gnu.org/gnu/bash/bash-5.3.tar.gz"
  tar xf bash.tar.gz
fi
cd bash-5.3
declare -A PATCH_SHA=(
  [001]=1f608434364af86b9b45c8b0ea3fb3b165fb830d27697e6cdfc7ac17dee3287f
  [002]=e385548a00130765ec7938a56fbdca52447ab41fabc95a25f19ade527e282001
  [003]=f245d9c7dc3f5a20d84b53d249334747940936f09dc97e1dcb89fc3ab37d60ed
  [004]=9591d245045529f32f0812f94180b9d9ce9023f5a765c039b852e5dfc99747d0
  [005]=cca1ef52dbbf433bc98e33269b64b2c814028efe2538be1e2c9a377da90bc99d
  [006]=29119addefed8eff91ae37fd51822c31780ee30d4a28376e96002706c995ff10
  [007]=c0976bbfffa1453c7cfdd62058f206a318568ff2d690f5d4fa048793fa3eb299
  [008]=097cd723cbfb8907674ac32214063a3fd85282657ec5b4e544d2c0f719653fb4
  [009]=eee30fe78a4b0cb2fe20e010e00308899cfc613e0774ebb3c8557a1552f24f8c
  [010]=cf76f1cce2ea300c18bff9f002d21f280cc931acd17c28518110b93fe6e72569
  [011]=0298df8f5ea2a31d3be43ed7d269c5b3c7c342dd5b570bea7f64d66dcbbe7531
  [012]=d71379b39bebaedaf123414414e77fb458a0a43b9ad3116594c6df7ca6754573
  [013]=042f9cda967e24bf4211944697441e93d06ff42b4b998629a98a1b249279f200
  [014]=bd4360b401d38507e358783dcad8536a99c6789f0d3a5bd0cfb8c4a34144696c
  [015]=55b79ceee2fc27f6767eed697e939a7eb2fe2a28c01556bd75f18d581014f46e
  [016]=9ea29b266b7d24cb34d0ff3f1c4631e4d527bfe2d1ef15d17cdb924bf31ef767
  [017]=443b927b45c1558ca72052410f8b8f6e5152b617ed707061a2781d4375b0d1c3
  [018]=ae715d76c50341d7d7095e9a8d2eeed1ca9546152c2ac7289206f90cf30ac697
  [019]=a25c581e4d0057dea3833918438a930e2e86ee4c6dc17fe15267b7f04cbc4e3d
  [020]=df217ed3a9122aa2286d9b67bbe348661b6a9db262b580c29150dae55d532896
)
for i in 001 002 003 004 005 006 007 008 009 010 011 012 013 014 015 016 017 018 019 020; do
  curl -sSLo p$i "https://ftp.gnu.org/gnu/bash/bash-5.3-patches/bash53-$i"
  echo "${PATCH_SHA[$i]}  p$i" | sha256sum -c - >/dev/null
  patch -p0 -s < p$i
done
echo "官方补丁 001-020 应用完成"
cd ..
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
  CPPFLAGS="-include $SUPPORT/libandroid-support-29/include/mbcompat.h -I$SUPPORT/libandroid-support-29/include" \
  LIBS="$SUPPORT/libandroid-support.a" \
  --prefix="$PREFIX" \
  --without-bash-malloc \
  --disable-nls \
  --disable-multibyte \
  bash_cv_job_control_missing=present \
  bash_cv_sys_siglist=yes \
  bash_cv_func_sigsetjmp=present \
  bash_cv_unusable_rtsigs=no \
  ac_cv_func_mbsnrtowcs=yes \
  bash_cv_dev_fd=whacky \
  bash_cv_getcwd_malloc=yes \
  ac_cv_func_dprintf=yes \
  ac_cv_func_gettimeofday=yes \
  ac_cv_func_rename=yes \
  ac_cv_func_strtod=yes \
  ac_cv_func_strtol=yes \
  ac_cv_func_strtoul=yes \
  ac_cv_func_strtoll=yes \
  ac_cv_func_strtoull=yes \
  ac_cv_func_strtoumax=yes \
  ac_cv_func_vsnprintf=yes \
  ac_cv_func_snprintf=yes \
  ac_cv_func_strchrnul=yes \
  bash_cv_func_strchrnul_works=yes
# 动态链接：静态链接下 AC_REPLACE_FUNCS 误判产物会与 bionic libc.a 重复符号；
# 动态链接 libc.so 是安卓系统自带（零额外依赖），且对误判免疫，产物更小
LDFLAGS=""

echo "== 5/5 make =="
make -j"$(nproc)" bash

echo "== 产物校验 =="
file bash
"$TOOLCHAIN/bin/llvm-strip" bash
ls -lh bash
mkdir -p "$ROOT/artifacts"
cp bash "$ROOT/artifacts/bash.aarch64"
echo "OK: artifacts/bash.aarch64"
