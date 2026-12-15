package top.nephari.a11y

import android.accessibilityservice.AccessibilityService
import android.accessibilityservice.AccessibilityServiceInfo
import android.accessibilityservice.GestureDescription
import android.content.Context
import android.graphics.Path
import android.graphics.Rect
import android.os.Bundle
import android.util.Log
import android.view.accessibility.AccessibilityManager
import android.view.accessibility.AccessibilityNodeInfo
import org.json.JSONObject

/**
 * ★★ r175（2026-09-27）：`ui.*` 动作域的【无障碍执行器】——「眼睛和手」
 *
 * 定位（口径 §6）：无障碍 = 本 App 自己一个服务 + 用户手动授权；**一开对所有档生效**；
 * 它是 `ui` 域四个执行器里的**最前一位**（最省事：不需 root、不需连接）。
 *
 * ★ 唯一判口：本类**不做许可判断** ✗ —— 许可在 `exec.TierRouter.run` 的口统一判。
 *   本类只回答两件事：① 无障碍**开没开**（如实）② 开着的状态下**能不能把这件 ui 活干成**。
 *
 * 如实口径（caps 表那行）：做不到就**明说**，绝不假装成功 ✗。
 */
object A11yExecutor {

    const val TAG = "NephariA11y"

    data class R(val ok: Boolean, val detail: String)

    /** dump 最多遍历多少节点（防超大界面把上下文灌爆） */
    private const val MAX_NODES = 300

    // ==================== ① 状态：开没开（如实） ====================

    /** 当前活着的服务 */
    fun service(ctx: Context): AccessibilityService? = NephariA11yService.INSTANCE

    /** 系统侧「本 App 的无障碍服务」在不在启用列表里 */
    fun enabledInSystem(ctx: Context): Boolean = runCatching {
        val am = ctx.getSystemService(Context.ACCESSIBILITY_SERVICE) as AccessibilityManager
        am.getEnabledAccessibilityServiceList(AccessibilityServiceInfo.FEEDBACK_ALL_MASK).any {
            it.resolveInfo?.serviceInfo?.packageName == ctx.packageName
        }
    }.getOrDefault(false)

    /** ★ 可用 = 系统启用列表里有它（这是判据；服务实例只是「已连上」的更快信号） */
    fun isEnabled(ctx: Context): Boolean = enabledInSystem(ctx)

    /** 一句话状态（界面常显 / 钩子 / 报告都用它，**如实**） */
    fun statusLine(ctx: Context): String {
        val sys = enabledInSystem(ctx)
        val live = NephariA11yService.INSTANCE != null
        return when {
            sys && live -> "已开 ✓"
            sys && !live -> "已开（系统已启用；服务在后台连接中）"
            else -> "已关 ✗"
        }
    }

    /** 为什么不能用（关了 / 未开时给可读原因 + 怎么开） */
    fun whyNotLine(ctx: Context): String =
        if (isEnabled(ctx)) "可用：ui.* 走【无障碍执行器】（不需 root / 不需 adb 连接）"
        else "不可用：本 App 的无障碍服务**没在系统的启用列表**里 ⇒ " +
            "去【设置 → 无障碍 → 已下载的服务】打开「Nephari 眼睛和手」；" +
            "或用本页「用 adb 一键开」（走 adb 档：`settings put secure enabled_accessibility_services`）。" +
            "★ Android 13+ 侧载 App 在设置里可能被「受限设置」挡住 ⇒ 那时走 adb 那条路。"

    // ==================== ② 执行 ====================

    fun run(ctx: Context, action: String, payload: String): R {
        val svc = service(ctx)
            ?: return R(false, "无障碍未开（服务没连上）⇒ 读不到界面、点不了（先打开无障碍）")
        return when (action) {
            "ui.dump" -> dump(svc)
            "ui.click" -> click(svc, payload)
            "ui.setText" -> setText(svc, payload)
            "ui.gesture" -> gesture(svc, payload)
            "ui.scroll" -> scroll(svc, payload)
            else -> R(false, "不认识的 ui 动作：$action")
        }
    }

    // ---------------- 选择器 ----------------

    private class Sel(
        val text: String?, val contains: String?, val id: String?, val desc: String?,
        val x: Int?, val y: Int?,
    ) {
        fun describe(): String = when {
            text != null -> "text=\"$text\""
            contains != null -> "包含 \"$contains\""
            id != null -> "id=$id"
            desc != null -> "desc=\"$desc\""
            x != null && y != null -> "坐标 ($x,$y)"
            else -> "(空选择器)"
        }
    }

    private fun parseSel(payload: String): Sel {
        val o = runCatching { JSONObject(payload.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        fun s(k: String) = o.optString(k, "").ifBlank { null }
        val xy = o.optJSONArray("xy")
        return Sel(s("text"), s("contains"), s("id"), s("desc"), xy?.optInt(0), xy?.optInt(1))
    }

    private fun selOf(o: JSONObject): Sel {
        fun s(k: String) = o.optString(k, "").ifBlank { null }
        val xy = o.optJSONArray("xy")
        return Sel(s("text"), s("contains"), s("id"), s("desc"), xy?.optInt(0), xy?.optInt(1))
    }

    private fun match(n: AccessibilityNodeInfo, s: Sel): Boolean {
        if (!n.isVisibleToUser) return false
        val t = n.text?.toString() ?: ""
        val d = n.contentDescription?.toString() ?: ""
        val id = n.viewIdResourceName ?: ""
        return when {
            s.text != null -> t == s.text
            s.contains != null -> t.contains(s.contains) || d.contains(s.contains)
            s.id != null -> id == s.id || id.endsWith("/" + s.id) || id.endsWith(":id/" + s.id)
            s.desc != null -> d == s.desc
            s.x != null && s.y != null -> {
                val b = Rect(); n.getBoundsInScreen(b); b.contains(s.x, s.y)
            }
            else -> false
        }
    }

    private fun findNode(root: AccessibilityNodeInfo?, s: Sel): AccessibilityNodeInfo? {
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || hit != null) return
            if (match(n, s)) { hit = n; return }
            for (i in 0 until n.childCount) {
                walk(n.getChild(i))
                if (hit != null) return
            }
        }
        walk(root)
        return hit
    }

    /** 往上找可点击祖先（真正能点的常常是包着文本的那层） */
    private fun clickableAncestor(n: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var cur = n
        var depth = 0
        while (cur != null && depth < 6) {
            if (cur.isClickable) return cur
            cur = cur.parent
            depth++
        }
        return n
    }

    private fun nodeDesc(n: AccessibilityNodeInfo?): String {
        if (n == null) return "(null)"
        val b = Rect(); n.getBoundsInScreen(b)
        val cls = n.className?.toString()?.substringAfterLast('.') ?: "?"
        val t = n.text?.toString() ?: ""
        val d = n.contentDescription?.toString() ?: ""
        val id = n.viewIdResourceName?.substringAfterLast('/') ?: ""
        return buildString {
            append(cls)
            if (id.isNotBlank()) append(" #").append(id)
            if (t.isNotBlank()) append(" text=\"").append(t.take(40)).append("\"")
            if (d.isNotBlank()) append(" desc=\"").append(d.take(40)).append("\"")
            append(" @[").append(b.left).append(",").append(b.top).append("][").append(b.right).append(",").append(b.bottom).append("]")
        }
    }

    // ---------------- ui.dump ----------------

    fun dump(svc: AccessibilityService): R {
        val root = svc.rootInActiveWindow
            ?: svc.windows.getOrNull(0)?.root
            ?: return R(false, "拿不到窗口根节点（当前窗口不可读 / 无障碍刚开还在建树 —— 稍等再试）")
        val sb = StringBuilder()
        var count = 0
        var truncated = false
        fun walk(n: AccessibilityNodeInfo?, d: Int) {
            if (n == null) return
            if (count >= MAX_NODES) { truncated = true; return }
            count++
            val t = n.text?.toString() ?: ""
            val desc = n.contentDescription?.toString() ?: ""
            val id = n.viewIdResourceName?.substringAfterLast('/') ?: ""
            val cls = n.className?.toString()?.substringAfterLast('.') ?: "?"
            if (n.isVisibleToUser && (t.isNotBlank() || desc.isNotBlank() || id.isNotBlank() || n.isClickable || n.isScrollable)) {
                val b = Rect(); n.getBoundsInScreen(b)
                sb.append("  ".repeat(d)).append("[").append(cls)
                if (id.isNotBlank()) sb.append(" #").append(id)
                if (t.isNotBlank()) sb.append(" text=\"").append(t.replace("\n", " ")).append("\"")
                if (desc.isNotBlank()) sb.append(" desc=\"").append(desc.replace("\n", " ")).append("\"")
                if (n.isClickable) sb.append(" clickable")
                if (n.isScrollable) sb.append(" scrollable")
                sb.append(" bounds=[").append(b.left).append(",").append(b.top)
                    .append("][").append(b.right).append(",").append(b.bottom).append("]\n")
            }
            val childIndent = if (t.isNotBlank() || desc.isNotBlank() || n.isClickable) d + 1 else d
            for (i in 0 until n.childCount) walk(n.getChild(i), childIndent)
        }
        walk(root, 0)
        val head = "★ 界面节点树（由【无障碍执行器】读 · 共 $count 节点" +
            (if (truncated) "，已截断到 $MAX_NODES" else "") + "）\n"
        val pkg = root.packageName?.toString() ?: "?"
        return if (sb.isEmpty()) R(true, head + "当前窗口（$pkg）里没有可读文本节点")
        else R(true, head + "窗口包名：$pkg\n" + sb)
    }

    // ---------------- ui.click ----------------

    private fun click(svc: AccessibilityService, payload: String): R {
        val o = runCatching { JSONObject(payload.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val s = selOf(o)
        // 纯坐标 ⇒ 直接手势点（无需找节点）
        if (s.text == null && s.contains == null && s.id == null && s.desc == null && s.x != null && s.y != null) {
            val ok = tap(svc, s.x, s.y)
            return if (ok) R(true, "已点击坐标 (${s.x},${s.y})（无障碍手势注入）") else R(false, "手势点击失败")
        }
        val root = svc.rootInActiveWindow ?: return R(false, "拿不到窗口根节点")
        val node = findNode(root, s) ?: return R(false, "没找到匹配节点：${s.describe()}（可用 ui.dump 看现有节点）")
        val target = clickableAncestor(node) ?: node
        val done = target.performAction(AccessibilityNodeInfo.ACTION_CLICK)
        if (done) return R(true, "已点击：${nodeDesc(node)}（ACTION_CLICK）")
        // 兜底：手势点节点中心
        val b = Rect(); node.getBoundsInScreen(b)
        if (b.width() <= 0 || b.height() <= 0) return R(false, "节点没有可点区域：${nodeDesc(node)}")
        val ok = tap(svc, b.centerX(), b.centerY())
        return if (ok) R(true, "已点击：${nodeDesc(node)}（手势点中心 ${b.centerX()},${b.centerY()}）")
        else R(false, "点击失败（ACTION_CLICK 被拒 + 手势失败）：${nodeDesc(node)}")
    }

    // ---------------- ui.setText ----------------

    private fun setText(svc: AccessibilityService, payload: String): R {
        val o = runCatching { JSONObject(payload.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val value = o.optString("value", "")
        val s = selOf(o)
        val root = svc.rootInActiveWindow ?: return R(false, "拿不到窗口根节点")
        val node = findNode(root, s) ?: return R(false, "没找到输入节点：${s.describe()}")
        runCatching { node.performAction(AccessibilityNodeInfo.ACTION_FOCUS) }
        val args = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        if (node.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
            return R(true, "已输入：${nodeDesc(node)} ⇐ \"$value\"")
        return R(false, "该节点不接受输入（不是可编辑框？）：${nodeDesc(node)}")
    }

    // ---------------- ui.gesture ----------------

    private fun gesture(svc: AccessibilityService, payload: String): R {
        val o = runCatching { JSONObject(payload.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val op = o.optString("op", "swipe").lowercase()
        val ms = o.optInt("ms", if (op.startsWith("long")) 800 else 300).coerceIn(1, 15_000)
        return when (op) {
            "tap" -> {
                val ok = tap(svc, o.optInt("x"), o.optInt("y"))
                if (ok) R(true, "已点击坐标 (${o.optInt("x")},${o.optInt("y")})") else R(false, "手势点击失败")
            }
            "long", "longpress", "long_press" -> {
                val x = o.optInt("x"); val y = o.optInt("y")
                val ok = stroke(svc, x, y, x, y, ms)
                if (ok) R(true, "已长按 ($x,$y) ${ms}ms") else R(false, "长按失败")
            }
            else -> {
                val x1 = o.optInt("x1"); val y1 = o.optInt("y1")
                val x2 = o.optInt("x2"); val y2 = o.optInt("y2")
                val ok = stroke(svc, x1, y1, x2, y2, ms)
                if (ok) R(true, "已滑动 ($x1,$y1) → ($x2,$y2) ${ms}ms") else R(false, "滑动失败")
            }
        }
    }

    // ---------------- ui.scroll ----------------

    private fun scroll(svc: AccessibilityService, payload: String): R {
        val o = runCatching { JSONObject(payload.ifBlank { "{}" }) }.getOrDefault(JSONObject())
        val dir = o.optString("dir", "forward").lowercase()
        val forward = dir !in setOf("backward", "back", "up", "prev", "previous")
        val root = svc.rootInActiveWindow ?: return R(false, "拿不到窗口根节点")
        // 优先：找一个可滚动节点（有选择器就找它，没有就找第一个 scrollable）
        val s = selOf(o)
        val hasSel = s.text != null || s.contains != null || s.id != null || s.desc != null
        val target = if (hasSel) findNode(root, s) else findScrollable(root)
        if (target != null && target.isScrollable) {
            val act = if (forward) AccessibilityNodeInfo.ACTION_SCROLL_FORWARD
            else AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD
            if (target.performAction(act))
                return R(true, "已滚动（${if (forward) "向下/前" else "向上/后"}）：${nodeDesc(target)}")
        }
        // 兜底：手势滑（用可滚动节点区域或全屏中心）
        val b = Rect()
        if (target != null) target.getBoundsInScreen(b)
        if (b.width() <= 0 || b.height() <= 0) {
            val dm = svc.resources.displayMetrics
            b.set(0, 0, dm.widthPixels, dm.heightPixels)
        }
        val cx = b.centerX()
        val y1 = b.top + (b.height() * 0.75).toInt()
        val y2 = b.top + (b.height() * 0.25).toInt()
        val ok = if (forward) stroke(svc, cx, y1, cx, y2, 300) else stroke(svc, cx, y2, cx, y1, 300)
        return if (ok) R(true, "已滚动（${if (forward) "向下/前" else "向上/后"} · 手势）") else R(false, "滚动失败")
    }

    private fun findScrollable(root: AccessibilityNodeInfo?): AccessibilityNodeInfo? {
        var hit: AccessibilityNodeInfo? = null
        fun walk(n: AccessibilityNodeInfo?) {
            if (n == null || hit != null) return
            if (n.isScrollable && n.isVisibleToUser) { hit = n; return }
            for (i in 0 until n.childCount) { walk(n.getChild(i)); if (hit != null) return }
        }
        walk(root)
        return hit
    }

    // ---------------- 手势注入工具 ----------------

    private fun tap(svc: AccessibilityService, x: Int, y: Int): Boolean {
        val p = Path().apply { moveTo(x.toFloat(), y.toFloat()) }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, 60))
            .build()
        return dispatch(svc, g)
    }

    private fun stroke(svc: AccessibilityService, x1: Int, y1: Int, x2: Int, y2: Int, ms: Int): Boolean {
        val p = Path().apply {
            moveTo(x1.toFloat(), y1.toFloat())
            lineTo(x2.toFloat(), y2.toFloat())
        }
        val g = GestureDescription.Builder()
            .addStroke(GestureDescription.StrokeDescription(p, 0, ms.toLong()))
            .build()
        return dispatch(svc, g)
    }

    private fun dispatch(svc: AccessibilityService, g: GestureDescription): Boolean {
        val latch = java.util.concurrent.CountDownLatch(1)
        val done = java.util.concurrent.atomic.AtomicBoolean(false)
        val ok = runCatching {
            svc.dispatchGesture(g, object : AccessibilityService.GestureResultCallback() {
                override fun onCompleted(d: GestureDescription?) { done.set(true); latch.countDown() }
                override fun onCancelled(d: GestureDescription?) { latch.countDown() }
            }, null)
        }.getOrDefault(false)
        if (!ok) return false
        runCatching { latch.await(3, java.util.concurrent.TimeUnit.SECONDS) }
        return done.get()
    }

    // ==================== ③ adb 自开无障碍（走 adb 档 / su 档 · 唯一判口） ====================

    /**
     * ★★ 一键开无障碍：走 `TierRouter`（**唯一判口**）的 `host.a11y.enable`（操作类：su → adb）。
     *   底层 = `settings put secure enabled_accessibility_services <pkg>/<Svc>` ＋
     *          `settings put secure accessibility_enabled 1`（shell/uid2000 天然持 WRITE_SECURE_SETTINGS）。
     * ★ 不绕判口 ✗ —— 走到的是 `host.a11y.enable`（属「无障碍**档**」的开关动作，不是许可条目）。
     */
    fun enableViaRouter(ctx: Context): top.nephari.exec.TierRouter.Outcome =
        top.nephari.exec.TierRouter.run(ctx, "host.a11y.enable", "")

    /** 关无障碍（adb 自关；把本服务从启用列表里摘掉）—— 验收「关掉即失效」用 */
    fun disableViaRouter(ctx: Context): top.nephari.exec.TierRouter.Outcome =
        top.nephari.exec.TierRouter.run(ctx, "host.a11y.disable", "")

    // ==================== ④ 装包后自动重开（Android 14+ 会吊销） ====================

    /**
     * ★ App 启动时跑一次：若「无障碍曾被开过」但现在不在启用列表 ⇒ 典型形态就是
     *   **Android 14+ 装/更新 App 后无障碍被吊销**（口径 §6.4 闭环）。
     *   ① 已开 ⇒ 记一笔「曾开过」✓
     *   ② 曾被开过 + 现在关了 + 用户开着自动重开 + ui 动作许可已设「自动」⇒ **自动走一遍 adb 重开** ✓
     *   ③ 其它情况 ⇒ 只记录（界面会如实显示「已关」+ 一键重开按钮）
     */
    fun onAppLaunch(ctx: Context) {
        val on = isEnabled(ctx)
        if (on) {
            if (!top.nephari.Prefs.a11yWasOn) {
                top.nephari.Prefs.a11yWasOn = true
                Log.i(TAG, "无障碍在启用列表 ⇒ 记「曾开过=是」")
            }
            return
        }
        if (!top.nephari.Prefs.a11yWasOn) return
        Log.w(TAG, "无障碍曾被开过、现在不在启用列表 ⇒ 疑似【装包后被吊销】（Android 14+）")
        if (!top.nephari.Prefs.a11yAutoReenable) {
            Log.i(TAG, "自动重开=关 ⇒ 只提示，不自动动")
            return
        }
        if (top.nephari.exec.Perms.effective(top.nephari.exec.PermSlot.UI_ACTIONS) !=
            top.nephari.exec.PermState.AUTO
        ) {
            Log.i(TAG, "ui 动作许可未设「自动」 ⇒ 不自动重开（界面会给一键重开按钮 + 提示）")
            return
        }
        val o = enableViaRouter(ctx)
        Log.i(TAG, "装包后自动重开无障碍 ⇒ ok=${o.ok}｜${o.detail}")
    }
}
