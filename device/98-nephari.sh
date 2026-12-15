#!/system/bin/sh
# ============================================================
# nephos / nephari 开机脚本（作者 2026-09-23 · 按定稿 08 §二 改造）
#   位置：/data/adb/service.d/98-nephari.sh
#   作用：① 等首次解锁（CE 存储）② 上保险：blockdev --setro（幂等）③ 点火 helper ④ 拉起看门狗
#   落点：/data/adb/nephos/<实例>/（定稿 03 §4：按实例分，两个 App 各一份不打架）
#   删除：rm /data/adb/service.d/98-nephari.sh （助手本身另有单实例锁，删了不会重复起）
#   ⚠️ 安装说明必须写明（已定）：本脚本会往 /data/adb 放东西，并拉起一个 **uid 0 常驻进程（看门狗）**
#      —— 能一键拔掉，它就不是后门：`rm -f /data/adb/service.d/98-nephari.sh` 后重启即干净（看门狗也随之消失）
# ============================================================

# ---- 实例参数（换实例只改这两行；定稿 03 §3：名字不许硬编码在 dex 里）----
INST=nephari
INST_DIR=/data/adb/nephos/$INST

APP=/data/data/top.nephari/files
DEX=$APP/nephos-helper.dex
SOCK=nephari.sock
TOK=.nephari_token
LOG=$INST_DIR/boot.log

mkdir -p "$INST_DIR"

# ---- ① 等首次解锁：App 私有目录在解锁前是 CE 存储，root 也看不到 ----
waited=0
while [ $waited -lt 360 ]; do
  [ -d "$APP" ] && break
  sleep 5
  waited=$((waited + 1))
done
if [ ! -d "$APP" ]; then
  echo "$(date '+%F %T') 等不到 App 目录（30 分钟）→ 放弃（没解锁 / App 已卸）" >> "$LOG"
  exit 0
fi
echo "$(date '+%F %T') 等到 App 目录（等了约 $((waited * 5))s）" >> "$LOG"

# ---- ② 上保险：不可逆分区设只读（幂等；重启后必须重设，因为是运行期标志）----
#   清单在 $INST_DIR/setro.list，一行一个分区名。
#   ★ 要写回某条：blockdev --setrw /dev/block/by-name/<那条>   ← 别删这句注释
SETRO_N=0
if [ -f "$INST_DIR/setro.list" ]; then
  for p in $(cat "$INST_DIR/setro.list"); do
    d=/dev/block/by-name/$p
    [ -e "$d" ] || continue
    [ "$(blockdev --getro "$d" 2>/dev/null)" = "1" ] && continue
    blockdev --setro "$d" 2>/dev/null && SETRO_N=$((SETRO_N + 1))
  done
fi
echo "$(date '+%F %T') setro 本次新设 $SETRO_N 条" >> "$LOG"

# ---- ③ 点火 ----
[ -f "$DEX" ] || { echo "$(date '+%F %T') 缺 dex（App 跑过首启没？），放弃" >> "$LOG"; exit 0; }

# 等 rootfs 铺好（判据用 dpkg：第一阶段 rootfs 里 python3 还没配出来）
i=0
while [ $i -lt 60 ]; do
  [ -x "$APP/rootfs/usr/bin/dpkg" ] && break
  sleep 2
  i=$((i + 1))
done

# 传播切断：必须 busybox 的 unshare（toybox 切不断，实测 shared=110）
BB=/data/adb/ksu/bin/busybox
[ -x "$BB" ] || BB=/data/adb/magisk/busybox
if [ -x "$BB" ]; then UNSHARE="$BB unshare -m --propagation private"; else UNSHARE="/system/bin/unshare -m"; fi

echo "$(date '+%F %T') starting helper ..." >> "$LOG"
CLASSPATH="$DEX" setsid $UNSHARE /system/bin/app_process /system/bin \
  top.nephos.helper.HelperMain "$APP" "$APP/rootfs" "$SOCK" "$TOK" "$INST_DIR" >> "$LOG" 2>&1 &

# ---- ④ 看门狗：helper 崩了/卡死了自己拉起来（B 路封档后唯一的自愈手段）----
#   ★ 跟 helper 同一个域起（都在这个脚本里，不换身份）—— 评审 2026-09-24 定的约束
#   ★ 看门狗自己也会死 → 所以它是「两层持久」的第一层；第二层 = 本脚本（每次开机必跑）
if [ "${NEPHOS_NO_WATCHDOG:-0}" != "1" ]; then
  if [ -f "$INST_DIR/watchdog.sh" ]; then
    setsid sh "$INST_DIR/watchdog.sh" "$INST" "$INST_DIR" "$APP" "$SOCK" "$TOK" "$0" \
      >> "$INST_DIR/watchdog.log" 2>&1 &
    echo "$(date '+%F %T') 看门狗已拉起（pid 文件 $INST_DIR/watchdog.pid）" >> "$LOG"
  else
    echo "$(date '+%F %T') 没找到 $INST_DIR/watchdog.sh → 跳过看门狗" >> "$LOG"
  fi
fi
