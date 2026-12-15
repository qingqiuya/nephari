#!/bin/sh
# build-proot-termux.sh —— 自建可用的 proot（aarch64, musl 静态）
# 2026-09-24 作者 · 实测通过（App 真身域 + Debian 13.7 → rc=0 ×3）
#
# ============================================================================
# 对应源码 / 许可证（GPL 合规声明）
# ----------------------------------------------------------------------------
# 本脚本用于构建 Nephari 随包分发的 proot 运行时二进制：
#   libproot-exec.so   ← src/proot          508,608 B
#   libproot_loader.so ← src/loader/loader   22,488 B
#
# 上游源码与组件：
#   1) proot (termux fork) tag v5.1.107.92
#      上游：https://github.com/termux/proot/archive/refs/tags/v5.1.107.92.tar.gz
#      许可证：GPL-2.0-or-later
#   2) talloc 2.4.2 (静态链接进 proot)
#      上游：https://www.samba.org/ftp/talloc/talloc-2.4.2.tar.gz
#      许可证：LGPL-3.0-or-later
#
# 本仓库施加的构建修改：
#   - 5 处 musl 静态编译适配（struct statx 走 linux/stat.h、TEMP_FAILURE_RETRY 补进 compat.h、
#     跳过 m32 loader 校验、loader-info.awk 换 mawk 兼容语法等）；
#   - aarch64 16KB 内存页面对齐补丁（-Wl,-z,max-page-size=16384）；
#
# 许可证分发声明：
#   由于 talloc (LGPL-3.0-or-later) 静态链接至 proot 可执行文件中，依据 LGPL-3.0 条款，
#   最终随包分发的静态二进制产物整体按 GPL-3.0-or-later 许可证声明并提供对应源码。
#   proot 作为独立进程（通过 execve 调用运行，非库链接），在 Android APK 中属于聚合分发。
# ============================================================================
#
# 背景：我们原来那份 proot（proot-me 5.4.1 + musl 静态 + 内嵌 loader）
#       在 App 真身域里【静态客能跑、动态客 255】；换 termux/proot fork 就好了。
#       两份实测对照（各 3 次）：我们的 255/255/255  vs  termux fork 的 0/0/0。
#
# 产物（两个都要，放 APK 的 jniLibs/arm64-v8a/）：
# ⚠️ 尺寸口径（2026-09-25 修）：loader 从 71,640 B → 22,488 B 是**同一份源码**换成
#    -z,max-page-size=16384 之后段间 padding 变少所致，不是换了版本；exec 仍是 508,608 B。
#    两份产物的 md5 记在 内部设计文档，并由 :app:verifyProotArtifacts 在构建前校验。
#   libproot-exec.so   ← src/proot          508,608 B
#   libproot_loader.so ← src/loader/loader   22,488 B
# 运行期由 App 设 PROOT_LOADER 指向 lib 目录里那份 loader（PROOT_UNBUNDLE_LOADER 只影响内嵌路径）
set -e

VER=${VER:-v5.1.107.92}
BUILD=${BUILD:-$HOME/termux-proot-src}
TC=${TC:-$HOME/toolchain/proot-build}
TALLOC_INC=$TC/talloc-static/include
TALLOC_LIB=$TC/talloc-static/lib
XB=$TC/aarch64-linux-musl-cross/bin
export PATH=$XB:$PATH

echo "== 1/5 取源码 =="
[ -d "$BUILD" ] || { mkdir -p "$BUILD"; \
  curl -sL --max-time 300 -o /tmp/tp.tar.gz "https://github.com/termux/proot/archive/refs/tags/${VER}.tar.gz"; \
  tar -xzf /tmp/tp.tar.gz -C "$BUILD" --strip-components=1; }
cd "$BUILD/src"

echo "== 2/5 打补丁（bionic→musl 适配 + 16KB 对齐，共 5 处）=="
# ① struct statx 在 musl 的 sys/stat.h 里没有 → 用内核头的
grep -q "linux/stat.h" tracee/statx.h || sed -i "1i #include <linux/stat.h>" tracee/statx.h
# ② TEMP_FAILURE_RETRY 是 glibc 专有（musl 无）→ 加到 compat.h（只影响 C，不影响 .S）
grep -q "TEMP_FAILURE_RETRY" compat.h || cat >> compat.h <<'EOF'

/* --- musl 适配 --- */
#include <errno.h>
#ifndef TEMP_FAILURE_RETRY
#define TEMP_FAILURE_RETRY(expression) (__extension__ ({ long int __r; do { __r = (long int)(expression); } while (__r == -1L && (errno == EINTR)); __r; }))
#endif
EOF
# ③ GNUmakefile 无条件要编 32 位 loader（musl 无 -m32）→ 跳过
sed -i 's|^\$(eval \$(call build_loader,-m32))|# SKIPPED m32 loader (musl)|' GNUmakefile
# ④ loader-info.awk 用了 gawk 的 strtonum → 换 mawk 兼容版
cat > loader/loader-info.awk <<'EAWK'
function hx(s,   d,i,c,v,n) {
    sub(/^0x/,"",s); d="0123456789abcdef"; n=0
    for (i=1; i<=length(s); i++) { c=tolower(substr(s,i,1)); v=index(d,c)-1; if (v<0) v=0; n=n*16+v }
    return n
}
/\ypokedata_workaround\y/{pw=hx($2)}
/\y_start\y/{st=hx($2)}
END {
    print "#include <unistd.h>"
    print "const ssize_t offset_to_pokedata_workaround=" (pw-st) ";"
}
EAWK
# ⑤ loader 的 LOAD 对齐也要到 16KB：它走独立的 LOADER_LDFLAGS，不吃命令行那份 LDFLAGS
#    （makefile 第 217 行；不补这条 loader 会停在工具链默认的 0x10000/0x1000）
grep -q "max-page-size" GNUmakefile || \
  sed -i 's|\(LOADER_LDFLAGS\$1 += .*\)-z,noexecstack|\1-z,noexecstack,-z,max-page-size=16384|' GNUmakefile

echo "== 3/5 编译 =="
# ★ 16KB 页对齐（2026-09-25）：Android 15+/新设备要求 ELF 的 LOAD 对齐 ≥ 16KB
# ⚠️ 注释别夹进 make 的 \ 续行链！dash(/bin/sh) 会把注释后那行 LDFLAGS= 当独立命令丢弃
#    ⇒ make 收不到 -L$TALLOC_LIB -ltalloc ⇒ `ld: cannot find -ltalloc`（2026-09-25 在此卡过）
make -f GNUmakefile clean >/dev/null 2>&1 || true
make -f GNUmakefile proot \
  CROSS_COMPILE=aarch64-linux-musl- \
  CC=aarch64-linux-musl-gcc LD=aarch64-linux-musl-gcc \
  PROOT_UNBUNDLE_LOADER=/dev/null \
  CPPFLAGS="-D_FILE_OFFSET_BITS=64 -D_GNU_SOURCE -I. -I$TALLOC_INC -DMSG_COPY=040000 -DMSG_EXCEPT=020000" \
  LDFLAGS="-static -L$TALLOC_LIB -ltalloc -Wl,-z,noexecstack -Wl,-z,max-page-size=16384"

echo "== 4/5 校验产物 =="
file proot loader/loader | sed 's/^/   /'
ls -la proot loader/loader

echo "== 5/5 拷进 jniLibs（给 App 用）=="
DEST=${DEST:-}
if [ -n "$DEST" ]; then
  cp proot "$DEST/libproot-exec.so"
  cp loader/loader "$DEST/libproot_loader.so"
  chmod 755 "$DEST/libproot-exec.so" "$DEST/libproot_loader.so"
  ls -la "$DEST"/libproot*.so
fi
echo "DONE. 验收：am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_PROOT → 期望 rc=0 / PROOT-OK"
