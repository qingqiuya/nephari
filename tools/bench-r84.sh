#!/usr/bin/env bash
# r84 验收：产品默认（不传消融开关）+ 单飞锁 + 向量自检
#   ① 产品默认 k=10 应与 r82-base（@5=83.3）逐位相同
#   ② 乱序逐位相同
#   ③ k=8 线上口径
# 用法: tools/bench-r84.sh <serial> <输出目录>
set -u
SER="${1:?用法: bench-r84.sh <serial> <outdir>}"
OUT="${2:?用法: bench-r84.sh <serial> <outdir>}"
PKG=top.nephari
ADB="adb -s $SER"
mkdir -p "$OUT"

rd_ls()   { $ADB shell "run-as $PKG ls files/$1 2>/dev/null" | grep -q json; }
rd_ls_su(){ $ADB shell "su -c 'ls /data/data/$PKG/files/$1 2>/dev/null'" 2>/dev/null | grep -q json; }
wait_for() {
  local f="$1" max="${2:-180}" t=0
  while [ "$t" -lt "$max" ]; do
    rd_ls "$f" && return 0; rd_ls_su "$f" && return 0
    sleep 3; t=$((t+3))
  done
  return 1
}
pull() {
  local f="$1"
  if $ADB shell "run-as $PKG cat files/$f" > "$OUT/$f" 2>/dev/null && [ -s "$OUT/$f" ]; then return 0; fi
  $ADB shell "su -c 'cat /data/data/$PKG/files/$f'" > "$OUT/$f" 2>/dev/null
}
rmfile() {
  $ADB shell "run-as $PKG rm -f files/$1" >/dev/null 2>&1 \
    || $ADB shell "su -c 'rm -f /data/data/$PKG/files/$1'" >/dev/null 2>&1
}
run() {
  local name="$1"; shift
  echo "== $SER :: $name :: $* =="
  rmfile "$name.json"
  $ADB shell am broadcast -n $PKG/.priv.TestReceiver -a top.nephari.TEST_BENCH --es out "$name.json" "$@" >/dev/null
  if wait_for "$name.json" 180; then pull "$name.json" && \
    echo "   ✓ $OUT/$name.json  $(grep -o '"vectorSelfCheck":"[^"]*"' "$OUT/$name.json")"; else echo "   ✗ 超时：$name"; fi
  sleep 2   # ★ 单飞锁之外再加一道间隔，避免相邻两轮贴太近
}

$ADB shell svc power stayon true >/dev/null 2>&1

run r84-default       --ei k 10
run r84-default-shuf  --ei k 10 --es shuffle true
run r84-k8            --ei k 8
run r84-k8-shuf       --ei k 8 --es shuffle true
