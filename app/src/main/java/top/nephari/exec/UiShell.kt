package top.nephari.exec

import org.json.JSONObject

/**
 * ★★ r175（2026-09-27）：`ui.*` 在 **su / adb** 两档的兜底实现
 *
 * 口径（§6.3 链）：`ui` 域 ⇒ **无障碍（最前）→ su → adb → 如实说没权限**。
 * 无障碍不在 / 未开时**往下滚**到这层：老实做法 =
 *   `uiautomator dump` 拿界面 XML → **App 侧解析** → 算坐标 → `input` 注入。
 *
 * ★ 如实门槛（照 caps 表）：su ✓ / adb ✓；管理员 ✗（没眼睛没手，不在 OPS 链上）；app ✗。
 * ★ 唯一判口：本类**不做许可判断** ✗ —— 许可在 [TierRouter.run] 的口统一判。
 * ★ 不认识的 / 做不到的 ⇒ **明说**，绝不假装成功 ✗（例：`input text` 不支持中文）。
 */
object UiShell {

    data class R(val ok: Boolean, val detail: String)

    private const val DUMP_PATH = "/sdcard/nephari_ui.xml"

    /** 执行器给出的「跑一条命令」：返回 (ok, stdout) */
    fun interface Runner { fun run(cmd: String): Pair<Boolean, String> }

    private class XNode(
        val text: String, val desc: String, val id: String,
        val clickable: Boolean, val scrollable: Boolean, val cls: String, val b: IntArray?,
    ) {
        val cx: Int get() = (b!![0] + b[2]) / 2
        val cy: Int get() = (b!![1] + b[3]) / 2
        fun label(): String = buildString {
            append(cls.ifBlank { "?" })
            if (id.isNotBlank()) append(" #").append(id.substringAfterLast('/'))
            if (text.isNotBlank()) append(" text=\"").append(text.take(40)).append("\"")
            if (desc.isNotBlank()) append(" desc=\"").append(desc.take(40)).append("\"")
        }
    }

    fun run(action: String, payload: String, tierLabel: String, runner: Runner): R = when (action) {
        "ui.dump" -> dump(tierLabel, runner)
        "ui.click" -> click(payload, tierLabel, runner)
        "ui.setText" -> setText(payload, tierLabel, runner)
        "ui.gesture" -> gesture(payload, tierLabel, runner)
        "ui.scroll" -> scroll(payload, tierLabel, runner)
        else -> R(false, "不认识的 ui 动作：$action")
    }

    // ---------------- dump ----------------

    private fun dump(tier: String, runner: Runner): R {
        val (ok, out) = runner.run("uiautomator dump $DUMP_PATH >/dev/null 2>&1; cat $DUMP_PATH")
        if (!ok) return R(false, "$tier 档执行 uiautomator dump 失败：${out.take(200)}")
        val xml = out.substring(out.indexOf('<').coerceAtLeast(0))
        if (!xml.contains("<hierarchy")) return R(false, "$tier 档没拿到界面 XML：${out.take(200)}")
        val nodes = parse(xml)
        val visible = nodes.filter { it.text.isNotBlank() || it.desc.isNotBlank() || it.id.isNotBlank() || it.clickable }
        if (visible.isEmpty()) return R(true, "★ 界面节点树（由【$tier】档 · uiautomator dump；共 ${nodes.size} 节点，无文本）")
        val sb = StringBuilder("★ 界面节点树（由【$tier】档 · uiautomator dump + App 侧解析；共 ${nodes.size} 节点）\n")
        visible.take(300).forEach { n ->
            sb.append("  [").append(n.label())
            if (n.clickable) sb.append(" clickable")
            if (n.scrollable) sb.append(" scrollable")
            if (n.b != null) sb.append(" bounds=[").append(n.b[0]).append(",").append(n.b[1])
                .append("][").append(n.b[2]).append(",").append(n.b[3]).append("]")
            sb.append("]\n")
        }
        return R(true, sb.toString())
    }

    // ---------------- click ----------------

    private fun click(payload: String, tier: String, runner: Runner): R {
        val o = runCatching { JSONObject(payload.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val xy = o.optJSONArray("xy")
        if (xy != null) return tap(xy.optInt(0), xy.optInt(1), tier, runner)
        val nodes = dumpNodes(runner) ?: return R(false, "$tier 档拿不到界面（uiautomator dump 失败）")
        val n = findNode(nodes, o) ?: return R(false, "$tier 档没找到匹配节点（${selDesc(o)}）")
        if (n.b == null) return R(false, "$tier 档找到节点但没有 bounds（点不了）：${n.label()}")
        val (ok, out) = runner.run("input tap ${n.cx} ${n.cy}")
        return if (ok) R(true, "已点击（$tier 档 · input tap ${n.cx},${n.cy}）：${n.label()}")
        else R(false, "$tier 档点击失败：${out.take(200)}")
    }

    // ---------------- setText ----------------

    private fun setText(payload: String, tier: String, runner: Runner): R {
        val o = runCatching { JSONObject(payload.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val value = o.optString("value", "")
        val nodes = dumpNodes(runner) ?: return R(false, "$tier 档拿不到界面（uiautomator dump 失败）")
        val n = findNode(nodes, o) ?: return R(false, "$tier 档没找到输入节点（${selDesc(o)}）")
        if (n.b == null) return R(false, "$tier 档找到节点但没有 bounds：${n.label()}")
        runner.run("input tap ${n.cx} ${n.cy}")
        val ascii = value.all { it.code in 0x20..0x7E }
        if (!ascii) return R(false,
            "$tier 档做不到中文/非 ASCII 输入（`input text` 只吃 ASCII）⇒ **如实报**；" +
                "中文输入请用【无障碍执行器】（ui.setText 走 ACTION_SET_TEXT）")
        val esc = value.replace(" ", "%s")
        val (ok, out) = runner.run("input text '$esc'")
        return if (ok) R(true, "已输入（$tier 档 · input text）：${n.label()} ⇐ \"$value\"")
        else R(false, "$tier 档输入失败：${out.take(200)}")
    }

    // ---------------- gesture ----------------

    private fun gesture(payload: String, tier: String, runner: Runner): R {
        val o = runCatching { JSONObject(payload.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val op = o.optString("op", "swipe").lowercase()
        val ms = o.optInt("ms", if (op.startsWith("long")) 800 else 300).coerceIn(1, 15_000)
        return when (op) {
            "tap" -> tap(o.optInt("x"), o.optInt("y"), tier, runner)
            "long", "longpress", "long_press" -> {
                val x = o.optInt("x"); val y = o.optInt("y")
                val (ok, out) = runner.run("input swipe $x $y $x $y $ms")
                if (ok) R(true, "已长按（$tier 档 · input swipe 同点 $ms ms）($x,$y)") else R(false, "$tier 档长按失败：${out.take(200)}")
            }
            else -> {
                val (ok, out) = runner.run("input swipe ${o.optInt("x1")} ${o.optInt("y1")} ${o.optInt("x2")} ${o.optInt("y2")} $ms")
                if (ok) R(true, "已滑动（$tier 档 · input swipe）${o.optInt("x1")},${o.optInt("y1")} → ${o.optInt("x2")},${o.optInt("y2")} $ms ms")
                else R(false, "$tier 档滑动失败：${out.take(200)}")
            }
        }
    }

    private fun tap(x: Int, y: Int, tier: String, runner: Runner): R {
        val (ok, out) = runner.run("input tap $x $y")
        return if (ok) R(true, "已点击（$tier 档 · input tap）($x,$y)") else R(false, "$tier 档点击失败：${out.take(200)}")
    }

    // ---------------- scroll ----------------

    private fun scroll(payload: String, tier: String, runner: Runner): R {
        val o = runCatching { JSONObject(payload.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val dir = o.optString("dir", "forward").lowercase()
        val forward = dir !in setOf("backward", "back", "up", "prev", "previous")
        var b: IntArray? = null
        val hasSel = listOf("text", "contains", "id", "desc").any { o.optString(it, "").isNotBlank() }
        dumpNodes(runner)?.let { nodes ->
            val n = if (hasSel) findNode(nodes, o) else nodes.firstOrNull { it.scrollable && it.b != null }
            if (n != null) b = n.b
        }
        if (b == null) b = screenBounds(runner)
        if (b == null) return R(false, "$tier 档拿不到屏幕尺寸（`wm size` 失败）")
        val cx = (b[0] + b[2]) / 2
        val yTop = b[1] + ((b[3] - b[1]) * 0.25).toInt()
        val yBot = b[1] + ((b[3] - b[1]) * 0.75).toInt()
        val (y1, y2) = if (forward) yBot to yTop else yTop to yBot
        val (ok, out) = runner.run("input swipe $cx $y1 $cx $y2 300")
        return if (ok) R(true, "已滚动（$tier 档 · input swipe ${if (forward) "向下/前" else "向上/后"}）")
        else R(false, "$tier 档滚动失败：${out.take(200)}")
    }

    // ---------------- 工具 ----------------

    private fun dumpNodes(runner: Runner): List<XNode>? {
        val (ok, out) = runner.run("uiautomator dump $DUMP_PATH >/dev/null 2>&1; cat $DUMP_PATH")
        if (!ok) return null
        val xml = out.substring(out.indexOf('<').coerceAtLeast(0))
        if (!xml.contains("<hierarchy")) return null
        return parse(xml)
    }

    private fun screenBounds(runner: Runner): IntArray? {
        val (ok, out) = runner.run("wm size")
        if (!ok) return null
        val m = Regex("(\\d+)x(\\d+)").find(out) ?: return null
        val w = m.groupValues[1].toInt(); val h = m.groupValues[2].toInt()
        return intArrayOf(0, 0, w, h)
    }

    /** uiautomator dump 的 XML ⇒ 节点表（只用属性，不建树；够找节点用） */
    private fun parse(xml: String): List<XNode> =
        Regex("<node\\b[^>]*>").findAll(xml).mapNotNull { mm ->
            val tag = mm.value
            fun attr(k: String): String =
                Regex(k + "=\"([^\"]*)\"").find(tag)?.groupValues?.get(1) ?: ""
            val bm = Regex("\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]").find(attr("bounds"))
            XNode(
                text = unesc(attr("text")),
                desc = unesc(attr("content-desc")),
                id = attr("resource-id"),
                clickable = attr("clickable") == "true",
                scrollable = attr("scrollable") == "true",
                cls = attr("class").substringAfterLast('.'),
                b = bm?.groupValues?.drop(1)?.map { it.toInt() }?.toIntArray(),
            )
        }.toList()

    private fun unesc(s: String): String =
        s.replace("&amp;", "&").replace("&lt;", "<").replace("&gt;", ">")
            .replace("&quot;", "\"").replace("&apos;", "'")

    private fun findNode(nodes: List<XNode>, o: JSONObject): XNode? {
        fun s(k: String) = o.optString(k, "").ifBlank { null }
        val text = s("text"); val contains = s("contains"); val id = s("id"); val desc = s("desc")
        val xy = o.optJSONArray("xy")
        return nodes.firstOrNull { n ->
            when {
                text != null -> n.text == text
                contains != null -> n.text.contains(contains) || n.desc.contains(contains)
                id != null -> n.id == id || n.id.endsWith("/" + id) || n.id.endsWith(":id/" + id)
                desc != null -> n.desc == desc
                xy != null -> n.b != null && xy.optInt(0) in n.b[0]..n.b[2] && xy.optInt(1) in n.b[1]..n.b[3]
                else -> false
            }
        }
    }

    private fun selDesc(o: JSONObject): String = listOf("text", "contains", "id", "desc", "xy")
        .firstOrNull { o.optString(it, "").isNotBlank() || (it == "xy" && o.optJSONArray(it) != null) }
        ?.let { "$it=${o.optString(it)}" } ?: "(空选择器)"
}
