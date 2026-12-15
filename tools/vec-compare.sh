#!/usr/bin/env bash
# 向量对拍（评审 50）：把 App 的 ids + 向量 dump 出来
#   关键设计：**连 token ids 一起 dump** ⇒ Python 侧用同一批 ids 跑同一个 ONNX，
#   就只验「池化 / 归一化」这一段（把 tokenizer 从等式里拿掉）
# 用法: tools/vec-compare.sh <serial> <输出json>
set -eu
SER="${1:?用法: vec-compare.sh <serial> <out.json>}"
OUT="${2:?用法: vec-compare.sh <serial> <out.json>}"
PKG=top.nephari
CORPUS="$(dirname "$0")/../app/src/main/assets/vec-direct.txt"
ADB="adb -s $SER"
# 语料塞进 App 私有目录（/sdcard 会被分区存储挡掉：EACCES）
$ADB shell "run-as $PKG sh -c 'cat > files/vec-corpus.txt'" < "$CORPUS" 2>/dev/null \
  || $ADB shell "su -c 'cat > /data/data/$PKG/files/vec-corpus.txt'" < "$CORPUS"
$ADB shell "run-as $PKG rm -f files/last-vec.json" 2>/dev/null || true
$ADB shell "am broadcast -n $PKG/.priv.TestReceiver -a top.nephari.TEST_MEM --es op vecfile" >/dev/null
for i in $(seq 1 30); do
  sleep 3
  if $ADB shell "run-as $PKG ls files/last-vec.json" >/dev/null 2>&1; then break; fi
done
$ADB shell "run-as $PKG cat files/last-vec.json" > "$OUT" 2>/dev/null \
  || $ADB shell "su -c 'cat /data/data/$PKG/files/last-vec.json'" > "$OUT"
echo "⇒ $OUT ($(wc -c < "$OUT") bytes)"
