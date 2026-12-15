#!/system/bin/sh
# ============================================================
# nephari · root 侧「adb 公钥装机」助手   v1.0（作者 2026-09-26）
#   位置：/data/adb/service.d/99-nephari-adbkey.sh
#         （Magisk：service.d 里的 .sh 开机由 Magisk 以 root 执行；
#           参考 98-nephari-helper.sh 的跑法，busybox 用 /data/adb/magisk/busybox）
#   作用：把 **App 自持的 adb 公钥**（App 导出到 filesDir/adb.pubkey）追加进设备
#         /data/misc/adb/adb_keys ⇒ 然后重载 adbd ⇒ **无线 connect 口（TLS + 校验客户端
#         证书）直接认这把 key** ⇒ App 不靠电脑、不靠线就能自点火。
#
#   ★ 为什么不是 App 自己写：App 进程里 exec `su` 被拒（error=13）⇒ 交给**已以 root
#     跑着的助手**代劳。App 只负责把【公钥】（非私钥）写成一个文件。
#
#   幂等：同一把 key 已在 adb_keys 就跳过，不改动。
#   备份：第一次动之前把原 adb_keys 原样存一份（$BAK）。
#   撤销：见文件末尾「撤销办法」。
#   卸载本助手：rm /data/adb/service.d/99-nephari-adbkey.sh
# ============================================================

APP_DIR=/data/data/top.nephari/files     # App 私有目录（解锁后 root 才可见）
KEYFILE=$APP_DIR/adb.pubkey              # App 导出的 adb 公钥（一行，adb_keys 同格式）
AK=/data/misc/adb/adb_keys               # 设备钥匙库
INST_DIR=/data/adb/nephos/nephari        # 助手落点（与 98-nephari 同实例目录）
LOG=$INST_DIR/adbkey.log
BAK=$INST_DIR/adb_keys.bak               # 原文件备份（可撤的基础）
MARK=nephari-onself                      # 我们那行的「名字」= 可撤标记（撤销按它删）

mkdir -p "$INST_DIR"
log() { echo "$(date '+%F %T') $*" >> "$LOG"; }

# ---- 0) 等首次解锁：App 私有目录在解锁前是凭据加密存储，连 root 都看不到 ----
w=0
while [ $w -lt 360 ]; do [ -d "$APP_DIR" ] && break; sleep 5; w=$((w+1)); done
if [ ! -d "$APP_DIR" ]; then log "等不到 App 目录（30 分钟）→ 放弃（没解锁 / App 已卸）"; exit 0; fi

# ---- 1) 等 App 导出公钥（App 首启/收到 TEST_ADB_PUBKEY 时写；最多等 10 分钟）----
w=0
while [ $w -lt 120 ]; do [ -s "$KEYFILE" ] && break; sleep 5; w=$((w+1)); done
if [ ! -s "$KEYFILE" ]; then log "等不到 $KEYFILE（App 没跑过首启？）→ 放弃"; exit 0; fi

PUB=$(head -n1 "$KEYFILE" | tr -d '\r')
B64=$(printf '%s' "$PUB" | cut -d' ' -f1)
[ -n "$B64" ] || { log "公钥文件为空 → 放弃"; exit 0; }

# ---- 2) 幂等：adb_keys 里已有这把 key（按 base64 比对）就跳过 ----
if [ -f "$AK" ] && grep -qF "$B64" "$AK" 2>/dev/null; then
  log "已就位（App 公钥已在 adb_keys）→ 无需改动"
  exit 0
fi

# ---- 3) 动之前先备份原文件（只备份一次，保原样）----
if [ -f "$AK" ] && [ ! -f "$BAK" ]; then
  cp -a "$AK" "$BAK" && log "已备份原 adb_keys → $BAK（$(wc -c < "$BAK") B）"
fi

# ---- 4) 追加我们那行（带名字 = 可撤标记；不给 adb_keys 加注释行，免得解析不保证）----
printf '%s %s\n' "$B64" "$MARK" >> "$AK"
chown system:shell "$AK" 2>/dev/null
chmod 640 "$AK" 2>/dev/null
restorecon "$AK" 2>/dev/null
log "已追加 App 公钥（name=$MARK, base64 前 16 = $(printf '%s' "$B64" | cut -c1-16)）⇒ adb_keys 现 $(wc -l < "$AK") 行"

# ---- 5) ★ 不重启 adbd（2026-09-26 实测修正）----
#   原因两条：
#     ① adbd 每次接受连接时都会重读 adb_keys（真机日志：`adbd_auth: loading keys from
#        /data/misc/adb/adb_keys` 就出现在 TLS 握手之前）⇒ **不需要**为了生效而重启。
#     ② MIUI 的 AdbDebuggingManager 会在 adbd 重载后把 adb_keys **重写回它自己那份清单**，
#        我们那行会被抹掉（实测三次都被抹回 4 行）—— 不重启就不会踩这个坑。
log "已追加 App 公钥（不重启 adbd：adbd 每次连接会重读 adb_keys）"

exit 0

# ============================================================
# 撤销办法（把 App 那把 key 从设备上拿掉）：
#   su -c "grep -v ' nephari-onself$' /data/misc/adb/adb_keys > /data/local/tmp/ak.new
#          && cat /data/local/tmp/ak.new > /data/misc/adb/adb_keys
#          && rm -f /data/local/tmp/ak.new"
#   —— 或直接用备份整体回滚：
#   su -c "cat /data/adb/nephos/nephari/adb_keys.bak > /data/misc/adb/adb_keys"
#   （※ 不重启 adbd：它每次连接会自己重读；若确实要重启，注意 MIUI 会回写 adb_keys）
# 再彻底一点：rm /data/adb/service.d/99-nephari-adbkey.sh（下次开机不再自动写）
# ============================================================
