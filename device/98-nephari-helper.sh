#!/system/bin/sh
# ============================================================
# nephari 助手自启（作者 2026-09-23）
#   位置：/data/adb/service.d/98-nephari-helper.sh
#   作用：开机以 root 拉起特权助手 —— **App 侧不需要 su 授权**
#         （KSU-Next 上普通 App exec `su` 会被拒：error=13，所以点火交给这里）
#   删除方法：rm /data/adb/service.d/98-nephari-helper.sh
# ============================================================
A=/data/data/top.nephari/files
LOG=/data/adb/nephari-helper.log

# ★ 2026-09-23 实测（带标记脚本重启验证）：service.d 确实会执行，但**开机时手机还没解锁**，
#   App 私有目录处于**凭据加密存储**状态，连 root 都看不到（ls: No such file or directory）
#   → 所以不能「看不到就放弃」，得**等解锁**（解锁后目录才出现）。
#   实测等待窗：最多 30 分钟，每 5 秒看一眼。
waited=0
while [ $waited -lt 360 ]; do
  [ -d "$A" ] && break
  sleep 5
  waited=$((waited + 1))
done
if [ ! -d "$A" ]; then
  echo "$(date '+%F %T') 等不到 App 目录（30 分钟），放弃。可能：没解锁 / App 已卸" >> "$LOG"
  exit 0
fi
[ $waited -gt 0 ] && echo "$(date '+%F %T') 等到 App 目录（等了约 $((waited * 5))s，说明解锁才可用）" >> "$LOG"

# 没装 / 没铺料 → 静默退出
DEX="$A/nephos-helper.dex"
[ -f "$DEX" ] || { echo "$(date '+%F %T') 缺 dex（App 没跑过首启？），放弃" >> "$LOG"; exit 0; }
# 等 rootfs 铺好（开机早期 /data 可能还没挂好）
# ⚠️ 判据用 dpkg 而不是 python3：第一阶段 rootfs 里 python3 还没配出来（要等 App 跑第二阶段）
i=0
while [ $i -lt 60 ]; do
  [ -x "$A/rootfs/usr/bin/dpkg" ] && break
  sleep 2
  i=$((i + 1))
done

# 传播切断：必须用 busybox 的 unshare（toybox 的切不断，实测 shared=110）
BB=/data/adb/ksu/bin/busybox
[ -x "$BB" ] || BB=/data/adb/magisk/busybox
if [ -x "$BB" ]; then
  UNSHARE="$BB unshare -m --propagation private"
else
  UNSHARE="/system/bin/unshare -m"
fi

echo "$(date '+%F %T') starting helper ..." >> "$LOG"
CLASSPATH="$DEX" setsid $UNSHARE /system/bin/app_process /system/bin \
  top.nephos.helper.HelperMain "$A" "$A/rootfs" nephari.sock .nephari_token >> "$LOG" 2>&1 &
