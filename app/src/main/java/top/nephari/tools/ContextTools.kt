package top.nephari.tools

import android.app.KeyguardManager
import android.content.Context
import top.nephari.engine.ChatApiFactory
import top.nephari.engine.VisionRouter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.Build
import android.os.PowerManager
import org.json.JSONArray
import org.json.JSONObject

/**
 * ★★ 2026-10-17（作者：「模型驱动」+ 1/2/3 都做）：
 *   · [env]  —— **环境快照**：充电/电量/屏幕/网络/前台 App/最近通知（模型想知道时自己查）
 *   · [look] —— **看图闭环**：截屏 → 交给视觉模型 → 把看到的当成工具结果回到同一轮
 *
 * 口径：
 *   · 都是**只读**、**不自动上报**（模型不问就不读）
 *   · 每一项能力缺权限/缺服务 ⇒ **如实写"拿不到 + 为什么"**，不静默省略、不假装有
 *   · 看图那条：截屏走 `host.screencap`（su→adb 那条既有链）；拿不到就回落 `ui.dump` 的文本
 */
object ContextTools {

    // ---------------------------------------------------------------- 环境快照

    fun env(ctx: Context): String {
        val o = JSONObject()
        o.put("now", android.text.format.DateFormat.format("yyyy-MM-dd HH:mm:ss", System.currentTimeMillis()))
        o.put("timezone", java.util.TimeZone.getDefault().id)

        // 电量 / 充电
        runCatching {
            val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
            val level = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            val charging = bm.isCharging
            o.put("battery", JSONObject().put("percent", level).put("charging", charging))
        }.onFailure { o.put("battery", "拿不到：${it.javaClass.simpleName}") }

        // 屏幕 / 锁屏
        runCatching {
            val pm = ctx.getSystemService(Context.POWER_SERVICE) as PowerManager
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE) as KeyguardManager
            o.put("screen", JSONObject().apply {
                put("on", pm.isInteractive)
                put("locked", km.isKeyguardLocked)
            })
        }.onFailure { o.put("screen", "拿不到：${it.javaClass.simpleName}") }

        // 网络
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
            val n = cm.activeNetwork
            val caps = n?.let { cm.getNetworkCapabilities(it) }
            val kind = when {
                caps == null -> "无"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "其它"
            }
            // 有网但可能被墙/不通 —— 给个"已验证连通"的标记（系统给的）
            val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            o.put("network", JSONObject().put("kind", kind).put("validated", validated))
        }.onFailure { o.put("network", "拿不到：${it.javaClass.simpleName}") }

        // 前台 App（要「使用情况访问」权限；没有就如实说）
        runCatching {
            val usm = ctx.getSystemService(Context.USAGE_STATS_SERVICE) as android.app.usage.UsageStatsManager
            val end = System.currentTimeMillis()
            var pkg = ""
            // ★ 2026-10-17（真机踩到）：只看最近 60 秒会"拿不到"——人可能好几分钟没切 App。
            //   改成由近到远找：1 分钟 → 15 分钟 → 2 小时。
            for (win in longArrayOf(60_000, 15 * 60_000, 2 * 3600_000)) {
                val evs = usm.queryEvents(end - win, end)
                val e = android.app.usage.UsageEvents.Event()
                while (evs.hasNextEvent()) {
                    evs.getNextEvent(e)
                    if (e.eventType == android.app.usage.UsageEvents.Event.MOVE_TO_FOREGROUND ||
                        e.eventType == android.app.usage.UsageEvents.Event.ACTIVITY_RESUMED
                    ) pkg = e.packageName
                }
                if (pkg.isNotBlank()) break
            }
            o.put(
                "foreground",
                if (pkg.isBlank()) "拿不到（没给「使用情况访问」权限，或最近一分钟没有切换）"
                else pkg,
            )
        }.onFailure { o.put("foreground", "拿不到：${it.javaClass.simpleName}（要「使用情况访问」权限）") }

        // 最近通知（要「通知使用权」）
        runCatching {
            val arr = JSONArray()
            top.nephari.notif.NephariNotificationListener.readItems(null, 6).forEach { n ->
                arr.put(JSONObject().put("app", n.pkg).put("title", n.title).put("text", n.text.take(120)))
            }
            o.put("notifications", if (arr.length() == 0) "拿不到（没给「通知使用权」）或最近没有通知" else arr)
        }.onFailure { o.put("notifications", "拿不到：${it.javaClass.simpleName}") }

        // ★★ 2026-10-18：**最近发生的变化**（插电/拔电/亮灭屏/解锁/网络切换）—— 由 EnvEvents 记账
        runCatching {
            EnvEvents.install(ctx)
            o.put("recent_events", EnvEvents.describe(10))
        }.onFailure { o.put("recent_events", "拿不到：${it.javaClass.simpleName}") }

        return o.toString(2)
    }

    // ---------------------------------------------------------------- 看图

    data class Look(val ok: Boolean, val text: String)

    /**
     * ★ 2026-12-06（第三项）：**一次定位的结果**。
     * 坐标是模型给的**相对比例**（0–1000，左上角为原点），还没换算成像素；
     * `found=false` 时 x/y 无意义（-1），只有 [screen]/[note] 可信。
     */
    data class Locate(
        val found: Boolean,
        val label: String,
        val x: Int,
        val y: Int,
        val screen: String,
        val note: String,
    )

    /**
     * 截一张屏 → 交给**看图模型**看 → 返回它的描述（当工具结果用）。
     *
     * ★ 2026-12-06：加了 [target] 这一档**定位模式** —— 给我一个「要点的东西」，
     *   模型只回一个 JSON（found/label/x/y/screen/note），我按**截图自身像素尺寸**换算成
     *   屏幕坐标，直接给出能填进 `ui_click` 的 `xy=…`。
     *   `target` 为空 ⇒ 和以前**一字不差**（纯描述）。
     *
     * @param question 想问什么（空则用默认"描述屏幕上有什么、有没有报错"）
     * @param target   要定位的东西（例如「登录按钮」）；空了就是描述模式
     */
    fun look(ctx: Context, question: String, convId: Long, target: String = ""): Look {
        val want = target.trim()
        // 定位模式下调用方常把 target 又当 question 传一遍 —— 重复的那份不再当补充说明
        val extra = question.trim().let { if (it == want) "" else it }
        val q = if (want.isEmpty()) {
            question.ifBlank { "这是手机当前屏幕。简述上面有什么；如果有报错/警告，把关键文字原样抄下来。" }
        } else {
            locatePrompt(want, extra)
        }
        // ① 截屏（走既有 host.screencap 链：su→adb；拿不到就回落 ui.dump）
        val out = java.io.File(ctx.cacheDir, "look.png")
        runCatching { if (out.exists()) out.delete() }
        val capMsg = runCatching {
            HostShell.runAction("host.screencap", out.absolutePath)
        }.getOrElse { "截屏失败：${it.javaClass.simpleName} ${it.message}" }
        if (!out.exists() || out.length() < 1000) {
            // 回落：把界面树当文本给模型（没有图也能看懂结构）
            val dump = runCatching { HostShell.runAction("ui.dump", "{}") }.getOrElse { "ui.dump 也失败：${it.message}" }
            return Look(
                false,
                "截屏拿不到（$capMsg）⇒ 退回读界面树（这不是图，是节点文本，可能更好读）：\n" + dump.take(4000),
            )
        }
        // ② 选线：主模型能吃图就用它，否则用看图槽位（与聊天那条完全同一条路由）
        val route = VisionRouter.resolve(convId)
        val ep = route.ep ?: return Look(false, "没有能吃图的模型：${route.why}")
        // ③ 真看图
        return runCatching {
            val b64 = android.util.Base64.encodeToString(out.readBytes(), android.util.Base64.NO_WRAP)
            val client = ChatApiFactory.of(ep)
            val r = client.chatVisionOnce(q, b64, "image/png")
            val text = r.content.trim()
            if (want.isEmpty()) {
                // 描述模式：与改动前完全一致（一个字都不动）
                if (text.isBlank()) return Look(false, "看图模型（${ep.model}）这次没返回内容")
                Look(true, "（看图模型 ${ep.model} · 走「${route.who}」）\n$text")
            } else {
                locateResult(ep.model, route.who, want, text, out)
            }
        }.getOrElse { Look(false, "看图失败：${it.javaClass.simpleName} ${it.message}") }
    }

    // ---------------------------------------------------------------- 定位模式的提示词

    /**
     * ★ 定位模式的提示词：只许回一个 JSON，坐标是 0–1000 的**比例**（不是像素）。
     * 这些约束写死在提示词里，因为模型不这么问就一定会按像素乱报。
     */
    private fun locatePrompt(target: String, question: String): String = buildString {
        appendLine("这是一张手机截图。你的任务：在上面**找到**下面这个可以点的东西，把它的位置告诉我。")
        appendLine()
        appendLine("《要定位的东西》$target")
        if (question.isNotBlank()) {
            appendLine()
            appendLine("《补充说明》$question")
        }
        appendLine()
        appendLine("只回一个 JSON 对象，别的话一个字都不要写（不要解释、不要代码围栏、不要前后缀）：")
        appendLine("{\"found\":true,\"label\":\"它上面写的字\",\"x\":0,\"y\":0,\"screen\":\"一句话说明当前是什么界面\",\"note\":\"可空：为什么选这个位置\"}")
        appendLine()
        appendLine("必须守的几条：")
        appendLine("· x / y 是**相对整张截图的比例**，不是像素：左上角是 (0,0)，右下角是 (1000,1000)，正中心是 (500,500)")
        appendLine("· 优先选**可交互**的东西：按钮、输入框、开关、标签页、列表项；不要报纯文字、标题、装饰图标")
        appendLine("· 坐标取那个元素的**正中心**（点中心最不容易点偏）")
        appendLine("· 找不到就 found=false，并在 screen 里说清你看到的是什么界面、有哪些能点的东西")
        appendLine("· label 写它上面**实际显示的字**，别自己编一个名字")
    }

    /**
     * ★ 把模型那次回复变成给人／给模型看的结论：
     *   · 抠出 JSON 且 found=true ⇒ 换算成像素，直接给出 `ui_click` 的 arg
     *   · found=false ⇒ 如实说没找到（**不编坐标**），附上它看到的界面
     *   · 压根没给合法 JSON ⇒ 退回**描述模式的结果**，前面加一句说明
     */
    private fun locateResult(
        model: String,
        who: String,
        target: String,
        raw: String,
        png: java.io.File,
    ): Look {
        val loc = parseLocate(pickJsonObject(raw))
        if (loc == null) {
            // 模型没给结构化结果 ⇒ 原始描述原样保留，但先说清「这不是定位结果」
            val head = "（要求定位「$target」，但模型没给结构化结果，下面是它的原始描述）"
            val body = if (raw.isBlank()) "（它这次什么都没返回）" else "（看图模型 $model · 走「$who」）\n$raw"
            return Look(true, "$head\n$body")
        }
        val head = "（看图模型 $model · 定位「$target」）"
        val screen = loc.screen.ifBlank { "（模型没描述屏幕）" }
        val why = if (loc.note.isBlank()) "" else "\n· 它的理由：${loc.note}"
        if (!loc.found) {
            return Look(
                true,
                "$head\n屏幕：$screen\n❌ 这张屏上没找到「$target」—— 别硬点，先换个说法，或先滚动／切到对应页面再说$why",
            )
        }
        // ★ 换算基准是**截图 PNG 自己的像素尺寸**（不是 displayMetrics）——不同机型缩放都不会错位
        val size = imageSizeOf(png)
        if (size == null) {
            return Look(
                false,
                "$head\n屏幕：$screen\n模型认为在相对位置 (${loc.x}, ${loc.y})/1000，但截图尺寸没读出来，坐标没法换成像素 —— 先别点$why",
            )
        }
        val (wPx, hPx) = size
        val px = toPixels(loc.x, wPx)
        val py = toPixels(loc.y, hPx)
        val name = loc.label.ifBlank { target }
        return Look(
            true,
            "$head\n屏幕：$screen\n✅ 找到「$name」，坐标 ($px, $py)\n" +
                "⇒ 直接点它：ui_click 的 arg 传 \"xy=$px,$py\"$why",
        )
    }

    /** 只读 PNG 头拿像素尺寸（`inJustDecodeBounds`），不解整张图、不占内存 */
    private fun imageSizeOf(f: java.io.File): Pair<Int, Int>? {
        val o = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        runCatching { android.graphics.BitmapFactory.decodeFile(f.absolutePath, o) }
        if (o.outWidth <= 0 || o.outHeight <= 0) return null
        return o.outWidth to o.outHeight
    }
}

// ---------------------------------------------------------------- 纯函数（单测直接打这里）

/**
 * ★ 2026-12-06：从看图模型的**脏回复**里抠出一个 JSON 对象。
 *
 * 模型十次有八次会加 ```json 围栏、或前面写一句「好的，我看到了：」—— 所以：
 *  ① 先拿整串直解；② 失败就截第一个 `{` 到最后一个 `}` 再试；③ 还不行回 null。
 * ★ 只取**最外层**：原文里的嵌套对象会被一起带上，不会被截成半个。
 */
internal fun pickJsonObject(raw: String): JSONObject? {
    val s = raw.trim()
    if (s.isEmpty()) return null
    runCatching { JSONObject(s) }.getOrNull()?.let { return it }
    val from = s.indexOf('{')
    val to = s.lastIndexOf('}')
    if (from < 0 || to <= from) return null
    return runCatching { JSONObject(s.substring(from, to + 1)) }.getOrNull()
}

/**
 * ★ 把 0–1000 的相对比例换算成像素下标。
 *  · 0 ⇒ 0；1000 ⇒ totalPx-1（不是 totalPx —— 下标越界会点到屏幕外）
 *  · 500 ⇒ 中点；负数／超 1000 都夹住；totalPx 不合法就当 0
 */
internal fun toPixels(rel: Int, totalPx: Int): Int {
    if (totalPx <= 0) return 0
    val r = rel.coerceIn(0, 1000)
    val px = kotlin.math.round(r / 1000f * totalPx).toInt()
    return px.coerceIn(0, totalPx - 1)
}

/**
 * ★ 解析定位 JSON。
 *  · `found` 允许布尔或字符串（"true"/"false"）
 *  · x / y 允许数字或数字字符串（"540"）；缺失或非数字 ⇒ **当作没找到**（宁可不点，也不点错）
 *  · 传 null（压根没抠出 JSON）⇒ 回 null，交给上层退回描述模式
 */
internal fun parseLocate(obj: JSONObject?): ContextTools.Locate? {
    if (obj == null) return null
    val screen = obj.optString("screen", "").trim()
    val note = obj.optString("note", "").trim()
    val label = obj.optString("label", "").trim()
    val foundFlag = when (val f = obj.opt("found")) {
        is Boolean -> f
        is String -> f.trim().equals("true", ignoreCase = true)
        else -> false
    }
    if (!foundFlag) return ContextTools.Locate(false, label, -1, -1, screen, note)
    val x = relOf(obj.opt("x")) ?: return ContextTools.Locate(false, label, -1, -1, screen, note)
    val y = relOf(obj.opt("y")) ?: return ContextTools.Locate(false, label, -1, -1, screen, note)
    return ContextTools.Locate(true, label, x, y, screen, note)
}

/** 相对坐标取整数：数字直接转，字符串按小数解析，其它一律 null */
private fun relOf(v: Any?): Int? = when (v) {
    is Number -> v.toInt()
    is String -> v.trim().toDoubleOrNull()?.toInt()
    else -> null
}
