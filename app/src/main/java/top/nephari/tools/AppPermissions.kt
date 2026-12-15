package top.nephari.tools

import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.PermissionInfo
import android.net.Uri
import android.provider.Settings

/**
 * ★★ r186 · 「权限声明」页的**唯一数据源**
 *
 * 口径（作者 2026-09-27 03:00「加个声明 有什么权限列出来」）：
 *   · ★ **从 App 自己的声明自动枚举**（`PackageManager.getPackageInfo(GET_PERMISSIONS)`）
 *     ⇒ **新加权限会自动出现**；✗ **不许手写一份静态清单**（会过期）
 *   · 每项显示三样：**权限**（名字 ＋ 一句人话，用途说明用**静态对照表**）· **当前状态** · **操作**（去授权 / 去撤销）
 *   · ★ **没归类的权限也要照实列出来**（标「未归类」）—— ✗ 不许藏
 *
 * ★ 状态一律**实测**（`checkSelfPermission` / AppOps），✗ 不按声明猜。
 */
object AppPermissions {

    enum class State { GRANTED, DENIED, NA }

    data class Item(
        val name: String,
        /** ★ r256：中文显示名（映射表）；未映射 ⇒ 空串 */
        val cn: String,
        /** 是否已映射到中文 */
        val mapped: Boolean,
        /** 短名（去掉包名/权限前缀）—— 只用于**日志 / 排查**，✗ 不上界面（未映射时才如实回退显示） */
        val simple: String,
        /** 一句人话用途（静态对照表；没归类 ⇒ 明说） */
        val desc: String,
        val state: State,
        /** 保护级别人话标签 */
        val protection: String,
        /** 现状 / 原因（如实） */
        val why: String,
        /** 按钮文字："" = 本项没有可点的系统动作（会如实说明为什么） */
        val action: String,
        /** 跳转目标：usage（使用情况访问）/ details（应用详情页） */
        val target: String,
        /** ★ r256：功能组（非空 = App 侧可自控 ⇒ 独立开关）；空 = 系统侧，App 不能单独开关 */
        val feature: String,
    ) {
        /** 界面显示名：已映射 ⇒ 中文；未映射 ⇒ 如实显示英文原名（✗ 不瞎翻） */
        val display: String get() = if (mapped) cn else simple
        /** App 侧能不能单独开关 */
        val controllable: Boolean get() = feature.isNotEmpty()
    }

    /** ★ 页首「总声明」—— 照定稿口径（大白话），一字不改自别处 */
    const val DECLARATION: String =
        "本 App（Nephari）的权限面，一句话说清：\n" +
            "· **不申请 root**、**不装任何模块**、**不申请悬浮窗**；\n" +
            "· 所有宿主动作（改手机的事）**只经唯一判口**（TierRouter）—— 没有第二条路；\n" +
            "· **危险动作默认关**，关卡**立即失效**（随时可收回）；\n" +
            "· 沙盒**读只读**（只读挂载）、**写只走宿主动作**（host.*）—— 沙盒里不存在可写挂载。"

    /** ★ 用途对照表：权限名 ⇒ 一句人话。★ 没在这里的 ⇒ 照实列出来并标「未归类」 */
    private val DESC: Map<String, String> = mapOf(
        "android.permission.ACCESS_NETWORK_STATE" to "查看网络连接状态（判断有没有网）",
        "android.permission.NEARBY_WIFI_DEVICES" to "发现本机附近的无线调试服务（adb 自连 / mDNS）",
        "android.permission.POST_NOTIFICATIONS" to "发通知（前台服务常驻通知、配对填码通知）",
        "android.permission.FOREGROUND_SERVICE" to "跑前台服务（长回复、配对时不被打断）",
        "android.permission.FOREGROUND_SERVICE_DATA_SYNC" to "前台服务类型：数据同步",
        "android.permission.RECORD_AUDIO" to "麦克风（语音输入 ASR）",
        "android.permission.PACKAGE_USAGE_STATS" to "读取各 App 的屏幕使用时间 / 当前前台（特殊权限，要去系统页手点）",
        "android.permission.QUERY_ALL_PACKAGES" to "列出已安装应用（应用信息 local_apps 的列表）",
        "android.permission.READ_CALENDAR" to "读日历（查询日历事件）",
        "android.permission.WRITE_CALENDAR" to "写日历（创建日历事件）",
        "android.permission.ACCESS_COARSE_LOCATION" to "大致位置（天气「取一次粗定位」时才用，✗ 不做后台定位）",
        "com.android.alarm.permission.SET_ALARM" to "让系统时钟设闹钟 / 计时器（普通权限，声明即授予）",
    )

    /**
     * ★★ r256：权限名 ⇒ **中文名**（作者 2026-09-29 10:21 明确：界面**只显示中文名**，
     *   ✗ 不显示 `android.permission.CAMERA` 这类英文；原始名只留代码/日志供排查）。
     *   ★ **没映射到的** ⇒ 界面如实回退显示英文原名（✗ 不瞎翻），并计入「待补映射」清单。
     */
    private val CN: Map<String, String> = mapOf(
        "android.permission.INTERNET" to "网络访问",
        "android.permission.ACCESS_NETWORK_STATE" to "网络状态",
        "android.permission.ACCESS_WIFI_STATE" to "无线网络状态",
        "android.permission.NEARBY_WIFI_DEVICES" to "附近无线设备",
        "android.permission.POST_NOTIFICATIONS" to "通知",
        "android.permission.FOREGROUND_SERVICE" to "前台服务",
        "android.permission.FOREGROUND_SERVICE_DATA_SYNC" to "前台服务（数据同步）",
        "android.permission.RECORD_AUDIO" to "麦克风",
        "android.permission.ACCESS_COARSE_LOCATION" to "大致位置",
        "android.permission.ACCESS_FINE_LOCATION" to "精确位置",
        "android.permission.PACKAGE_USAGE_STATS" to "使用情况访问",
        "android.permission.QUERY_ALL_PACKAGES" to "应用列表",
        "android.permission.READ_CALENDAR" to "读取日历",
        "android.permission.WRITE_CALENDAR" to "写入日历",
        "com.android.alarm.permission.SET_ALARM" to "闹钟/计时器",
        "android.permission.TRANSMIT_IR" to "红外发射",
        "android.permission.READ_CONTACTS" to "读取联系人",
        "android.permission.READ_MEDIA_IMAGES" to "读取图片",
        "android.permission.READ_MEDIA_AUDIO" to "读取音频",
        "android.permission.READ_EXTERNAL_STORAGE" to "读取外置存储",
        "android.permission.BLUETOOTH_CONNECT" to "蓝牙连接",
        "android.permission.BLUETOOTH_SCAN" to "蓝牙扫描",
        "android.permission.BLUETOOTH" to "蓝牙（旧版）",
        "android.permission.BLUETOOTH_ADMIN" to "蓝牙管理（旧版）",
        "android.permission.ACCESS_NOTIFICATION_POLICY" to "勿扰访问",
        // ★★ r277（作者 19:29 截图）：两条「待补映射」补齐 —— 照实写，✗ 不夸大
        "android.permission.READ_MEDIA_VISUAL_USER_SELECTED" to "照片/视频（仅你选中的那些）",
        "top.nephari.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION" to "动态广播接收器保护（系统库自动注入）",
    )

    /**
     * ★★ r256：权限名 ⇒ **功能组**（非空 = **App 侧可自控** ⇒ 给独立开关）。
     *   ★ **不在表里** = **系统侧**（系统授权 / 特殊权限 / 基础机制）⇒ App **不能单独开关**，
     *     那一行只能「显示状态 ＋ 去系统页授权」（✗ 别放个点了没用的开关）。
     *   ★ 与 r248「四档 / 许可表」分清：四档 = 特权通道档次；这里 = 具体权限。
     */
    private val FEATURE: Map<String, String> = mapOf(
        "android.permission.READ_CONTACTS" to PermGate.CONTACTS,
        "android.permission.RECORD_AUDIO" to PermGate.RECORDING,
        "android.permission.READ_CALENDAR" to PermGate.CALENDAR,
        "android.permission.WRITE_CALENDAR" to PermGate.CALENDAR,
        "android.permission.READ_MEDIA_IMAGES" to PermGate.MEDIA,
        "android.permission.READ_MEDIA_AUDIO" to PermGate.MEDIA,
        "android.permission.READ_EXTERNAL_STORAGE" to PermGate.MEDIA,
        "android.permission.BLUETOOTH_CONNECT" to PermGate.BLUETOOTH,
        "android.permission.BLUETOOTH_SCAN" to PermGate.BLUETOOTH,
        "android.permission.ACCESS_COARSE_LOCATION" to PermGate.LOCATION,
        "android.permission.ACCESS_FINE_LOCATION" to PermGate.LOCATION,
        "android.permission.QUERY_ALL_PACKAGES" to PermGate.APPS,
        "com.android.alarm.permission.SET_ALARM" to PermGate.CLOCK,
        "android.permission.TRANSMIT_IR" to PermGate.IR,
        "android.permission.POST_NOTIFICATIONS" to PermGate.NOTIFICATION,
        "android.permission.NEARBY_WIFI_DEVICES" to PermGate.NEARWIFI,
    )

    /** 特殊权限（AppOps 类）：状态不看 checkSelfPermission，要去问 AppOps */
    private val SPECIAL_APPOP: Set<String> = setOf(
        "android.permission.PACKAGE_USAGE_STATS",
    )

    /**
     * ★ 保护级别**兜底表**（普通权限）—— 实测（device-b / LineageOS 15）：
     *   `getPermissionInfo` 只对**危险权限**返回信息，普通/签名级一律抛 NameNotFound ⇒ `protection` 读不到。
     *   这几个是**普通权限**（声明即授予）—— 用途说明表同样是静态对照，不违背「权限清单本身必须自动枚举」。
     */
    private val NORMAL_PERMS: Set<String> = setOf(
        "android.permission.INTERNET",
        "android.permission.ACCESS_NETWORK_STATE",
        "android.permission.FOREGROUND_SERVICE",
        "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
        "android.permission.QUERY_ALL_PACKAGES",
        "com.android.alarm.permission.SET_ALARM",
    )

    /** ★ 从 manifest 声明**自动枚举**（排序后返回） */
    fun enumerate(ctx: Context): List<Item> {
        val pm = ctx.packageManager
        @Suppress("DEPRECATION")
        val pi = runCatching { pm.getPackageInfo(ctx.packageName, PackageManager.GET_PERMISSIONS) }.getOrNull()
            ?: return emptyList()
        val names = (pi.requestedPermissions ?: emptyArray()).distinct().sorted()
        return names.map { one(ctx, it) }
    }

    private fun one(ctx: Context, name: String): Item {
        val pm = ctx.packageManager
        val info = runCatching { pm.getPermissionInfo(name, 0) }.getOrNull()
        val prot = info?.protection ?: 0

        val granted = when (name) {
            "android.permission.PACKAGE_USAGE_STATS" -> LocalTools.hasUsageAccess(ctx)
            else -> ctx.checkSelfPermission(name) == PackageManager.PERMISSION_GRANTED
        }

        val isSigOnly = (prot and PermissionInfo.PROTECTION_SIGNATURE) != 0 &&
            (prot and PermissionInfo.PROTECTION_DANGEROUS) == 0 &&
            (prot and PermissionInfo.PROTECTION_FLAG_APPOP) == 0

        // ★ 保护级别人话（先看特殊/实测，再看兜底表）
        val protection = when {
            name in SPECIAL_APPOP -> "特殊权限（要去系统页手点）"
            prot != 0 -> protectionLabel(prot)
            name in NORMAL_PERMS -> "普通权限（声明即授予）"
            else -> "（平台未返回保护级别）"
        }

        val state = when {
            granted -> State.GRANTED
            // ★ 特殊权限（AppOps）：可去系统页开 ⇒ 没开就是「未授权」（不是「不适用」）
            name in SPECIAL_APPOP -> State.DENIED
            info == null -> State.NA                              // 平台根本不认识这个权限
            isSigOnly -> State.NA                                 // 签名级：普通 App 拿不到 ⇒ 不适用
            else -> State.DENIED
        }

        val desc = DESC[name] ?: "未归入功能组（不属于本 App 可控的功能项，仅如实展示状态）"

        // 能不能在系统页撤：危险权限（运行时）/ 特殊权限（AppOps）可撤；普通/签名级没有单独开关
        val revocable = (prot and PermissionInfo.PROTECTION_DANGEROUS) != 0 ||
            name in SPECIAL_APPOP

        val (why, action) = when (state) {
            State.GRANTED ->
                ("**已授权 ✓**（$protection）" +
                    if (revocable) "" else "　·　普通权限系统页**没有单独开关**，只能靠卸载收回（如实）") to
                    (if (revocable) "去撤销" else "")
            State.DENIED -> "**未授权 ⚠️**（$protection）—— 需要时去系统页给/撤" to "去授权"
            State.NA -> "**不适用** —— " + (if (info == null) "本机 / 本版本平台不识别这个权限"
                else "签名级权限，普通 App 拿不到") to ""
        }
        val target = if (name in SPECIAL_APPOP) "usage" else "details"

        val cn = CN[name] ?: ""
        val feature = FEATURE[name] ?: ""
        return Item(
            name = name,
            cn = cn,
            mapped = cn.isNotEmpty(),
            simple = simpleName(name),
            desc = desc,
            state = state,
            protection = protection,
            why = why,
            action = action,
            target = target,
            feature = feature,
        )
    }

    /** ★ r256：「待补映射」清单（声明了但没中文名的权限）—— 台账 / 自检用（如实） */
    fun unmapped(ctx: Context): List<String> =
        enumerate(ctx).filter { !it.mapped }.map { it.name }

    /** ★ r256：某个权限的 App 侧开关是否开着（默认开） */
    fun gateOn(name: String): Boolean {
        val f = FEATURE[name] ?: return true
        return PermGate.on(f)
    }

    /** ★ r256：切换某个权限的 App 侧开关（同组同步） */
    fun setGate(name: String, on: Boolean) {
        val f = FEATURE[name] ?: return
        PermGate.set(f, on)
    }

    /** 跳系统那页（去授权 / 去撤销都走它） */
    fun jumpIntent(ctx: Context, it: Item): Intent {
        val base = if (it.target == "usage")
            Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS)
        else
            Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.parse("package:" + ctx.packageName))
        return base.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    }

    private fun simpleName(name: String): String {
        val s = name.removePrefix("android.permission.").removePrefix("com.android.alarm.permission.")
        return s.removePrefix("permission.")
    }

    private fun protectionLabel(p: Int): String {
        if (p == 0) return "未定义"
        val sig = (p and PermissionInfo.PROTECTION_SIGNATURE) != 0
        val dang = (p and PermissionInfo.PROTECTION_DANGEROUS) != 0
        val appop = (p and PermissionInfo.PROTECTION_FLAG_APPOP) != 0
        return when {
            appop -> "特殊权限（要去系统页手点）"
            dang -> "危险权限（运行时，会弹框 / 手点）"
            sig -> "签名级（普通 App 拿不到）"
            else -> "普通权限（声明即授予）"
        }
    }

    /** ★ 一行行 dump（给自检钩子留证：与 manifest 声明逐条对照） */
    fun lines(ctx: Context): String = buildString {
        val items = enumerate(ctx)
        append("共 ").append(items.size).append(" 条（= manifest 实际声明）\n")
        items.forEach { i ->
            append("· ").append(i.name).append(" ｜ ")
                .append(when (i.state) { State.GRANTED -> "已授权"; State.DENIED -> "未授权"; State.NA -> "不适用" })
                .append(" ｜ ").append(i.protection)
                .append(" ｜ ").append(i.desc).append('\n')
        }
    }

    /** ★ 结构化 dump（钩子写 JSON 用） */
    fun toJson(ctx: Context): org.json.JSONArray {
        val arr = org.json.JSONArray()
        enumerate(ctx).forEach { i ->
            arr.put(org.json.JSONObject().apply {
                put("name", i.name)
                put("cn", i.cn)
                put("mapped", i.mapped)
                put("display", i.display)
                put("state", when (i.state) { State.GRANTED -> "已授权"; State.DENIED -> "未授权"; State.NA -> "不适用" })
                put("protection", i.protection)
                put("desc", i.desc)
                put("action", i.action)
                put("target", i.target)
                put("feature", i.feature)
                put("gateOn", i.feature.isEmpty() || PermGate.on(i.feature))
            })
        }
        return arr
    }
}
