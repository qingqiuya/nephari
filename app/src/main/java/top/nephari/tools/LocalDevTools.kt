package top.nephari.tools

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.ConsumerIrManager
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.AudioManager
import android.net.Uri
import android.os.BatteryManager
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.os.PowerManager
import android.os.StatFs
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

/**
 * ★★ r189 · `local` 域「零权限」一批（7 个工具）的实现
 *
 * 口径（作者 2026-09-27 11:15「听你的」⇒ 先做这批；形态照定案）：
 *   · **全部零权限**（不申请任何运行时/危险权限；红外用到的 `TRANSMIT_IR` 是 normal，声明即授予）
 *   · **不给单独开关** ⇒ 归「本地工具」**域总闸**（`Prefs.localDomainOn`，默认开；关 ⇒ 不进清单 + 调用如实拒）
 *   · 「能力清单」页逐条显示 ✅ / ⚠️ / ✗（★ 红外没发射器要显示 `✗ 本机没有红外发射器`）
 *   · ✗ 不动四档 / 危险动作 / 挂载那套
 *
 * ★ 边界**必须如实**（写进工具描述）：
 *   ① 红外：`hasIrEmitter()` 为假 ⇒ 明说 ✗（别假装能发）
 *   ② 深色模式：个别 ROM 可能不生效 ⇒ 如实报「已请求，实际以系统为准」
 *   ③ `local_open` 是「**打开界面**」不是「静默完成」（拨号/导航/分享都要用户再点一下）
 *   ④ 音量 / 手电筒改了就是改了（**没有撤销**）
 *
 * ★ 实现说明：
 *   · 深色模式走 `UiModeManager.setNightMode`（AOSP `setNightModeInternal` 只在 `config_lockDayNightMode`
 *     为真时才查 `MODIFY_DAY_NIGHT_MODE` 签名权限；普通机型**不拦**）—— 实测以真机为准，被拦就如实报
 *   · 手电筒走 `CameraManager.setTorchMode`，并用 `TorchCallback` **读回**真实状态（佐证真生效）
 *   · 传感器采样 ~0.9s（加速度/陀螺/磁场/光感/气压/距离/温湿度/重力/旋转矢量；步数/心率要权限 ⇒ 不读）
 */
object LocalDevTools {

    // ---------------- 能力探测（供 LocalTools.capability 用） ----------------

    /** 有闪光灯的相机 id（没有 ⇒ null） */
    fun flashId(ctx: Context): String? = runCatching {
        val cm = ctx.getSystemService(CameraManager::class.java) ?: return null
        cm.cameraIdList.firstOrNull { id ->
            cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
        }
    }.getOrNull()

    fun hasFlash(ctx: Context): Boolean = flashId(ctx) != null

    fun hasIr(ctx: Context): Boolean = runCatching {
        val ir = ctx.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager
        ir?.hasIrEmitter() == true
    }.getOrDefault(false)

    // ---------------- 派发（只被 LocalTools.run 调；闸在 ToolRegistry） ----------------

    fun run(t: LocalTool, ctx: Context?, argsJson: String?): String {
        if (ctx == null) return "本地工具没接上 App 上下文 —— 如实失败（App 未初始化）"
        return when (t) {
            LocalTool.DEVICE -> device(ctx, argsJson)
            LocalTool.VOLUME -> volume(ctx, argsJson)
            LocalTool.NIGHT_MODE -> nightMode(ctx, argsJson)
            LocalTool.TORCH -> torch(ctx, argsJson)
            LocalTool.SENSORS -> sensors(ctx, argsJson)
            LocalTool.OPEN -> open(ctx, argsJson)
            LocalTool.IR -> ir(ctx, argsJson)
            else -> "（$t 不由 LocalDevTools 处理）"
        }
    }

    // ================= ① 设备信息（info / storage / battery） =================

    private fun device(ctx: Context, argsJson: String?): String =
        when (arg(argsJson, "kind").ifBlank { "info" }.lowercase()) {
            "storage", "存储", "space", "disk" -> deviceStorage()
            "battery", "电量", "电池" -> deviceBattery(ctx)
            "wifi", "wi-fi", "无线", "ssid", "网络" -> deviceWifi(ctx)
            else -> deviceInfo(ctx)
        }

    private fun deviceInfo(ctx: Context): String {
        val dm = ctx.resources.displayMetrics
        val sb = StringBuilder()
        sb.append("设备：").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        sb.append("型号 / 代号 / 产品：").append(Build.MODEL).append(" / ").append(Build.DEVICE)
            .append(" / ").append(Build.PRODUCT).append('\n')
        sb.append("品牌 / 厂商 / 主板：").append(Build.BRAND).append(" / ").append(Build.MANUFACTURER)
            .append(" / ").append(Build.BOARD).append('\n')
        sb.append("系统：Android ").append(Build.VERSION.RELEASE).append("（SDK ").append(Build.VERSION.SDK_INT).append("）")
        runCatching { sb.append(" · 安全补丁 ").append(Build.VERSION.SECURITY_PATCH) }
        sb.append('\n')
        sb.append("构建号：").append(Build.DISPLAY).append('\n')
        sb.append("指纹：").append(Build.FINGERPRINT).append('\n')
        sb.append("支持 ABI：").append(Build.SUPPORTED_ABIS.joinToString(", ")).append('\n')
        sb.append("屏幕：").append(dm.widthPixels).append(" x ").append(dm.heightPixels)
            .append("（").append(dm.densityDpi).append(" dpi · ").append(dm.density).append("x）")
        return sb.toString()
    }

    private fun deviceStorage(): String {
        val sb = StringBuilder()
        fun one(label: String, path: String) {
            val r = runCatching {
                val s = StatFs(path)
                Triple(s.blockCountLong * s.blockSizeLong, s.availableBlocksLong * s.blockSizeLong, path)
            }.getOrNull()
            if (r == null) {
                sb.append("· ").append(label).append("：读不到（").append(path).append("）—— 如实报\n"); return
            }
            val (total, free, p) = r
            val used = (total - free).coerceAtLeast(0)
            sb.append("· ").append(label).append("（").append(p).append("）：总 ").append(fmtBytes(total))
                .append(" · 可用 ").append(fmtBytes(free)).append(" · 已用 ").append(fmtBytes(used)).append('\n')
        }
        one("内部存储 /data", Environment.getDataDirectory().absolutePath)
        one("共享存储", Environment.getExternalStorageDirectory().absolutePath)
        one("系统分区 /system", Environment.getRootDirectory().absolutePath)
        return "存储（StatFs）：\n" + sb.toString().trimEnd()
    }

    /**
     * ★★ r190：WiFi（`kind=wifi`）—— `ACCESS_WIFI_STATE` 是 normal（声明即授予），
     *   **但 Android 10+ 读 SSID 要定位权限** ⇒ 没给就**如实报「需定位权限」**（✗ 不假装、✗ 不用假 SSID）。
     */
    private fun deviceWifi(ctx: Context): String {
        val wm = runCatching { ctx.getSystemService(android.net.wifi.WifiManager::class.java) }.getOrNull()
            ?: return "这台机器没有 WiFi 服务（WifiManager = null）—— 如实报"
        val hasWifiState = runCatching {
            ctx.checkSelfPermission(android.Manifest.permission.ACCESS_WIFI_STATE) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val hasLoc = runCatching {
            ctx.checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED ||
                ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == android.content.pm.PackageManager.PERMISSION_GRANTED
        }.getOrDefault(false)
        val locOn = runCatching {
            ctx.getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled == true
        }.getOrDefault(false)

        val enabled = runCatching { wm.isWifiEnabled }.getOrNull()
        val sb = StringBuilder("WiFi（WifiManager）：\n")
        sb.append("· WiFi 开关：").append(
            when (enabled) { true -> "开"; false -> "关"; null -> "读不到（如实报）" },
        ).append('\n')
        sb.append("· ACCESS_WIFI_STATE：").append(if (hasWifiState) "已授予（normal 权限）" else "未授予")
            .append("　· 定位权限：").append(if (hasLoc) "已授予" else "**未授予**")
            .append("　· 定位服务：").append(if (locOn) "开" else "关").append('\n')

        // ★ SSID：多来源探测 —— API 31+ 正路 = ConnectivityManager.transportInfo；回落 getConnectionInfo
        @Suppress("DEPRECATION")
        val legacy = runCatching { wm.connectionInfo }.getOrNull()
        val modern = if (Build.VERSION.SDK_INT >= 31) runCatching {
            val cm = ctx.getSystemService(android.net.ConnectivityManager::class.java)
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI))
                caps.transportInfo as? android.net.wifi.WifiInfo else null
        }.getOrNull() else null
        fun cleanSsid(raw: String?): String? = raw?.let {
            if (it.length >= 2 && it.startsWith("\"") && it.endsWith("\"")) it.substring(1, it.length - 1) else it
        }?.takeIf { it.isNotBlank() && it != "<unknown ssid>" && it != "0x" }
        val diag = StringBuilder()
        var ssid: String? = null
        var src = ""
        listOf("CM.transportInfo" to modern, "getConnectionInfo" to legacy).forEach { (name, w) ->
            val raw = runCatching { w?.ssid }.getOrNull()
            val s = cleanSsid(raw)
            diag.append("\n　· [来源] ").append(name).append(" = ")
                .append(if (w == null) "null" else "raw=" + raw)
            if (ssid == null && s != null) { ssid = s; src = name }
        }
        if (ssid == null) {
            val why = when {
                !hasLoc -> "**需定位权限**（Android 10+ 读 SSID 要 ACCESS_FINE_LOCATION）；去【设置 → 本地工具 → 设备信息】给定位，或在系统设置里给。"
                !locOn -> "已给定位权限，但**定位服务关着**（Android 要定位服务开 + 权限才有 SSID）—— 请打开系统定位服务后重试。"
                else -> "已给权限 / 定位服务也开着，仍读不到（本 ROM 可能把非系统 App 的 SSID 额外脱敏，或没连 WiFi）—— 如实报，**不假装**。"
            }
            sb.append("· 当前 SSID：**拿不到** —— ").append(why)
            sb.append("\n　★ 诊断（各来源原始值）：").append(diag)
            sb.append('\n')
        } else {
            sb.append("· 当前 SSID：**").append(ssid).append("**（来源：").append(src).append("）\n")
        }
        // IP：connectInfo.ipAddress（int，小端）—— 普通 App 到 API 35 仍能用
        runCatching {
            @Suppress("DEPRECATION")
            val raw = legacy?.ipAddress ?: 0
            if (raw != 0) sb.append("· IP：").append(
                (raw and 0xff).toString() + "." + (raw shr 8 and 0xff) + "." + (raw shr 16 and 0xff) + "." + (raw shr 24 and 0xff),
            ).append('\n')
        }
        runCatching { legacy?.linkSpeed?.takeIf { it > 0 }?.let { sb.append("· 链接速度：").append(it).append(" Mbps\n") } }
        runCatching { legacy?.rssi?.takeIf { it != 0 }?.let { sb.append("· 信号（RSSI）：").append(it).append(" dBm\n") } }
        runCatching { legacy?.frequency?.takeIf { it > 0 }?.let { sb.append("· 频率：").append(it).append(" MHz\n") } }
        sb.append("★ 如实：SSID 属敏感信息（要定位权限 + 定位服务才读得到）—— 拿不到就直说，✗ 不假装、✗ 不用假名。")
        return sb.toString().trimEnd()
    }

    private fun deviceBattery(ctx: Context): String {
        val bm = runCatching { ctx.getSystemService(BatteryManager::class.java) }.getOrNull()
        val pm = runCatching { ctx.getSystemService(PowerManager::class.java) }.getOrNull()
        val it = runCatching { ctx.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED)) }.getOrNull()
        val level = it?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = it?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        var pct = if (level >= 0 && scale > 0) level * 100 / scale else -1
        if (pct < 0) pct = runCatching { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1 }.getOrDefault(-1)
        val status = it?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val plugged = it?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0
        val health = it?.getIntExtra(BatteryManager.EXTRA_HEALTH, -1) ?: -1
        val temp = it?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val volt = it?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1) ?: -1
        val chargeUah = runCatching { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER) ?: -1 }.getOrDefault(-1)
        val curNow = runCatching { bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW) ?: Int.MIN_VALUE }.getOrDefault(Int.MIN_VALUE)
        val save = runCatching { pm?.isPowerSaveMode == true }.getOrDefault(false)
        val charging = plugged != 0 ||
            status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL
        val sb = StringBuilder()
        sb.append("电量：").append(if (pct >= 0) "$pct%" else "读不到").append('\n')
        sb.append("是否充电：").append(if (charging) "是（充电中）" else "否（未充电）")
            .append("　· 状态=").append(statusName(status)).append(" · 电源=").append(plugName(plugged)).append('\n')
        sb.append("健康：").append(healthName(health))
            .append(" · 温度：").append(if (temp != Int.MIN_VALUE) String.format(Locale.ROOT, "%.1f℃", temp / 10.0) else "?")
            .append(" · 电压：").append(if (volt >= 0) String.format(Locale.ROOT, "%.2f V", volt / 1000.0) else "?")
            .append('\n')
        if (chargeUah >= 0) sb.append("剩余容量：").append(chargeUah / 1000).append(" mAh").append('\n')
        if (curNow != Int.MIN_VALUE) sb.append("电流：").append(curNow / 1000).append(" mA（")
            .append(if (curNow >= 0) "流入/充电" else "流出/放电").append("）").append('\n')
        sb.append("省电模式：").append(if (save) "开" else "关")
        return "电池（BatteryManager · 零权限）：\n" + sb.toString().trimEnd()
    }

    private fun statusName(s: Int): String = when (s) {
        BatteryManager.BATTERY_STATUS_CHARGING -> "充电中"
        BatteryManager.BATTERY_STATUS_DISCHARGING -> "放电中"
        BatteryManager.BATTERY_STATUS_FULL -> "已充满"
        BatteryManager.BATTERY_STATUS_NOT_CHARGING -> "未充电"
        else -> "未知"
    }

    private fun plugName(p: Int): String = when (p) {
        BatteryManager.BATTERY_PLUGGED_AC -> "交流电"
        BatteryManager.BATTERY_PLUGGED_USB -> "USB"
        BatteryManager.BATTERY_PLUGGED_WIRELESS -> "无线"
        else -> "未插电"
    }

    private fun healthName(h: Int): String = when (h) {
        BatteryManager.BATTERY_HEALTH_GOOD -> "好"
        BatteryManager.BATTERY_HEALTH_OVERHEAT -> "过热"
        BatteryManager.BATTERY_HEALTH_DEAD -> "损坏"
        BatteryManager.BATTERY_HEALTH_OVER_VOLTAGE -> "电压过高"
        BatteryManager.BATTERY_HEALTH_COLD -> "过冷"
        BatteryManager.BATTERY_HEALTH_UNSPECIFIED_FAILURE -> "故障"
        else -> "未知"
    }

    // ================= ② 音量（get / set / mute） =================

    private val streams = linkedMapOf(
        "媒体 music" to AudioManager.STREAM_MUSIC,
        "铃声 ring" to AudioManager.STREAM_RING,
        "闹钟 alarm" to AudioManager.STREAM_ALARM,
        "通知 notification" to AudioManager.STREAM_NOTIFICATION,
        "通话 call" to AudioManager.STREAM_VOICE_CALL,
        "系统 system" to AudioManager.STREAM_SYSTEM,
    )

    private fun volume(ctx: Context, argsJson: String?): String {
        val am = runCatching { ctx.getSystemService(AudioManager::class.java) }.getOrNull()
            ?: return "这台机器没有音频服务 —— 如实失败"
        return when (arg(argsJson, "kind").ifBlank { "get" }.lowercase()) {
            "set", "调", "设置" -> {
                val key = arg(argsJson, "stream").ifBlank { "music" }
                val st = streamOf(key)
                    ?: return "不认识的 stream：$key（可用 music / ring / alarm / notification / call / system）"
                val lv = optInt(argsJson, "level") ?: optInt(argsJson, "arg")
                    ?: return "缺少参数 level（0..max）"
                val max = runCatching { am.getStreamMaxVolume(st) }.getOrDefault(-1)
                val target = if (max > 0) lv.coerceIn(0, max) else lv
                try {
                    am.setStreamVolume(st, target, 0)
                    val now = am.getStreamVolume(st)
                    "已设置 ${streamName(st)} 音量：$target/$max（请求 $lv）\n读回：$now/$max " +
                        (if (now == target) "✅ 真的变了" else "⚠️ 读回与设置不一致 —— 如实报") +
                        "\n★ 音量改了就是改了（**没有撤销**）；要还原请先记原值再设回去。"
                } catch (t: Throwable) {
                    "设置音量失败：${t.javaClass.simpleName}: ${t.message} —— 如实报"
                }
            }
            "mute", "静音", "silent" -> {
                val want = arg(argsJson, "arg").ifBlank { arg(argsJson, "state") }.ifBlank { "on" }.lowercase()
                val mode = when (want) {
                    "off", "unmute", "取消", "关" -> AudioManager.RINGER_MODE_NORMAL
                    "vibrate", "振动", "震动" -> AudioManager.RINGER_MODE_VIBRATE
                    else -> AudioManager.RINGER_MODE_SILENT
                }
                try {
                    am.ringerMode = mode
                    "已把铃声设为：${ringerName(am.ringerMode)}（请求 ${ringerName(mode)}）\n" +
                        "★ 若开着「勿扰」(DND) 可能被系统拦；改了就是改了（**没有撤销**）。"
                } catch (t: Throwable) {
                    "设置静音失败：${t.javaClass.simpleName}: ${t.message}（可能被勿扰策略拦）—— 如实报"
                }
            }
            else -> {
                val sb = StringBuilder("音量（AudioManager · 零权限）：\n")
                streams.forEach { (label, st) ->
                    val cur = runCatching { am.getStreamVolume(st) }.getOrDefault(-1)
                    val max = runCatching { am.getStreamMaxVolume(st) }.getOrDefault(-1)
                    val m = runCatching { am.isStreamMute(st) }.getOrDefault(false)
                    sb.append("· ").append(label).append("：").append(cur).append('/').append(max)
                        .append(if (m) "（静音）" else "").append('\n')
                }
                sb.append("铃声模式：").append(ringerName(runCatching { am.ringerMode }.getOrDefault(-1)))
                sb.toString()
            }
        }
    }

    private fun streamOf(k: String): Int? = when (k.trim().lowercase()) {
        "music", "媒体", "音乐" -> AudioManager.STREAM_MUSIC
        "ring", "铃声", "ringtone" -> AudioManager.STREAM_RING
        "alarm", "闹钟" -> AudioManager.STREAM_ALARM
        "notification", "通知", "notif" -> AudioManager.STREAM_NOTIFICATION
        "call", "通话", "voice" -> AudioManager.STREAM_VOICE_CALL
        "system", "系统" -> AudioManager.STREAM_SYSTEM
        else -> null
    }

    private fun streamName(st: Int): String = streams.entries.firstOrNull { it.value == st }?.key ?: "stream$st"

    private fun ringerName(m: Int): String = when (m) {
        AudioManager.RINGER_MODE_SILENT -> "静音"
        AudioManager.RINGER_MODE_VIBRATE -> "振动"
        AudioManager.RINGER_MODE_NORMAL -> "正常"
        else -> "未知($m)"
    }

    // ================= ③ 深色模式（on / off / auto） =================

    private fun nightMode(ctx: Context, argsJson: String?): String {
        val um = runCatching { ctx.getSystemService(UiModeManager::class.java) }.getOrNull()
            ?: return "这台机器没有 UiMode 服务 —— 如实失败"
        val kind = arg(argsJson, "kind").ifBlank { "auto" }.lowercase()
        val target = when (kind) {
            "on", "yes", "dark", "开", "深色", "night" -> UiModeManager.MODE_NIGHT_YES
            "off", "no", "light", "关", "浅色", "day" -> UiModeManager.MODE_NIGHT_NO
            else -> UiModeManager.MODE_NIGHT_AUTO
        }
        val before = runCatching { um.nightMode }.getOrDefault(Int.MIN_VALUE)
        val err = runCatching { um.setNightMode(target) }.exceptionOrNull()
        val after = runCatching { um.nightMode }.getOrDefault(Int.MIN_VALUE)
        val sb = StringBuilder()
        sb.append("深色模式：请求 ").append(nightName(target)).append("（此前 ").append(nightName(before)).append("）\n")
        if (err != null) {
            sb.append("★ 调用被系统拒绝：").append(err.javaClass.simpleName).append(": ").append(err.message).append('\n')
            sb.append("⇒ 本机把「改全局深色」设成了受保护项（AOSP：`config_lockDayNightMode=true` ⇒ 要 " +
                "`MODIFY_DAY_NIGHT_MODE` 签名权限，普通 App 拿不到）—— 如实报：**全局深色改不了**。")
        } else {
            sb.append("读回：").append(nightName(after))
            if (after == target) {
                sb.append(" ✅ 本机当前已是目标模式")
                if (before == target) sb.append("（★ 此前就已是 —— 不一定是本次改出来的，如实）")
            } else {
                sb.append(" ⚠️ 读回与请求不一致 —— 如实报：本机很可能把深色模式**锁了**")
                sb.append("（AOSP：`config_lockDayNightMode=true` ⇒ 非特权 App 的调用被**静默忽略**、不报错），")
                sb.append("或该 ROM 不支持 ⇒ **以系统为准**（可到系统设置的「深色模式」手动改）。")
            }
            sb.append("\n★ 如实：个别 ROM 可能不生效（已请求，**实际以系统为准**）；可用 `on/off/auto` 切回。")
        }
        return sb.toString()
    }

    private fun nightName(m: Int): String = when (m) {
        UiModeManager.MODE_NIGHT_YES -> "深色(yes)"
        UiModeManager.MODE_NIGHT_NO -> "浅色(no)"
        UiModeManager.MODE_NIGHT_AUTO -> "自动(auto)"
        UiModeManager.MODE_NIGHT_CUSTOM -> "自定义(custom)"
        else -> "未知($m)"
    }

    // ================= ④ 手电筒（on / off） =================

    private fun torch(ctx: Context, argsJson: String?): String {
        val on = when (arg(argsJson, "kind").ifBlank { arg(argsJson, "action") }
            .ifBlank { arg(argsJson, "arg") }.lowercase()) {
            "on", "开", "true", "1" -> true
            "off", "关", "false", "0" -> false
            else -> return "缺少参数 kind（on / off）—— 手电筒只有开/关"
        }
        val cm = runCatching { ctx.getSystemService(CameraManager::class.java) }.getOrNull()
            ?: return "这台机器没有相机服务 —— 如实失败"
        val flashId = flashId(ctx) ?: return "本机没有闪光灯/手电筒 ⇒ 用不了（如实报）"
        // ★ 用**一个持续注册**的 TorchCallback 收集状态事件：`setTorchMode` 是异步（HAL），
        //   读完太早会拿到旧值 ⇒ 先 sleep 拿初值，set 后 sleep 再拿最新事件。
        val events = java.util.Collections.synchronizedList(ArrayList<Boolean>())
        val cb = object : CameraManager.TorchCallback() {
            override fun onTorchModeChanged(cameraId: String, enabled: Boolean) {
                if (cameraId == flashId) events.add(enabled)
            }
        }
        return try {
            cm.registerTorchCallback(cb, Handler(Looper.getMainLooper()))
            Thread.sleep(450)
            val before = synchronized(events) { events.lastOrNull() }
            cm.setTorchMode(flashId, on)
            Thread.sleep(900)
            val after = synchronized(events) { events.lastOrNull() }
            val sb = StringBuilder()
            sb.append("已请求手电筒：").append(if (on) "开" else "关").append("（camera $flashId）")
                .append("　读回此前：").append(torchName(before)).append('\n')
            sb.append("读回状态：").append(torchName(after))
            if (after == on) sb.append(" ✅ 真的").append(if (on) "亮了" else "灭了")
            else sb.append(" ⚠️ 与请求不一致 —— 如实报（可能被相机占用 / 被别的 App 抢了闪光灯）")
            sb.append("\n★ 手电筒改了就是改了（**没有撤销**）；要还原再调一次相反的 kind。")
            sb.toString()
        } catch (t: Throwable) {
            "设置手电筒失败：${t.javaClass.simpleName}: ${t.message}（相机可能被占用 / 被系统拦）—— 如实报"
        } finally {
            runCatching { cm.unregisterTorchCallback(cb) }
        }
    }

    private fun torchName(b: Boolean?): String = when (b) { true -> "亮"; false -> "灭"; null -> "读不到" }

    // ================= ⑤ 传感器（list / read） =================

    private val sensorWanted = listOf(
        Sensor.TYPE_ACCELEROMETER to "加速度",
        Sensor.TYPE_GYROSCOPE to "陀螺仪",
        Sensor.TYPE_MAGNETIC_FIELD to "磁场",
        Sensor.TYPE_LIGHT to "光感",
        Sensor.TYPE_PRESSURE to "气压",
        Sensor.TYPE_PROXIMITY to "距离",
        Sensor.TYPE_AMBIENT_TEMPERATURE to "环境温度",
        Sensor.TYPE_RELATIVE_HUMIDITY to "相对湿度",
        Sensor.TYPE_GRAVITY to "重力",
        Sensor.TYPE_ROTATION_VECTOR to "旋转矢量",
    )

    private fun sensors(ctx: Context, argsJson: String?): String {
        val sm = runCatching { ctx.getSystemService(SensorManager::class.java) }.getOrNull()
            ?: return "这台机器没有传感器服务 —— 如实失败"
        val all = runCatching { sm.getSensorList(Sensor.TYPE_ALL) }.getOrNull().orEmpty()
        if (arg(argsJson, "kind").ifBlank { "list" }.lowercase() !in setOf("read", "读", "读一次", "sample")) {
            if (all.isEmpty()) return "本机没有报告任何传感器 —— 如实报"
            val sb = StringBuilder("传感器：共 ${all.size} 个\n")
            all.sortedBy { it.type }.forEach { s ->
                sb.append("· ").append(s.name).append("　type=").append(typeName(s.type))
                    .append("　厂商=").append(s.vendor).append("　范围=").append(s.maximumRange)
                    .append("　分辨率=").append(s.resolution).append("　功耗=").append(s.power).append("mA\n")
            }
            return sb.toString().trimEnd()
        }

        // read：注册监听 ~0.9s，取最后样本
        val latest = ConcurrentHashMap<Int, FloatArray>()
        val listener = object : SensorEventListener {
            override fun onSensorChanged(e: SensorEvent) { latest[e.sensor.type] = e.values.copyOf() }
            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
        }
        val handler = Handler(Looper.getMainLooper())
        val reg = ArrayList<Sensor>()
        sensorWanted.forEach { (type, _) ->
            runCatching {
                sm.getDefaultSensor(type)?.let { s ->
                    if (sm.registerListener(listener, s, SensorManager.SENSOR_DELAY_UI, handler)) reg += s
                }
            }
        }
        try { Thread.sleep(900) } catch (_: InterruptedException) {}
        reg.forEach { runCatching { sm.unregisterListener(listener, it) } }

        val sb = StringBuilder("传感器读数（采样约 0.9s · 零权限）：\n")
        var got = false
        sensorWanted.forEach { (type, label) ->
            val v = latest[type]
            if (v == null) {
                if (sm.getDefaultSensor(type) != null)
                    sb.append("· ").append(label).append("：本次没读到样本（可能被系统限流）—— 如实报\n")
            } else {
                got = true
                sb.append("· ").append(label).append("：").append(v.joinToString(", ") { fmtF(it) }).append('\n')
            }
        }
        val acc = latest[Sensor.TYPE_ACCELEROMETER]
        val mag = latest[Sensor.TYPE_MAGNETIC_FIELD]
        if (acc != null && mag != null) {
            val r = FloatArray(9); val inc = FloatArray(9)
            if (SensorManager.getRotationMatrix(r, inc, acc, mag)) {
                val o = FloatArray(3)
                SensorManager.getOrientation(r, o)
                var az = Math.toDegrees(o[0].toDouble()); if (az < 0) az += 360.0
                sb.append("· 朝向（加速度+磁场算出）：方位角 ").append(fmtF(az.toFloat(), 1))
                    .append("° · 俯仰 ").append(fmtF(Math.toDegrees(o[1].toDouble()).toFloat(), 1))
                    .append("° · 翻滚 ").append(fmtF(Math.toDegrees(o[2].toDouble()).toFloat(), 1)).append("°\n")
            }
        }
        if (!got) sb.append("（一个样本都没读到 —— 如实报；这些均为零权限传感器，全读不到说明机器没有或系统限制）\n")
        sb.append("★ 零权限传感器：加速度/陀螺/磁场/光感/气压/距离/温湿度/重力/旋转矢量。" +
            "步数/心率等**要权限**的传感器本工具不读（如实）。")
        return sb.toString()
    }

    private fun typeName(t: Int): String = when (t) {
        Sensor.TYPE_ACCELEROMETER -> "加速度"
        Sensor.TYPE_GYROSCOPE -> "陀螺仪"
        Sensor.TYPE_MAGNETIC_FIELD -> "磁场"
        Sensor.TYPE_LIGHT -> "光感"
        Sensor.TYPE_PRESSURE -> "气压"
        Sensor.TYPE_PROXIMITY -> "距离"
        Sensor.TYPE_AMBIENT_TEMPERATURE -> "环境温度"
        Sensor.TYPE_RELATIVE_HUMIDITY -> "相对湿度"
        Sensor.TYPE_GRAVITY -> "重力"
        Sensor.TYPE_ROTATION_VECTOR -> "旋转矢量"
        Sensor.TYPE_STEP_COUNTER -> "计步器"
        Sensor.TYPE_HEART_RATE -> "心率"
        Sensor.TYPE_SIGNIFICANT_MOTION -> "显著运动"
        Sensor.TYPE_LINEAR_ACCELERATION -> "线性加速度"
        Sensor.TYPE_ORIENTATION -> "方向"
        else -> "type$t"
    }

    // ================= ⑥ 打开界面（app / dial / map / share） =================

    private fun open(ctx: Context, argsJson: String?): String {
        val kind = arg(argsJson, "kind").ifBlank { arg(argsJson, "action") }.ifBlank { "app" }.lowercase()
        return when (kind) {
            "app", "launch", "应用", "打开应用" -> {
                val pkg = arg(argsJson, "package").ifBlank { arg(argsJson, "pkg") }.ifBlank { arg(argsJson, "arg") }
                if (pkg.isBlank()) return "缺少参数 package（要打开的 App 包名）；可用 local_apps list 查包名"
                val li = runCatching { ctx.packageManager.getLaunchIntentForPackage(pkg) }.getOrNull()
                if (li == null)
                    "没找到可启动的界面：$pkg —— 可能包名不对，或本 ROM 在系统层过滤了包可见性（如实报）。" +
                        "可用 local_apps list 查包名。"
                else {
                    li.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        ctx.startActivity(li)
                        "已请求打开 App：$pkg\n" + OPEN_TAIL
                    } catch (t: Throwable) {
                        "打开失败：${t.javaClass.simpleName}: ${t.message} —— 如实报"
                    }
                }
            }
            "dial", "call", "拨号", "电话" -> {
                val num = arg(argsJson, "number").ifBlank { arg(argsJson, "arg") }.ifBlank { arg(argsJson, "text") }
                if (num.isBlank()) return "缺少参数 number（要拨的号码）"
                val i = Intent(Intent.ACTION_DIAL, Uri.parse("tel:" + Uri.encode(num)))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    ctx.startActivity(i)
                    "已打开拨号盘，号码：$num\n★ 只是**拨号盘带上号码**，**没拨出去** —— 要用户自己按拨打键。（如实）"
                } catch (t: Throwable) {
                    "打开拨号盘失败（可能没装拨号 App）：${t.javaClass.simpleName}: ${t.message} —— 如实报"
                }
            }
            "map", "navigate", "导航", "地图" -> {
                val q = arg(argsJson, "query").ifBlank { arg(argsJson, "arg") }.ifBlank { arg(argsJson, "text") }
                val lat = arg(argsJson, "lat"); val lon = arg(argsJson, "lon")
                val uri = when {
                    lat.isNotBlank() && lon.isNotBlank() -> Uri.parse("geo:$lat,$lon?q=$lat,$lon")
                    q.isNotBlank() -> Uri.parse("geo:0,0?q=" + Uri.encode(q))
                    else -> return "缺少参数 query（地点名）或 lat+lon（坐标）"
                }
                val i = Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    ctx.startActivity(i)
                    "已请求用地图打开：$uri\n★ 只是**打开地图界面**，导航要用户自己点「开始」。（如实）"
                } catch (t: Throwable) {
                    "打开地图失败（可能没装地图 App）：${t.javaClass.simpleName}: ${t.message} —— 如实报"
                }
            }
            "share", "分享", "send" -> {
                val text = arg(argsJson, "text").ifBlank { arg(argsJson, "arg") }
                if (text.isBlank()) return "缺少参数 text（要分享的文本）"
                val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
                val chooser = Intent.createChooser(send, arg(argsJson, "title").ifBlank { "分享" })
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                try {
                    ctx.startActivity(chooser)
                    "已弹出分享面板（文本 ${text.length} 字）\n" +
                        "★ 只是**弹出分享界面**，选哪个 App、是否真发出去，要用户自己点。（如实）"
                } catch (t: Throwable) {
                    "打开分享失败：${t.javaClass.simpleName}: ${t.message} —— 如实报"
                }
            }
            else -> "不认识的 kind：$kind（可用：app / dial / map / share）"
        }
    }

    private val OPEN_TAIL: String =
        "★ 如实：这是「**打开界面**」，不是「静默完成」—— 后面的操作要用户自己在界面上点（拨号/导航/分享都是这样）。"

    // ================= ⑦ 红外（list / send） =================

    private fun ir(ctx: Context, argsJson: String?): String {
        val ir = runCatching { ctx.getSystemService(Context.CONSUMER_IR_SERVICE) as? ConsumerIrManager }.getOrNull()
        if (ir == null || !ir.hasIrEmitter())
            return "✗ 本机没有红外发射器（ConsumerIrManager.hasIrEmitter() = false）—— 用不了，如实报，**不假装能发**。"
        if (arg(argsJson, "kind").ifBlank { "list" }.lowercase() in setOf("list", "列表", "freq", "载波")) {
            val freqs = runCatching { ir.carrierFrequencies }.getOrNull()
            if (freqs.isNullOrEmpty()) return "本机有红外发射器，但没报告可用载波频率 —— 如实报"
            val sb = StringBuilder("红外发射器：有 ✅\n可用载波频率：\n")
            freqs.forEach { sb.append("· ").append(it.minFrequency).append("–").append(it.maxFrequency).append(" Hz\n") }
            return sb.toString().trimEnd()
        }
        val freq = optInt(argsJson, "freq") ?: optInt(argsJson, "frequency")
            ?: return "缺少参数 freq（载波频率 Hz）"
        val pat = parsePattern(argsJson)
            ?: return "缺少参数 pattern（红外码：交替的 开/关 时长·微秒，个数须为偶数）"
        if (pat.size % 2 != 0) return "pattern 个数必须为偶数（交替 开/关 时长）—— 如实报"
        return try {
            ir.transmit(freq, pat)
            "已发送红外：载波 $freq Hz · ${pat.size} 段（合计 ${pat.sum()} µs）\n" +
                "★ 发出去就发出去了（没有撤销；目标设备是否响应以它为准）。"
        } catch (t: Throwable) {
            "发红外失败：${t.javaClass.simpleName}: ${t.message} —— 如实报"
        }
    }

    private fun parsePattern(argsJson: String?): IntArray? {
        val o = obj(argsJson)
        if (!o.has("pattern")) return null
        val out = ArrayList<Int>()
        when (val v = o.opt("pattern")) {
            is JSONArray -> for (i in 0 until v.length()) {
                val n = v.optInt(i, Int.MIN_VALUE); if (n != Int.MIN_VALUE) out += n
            }
            is Number -> out += v.toInt()
            is String -> v.split(",", "，", " ", "|").map { it.trim() }
                .filter { it.isNotEmpty() }.forEach { it.toIntOrNull()?.let { n -> out += n } }
            else -> {}
        }
        return if (out.isEmpty()) null else out.toIntArray()
    }

    // ================= 小工具 =================

    private fun obj(argsJson: String?): JSONObject =
        runCatching { JSONObject(argsJson ?: "{}") }.getOrElse { JSONObject() }

    private fun arg(argsJson: String?, key: String): String = obj(argsJson).optString(key, "").trim()

    private fun optInt(argsJson: String?, key: String): Int? {
        val o = obj(argsJson)
        if (!o.has(key)) return null
        return when (val v = o.opt(key)) {
            is Number -> v.toInt()
            is String -> v.trim().toIntOrNull()
            else -> null
        }
    }

    private fun fmtBytes(b: Long): String {
        if (b < 0) return "?"
        val gb = b / 1024.0 / 1024.0 / 1024.0
        return if (gb >= 1.0) String.format(Locale.ROOT, "%.1f GB", gb)
        else String.format(Locale.ROOT, "%.0f MB", b / 1024.0 / 1024.0)
    }

    private fun fmtF(f: Float, d: Int = 3): String = String.format(Locale.ROOT, "%.${d}f", f)
}
