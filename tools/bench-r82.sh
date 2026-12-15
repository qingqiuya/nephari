#!/usr/bin/env bash
# r82 验证：「平局稳定键」补上后，**打乱顺序必须逐位一致**
#   每档跑两遍（正常序 / 打乱序），比 rankDist 是否完全相同
# 用法: tools/bench-r82.sh <serial> <输出目录>
set -u
SER="${1:?用法: bench-r82.sh <serial> <outdir>}"
OUT="${2:?用法: bench-r82.sh <serial> <outdir>}"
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

# ① 当前最好的配置（旧算法整体 = k60 + 不设资格线）
run r82-base        --ei k 10 --es legacy true
run r82-base-shuf   --ei k 10 --es legacy true --es shuffle true
# ② 新 k + 资格线（r80 的主线配置）
run r82-newk10        --ei k 10
run r82-newk10-shuf   --ei k 10 --es shuffle true
# ③ 新 k + 资格线 − hits 加成
run r82-newk10-nohits       --ei k 10 --es nohits true
run r82-newk10-nohits-shuf  --ei k 10 --es nohits true --es shuffle true
