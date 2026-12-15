#!/usr/bin/env bash
# r83 验收：**产品默认**（= 旧算法 k60 + 不设资格线 + P0 冻 touch + 稳定键）
#   ① 与 r82-base 必须逐位相同（确认“产品默认 = 实测最好那套”）
#   ② 打乱顺序必须逐位相同（稳定键判据）
#   ③ k=8（线上真实参数）也要跑一遍
# 用法: tools/bench-r83.sh <serial> <输出目录>
set -u
SER="${1:?用法: bench-r83.sh <serial> <outdir>}"
OUT="${2:?用法: bench-r83.sh <serial> <outdir>}"
PKG=top.nephari
ADB="adb -s $SER"
mkdir -p "$OUT"

rd_ls()   { $ADB shell "run-as $PKG ls files/$1 2>/dev/null" | grep -q json; }
rd_ls_su(){ $ADB shell "su -c 'ls /data/data/$PKG/files/$1 2>/dev/null'" 2>/dev/null | grep -q json; }
wait_for() {
  local f="$1" max="${2:-120}" t=0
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
  if wait_for "$name.json" 180; then pull "$name.json" && echo "   ✓ $OUT/$name.json"; else echo "   ✗ 超时：$name"; fi
}

$ADB shell svc power stayon true >/dev/null 2>&1

run r83-k10        --ei k 10                       # 产品默认 · k=10
run r83-k10-shuf   --ei k 10 --es shuffle true     # 产品默认 · 乱序
run r83-k8         --ei k 8                        # 产品默认 · 线上参数
run r83-k8-shuf    --ei k 8 --es shuffle true
