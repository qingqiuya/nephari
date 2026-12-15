package top.nephari.tools

import top.nephari.Prefs

/**
 * ★★ r256 · 「权限声明页 · 单个权限独立开关」的**唯一判口**（功能组级）
 *
 * 口径（作者 2026-09-29 10:15「能不能给单个权限做单独开关啊」）：
 *   · 权限声明页每个**App 侧可自控**的权限一行一个开关；
 *   · 开关 ↓ = **App 自己用不用**（✗ 不是系统授权 —— 那要去系统页手点）；
 *   · 关掉 ⇒ App **真的不调用**该功能（工具不注册给模型 ＋ 被调用时如实拒 ＋ 界面上如实提示），
 *     ✗ **不静默放行、✗ 不假装成功**；
 *   · 状态**落盘**（`Prefs.permFeatureOn`，退出再进记住）。
 *
 * ★ 与 r248「四档 / 许可表」的语义**分清**：
 *   · 四档 = **特权通道档次**（裸装 / adb / root / 管理员）—— 管「宿主面动作」；
 *   · 本页 = **具体权限**（相机 / 联系人 / 通知…）—— 管「App 自己这些能力用不用」。
 *   两者互不替代、互不改写。
 *
 * ★ 功能组（同组权限共用一个开关，切一处同组各行同步）：
 *   contacts（联系人）· media（媒体）· bluetooth（蓝牙）· calendar（日历）·
 *   apps（应用列表）· clock（时钟·闹钟）· ir（红外）· location（位置）·
 *   recording（麦克风）· notification（通知）· nearwifi（附近无线设备）
 */
object PermGate {

    const val CONTACTS = "contacts"
    const val MEDIA = "media"
    const val BLUETOOTH = "bluetooth"
    const val CALENDAR = "calendar"
    const val APPS = "apps"
    const val CLOCK = "clock"
    const val IR = "ir"
    const val LOCATION = "location"
    const val RECORDING = "recording"
    const val NOTIFICATION = "notification"
    const val NEARWIFI = "nearwifi"

    /** 全部功能组（落盘 dump / 页面遍历用） */
    val ALL = listOf(
        CONTACTS, MEDIA, BLUETOOTH, CALENDAR, APPS, CLOCK, IR,
        LOCATION, RECORDING, NOTIFICATION, NEARWIFI,
    )

    /** 功能组 → 中文名（人话） */
    fun label(feature: String): String = when (feature) {
        CONTACTS -> "联系人"
        MEDIA -> "媒体（图片/音频/外置存储）"
        BLUETOOTH -> "蓝牙"
        CALENDAR -> "日历"
        APPS -> "应用列表"
        CLOCK -> "时钟（闹钟/计时器）"
        IR -> "红外"
        LOCATION -> "位置"
        RECORDING -> "麦克风（语音输入）"
        NOTIFICATION -> "通知"
        NEARWIFI -> "附近无线设备（无线调试发现）"
        else -> feature
    }

    /** 功能组 → 一句人话（关掉后会发生什么） */
    fun desc(feature: String): String = when (feature) {
        CONTACTS -> "关 ⇒ App 不再读联系人（搜/读联系人的工具直接拒，✗ 不假装读到）"
        MEDIA -> "关 ⇒ App 不再读图片/音频/外置存储（媒体工具直接拒）"
        BLUETOOTH -> "关 ⇒ App 不再列已配对/扫描蓝牙"
        CALENDAR -> "关 ⇒ App 不再查询/创建日历事件"
        APPS -> "关 ⇒ App 不再列已安装应用（应用信息工具直接拒）"
        CLOCK -> "关 ⇒ App 不再让系统时钟设闹钟/计时器（秒表不受影响）"
        IR -> "关 ⇒ App 不再发红外"
        LOCATION -> "关 ⇒ App 不再取位置（天气改用「手动城市」，✗ 不取粗定位）"
        RECORDING -> "关 ⇒ App 不再开麦克风（语音输入按钮直接提示已关）"
        NOTIFICATION -> "关 ⇒ App 不再发自己的通知（配对结果/提示类；前台服务常驻通知是系统硬要求，不受影响）"
        NEARWIFI -> "关 ⇒ App 不再用无线调试发现（退回端口扫描那条备路）"
        else -> ""
    }

    /** 开关是否开着（默认开）。关 ⇒ App 不调用该功能。 */
    fun on(feature: String): Boolean = Prefs.permFeatureOn(feature)

    fun set(feature: String, on: Boolean) = Prefs.setPermFeature(feature, on)

    /** 本地工具 → 固定的功能组闸（null = 该工具不归 App 侧开关管） */
    fun featureOf(t: LocalTool): String? = when (t) {
        LocalTool.CONTACTS -> CONTACTS
        LocalTool.MEDIA -> MEDIA
        LocalTool.BLUETOOTH -> BLUETOOTH
        LocalTool.CALENDAR -> CALENDAR
        LocalTool.APPS -> APPS
        LocalTool.CLOCK -> CLOCK
        LocalTool.IR -> IR
        else -> null
    }

    /** ★ 运行时判定：某本地工具此刻是否被 App 侧开关挡住（含天气的位置来源条件） */
    fun blockedTool(t: LocalTool): String? {
        featureOf(t)?.let { f ->
            if (!on(f)) return refuse(t.tool, f)
        }
        // 天气：只在「位置来源 = 取一次粗定位」时才需要位置权限
        if (t == LocalTool.WEATHER && Prefs.weatherSource == "coarse" && !on(LOCATION)) {
            return refuse(t.tool, LOCATION) + "（也可改回「手动城市」—— 那样零权限）"
        }
        return null
    }

    /** 静态闸（注册进模型清单时用；天气那种条件下才挡的不在这里剔） */
    fun staticOff(t: LocalTool): Boolean {
        val f = featureOf(t) ?: return false
        return !on(f)
    }

    private fun refuse(tool: String, feature: String): String =
        "工具不可用：$tool —— 【设置 → 权限声明】里把「${label(feature)}」的开关**关了**" +
            "（App 侧开关 ⇒ App 不再调用这一项）。★ 如实拒，不静默放行 ✗"

    /** 语音输入（ASR）能不能用（recording 开关） */
    fun recordingOn(): Boolean = on(RECORDING)

    /** 一行 dump（设置页 / 自检钩子共用；如实） */
    fun lines(): String = ALL.joinToString("\n") { f ->
        "· " + label(f) + "（" + f + "）=" + (if (on(f)) "开" else "关")
    }
}
