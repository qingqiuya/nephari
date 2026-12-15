package top.nephari.tools

import android.app.NotificationManager
import android.content.Context
import android.content.Intent
import android.provider.Settings
import androidx.core.app.NotificationManagerCompat
import org.json.JSONObject
import top.nephari.notif.NephariNotificationListener
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ★★ 乙-14（r205）· C 组 —— `local_notifications`（读通知）＋ `local_dnd`（勿扰）的实现
 *
 * 口径（沿用「本地工具」域定案）：
 *   · ✗ **不给单独开关** ⇒ 归 `local` 域的**域总闸**；能力清单逐条 ✅/⚠️/✗
 *   · ★ **闸 = 系统权限本身**（特殊权限要去系统页手点授；✗ 不自造第二套开关、✗ 不静默假装）
 *   · ★★ **隐私**：读到的**通知正文 / 勿扰状态** ⇒ **不写日志、不落盘**（除非用户显式要求导出）。
 *     工具**返回**里带有通知标题/文本（这是功能本身，交给模型这一次用），但**不落盘、不打 Log**。
 *
 * 两个特殊权限：
 *   · `local_notifications` ⇒ 「通知使用权」（`Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS`）
 *   · `local_dnd`           ⇒ 「勿扰访问」（`Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS`）
 *   没授权 ⇒ **如实报 ＋ 给跳转**；✗ 不返回空还装成功。
 */
object LocalNotifTools {

    // ---------------- 权限状态 ----------------

    /** 有没有「通知使用权」（特殊权限；靠已启用的监听器包名判断） */
    fun hasNotifAccess(ctx: Context): Boolean = runCatching {
        NotificationManagerCompat.getEnabledListenerPackages(ctx).contains(ctx.packageName)
    }.getOrDefault(false)

    /** 有没有「勿扰访问」（`NotificationManager.isNotificationPolicyAccessGranted`） */
    fun hasDndAccess(ctx: Context): Boolean = runCatching {
        ctx.getSystemService(NotificationManager::class.java)?.isNotificationPolicyAccessGranted == true
    }.getOrDefault(false)

    // ---------------- 跳转（能力清单「去授权」用） ----------------

    fun notifAccessIntent(): Intent =
        Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    fun dndAccessIntent(): Intent =
        Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)

    /** 跳转到系统页；返回是否成功拉起（拉不起也**如实**） */
    fun open(ctx: Context, i: Intent): Boolean = runCatching { ctx.startActivity(i); true }.getOrDefault(false)

    /**
     * ★★ 乙-14：**钩子专用**的隐私安全摘要 —— 只报**条数 / 应用 / 长度**，
     *   **绝不**含标题与文本（保证 last-notif.json / 日志里没有通知正文）。
     */
    fun hookSummary(ctx: Context, filterPkg: String?, limit: Int): JSONObject {
        val items = NephariNotificationListener.readItems(filterPkg, limit)
        val o = JSONObject()
        o.put("count", items.size)
        o.put("apps", org.json.JSONArray(items.map { it.pkg }.distinct()))
        o.put("appLabels", org.json.JSONArray(items.map { NephariNotificationListener.appLabel(ctx, it.pkg) }.distinct()))
        val arr = org.json.JSONArray()
        items.forEach { it ->
            arr.put(
                JSONObject()
                    .put("time", fmtTime(it.postTime))
                    .put("app", NephariNotificationListener.appLabel(ctx, it.pkg))
                    .put("pkg", it.pkg)
                    .put("hasTitle", it.title.isNotBlank())
                    .put("titleLen", it.title.length)
                    .put("hasText", it.text.isNotBlank())
                    .put("textLen", it.text.length),
            )
        }
        o.put("items", arr)
        return o
    }

    /** 特殊权限的**如实闸文案**（没授权时给模型/用户看） */
    fun notifGate(): String =
        "读不到：**没有「通知使用权」**（特殊权限 —— **弹框要不到，只能用户手点**）。\n" +
            "★ 给跳转：设置 → 通知与状态栏 → 通知使用权（或 设置 → 应用 → 特殊应用权限 → 通知使用权）→ Nephari → 允许；\n" +
            "   代码侧直接跳该页：Intent(android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)\n" +
            "   ★ 没授权 **如实报**，✗ 不返回空还装成功。"

    fun dndGate(): String =
        "读不到 / 改不了：**没有「勿扰访问」**（特殊权限 —— **弹框要不到，只能用户手点**）。\n" +
            "★ 给跳转：设置 → 通知与状态栏 → 勿扰访问（或 设置 → 应用 → 特殊应用权限 → 勿扰访问）→ Nephari → 允许；\n" +
            "   代码侧直接跳该页：Intent(android.settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)\n" +
            "   ★ 没授权 **如实报**，✗ 不假装能读能改。"

    // ---------------- 派发（只被 LocalTools.run 调；闸在 ToolRegistry） ----------------

    fun run(t: LocalTool, ctx: Context?, argsJson: String?): String {
        if (ctx == null) return "本地工具没接上 App 上下文 —— 如实失败（App 未初始化）"
        return when (t) {
            LocalTool.NOTIFICATIONS -> notifications(ctx, argsJson)
            LocalTool.DND -> dnd(ctx, argsJson)
            else -> "（$t 不由 LocalNotifTools 处理）"
        }
    }

    // ================= ① 读通知（NotificationListenerService）=================

    private fun notifications(ctx: Context, argsJson: String?): String {
        if (!hasNotifAccess(ctx)) return notifGate()
        val kind = arg(argsJson, "kind").ifBlank { arg(argsJson, "which") }.lowercase().ifBlank { "list" }
        return when (kind) {
            "list", "recent", "最近", "列表", "读" -> notifList(ctx, argsJson)
            else -> "不认识的 kind：$kind（可用：list / recent）"
        }
    }

    private fun notifList(ctx: Context, argsJson: String?): String {
        if (!NephariNotificationListener.isConnected())
            return "已授权「通知使用权」，但**监听服务还没连上**（刚授权时系统要一点时间才绑）—— " +
                "请等几秒再调；若一直连不上，把「通知使用权」开关**关一下再开**即可。★ 如实报（✗ 不假装读到）。"
        val filter = arg(argsJson, "app").ifBlank { arg(argsJson, "pkg") }.ifBlank { arg(argsJson, "package") }
        val limit = (optInt(argsJson, "limit") ?: 30).coerceIn(1, 100)
        val items = NephariNotificationListener.readItems(filter.ifBlank { null }, limit)
        if (items.isEmpty())
            return if (filter.isBlank())
                "最近通知：**0 条**（当下内存缓存与通知栏里都没有「用户可见」的通知）—— 如实报"
            else
                "没有来自「$filter」的最近通知 —— 如实报（可能它真没发过，或内容被划掉了）"
        val sb = StringBuilder()
        sb.append("最近通知：").append(items.size).append(" 条")
        if (filter.isNotBlank()) sb.append("（应用过滤：").append(filter).append("）")
        sb.append('\n')
        items.forEach { it ->
            sb.append("· ").append(fmtTime(it.postTime)).append("　")
                .append(NephariNotificationListener.appLabel(ctx, it.pkg))
                .append("（").append(it.pkg).append("）\n")
            if (it.title.isNotBlank()) sb.append("    标题：").append(it.title).append('\n')
            if (it.text.isNotBlank()) sb.append("    文本：").append(it.text.take(400)).append('\n')
        }
        sb.append("★ 只读**用户可见**的通知（跳过分组汇总 / 锁屏不显示的内容）；只列**最近**（默认 30，上限 100）。\n")
        sb.append("★★ 隐私：通知内容**只在本进程内存**里用于本次读取，**不写日志、不落盘**。")
        return sb.toString().trimEnd()
    }

    // ================= ② 勿扰（NotificationManager）=================

    private fun dnd(ctx: Context, argsJson: String?): String {
        if (!hasDndAccess(ctx)) return dndGate()
        val nm = ctx.getSystemService(NotificationManager::class.java)
            ?: return "这台机器没有 NotificationManager —— 如实失败"
        val kind = arg(argsJson, "kind").lowercase().ifBlank { "get" }
        return when (kind) {
            "set", "切", "改", "设" -> dndSet(nm, argsJson)
            else -> dndGet(nm)
        }
    }

    private fun dndGet(nm: NotificationManager): String {
        val mode = readMode(nm)
        val sb = StringBuilder()
        sb.append("当前勿扰模式：**").append(modeName(mode)).append("**")
        sb.append('\n')
        sb.append("· 勿扰是否开着：").append(if (mode == NotificationManager.INTERRUPTION_FILTER_ALL) "否（全部通知可响）" else "是")
        sb.append('\n')
        sb.append("· 系统读数：interruptionFilter=").append(mode)
        return sb.toString()
    }

    private fun dndSet(nm: NotificationManager, argsJson: String?): String {
        val m = arg(argsJson, "mode").ifBlank { arg(argsJson, "arg") }.lowercase()
        val filter = when (m) {
            "all", "全部", "关", "off", "0" -> NotificationManager.INTERRUPTION_FILTER_ALL
            "priority", "仅优先", "优先", "1" -> NotificationManager.INTERRUPTION_FILTER_PRIORITY
            "alarms", "仅闹钟", "闹钟", "2" -> NotificationManager.INTERRUPTION_FILTER_ALARMS
            "none", "静音", "全部勿扰", "3" -> NotificationManager.INTERRUPTION_FILTER_NONE
            else -> return "不认识的 mode：$m（可用：all / priority / alarms / none）"
        }
        val before = readMode(nm)
        val ok = runCatching { nm.setInterruptionFilter(filter); true }.getOrDefault(false)
        if (!ok) return "切勿扰失败（系统拒绝）—— 如实报"
        // ★ 读回确认（系统可能有延迟；最多等 ~1s）
        var after = readMode(nm)
        var i = 0
        while (after != filter && i < 10) {
            runCatching { Thread.sleep(100) }
            after = readMode(nm)
            i++
        }
        val confirmed = after == filter
        return "勿扰已请求切换：${modeName(before)} → ${modeName(filter)}\n" +
            "★ 读回确认：" + if (confirmed) "**已变**（interruptionFilter=$after）✓"
            else "**还没变**（读回 interruptionFilter=$after）—— 如实报（可能系统在延迟，或该 ROM 忽略）" + "\n" +
            "★ 提示：原模式是「${modeName(before)}」—— 要复原就把 mode 设回「${modeArg(before)}」。" +
            "（本工具**不会**自己复原；验收脚本改完会复原。）"
    }

    private fun readMode(nm: NotificationManager): Int = runCatching { nm.currentInterruptionFilter }.getOrDefault(0)

    private fun modeName(f: Int): String = when (f) {
        NotificationManager.INTERRUPTION_FILTER_ALL -> "全部（勿扰关）"
        NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "仅优先"
        NotificationManager.INTERRUPTION_FILTER_ALARMS -> "仅闹钟"
        NotificationManager.INTERRUPTION_FILTER_NONE -> "静音（完全勿扰）"
        else -> "未知（$f）"
    }

    private fun modeArg(f: Int): String = when (f) {
        NotificationManager.INTERRUPTION_FILTER_ALL -> "all"
        NotificationManager.INTERRUPTION_FILTER_PRIORITY -> "priority"
        NotificationManager.INTERRUPTION_FILTER_ALARMS -> "alarms"
        NotificationManager.INTERRUPTION_FILTER_NONE -> "none"
        else -> "all"
    }

    // ---------------- 小工具 ----------------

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

    private fun fmtTime(ms: Long): String =
        SimpleDateFormat("MM-dd HH:mm:ss", Locale.CHINA).format(Date(ms))
}
