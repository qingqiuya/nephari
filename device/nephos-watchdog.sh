#!/system/bin/sh
# ============================================================
# nephos 看门狗（作者 2026-09-23 深夜 · 评审放行后实现）
#
#   为什么需要：B 路封档后（App 不能自己点火），**helper 崩了只能靠 root 侧拉起来**。
#
#   ★ 四条设计约束（评审 2026-09-24 定，逐条对应）：
#     ① 探活 = **应用层 ping**（不看进程名 —— 进程在但卡死也算死）
#     ② **退避有尽头**：30→60→120（上限），连续失败 N 次 → 停手 + 留日志
#     ③ **日志轮转**：watchdog.log 超 256KB 切一刀（不撑大 /data/adb）
#     ④ 跟 helper **同一个域起**（都由 service.d 拉起）—— 不换身份
#     ⑤ 它是"门"的一部分 → **安装说明必须写明**（这是新增的 uid 0 常驻进程）
#
#   用法（由 98-nephari.sh 拉起）：
#     sh watchdog.sh <实例名> <实例落点> <appDir> <sock名> <token名> <开机脚本路径>
# ============================================================

INST="$1"; INST_DIR="$2"; APP="$3"; SOCK="$4"; TOK="$5"; BOOT_SH="$6"

LOG="$INST_DIR/watchdog.log"
PIDF="$INST_DIR/watchdog.pid"
MAX_LOG=262144          # 256 KB
MAX_FAIL=10             # 连续失败上限（到点停手，避免"疯狗"）
BASE_WAIT=30            # 正常探活间隔（秒）
MAX_WAIT=120            # 退避上限（秒）

# 日志轮转：超上限就把现网那一刀切走（只留一份 .1）
rotate() {
  [ -f "$LOG" ] || return 0
  sz=$(stat -c %s "$LOG" 2>/dev/null || echo 0)
  [ "$sz" -gt "$MAX_LOG" ] && mv -f "$LOG" "$LOG.1"
  return 0
}
say() { rotate; echo "$(date '+%F %T') $*" >> "$LOG"; }

# ---- 单实例：pid 文件里那个进程还活着（且 cmdline 像看门狗）就退出 ----
if [ -f "$PIDF" ]; then
  old=$(cat "$PIDF" 2>/dev/null)
  if [ -n "$old" ] && [ -d "/proc/$old" ] && grep -q nephos-watchdog "/proc/$old/cmdline" 2>/dev/null; then
    say "已有看门狗在跑（pid=$old）→ 退出"
    exit 0
  fi
fi
echo $$ > "$PIDF"
say "看门狗启动 pid=$$/$INST（探活=应用层 ping；退避 $BASE_WAIT→$MAX_WAIT；连续失败上限 $MAX_FAIL）"

fail=0
wait=$BASE_WAIT
while true; do
  sleep "$wait"

  # ---- 探活：现读 token（不缓存）+ 连 socket + 发应用层 ping ----
  tok=$(cat "$APP/$TOK" 2>/dev/null)
  live=0
  if [ -S "$APP/$SOCK" ] && [ -n "$tok" ]; then
    resp=$(printf '{"cmd":"ping","token":"%s"}\n' "$tok" | nc -U "$APP/$SOCK" 2>/dev/null | head -c 200)
    case "$resp" in
      *'"ok":true'*) live=1 ;;
    esac
  fi

  if [ "$live" = "1" ]; then
    [ "$fail" -gt 0 ] && say "探活恢复（此前连续失败 $fail 次）"
    fail=0; wait=$BASE_WAIT
    continue
  fi

  # ---- 判定为死：先清僵尸 socket，再让开机脚本重新点火（不嵌套看门狗）----
  fail=$((fail + 1))
  say "探活失败 #$fail → 清 socket 并重新点火"
  rm -f "$APP/$SOCK"
  NEPHOS_NO_WATCHDOG=1 sh "$BOOT_SH" >> "$INST_DIR/boot.log" 2>&1

  wait=$((wait * 2))
  [ "$wait" -gt "$MAX_WAIT" ] && wait=$MAX_WAIT

  if [ "$fail" -ge "$MAX_FAIL" ]; then
    say "连续失败 $fail 次 → 看门狗停手（日志留盘，等人工或下次开机）"
    rm -f "$PIDF"
    exit 1
  fi
done
