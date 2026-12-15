#!/usr/bin/env bash
# r86：**热库消融**（评审 51 §四：实验条件要和上线条件同形）
#   ① 预热：重放**真实提问**，让 touch() 自己把 hits 养起来 ⇒ 分布要和真库对得上
#   ② 测量：keep=true（不重导语料）+ touch 冻结 ⇒ 在新旧两套上做单变量消融
# 用法: tools/bench-r86.sh <serial> <输出目录>
set -u
SER="${1:?用法: bench-r86.sh <serial> <outdir>}"
OUT="${2:?用法: bench-r86.sh <serial> <outdir>}"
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
  # ★ 神农（MIUI）会把后台 App 冻进 freezer ⇒ 广播被拒（Greezer Denial）⇒ 每轮先拉前台
  $ADB shell am start -n $PKG/.MainActivity >/dev/null 2>&1
  sleep 2
  $ADB shell am broadcast -n $PKG/.priv.TestReceiver -a top.nephari.TEST_BENCH --es out "$name.json" "$@" >/dev/null
  if wait_for "$name.json" 240; then pull "$name.json" && \
    echo "   ✓ $OUT/$name.json  $(grep -o '"vectorSelfCheck":"[^"]*"' "$OUT/$name.json") $(grep -o '"hitsDesc":\[[^]]*\]' "$OUT/$name.json" | cut -c1-90)"; else echo "   ✗ 超时：$name"; fi
  sleep 2
}

$ADB shell svc power stayon true >/dev/null 2>&1

# ① 冷库基线（重导语料，hits 全 0）+ 预热（重放真实提问，k=8 = 线上）
run r86-cold      --ei k 10
echo "== $SER :: 预热（重放 60 条真实提问）=="
$ADB shell "run-as $PKG rm -f files/last-prime.json" 2>/dev/null
$ADB shell am start -n $PKG/.MainActivity >/dev/null 2>&1
sleep 2
$ADB shell "am broadcast -n $PKG/.priv.TestReceiver -a top.nephari.TEST_MEM --es op prime --ei k 8" >/dev/null
if wait_for "last-prime.json" 300; then pull "last-prime.json" && echo "   ✓ 预热报告 $OUT/last-prime.json"; else echo "   ✗ 预热超时"; fi
sleep 3

# ② 热库消融（keep=true：不重导，测“现在这个库”）
run r86-hot-base           --ei k 10 --es keep true
run r86-hot-nohits         --ei k 10 --es keep true --es nohits true
run r86-hot-none           --ei k 10 --es keep true --es nohits true --es norecency true --es nomain true
