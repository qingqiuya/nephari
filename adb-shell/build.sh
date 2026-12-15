#!/usr/bin/env bash
# ============================================================
# adb 档 shell 侧 runner dex 构建（2026-09-26 作者）
#   在哪跑：192.0.2.10（devbox，有 Android 工具链）
#   用法：  cd ~/nephari && ./adb-shell/build.sh
#   产物：  adb-shell/out/nephari-shell.dex  + 打印 md5
#
#   ★ 两个源：
#     ① adb-shell/src/top/nephari/shell/ShellMain.java   （shell 侧 runner）
#     ② app/src/main/java/top/nephari/priv/adb/BinderContainer.java
#        —— **两边必须同名同包**（Parcelable 跨进程按类名反序列化）
# ============================================================
set -euo pipefail
HERE="$(cd "$(dirname "$0")" && pwd)"
ROOT="$(cd "$HERE/.." && pwd)"
JDK="${JDK:-$HOME/toolchain/jdk-17}"
SDK="${SDK:-$HOME/toolchain/android-sdk}"
ANDROID_JAR="$SDK/platforms/android-36/android.jar"
D8="$SDK/build-tools/35.0.0/d8"

for f in "$JDK/bin/javac" "$ANDROID_JAR" "$D8"; do
  [ -e "$f" ] || { echo "缺工具：$f"; exit 1; }
done

OUT="$HERE/out"
rm -rf "$OUT"; mkdir -p "$OUT/classes"

SRCS="$(find "$HERE/src" -name '*.java') $ROOT/app/src/main/java/top/nephari/priv/adb/BinderContainer.java"
echo "== javac"
"$JDK/bin/javac" -source 8 -target 8 -nowarn -encoding UTF-8 -classpath "$ANDROID_JAR" \
  -d "$OUT/classes" $SRCS 2>&1 | grep -v -E "bootstrap class path|警告|warning|^注意" || true

echo "== d8"
JAVA_HOME="$JDK" PATH="$JDK/bin:$PATH" "$D8" --min-api 24 --output "$OUT" \
  $(find "$OUT/classes" -name '*.class' -print | sort)
mv "$OUT/classes.dex" "$OUT/nephari-shell.dex"
rm -rf "$OUT/classes"

echo "== 产物"
ls -l "$OUT/nephari-shell.dex" | awk '{print "  "$5" B"}'
echo "  md5 $(md5sum "$OUT/nephari-shell.dex" | cut -d' ' -f1)"
