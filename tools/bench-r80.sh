#!/usr/bin/env bash
# r80「改排序」bench 跑法 —— 改检索后照跑即可复跑
#   P0 = 冻结 touch（评测期间不许改库）· P1 = RRF k 随池缩放 · P2 = 关键词资格线进 hybrid
#   消融开关（都在广播 extras 里）：legacy=true 复现旧算法 / touch=true 复现旧评测 / shuffle=true 打乱顺序
# 用法: tools/bench-r80.sh <serial> <输出目录>
set -u
SER="${1:?用法: bench-r80.sh <serial> <outdir>}"
OUT="${2:?用法: bench-r80.sh <serial> <outdir>}"
PKG=top.nephari
ADB="adb -s $SER"
mkdir -p "$OUT"

# 读 App 私有目录：优先 run-as（debug 包），退回 su
rd_ls()   { $ADB shell "run-as $PKG ls files/$1 2>/dev/null" | grep -q json; }
rd_ls_su(){ $ADB shell "su -c 'ls /data/data/$PKG/files/$1 2>/dev/null'" 2>/dev/null | grep -q json; }
wait_for() {                                   # wait_for <文件名> [最多秒]
  local f="$1" max="${2:-120}" t=0
  while [ "$t" -lt "$max" ]; do
    rd_ls "$f" && return 0
    rd_ls_su "$f" && return 0
    sleep 3; t=$((t+3))
  done
  return 1
}
pull() {                                       # pull <files 内文件名>
  local f="$1"
  if $ADB shell "run-as $PKG cat files/$f" > "$OUT/$f" 2>/dev/null && [ -s "$OUT/$f" ]; then return 0; fi
  $ADB shell "su -c 'cat /data/data/$PKG/files/$f'" > "$OUT/$f" 2>/dev/null
}
rmfile() {
  $ADB shell "run-as $PKG rm -f files/$1" >/dev/null 2>&1 \
    || $ADB shell "su -c 'rm -f /data/data/$PKG/files/$1'" >/dev/null 2>&1
}
run() {                                        # run <名字> <extras...>
  local name="$1"; shift
  echo "== $SER :: $name :: $* =="
  rmfile "$name.json"
  $ADB shell am broadcast -n $PKG/.priv.TestReceiver -a top.nephari.TEST_BENCH \
      --es out "$name.json" "$@" >/dev/null
  if wait_for "$name.json" 180; then pull "$name.json" && echo "   ✓ $OUT/$name.json"; else echo "   ✗ 超时：$name"; fi
}

$ADB shell svc power stayon true >/dev/null 2>&1

# ① 复现 r79（旧算法 + 允许 touch）—— 先验证 harness 没改坏（应与 r79 的 rankDist 一致）
run r80-dirty          --ei k 10 --es legacy true --es touch true
# ② 干净基线：旧算法 + 冻结 touch（**P0 单变量**）
run r80-clean          --ei k 10 --es legacy true
# ③ 新算法 P0+P1+P2 · k=10（可比 r79）
run r80-k10            --ei k 10
# ④ 新算法 · k=8（**线上真实参数**）
run r80-k8             --ei k 8
# ⑤ 新算法 · k=8 · 打乱顺序（判据：打乱后仍一致）
run r80-k8-shuf        --ei k 8 --es shuffle true
# ⑥ 旧算法 · k=8 · 打乱（对照：看旧算法是否被顺序影响）
run r80-clean-k8-shuf  --ei k 8 --es legacy true --es shuffle true
