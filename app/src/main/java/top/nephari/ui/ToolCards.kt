package top.nephari.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Lock
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import org.json.JSONObject
import top.nephari.memory.MemoryStore
import top.nephari.tools.ExecTool

/**
 * ★★ r216（乙-25）· 消息流「过程 / 结果」渲染层（纯 UI，✗ 不动引擎/工具/许可/沙盒/备份）
 *
 * 依据 `share/界面改造清单-v1.md`（第二步 ＋ 第三步）：
 * ```
 * 正文有重量 · 过程是小药丸 · 结果是独立小卡 · 颜色只给状态
 * ```
 * 四类渲染（[ToolEntry] 按此分流，判据①③④⑤）：
 *   ① 记忆类（name 前缀 `memory_`）  ⇒ **独立记忆卡**（内容 ＋ 归属/可见范围/时间，与记忆管理页同口径）
 *   ② 许可/审批类（被拒 / 未授权 …）  ⇒ **仍然显眼**（整块暖红卡，✗ 不许被收成小药丸；这是安全信息）
 *   ③ 结构化数据（markdown 表）       ⇒ **渲染成表格**（列对齐，✗ 不原样吐竖线）
 *   ④ 其余工具调用                    ⇒ **一行小药丸**（默认收起 · 可展开看参数/结果）
 *   ⑤ 子任务委托（delegate）           ⇒ **折叠子任务卡**（状态徽标 ＋ 摘要；展开看产物/未解决/来源）
 *
 * ★ 长内容一律「默认收起，点开看全部」——别把长输出铺满屏幕。
 */

// ★ 状态色：与 `ui/ContextBar.kt` 同一套（成功绿 / 提醒琥珀 / 失败暖红）；其余全中性（跟随主题）
private val C_OK: Color @Composable get() = Neph.colors.positive
private val C_ERR: Color @Composable get() = Neph.colors.danger

/**
 * 卡片统一底色（浅底 · 无边框）。
 *
 * ★★ 2026-12-05：原来取 `Neph.colors.surface`（= `surfaceContainerLow`），正好和**正文对话气泡**撞同一个槽位 ⇒
 *   「过程工具卡」糊在正文里，分不出哪层是过程、哪层是回答。
 *   改用 `surfaceVariant`（弱对比的一档）：过程卡压一档、正文气泡仍是 surface，层级拉开但都还在同一张纸上；
 *   许可 / 审批块继续用 `errorContainer`（那是安全信息，不改口径）。
 */
@Composable
private fun cardColor(): Color = MaterialTheme.colorScheme.surfaceVariant

// ─────────────────────────────────────────────────────────────
// 入口：分四类渲染
// ─────────────────────────────────────────────────────────────

@Composable
internal fun ToolEntry(
    name: String,
    cmd: String,
    result: ExecTool.Result?,
    expanded: Boolean,
    at: Long,
    onToggle: () -> Unit,
) {
    val out = result?.output.orEmpty()
    when {
        // ① 记忆类 ⇒ 独立记忆卡
        name.startsWith("memory_") -> MemoryCard(name, cmd, result, expanded, at, onToggle)
        // ② 许可/审批类 ⇒ 仍然显眼（✗ 不许收小）
        //   ★ 排在子任务卡**之前**：delegate 被权限挡住时输出是纯文本（「未授权 / 被拒 …」），
        //     那是安全信息，不能被吞进「子任务卡」里
        isPermNotice(out) -> PermNoticeCard(name, cmd, result)
        // ⑤ 子任务委托（delegate / subtask）⇒ 折叠子任务卡（解析不出结构化结果时内部回落成药丸）
        isSubtaskEntry(name, out) -> SubtaskCard(name, cmd, result, expanded, onToggle)
        // ③ 结构化（markdown 表）⇒ 表格
        extractTable(out) != null -> TableCard(name, out, expanded, onToggle)
        // ④ 其余 ⇒ 一行药丸
        else -> ToolPill(name, cmd, result, expanded, onToggle)
    }
}

// ─────────────────────────────────────────────────────────────
// ④ 工具药丸（默认收起）
// ─────────────────────────────────────────────────────────────

private class ToolState(val icon: String, val text: String, val color: Color, val spinner: Boolean = false)

@Composable
private fun toolState(result: ExecTool.Result?): ToolState = when {
    // ★★ r218（乙-27）：工具在跑 ⇒ 「进行中」态（转圈＋文案），药丸样式与 r216 一致
    result == null -> ToolState("", "进行中…", MaterialTheme.colorScheme.tertiary, spinner = true)
    result.timedOut -> ToolState("✕", "超时 ${ExecTool.TIMEOUT_SEC} 秒已杀", C_ERR)
    result.exitCode == 0 -> ToolState("✓", "成功 · 用时 ${fmtSec(result.ms)} 秒", C_OK)
    else -> ToolState("✕", "失败（退出码 ${result.exitCode}）· 用时 ${fmtSec(result.ms)} 秒", C_ERR)
}

@Composable
private fun ToolPill(
    name: String,
    cmd: String,
    result: ExecTool.Result?,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val st = toolState(result)
    // ★★ r231（乙-42 · 动效统一）：① 按下反馈（缩 0.97）② 展开/收起 = 高度动画 150ms
    val ia = remember { MutableInteractionSource() }
    GlassRow(
        color = cardColor(),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .motionSize()
            .pressScale(ia)
            // ★★ r239（乙-50 · A10）：工具药丸
            //   · role=Button（药物可点开看参数/结果）＋ 状态（已展开/已收起）
            //   · liveRegion=Polite ⇒ 工具**结果**（进行中→成功/失败）等空闲再念（✗ 不疯狂打断）
            .a11yRoleButton(if (expanded) "已展开" else "已收起")
            .a11yLivePolite()
            .clickable(
                interactionSource = ia,
                indication = LocalIndication.current,
                onClick = onToggle,
            ),
    ) {
        Column(Modifier.padding(Neph.spacing.space3)) {
            // ★★ 2026-12-05：头部排版重整（原来用 FlowRow ⇒ 名称一长就折行、右侧状态跟着掉到第二行参差断裂）
            //   左：状态图标 / 转圈 ＋ 工具名（单行，过长省略）
            //   右：状态说明 ＋ 展开箭头（紧凑组合，永远贴着行尾；SpaceBetween 把它顶到右边）
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    // ★ 名称簇：不抢占（fill = false ⇒ 按内容宽、不硬撑满），挤不下时靠下面的名字省略
                    modifier = Modifier.weight(1f, fill = false),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    if (st.spinner) {
                        // ★ 转圈（与 r216 药丸同一行高/间距；尺寸小，不抢位置）
                        androidx.compose.material3.CircularProgressIndicator(
                            // ★★ r239：转圈 = 装饰（进度已有文字「进行中…」说）
                            modifier = Modifier.size(13.dp).a11yDecorative(),
                            strokeWidth = 1.6.dp,
                            color = st.color,
                        )
                    } else {
                        Text(st.icon, style = Neph.type.label, color = st.color)
                    }
                    Text(
                        "工具 · $name",
                        style = Neph.type.bodyStrong,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                // ★ 右侧紧凑组合：状态 + 箭头同一行右对齐；start padding 保证两边都吃满时仍有间隙
                Row(
                    modifier = Modifier
                        .weight(1f, fill = false)
                        .padding(start = Neph.spacing.space2),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Text(
                        st.text,
                        style = Neph.type.label, color = st.color,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (expanded) "收起 ▾" else "展开 ▸",
                        style = Neph.type.label, color = Neph.colors.muted,
                        maxLines = 1,
                    )
                }
            }
            if (expanded) {
                // ★ 参数（exec 本来就是命令 ⇒ 保留 `$ `；其余 ⇒ 「参数 = 值」；空/{}/null 整行不显示）
                val arg = cmd.trim()
                if (arg.isNotEmpty() && arg != "{}" && arg != "{ }" && arg != "null") {
                    SelectionContainer {
                        Text(
                            if (name == "exec") "$ $arg" else "参数 = $arg",
                            Modifier.padding(top = Neph.spacing.space2),
                            fontFamily = if (name == "exec") FontFamily.Monospace else FontFamily.Default,
                            style = Neph.type.body,
                            color = Neph.colors.muted,
                        )
                    }
                }
                if (result != null && result.output.isNotBlank()) {
                    HorizontalDivider(Modifier.padding(vertical = Neph.spacing.space2))
                    SelectionContainer {
                        Text(
                            result.output,
                            fontFamily = FontFamily.Monospace, style = Neph.type.body,
                            modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
                        )
                    }
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────
// ⑤ 子任务卡（delegate / subtask）
// ─────────────────────────────────────────────────────────────

/**
 * 子任务结果的**结构化视图**（字段与 `tools/ToolRegistry.kt` 的 `resultJson` 一一对应，见 48e2ba3）：
 * ```
 * { status: done|failed|cancelled, summary, artifacts[], unresolved[], taskId, origin, elapsedMs, note }
 * ```
 * ★ 这些是**独立字段** ⇒ 别去 `note` 里拆「taskId / 耗时」（`note` 现在只留人读备注）。
 */
internal class SubtaskView(
    val status: String,
    val summary: String,
    val artifacts: List<String>,
    val unresolved: List<String>,
    val taskId: String,
    val origin: String,
    val elapsedMs: Long,
    val note: String,
)

/**
 * 这条工具调用是不是「子任务委托」。
 * 判据：① 工具名是 delegate / subtask；② 或输出里带 `taskId` ＋（`summary` 或 `status`）的 JSON。
 * ★ 只是「看起来像」，真正能不能渲染还要看 [parseSubtask] 解不解得出来。
 */
internal fun isSubtaskEntry(name: String, out: String): Boolean {
    if (name == "delegate" || name == "subtask") return true
    if (!out.contains("\"taskId\"")) return false
    return out.contains("\"summary\"") || out.contains("\"status\"")
}

/**
 * 解析子任务结果 JSON（纯函数 · 单测覆盖）。
 * · 先整体 `JSONObject(out)`；不行就从第一个 `{` 到最后一个 `}` 截一段再试（工具输出常带前后说明文字）。
 * · `status` / `summary` / `taskId` **一个都没有** ⇒ 返回 null（不是子任务结果，交给药丸渲染，别硬当卡片）。
 */
internal fun parseSubtask(out: String): SubtaskView? {
    val s = out.trim()
    if (s.isEmpty()) return null
    val obj = runCatching { JSONObject(s) }.getOrElse {
        val a = s.indexOf('{')
        val b = s.lastIndexOf('}')
        if (a < 0 || b <= a) return null
        runCatching { JSONObject(s.substring(a, b + 1)) }.getOrNull() ?: return null
    }
    if (!obj.has("status") && !obj.has("summary") && !obj.has("taskId")) return null
    fun arr(k: String): List<String> {
        val a = obj.optJSONArray(k) ?: return emptyList()
        return (0 until a.length()).mapNotNull { i ->
            a.optString(i).trim().takeIf { it.isNotEmpty() }
        }
    }
    return SubtaskView(
        status = obj.optString("status").trim().lowercase(),
        summary = obj.optString("summary").trim(),
        artifacts = arr("artifacts"),
        unresolved = arr("unresolved"),
        taskId = obj.optString("taskId").trim(),
        origin = obj.optString("origin").trim(),
        elapsedMs = obj.optLong("elapsedMs", 0L),
        note = obj.optString("note").trim(),
    )
}

/** 耗时：<1s 给 ms（`850ms`），≥1s 给 `1.2s`；0/未知 ⇒ 空串（✗ 不显示「0」骗人） */
internal fun fmtElapsed(ms: Long): String = when {
    ms <= 0L -> ""
    ms < 1000L -> "${ms}ms"
    else -> "%.1fs".format(java.util.Locale.US, ms / 1000.0)
}

/** 编号只留尾巴（`sub-1a2b3c4d` 太长会挤掉摘要）；完整编号在展开态里给 */
internal fun shortTaskId(id: String): String {
    val s = id.trim()
    if (s.isEmpty()) return ""
    return if (s.length <= 14) s else "…" + s.takeLast(8)
}

private class SubtaskLook(val text: String, val color: Color)

@Composable
private fun subtaskLook(status: String, running: Boolean): SubtaskLook = when {
    running -> SubtaskLook("进行中", MaterialTheme.colorScheme.tertiary)
    status == "done" -> SubtaskLook("已完成", C_OK)
    status == "failed" -> SubtaskLook("失败", C_ERR)
    status == "cancelled" -> SubtaskLook("已取消", Neph.colors.muted)
    else -> SubtaskLook(status.ifBlank { "未知" }, Neph.colors.muted)
}

/** 状态胶囊（浅底 ＋ 同色字；颜色只给状态，别整张卡染色） */
@Composable
private fun StatusPill(text: String, tone: Color) {
    Surface(color = tone.copy(alpha = 0.14f), shape = RoundedCornerShape(50)) {
        Text(
            text, style = Neph.type.labelStrong, color = tone, maxLines = 1,
            modifier = Modifier.padding(horizontal = Neph.spacing.space2, vertical = Neph.spacing.space1),
        )
    }
}

/**
 * ★★ 2026-12-06：**子任务折叠卡片**（对接 `delegate` 的结构化结果）。
 *
 * · 收起态＝一行：状态胶囊 ＋ 子任务简称 ｜ 右：耗时 ＋ 展开箭头（展开时转 90°）
 * · 摘要默认只给两行 ⇒ 结论一眼看到，长讨论点开再说
 * · 展开态：完整编号 / 来源 / 摘要全文 / 未解决（浅色警告块）/ 产物 / 备注 / 原始委托参数（折叠）
 * · 解析不出结构化结果（旧数据、纯文本）⇒ 回落成普通工具药丸，✗ 不假装有结论
 */
@Composable
internal fun SubtaskCard(
    name: String,
    cmd: String,
    result: ExecTool.Result?,
    expanded: Boolean,
    onToggle: () -> Unit,
) {
    val out = result?.output.orEmpty()
    val v = remember(out) { parseSubtask(out) }
    if (v == null) {
        // 旧格式 / 纯文本输出 ⇒ 老实走药丸（参数和原文都还能点开看）
        ToolPill(name, cmd, result, expanded, onToggle)
        return
    }
    val look = subtaskLook(v.status, running = result == null)
    val ia = remember { MutableInteractionSource() }
    val reduceM = rememberReduceMotion()
    val chevron by animateFloatAsState(
        targetValue = if (expanded) 90f else 0f,
        animationSpec = tween(if (reduceM) 0 else Motion.DUR_FAST),
        label = "subtask-chevron",
    )
    var showRaw by remember(cmd) { mutableStateOf(false) }

    GlassRow(
        color = cardColor(),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .motionSize()
            .pressScale(ia)
            .a11yRoleButton(if (expanded) "已展开" else "已收起")
            .a11yLivePolite()
            .clickable(interactionSource = ia, indication = LocalIndication.current, onClick = onToggle),
    ) {
        Column(Modifier.padding(Neph.spacing.space3)) {
            // ── ① 顶行：状态 ＋ 简称 ｜ 耗时 ＋ 箭头
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                StatusPill(look.text, look.color)
                Spacer(Modifier.width(Neph.spacing.space2))
                Text(
                    buildString {
                        append("子任务")
                        if (v.taskId.isNotBlank()) append(" · ").append(shortTaskId(v.taskId))
                    },
                    style = Neph.type.bodyStrong,
                    modifier = Modifier.weight(1f),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                val el = fmtElapsed(v.elapsedMs)
                if (el.isNotEmpty()) {
                    Text(el, style = Neph.type.label, color = Neph.colors.muted, maxLines = 1)
                    Spacer(Modifier.width(Neph.spacing.space2))
                }
                Icon(
                    IcChevronRight, contentDescription = null,
                    modifier = Modifier.size(18.dp).graphicsLayer(rotationZ = chevron).a11yDecorative(),
                    tint = Neph.colors.muted,
                )
            }

            // ── ② 摘要：收起时前两行，展开时全文（很长的单独可滚，别把页面顶飞）
            val body = v.summary.ifBlank {
                if (result == null) "子代理还在跑…" else "（没有返回结论）"
            }
            if (expanded && body.length > 600) {
                SelectionContainer {
                    Text(
                        body, style = Neph.type.body,
                        modifier = Modifier
                            .padding(top = Neph.spacing.space2)
                            .heightIn(max = 320.dp)
                            .verticalScroll(rememberScrollState()),
                    )
                }
            } else {
                Text(
                    body, style = Neph.type.body,
                    color = if (result == null) Neph.colors.muted else Neph.colors.text,
                    maxLines = if (expanded) 30 else 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = Neph.spacing.space2),
                )
            }

            // 收起态就到此为止（摘要两行已给出结论）；展开才继续往下
            if (expanded) {
                // ── ③ 展开：溯源
                HorizontalDivider(Modifier.padding(vertical = Neph.spacing.space3))
                if (v.taskId.isNotBlank()) {
                    SelectionContainer {
                        Text("编号 ${v.taskId}", style = Neph.type.label, color = Neph.colors.muted)
                    }
                }
                if (v.origin.isNotBlank()) {
                    Text(
                        "来源 ${v.origin}", style = Neph.type.label, color = Neph.colors.muted,
                        modifier = Modifier.padding(top = Neph.spacing.space1),
                    )
                }

                // ── ④ 未解决（有就摆明，✗ 不和「已完成」混在一起）
                if (v.unresolved.isNotEmpty()) {
                    Surface(
                        color = Neph.colors.warning.copy(alpha = 0.12f),
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth().padding(top = Neph.spacing.space3),
                    ) {
                        Column(Modifier.padding(Neph.spacing.space3)) {
                            Text("未解决", style = Neph.type.labelStrong, color = Neph.colors.warning)
                            v.unresolved.forEach { u ->
                                Text(
                                    "▪ $u", style = Neph.type.body,
                                    modifier = Modifier.padding(top = Neph.spacing.space1),
                                )
                            }
                        }
                    }
                }

                // ── ⑤ 产物
                if (v.artifacts.isNotEmpty()) {
                    Text(
                        "产物", style = Neph.type.labelStrong, color = Neph.colors.text,
                        modifier = Modifier.padding(top = Neph.spacing.space3),
                    )
                    v.artifacts.forEach { a ->
                        SelectionContainer {
                            Text(
                                "▪ $a", style = Neph.type.body,
                                modifier = Modifier.padding(top = Neph.spacing.space1),
                            )
                        }
                    }
                }

                // ── ⑥ 备注（人读；旧格式里的结构化 JSON 不往这儿塞）
                if (v.note.isNotBlank() && !v.note.trimStart().startsWith("{")) {
                    Text(
                        v.note, style = Neph.type.footnote, color = Neph.colors.muted,
                        modifier = Modifier.padding(top = Neph.spacing.space3),
                    )
                }

                // ── ⑦ 原始委托参数（task / tools / 可读路径…）—— 折叠，别默认铺开
                val raw = cmd.trim()
                if (raw.isNotEmpty() && raw != "{}" && raw != "null") {
                    Text(
                        if (showRaw) "收起委托参数 ▾" else "查看委托参数 ▸",
                        style = Neph.type.label, color = Neph.colors.primary,
                        modifier = Modifier
                            .a11yRoleButton(if (showRaw) "已展开" else "已收起")
                            .clickable { showRaw = !showRaw }
                            .heightIn(min = 44.dp)
                            .padding(top = Neph.spacing.space2),
                    )
                    if (showRaw) {
                        Surface(
                            color = Neph.colors.surfaceSunken,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth().padding(top = Neph.spacing.space1),
                        ) {
                            SelectionContainer {
                                Text(
                                    runCatching { JSONObject(raw).toString(2) }.getOrDefault(raw),
                                    fontFamily = FontFamily.Monospace,
                                    style = Neph.type.footnote,
                                    color = Neph.colors.muted,
                                    modifier = Modifier
                                        .padding(Neph.spacing.space2)
                                        .heightIn(max = 220.dp)
                                        .verticalScroll(rememberScrollState()),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────
// ① 记忆卡
// ─────────────────────────────────────────────────────────────

private fun memLabel(name: String): String = when (name) {
    "memory_write" -> "写入"
    "memory_search" -> "检索"
    "memory_update" -> "更新"
    "memory_delete" -> "删除"
    "memory_share" -> "共享"
    "memory_unshare" -> "取消共享"
    "memory_edit_source" -> "编辑源"
    "memory_cleanup" -> "清理"
    else -> name.removePrefix("memory_")
}

/** 从工具输出里抽「可见范围」（与 `MemoryStore.scopeLabel` 同口径；抽不到就回落） */
private fun parseScope(out: String): String? {
    Regex("可见[=:：]\\s*([^；;。（(\\n]+)").find(out)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    Regex("范围[=:：]\\s*([^）)\\n]+)").find(out)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    Regex("〔([^〕]+)〕").find(out)?.groupValues?.get(1)?.trim()?.takeIf { it.isNotEmpty() }?.let { return it }
    return null
}

/** 检索命中行：`- [id] 内容 〔范围〕` ⇒ 去掉前导 "- " */
private fun hitLines(out: String): List<String> =
    out.lineSequence().map { it.trim() }.filter { it.startsWith("- ") }.map { it.removePrefix("- ") }.toList()

@Composable
private fun MemoryCard(
    name: String,
    cmd: String,
    result: ExecTool.Result?,
    expanded: Boolean,
    at: Long,
    onToggle: () -> Unit,
) {
    val out = result?.output.orEmpty()
    val args = remember(cmd) { runCatching { JSONObject(cmd.ifBlank { "{}" }) }.getOrNull() }
    // ★ 出处标注尽量与记忆管理页**同一份真源**：拿 id 去库里克（拿不到就只靠输出文本/时间）
    val ids = remember(out) {
        Regex("id=(\\d+)").findAll(out).mapNotNull { it.groupValues[1].toLongOrNull() }.toList()
    }
    val mem = remember(ids) {
        ids.firstOrNull()?.let { runCatching { MemoryStore.rawById(it) }.getOrNull() }
    }
    val owner = mem?.let { runCatching { MemoryStore.ownerLabel(it) }.getOrNull() }
    val scope = mem?.let { runCatching { MemoryStore.scopeLabel(it) }.getOrNull() } ?: parseScope(out)
    val time = mem?.createdAt?.takeIf { it > 0 } ?: at

    GlassRow(
        color = cardColor(),
        shape = MaterialTheme.shapes.medium,
        // ★ r231：记忆卡展开/收起 = 高度动画 150ms
        // ★★ r239：记忆卡可点开/收起 ⇒ role=Button ＋ 状态
        modifier = Modifier.fillMaxWidth().motionSize()
            .a11yRoleButton(if (expanded) "已展开" else "已收起")
            .clickable { onToggle() },
    ) {
        Column(Modifier.padding(Neph.spacing.space3)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // ★★ r293（P4 · 图标第二批）：🧠 → 矢量（IcHistory）
                Icon(IcHistory, contentDescription = null, modifier = Modifier.size(20.dp).a11yDecorative(), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(Neph.spacing.space2))
                Text("记忆 · ${memLabel(name)}", style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
                Text(
                    if (expanded) "收起 ▾" else "展开 ▸",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
            }
            Spacer(Modifier.height(Neph.spacing.space2))

            if (name == "memory_search") {
                Text("查询：「${args?.optString("query").orEmpty()}」", style = Neph.type.body)
                val lines = hitLines(out)
                if (lines.isEmpty()) {
                    Text("（没有命中）", style = Neph.type.label, color = Neph.colors.muted, modifier = Modifier.padding(top = Neph.spacing.space1))
                } else {
                    val show = if (expanded) lines else lines.take(4)
                    show.forEach { h -> Text("▪ $h", style = Neph.type.body, modifier = Modifier.padding(top = Neph.spacing.space1)) }
                    if (!expanded && lines.size > show.size) {
                        Text("…还有 ${lines.size - show.size} 条（点「展开」看全部）", style = Neph.type.label, color = Neph.colors.muted, modifier = Modifier.padding(top = Neph.spacing.space1))
                    }
                }
            } else {
                // 主体 = 这条记忆的正文（优先参数里的 content，其次库里那条，最后取输出首行）
                val content = args?.optString("content").orEmpty().trim()
                    .ifBlank { mem?.content.orEmpty().trim() }
                    .ifBlank { out.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim() }
                if (content.isNotBlank()) {
                    Text(
                        if (expanded || content.length <= 140) content else content.take(140) + "…",
                        style = Neph.type.body,
                    )
                }
                // 结果摘要（写入/更新/删除都有一句「已记下 / 已更新 / 已删除 …」）
                val summary = out.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim()
                if (summary.isNotBlank() && summary != content) {
                    Text(summary, style = Neph.type.label, color = Neph.colors.muted, modifier = Modifier.padding(top = Neph.spacing.space1))
                }
                if (expanded && out.isNotBlank()) {
                    HorizontalDivider(Modifier.padding(vertical = Neph.spacing.space2))
                    SelectionContainer {
                        Text(
                            out, fontFamily = FontFamily.Monospace, style = Neph.type.body,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
                        )
                    }
                }
            }

            Spacer(Modifier.height(Neph.spacing.space1))
            // ★ 出处标注：内容 ｜ 归属 ｜ 可见 ｜ 时间（★ 与记忆管理页 `MemoryUi` 同口径）
            //   检索类：结果集没有单一归属/可见 ⇒ 报「命中 N 条」（每条命中的范围已在行内〔〕标出）
            Text(
                if (name == "memory_search") "命中 ${hitLines(out).size} 条 ｜ ${fmtClock(time)}"
                else "归属: ${owner ?: "当前人格"} ｜ 可见: ${scope ?: "-"} ｜ ${fmtClock(time)}",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }
}

// ─────────────────────────────────────────────────────────────
// ③ 表格卡
// ─────────────────────────────────────────────────────────────

internal class MdTable(val header: List<String>, val rows: List<List<String>>)

private fun isTableSep(s: String): Boolean {
    if (!s.contains('-')) return false
    val t = s.trim().trim('|').trim()
    if (t.isEmpty()) return false
    return t.all { it == '-' || it == ':' || it == '|' || it == ' ' }
}

private fun splitRow(line: String): List<String> {
    var t = line.trim()
    if (t.startsWith("|")) t = t.substring(1)
    if (t.endsWith("|")) t = t.dropLast(1)
    return t.split('|').map { it.trim() }
}

private fun normalizeRow(r: List<String>, n: Int): List<String> =
    if (r.size >= n) r.take(n) else r + List(n - r.size) { "" }

/** 从一段文本里抽出第一个 markdown 表（表头 ＋ 分隔行 ＋ 若干数据行）；抽不到返回 null */
internal fun extractTable(s: String): MdTable? {
    if (s.isBlank()) return null
    val lines = s.lines()
    for (i in 0 until lines.size - 1) {
        val h = lines[i].trim()
        if (!h.contains('|')) continue
        if (!isTableSep(lines[i + 1].trim())) continue
        val header = splitRow(h)
        if (header.size < 2) continue
        val rows = mutableListOf<List<String>>()
        var j = i + 2
        while (j < lines.size && lines[j].isNotBlank() && lines[j].contains('|')) {
            rows += normalizeRow(splitRow(lines[j]), header.size)
            j++
        }
        if (rows.isNotEmpty()) return MdTable(header, rows)
    }
    return null
}

@Composable
private fun TableCard(name: String, output: String, expanded: Boolean, onToggle: () -> Unit) {
    val t = remember(output) { extractTable(output) } ?: return
    val clip = LocalClipboardManager.current
    val maxRows = if (expanded) t.rows.size else 6
    GlassRow(
        color = cardColor(),
        shape = MaterialTheme.shapes.medium,
        // ★ r231：表格卡展开/收起 = 高度动画 150ms
        modifier = Modifier.fillMaxWidth().motionSize(),
    ) {
        Column(Modifier.padding(Neph.spacing.space3)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text("表格 · $name", style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
                Text(
                    "复制", style = Neph.type.body, color = Neph.colors.primary,
                    // ★★ r239：读得出「复制」
                    modifier = Modifier.a11yRoleButton()
                        // ★ 48dp 是触达尺寸（不是间距 token），内边距走 space2 / space3
                        .clickable { clip.setText(AnnotatedString(output)) }.heightIn(min = 48.dp)
                        .padding(horizontal = Neph.spacing.space2, vertical = Neph.spacing.space3),
                )
                Text(
                    if (expanded) "收起 ▾" else "展开 ▸",
                    style = Neph.type.body, color = Neph.colors.primary,
                    modifier = Modifier.a11yRoleButton(if (expanded) "已展开" else "已收起").clickable { onToggle() }
                        .heightIn(min = 48.dp).padding(vertical = Neph.spacing.space3),
                )
            }
            Spacer(Modifier.height(Neph.spacing.space2))
            // ★ 列对齐：等宽列（weight=1f），表头加粗 + 分隔线
            Row(Modifier.fillMaxWidth().padding(vertical = Neph.spacing.space1)) {
                t.header.forEach { c ->
                    Text(
                        c, modifier = Modifier.weight(1f).padding(horizontal = Neph.spacing.space1),
                        style = Neph.type.bodyStrong, maxLines = 3,
                    )
                }
            }
            HorizontalDivider()
            t.rows.take(maxRows).forEach { r ->
                Row(Modifier.fillMaxWidth().padding(vertical = Neph.spacing.space1)) {
                    r.forEach { c ->
                        Text(
                            c, modifier = Modifier.weight(1f).padding(horizontal = Neph.spacing.space1),
                            style = Neph.type.body, color = Neph.colors.text, maxLines = 3,
                        )
                    }
                }
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            }
            if (t.rows.size > maxRows) {
                Text(
                    "…还有 ${t.rows.size - maxRows} 行（点「展开」看全部）",
                    style = Neph.type.label, color = Neph.colors.muted,
                    modifier = Modifier.padding(top = Neph.spacing.space2),
                )
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────
// ② 许可 / 审批卡（★ 仍然显眼 —— 这是安全信息，✗ 不许收小）
// ─────────────────────────────────────────────────────────────

private val PERM_MARKERS = listOf(
    "本次被跳过", "未授权", "被拒", "只许本 App 主进程", "每次问·", "内联确认卡", "许可表",
    "出厂默认=禁止", "禁止（默认", "权限不足", "denied", "forbidden",
)

/** 这段工具输出是不是「许可 / 审批」类（⇒ 必须仍然显眼，✗ 不许被收成小药丸） */
internal fun isPermNotice(out: String): Boolean =
    out.isNotBlank() && PERM_MARKERS.any { out.contains(it) }

@Composable
private fun PermNoticeCard(name: String, cmd: String, result: ExecTool.Result?) {
    val out = result?.output.orEmpty()
    val on = MaterialTheme.colorScheme.onErrorContainer
    GlassRow(
        color = MaterialTheme.colorScheme.errorContainer,
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(Neph.spacing.space3)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                // ★★ r239：纯装饰（后面的「许可 · <名>」已说明）⇒ 读屏跳过
                // ★★ r293（P4 · 图标第二批）：🔒 → 矢量（Icons.Default.Lock）
                Icon(Icons.Default.Lock, contentDescription = null, modifier = Modifier.size(20.dp).a11yDecorative(), tint = Neph.colors.danger)
                Spacer(Modifier.width(Neph.spacing.space2))
                Text("许可 · $name", style = Neph.type.bodyStrong, color = on)
            }
            Spacer(Modifier.height(Neph.spacing.space1))
            Text(
                out.ifBlank { if (result == null) "执行中…" else "（无输出）" },
                style = Neph.type.body, color = on,
            )
            val arg = cmd.trim()
            if (arg.isNotEmpty() && arg != "{}" && arg != "{ }" && arg != "null") {
                Text("参数 = $arg", style = Neph.type.label, color = on, modifier = Modifier.padding(top = Neph.spacing.space1))
            }
        }
    }
}

// ─────────────────────────────────────────────────────────────
// 小工具
// ─────────────────────────────────────────────────────────────

/** ★ 耗时一律「X.X 秒」（给机器看的 ms 不进 UI ✗） */
private fun fmtSec(ms: Long): String = "%.1f".format(java.util.Locale.US, ms / 1000.0)

/** 时间（与记忆管理页 `MemoryUi.timeText` 同格式）；0/未知 ⇒ "-" */
private fun fmtClock(at: Long): String = if (at <= 0) "-" else MemoryUi.timeText(at)
