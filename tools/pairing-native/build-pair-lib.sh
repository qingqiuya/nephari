#!/usr/bin/env bash
# 编 libnephari_pair.so（无线 adb 配对 native 腿）—— 在构建机（devbox2hx）上跑
# 用法： bash build-pair-lib.sh
set -euo pipefail

NDK="${NDK:-$HOME/toolchain/android-ndk-r27c}"
BSDL="${BSDL:-/tmp/bsdl/x}"          # BoringSSL 20250114 prefab 解包目录
SRC="$(cd "$(dirname "$0")" && pwd)"
OUT="${OUT:-$SRC/out}"

CC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/aarch64-linux-android28-clang++"
INC="$BSDL/prefab/modules/crypto_static/include"
LIBCRYPTO="$BSDL/prefab/modules/crypto_static/libs/android.arm64-v8a/libcrypto_static.a"

[ -x "$CC" ] || { echo "缺 clang: $CC"; exit 1; }
[ -f "$LIBCRYPTO" ] || { echo "缺 BoringSSL: $LIBCRYPTO"; exit 1; }

mkdir -p "$OUT/arm64-v8a"
echo "== 编 libnephari_pair.so（arm64-v8a）=="
"$CC" -shared -fPIC -O2 -std=c++17 \
  -fno-exceptions -fno-rtti -fvisibility=hidden -fvisibility-inlines-hidden \
  -DANDROID_STL=none \
  -I"$INC" \
  -o "$OUT/arm64-v8a/libnephari_pair.so" \
  "$SRC/adb_pairing.cpp" \
  "$LIBCRYPTO" \
  -llog -nostdlib++ \
  -Wl,--gc-sections -Wl,--strip-all -Wl,-z,max-page-size=16384

echo "== 产物 =="
ls -l "$OUT/arm64-v8a/libnephari_pair.so"
md5sum "$OUT/arm64-v8a/libnephari_pair.so"
echo "== 动态依赖 =="
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -d "$OUT/arm64-v8a/libnephari_pair.so" | grep -E "NEEDED|TEXTREL" || true
echo "== 导出符号（应看到 JNI_OnLoad）=="
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-nm" -D --defined-only "$OUT/arm64-v8a/libnephari_pair.so" | head
echo "== 页对齐（LOAD 应>=0x4000）=="
"$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin/llvm-readelf" -l "$OUT/arm64-v8a/libnephari_pair.so" | grep -A1 LOAD | grep -o "0x[0-9a-f]*" | sort -u | head
