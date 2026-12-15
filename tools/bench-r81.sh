#!/usr/bin/env bash
# r81「拆 P3（hits 加成）→ 再回头测 k」bench 跑法
#   全部 k=10、**touch 冻结**（默认就是冻的）、正常顺序
#   消融 = 撤掉一个非相关信号：nohits / norecency / nomain
#   legacy = 旧算法整体（k=60 + 关键词不设资格线）；--es gate true 可单独把资格线装回来
# 用法: tools/bench-r81.sh <serial> <输出目录>
set -u
SER="${1:?用法: bench-r81.sh <serial> <outdir>}"
OUT="${2:?用法: bench-r81.sh <serial> <outdir>}"
PKG=top.nephari
ADB="adb -s $SER"
mkdir -p "$OUT"

rd_ls()   { $ADB shell "run-as $PKG ls files/$1 2>/dev/null" | grep -q json; }
rd_ls_su(){ $ADB shell "su -c 'ls /data/data/$PKG/files/$1 2>/dev/null'" 2>/dev/null | grep -q json; }
wait_for() {
  local f="$1" max="${2:-120}" t=0
  while [ "$t" -lt "$max" ]; do
    rd_ls "$f" && return 0
    rd_ls_su "$f" && return 0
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
  $ADB shell am broadcast -n $PKG/.priv.TestReceiver -a top.nephari.TEST_BENCH \
      --es out "$name.json" "$@" >/dev/null
  if wait_for "$name.json" 180; then pull "$name.json" && echo "   ✓ $OUT/$name.json"; else echo "   ✗ 超时：$name"; fi
}

$ADB shell svc power stayon true >/dev/null 2>&1

# ① 基线（旧算法整体 = 等价 r80-clean）—— 先验 harness
run r81-base               --ei k 10 --es legacy true

# ── 第二步：撤掉脏信号（P3）─────────────────────────────
run r81-nohits             --ei k 10 --es legacy true --es nohits true
run r81-nohits-norec       --ei k 10 --es legacy true --es nohits true --es norecency true
run r81-nohits-all         --ei k 10 --es legacy true --es nohits true --es norecency true --es nomain true

# ── 第三步：回头测 k（P1）与资格线（P2）────────────────
run r81-newk10             --ei k 10                                  # 新 k（=10）+ 资格线
run r81-newk10-nohits      --ei k 10 --es nohits true                 # ★ 关键：脏信号撤掉后再看 k
run r81-nogate             --ei k 10 --es legacy true --es gate true   # k=60 + 资格线（单独看 P2）

# ── 第四步：最佳候选的乱序复跑（确定性判据）────────────
run r81-newk10-nohits-shuf --ei k 10 --es nohits true --es shuffle true
