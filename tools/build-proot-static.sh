#!/usr/bin/env bash
# build-proot-static.sh
# 交叉编译 proot v5.4.1 → aarch64 静态二进制（musl），给 nephari App「裸装档」当沙盒底座
#   产物：proot（ELF 64-bit LSB executable, ARM aarch64, statically linked）
#   落点：app/src/main/assets/proot-aarch64
#
# 运行环境：x86_64 Linux 构建机（本项目构建机 = devbox2hx / 192.0.2.10）
# 用法：
#   在构建机上：  bash build-proot-static.sh
#   从 DEVBOX_X 驱动：  ssh dev@192.0.2.10 'bash -s' < tools/build-proot-static.sh
#   自带发布：    DEVBOX_X_ASSETS_DIR=~/projects/nephari/app/src/main/assets bash build-proot-static.sh
#
# ============================================================================
# 对应源码 / 许可证（GPL-2.0 合规：proot 以 GPL-2.0-or-later 分发，二进制再分发
# 需能提供「对应源码」，所以这里把上游 URL + 版本写死，任何人可据此复现同一份源码）
# ----------------------------------------------------------------------------
#   proot     v5.4.1  https://github.com/proot-me/proot/archive/refs/tags/v5.4.1.tar.gz
#                     License: GPL-2.0-or-later（源码内 COPYING；proot --version 也会打印）
#   talloc    2.4.2   https://www.samba.org/ftp/talloc/talloc-2.4.2.tar.gz
#                     License: LGPL-3.0-or-later（源码内 COPYING）
#   工具链    musl-cross  aarch64-linux-musl（GCC 11.2.1 / musl 1.2.x）
#   模拟器    qemu-user-static amd64 包内的 qemu-aarch64-static（只用于 configure 自检，不进产物）
#   sys/queue.h  取自 glibc（BSD-3-Clause），musl 不提供该头文件
# 运行期依赖：无（完全静态链接，不带 .so / 不带 loader 依赖）
# ============================================================================
#
# 踩过的坑（改参数前先看这里）：
#  1) talloc 是 waf 工程：交叉编译必须同时给 --cross-compile + --cross-execute=<aarch64 模拟器>，
#     否则 configure 直接报 "Cannot cross-compile without either --cross-execute or --cross-answers"。
#     （只给 --host= 没用：waf 里 --host 是 SUPPRESS_HELP 的忽略项，CROSS_COMPILE 只由 --cross-compile 置位）
#  2) qemu 跑 musl「动态」自检程序时找不到 /lib/ld-musl-aarch64.so.1 —— 工具链 sysroot 里那个
#     符号链接指向绝对路径 /lib/libc.so，跨到宿主就断了。→ 自建 sysroot 前缀（libc.so + 相对符号链接），
#     qemu 用 -L <前缀> 指过去。
#  3) musl 没有 <sys/queue.h>，proot 需要 → 从 glibc 拷一份进工具链 sysroot。
#  4) talloc 的 waf 只产出 libtalloc.so，不出 .a → 拿编好的 talloc.c.*.o 直接打一个 libtalloc.a
#     （不要用 -D_PUBLIC_=_PRIVATE_ 那个静态变体，符号会被本地化，链接时拉不动）。
#  5) proot 的 src/GNUmakefile 必须「cd src 之后再 make」：SRC/VPATH 由 MAKEFILE_LIST 推导，
#     用 `-f <相对路径>` 会把路径拼重复（src/src/...）。
#  6) 必须传 CROSS_COMPILE=aarch64-linux-musl-，否则 STRIP/OBJCOPY 落到宿主工具上，
#     报 "strip: Unable to recognise the format of the input file 'loader.elf'"。
#  7) 命令行传 LDFLAGS 会覆盖 makefile 里的 `LDFLAGS += $(pkg-config --libs talloc)`，
#     所以 talloc 的 -L/-ltalloc 得自己带上（否则一堆 undefined reference to talloc_*）。
#  8) GCC 默认出 static-pie；判据要 "statically linked" → 链接加 -no-pie。
set -euo pipefail

PROOT_VER=5.4.1
TALLOC_VER=2.4.2
BUILD_DIR=${BUILD_DIR:-$HOME/toolchain/proot-build}
DEVBOX_X_ASSETS_DIR=${DEVBOX_X_ASSETS_DIR:-}     # 非空则把产物 scp 到该目录（DEVBOX_X 上的 assets 路径）
JOBS=${JOBS:-4}
XARCH=${XARCH:-aarch64-linux-musl}
CROSS=$XARCH-                       # 工具链前缀

log() { printf '\n=== %s ===\n' "$*"; }

mkdir -p "$BUILD_DIR"
cd "$BUILD_DIR"

# ----------------------------------------------------------------------------
# 1. 取源码（已有就跳过；版本 URL 见文件头，保证可复现）
# ----------------------------------------------------------------------------
log "1/6 源码"
PROOT_TGZ=proot.tar.gz
TALLOC_TGZ=talloc.tar.gz
[ -f "$PROOT_TGZ" ]  || curl -fL -o "$PROOT_TGZ"  "https://github.com/proot-me/proot/archive/refs/tags/v$PROOT_VER.tar.gz"
[ -f "$TALLOC_TGZ" ] || curl -fL -o "$TALLOC_TGZ" "https://www.samba.org/ftp/talloc/talloc-$TALLOC_VER.tar.gz"
[ -d "proot-$PROOT_VER" ]   || tar xzf "$PROOT_TGZ"
[ -d "talloc-$TALLOC_VER" ] || tar xzf "$TALLOC_TGZ"

# ----------------------------------------------------------------------------
# 2. 交叉工具链（解包即用，不进系统目录）
# ----------------------------------------------------------------------------
log "2/6 musl-cross 工具链"
if [ ! -x "$BUILD_DIR/$XARCH-cross/bin/$CROSS"gcc ]; then
  [ -f musl-cross.tgz ] || { echo "缺 musl-cross.tgz（aarch64-linux-musl-cross）" >&2; exit 1; }
  tar xzf musl-cross.tgz
fi
export PATH="$BUILD_DIR/$XARCH-cross/bin:$PATH"
"$CROSS"gcc --version | head -1

# ----------------------------------------------------------------------------
# 3. aarch64 模拟器（只给 talloc 的 configure 自检用；无 sudo：直接解包 .deb）
# ----------------------------------------------------------------------------
log "3/6 qemu-aarch64-static"
mkdir -p "$HOME/bin"
if [ ! -x "$HOME/bin/qemu-aarch64-static" ]; then
  mkdir -p /tmp/qemu-dl && cd /tmp/qemu-dl
  apt-get download qemu-user-static
  mkdir -p ext && dpkg-deb -x qemu-user-static_*.deb ext
  cp ext/usr/bin/qemu-aarch64-static "$HOME/bin/"
  cd "$BUILD_DIR"
fi
chmod +x "$HOME/bin/qemu-aarch64-static"
"$HOME/bin/qemu-aarch64-static" --version | head -1

# qemu 需要一个「能解析出 musl loader」的 sysroot 前缀（见坑 2）
SYSROOT=$BUILD_DIR/$XARCH-cross/$XARCH
QEMU_ROOT=$HOME/musl-sysroot
mkdir -p "$QEMU_ROOT/lib"
cp -a "$SYSROOT/lib/libc.so" "$QEMU_ROOT/lib/libc.so"
ln -sf libc.so "$QEMU_ROOT/lib/ld-musl-aarch64.so.1"
cat > "$HOME/bin/qemu-aarch64-x" <<EOF
#!/bin/sh
exec $HOME/bin/qemu-aarch64-static -L $QEMU_ROOT "\$@"
EOF
chmod +x "$HOME/bin/qemu-aarch64-x"

# musl 无 <sys/queue.h>，proot 需要（坑 3）
if [ ! -f "$SYSROOT/include/sys/queue.h" ]; then
  mkdir -p "$SYSROOT/include/sys"
  cp /usr/include/x86_64-linux-gnu/sys/queue.h "$SYSROOT/include/sys/queue.h"
fi

# ----------------------------------------------------------------------------
# 4. talloc 2.4.2 → 静态 libtalloc.a（waf + cross-execute，见坑 1/4）
# ----------------------------------------------------------------------------
log "4/6 talloc $TALLOC_VER (static)"
cd "$BUILD_DIR/talloc-$TALLOC_VER"
rm -rf bin .lock-waf* "$BUILD_DIR/talloc-static"
CC="$CROSS"gcc ./configure \
  --cross-compile \
  --cross-execute="$HOME/bin/qemu-aarch64-x" \
  --hostcc=gcc \
  --disable-python --disable-rpath \
  --prefix="$BUILD_DIR/talloc-out/usr/local"
make -j"$JOBS"

# 用非 PIC 的 talloc.c.*.o 打静态库（waf 只给 .so）
OBJ=$(ls bin/default/talloc.c.[0-9]*.o | sort | head -1)
TSTATIC=$BUILD_DIR/talloc-static
mkdir -p "$TSTATIC/include" "$TSTATIC/lib/pkgconfig"
cp talloc.h "$TSTATIC/include/"
ar rcs "$TSTATIC/lib/libtalloc.a" "$OBJ"
cat > "$TSTATIC/lib/pkgconfig/talloc.pc" <<EOF
prefix=$TSTATIC
exec_prefix=\${prefix}
libdir=\${prefix}/lib
includedir=\${prefix}/include

Name: talloc
Description: A hierarchical pool based memory system with destructors
Version: $TALLOC_VER
Libs: -L\${libdir} -ltalloc
Cflags: -I\${includedir}
EOF
ls -l "$TSTATIC/lib/libtalloc.a"

# ----------------------------------------------------------------------------
# 5. proot v5.4.1 → aarch64 静态二进制（见坑 5/6/7/8）
# ----------------------------------------------------------------------------
log "5/6 proot $PROOT_VER (static aarch64)"
cd "$BUILD_DIR/proot-$PROOT_VER/src"
export PKG_CONFIG_PATH="$TSTATIC/lib/pkgconfig"
export PKG_CONFIG_LIBDIR="$PKG_CONFIG_PATH"
make clean >/dev/null 2>&1 || true
make -j"$JOBS" \
  CROSS_COMPILE="$CROSS" \
  # ★ 16KB 页对齐（2026-09-25）：Android 15+/新设备要求 ELF 的 LOAD 对齐 ≥ 16KB ✗
  #   不加这个 ⇒ 16KB 页设备上 proot 库加载失败 ✗（App 的 UI 能起，很容易漏 ✗）
  LDFLAGS="-static -no-pie -Wl,-z,noexecstack -Wl,-z,max-page-size=16384 -L$TSTATIC/lib -ltalloc"
"$CROSS"strip proot

# ----------------------------------------------------------------------------
# 6. 校验 + 交付
# ----------------------------------------------------------------------------
log "6/6 校验"
BIN=$BUILD_DIR/proot-$PROOT_VER/src/proot
file "$BIN" | grep -q 'ARM aarch64'    || { echo "FAIL: 不是 aarch64" >&2; exit 1; }
file "$BIN" | grep -q 'statically linked' || { echo "FAIL: 不是静态链接" >&2; exit 1; }
"$HOME/bin/qemu-aarch64-static" "$BIN" --version   # aarch64 上能起来（宿主用 qemu 先过一遍）
du -b "$BIN"; md5sum "$BIN"; file "$BIN"

if [ -n "$DEVBOX_X_ASSETS_DIR" ]; then
  install -m 644 "$BIN" "$DEVBOX_X_ASSETS_DIR/proot-aarch64"
  echo "已交付 → $DEVBOX_X_ASSETS_DIR/proot-aarch64"
fi
echo "OK: $BIN"
