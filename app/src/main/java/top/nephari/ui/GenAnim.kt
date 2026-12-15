package top.nephari.ui

import android.database.ContentObserver
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import top.nephari.ChatStyle
import top.nephari.Prefs
import top.nephari.engine.AgentEvent
import kotlin.math.ceil

/**
 * ★★ r218（乙-27）· 对话返回体验三件套 —— **等待期预感 / 流式打磨 / 预渲染过渡**
 *
 * 口径（开工单）：
 *   · ★ 阶段状态**必须有事实依据**（来自引擎事件）：在想 → 在跑工具（带工具名）→ 在写 → 完成
 *     ✗ 不是随机翻转；✗ 不编造
 *   · ★ 骨架占位按「上一条同类回复的形状」放**低承诺占位** —— 灰条／呼吸
 *     ★ **一眼看出是占位**（✗ 不假装有内容）
 *   · ★ 尊重系统「减少动画 / 无障碍」：关了 ⇒ **降级为直接显示**（✗ 硬加动画）
 *   · ★ 快就快：<150ms 的切换 **不闪骨架**（见 [WaitingGate]）
 *   · ✗ 不拖慢主链路：动画只做补间，✗ 不阻塞渲染 / 网络
 */

/**
 * ★ 等待期的「阶段」—— **全部由引擎事件驱动**（[stageOf] 是唯一映射处）
 *
 * 事实来源（`engine/AgentEngine.kt`）：
 *   · `AgentEvent.Thinking`       ⇒ 在想…      （每轮进入「等模型」时，引擎抛）
 *   · `AgentEvent.ToolStarted`    ⇒ 在跑工具 · <工具名>
 *   · `AgentEvent.ToolFinished`   ⇒ 回到「在想…」（结果回给模型，下一轮又要等）
 *   · `AgentEvent.AssistantChunk` ⇒ 在写…
 *   · `AgentEvent.AssistantDone`  ⇒ 完成（短暂显示后自收）
 *   · `AgentEvent.Failed`         ⇒ 收掉（错误交给消息流里的 Error 条如实说）
 */
enum class GenStage(val label: String) {
    IDLE(""),
    THINKING("在想…"),
    TOOL("在跑工具"),
    WRITING("在写…"),
    DONE("完成"),
}

/** ★ 引擎事件 ⇒ 阶段（**唯一映射处**）；null = 这个事件不改变阶段 */
fun stageOf(e: AgentEvent): Pair<GenStage, String>? = when (e) {
    is AgentEvent.Thinking -> GenStage.THINKING to ""
    is AgentEvent.ToolStarted -> GenStage.TOOL to e.name
    is AgentEvent.ToolFinished -> GenStage.THINKING to ""
    is AgentEvent.AssistantChunk -> GenStage.WRITING to ""
    is AgentEvent.AssistantDone -> GenStage.DONE to ""
    is AgentEvent.Failed -> GenStage.IDLE to ""
    // ★★ 2026-12-04：按了停止 ⇒ 阶段立刻收掉（✗ 不留「正在生成」挂着）
    is AgentEvent.Cancelled -> GenStage.IDLE to ""
    else -> null
}

/**
 * ★★ 测试/驱动总线（r218）—— **只给验收钩子用**：把合成的 [AgentEvent] 送进**聊天页真渲染**那条路。
 *   聊天页是唯一消费者（`ChatScreen` 的第二个 collector）⇒ 与真模型事件**同一条 UI 路**。
 *   ⚠️ 不是旁路：事件类型与处理函数与真路径完全相同（只是来源是钩子而非网络）。
 */
object UiAnimBus {
    private val _events = MutableSharedFlow<AgentEvent>(extraBufferCapacity = 512)
    val events = _events.asSharedFlow()

    /** ★ 验收用：本次驱动开始的时间（UI 侧算「首字/完成」相对它多少 ms —— 判据⑥「不拖慢」） */
    @Volatile var t0: Long = 0L

    fun emit(e: AgentEvent) { _events.tryEmit(e) }
}

/**
 * ★★ 「对话样式」当前生效态（Compose 状态）
 *   同 `InputBarUiState`：持久化归 [Prefs]，**当前生效**归这里；切的时候两个一起写 ✓
 *   `revision` = 人格头像在别处改了、这一页要重读时的失效触发器。
 */
object ChatUiState {
    var style: ChatStyle by mutableStateOf(
        runCatching { Prefs.chatStyle }.getOrDefault(ChatStyle.AVATAR_BUBBLE)
    )
        private set

    /** ★ 失效触发器：人格头像改了 ⇒ +1 ⇒ 聊天页重读头像（判据⑨「改完立刻生效」） */
    var revision: Int by mutableStateOf(0)
        private set

    fun set(s: ChatStyle) { Prefs.chatStyle = s; style = s }

    fun bump() { revision++ }
}

/**
 * ★ 系统「减少动画 / 无障碍」开关（实时跟随）
 *
 * 判据：`Settings.Global.ANIMATOR_DURATION_SCALE == 0`（开发者选项动画时长关掉 / 无障碍「移除动画」）
 * ⇒ 一律**降级为直接显示**（✗ 不加补间）。挂 ContentObserver ⇒ 真机上现改立刻生效（不重启）。
 */
@Composable
fun rememberReduceMotion(): Boolean {
    val ctx = LocalContext.current
    var reduce by remember {
        mutableStateOf(
            runCatching {
                Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
            }.getOrDefault(1f) == 0f
        )
    }
    DisposableEffect(ctx) {
        val obs = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) {
                reduce = runCatching {
                    Settings.Global.getFloat(ctx.contentResolver, Settings.Global.ANIMATOR_DURATION_SCALE, 1f)
                }.getOrDefault(1f) == 0f
            }
        }
        runCatching {
            ctx.contentResolver.registerContentObserver(
                Settings.Global.getUriFor(Settings.Global.ANIMATOR_DURATION_SCALE), false, obs,
            )
        }
        onDispose { runCatching { ctx.contentResolver.unregisterContentObserver(obs) } }
    }
    return reduce
}

/** ★ 阶段条（贴着输入框上方那行状态小字）—— 文案**直接来自引擎事件**（原文） */
@Composable
fun StageBanner(stage: GenStage, tool: String, modifier: Modifier = Modifier) {
    if (stage == GenStage.IDLE) return
    val reduce = rememberReduceMotion()
    val text = when (stage) {
        GenStage.TOOL -> "${stage.label} · ${tool.ifBlank { "工具" }}"
        else -> stage.label
    }
    val dot = when (stage) {
        GenStage.DONE -> MaterialTheme.colorScheme.primary
        GenStage.TOOL -> MaterialTheme.colorScheme.tertiary
        else -> MaterialTheme.colorScheme.primary
    }
    // 呼吸点：不是「完成」且动画开着才闪（关动画 ⇒ 静止实心点，阶段照样看得见 ✓）
    val alpha = if (reduce || stage == GenStage.DONE) 1f else breathAlpha()
    Row(
        modifier
            .fillMaxWidth()
            .padding(start = 12.dp, top = 4.dp, bottom = 4.dp)
            // ★★ r239（乙-50 · A10）：阶段条是**动态内容** ⇒ **礼貌**公告（等空闲再念，✗ 不抢话）
            .a11yLivePolite(),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // ★ 呼吸点 = 纯装饰（读屏跳过）
        Box(Modifier.size(6.dp).alpha(alpha).clip(CircleShape).a11yDecorative().background(dot))
        Spacer(Modifier.width(8.dp))
        Text(text, style = Neph.type.label, color = Neph.colors.muted)
    }
}

@Composable
private fun breathAlpha(): Float = 1f // 静态阶段点：状态由文案表达，不做无因果呼吸。

/**
 * ★★ 骨架占位（低承诺）—— **一眼看出是占位**：
 *   · 只有几条**灰条**（无文字、无「假装的内容」）；条宽参差，像上一段回复的行形状
 *   · 明确标「占位（还没内容 · 只是形状预告）」⇒ ✗ 绝不让人误以为是真内容
 *   · 呼吸（0.30↔0.62）；关动画 ⇒ 定值（仍是灰条，仍一眼是占位 ✓）
 */
@Composable
fun SkeletonBubble(lines: Int, modifier: Modifier = Modifier) {
    val reduce = rememberReduceMotion()
    val n = lines.coerceIn(1, 6)
    val widths = listOf(0.94f, 0.80f, 0.88f, 0.62f, 0.90f, 0.52f)
    val a = if (reduce) 0.42f else breatheSkeleton()
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
        Box(
            Modifier
                .widthIn(max = 320.dp)
                .clip(MaterialTheme.shapes.large)
                .background(MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.35f))
                .padding(12.dp),
        ) {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    "占位（还没内容 · 只是形状预告）", style = Neph.type.label,
                    color = Neph.colors.muted,
                )
                repeat(n) { i ->
                    // ★★ r239：骨架灰条 = 纯装饰（上面那句「占位」才是给读屏的信息）
                    Box(
                        Modifier
                            .fillMaxWidth(widths[i % widths.size])
                            .height(9.dp)
                            .alpha(a)
                            .clip(MaterialTheme.shapes.small)
                            .a11yDecorative()
                            .background(MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.22f)),
                    )
                }
            }
        }
    }
}

@Composable
private fun breatheSkeleton(): Float = 0.42f // 占位保持静止，真正出现/消失仍走 WaitingGate。

/** ★ 光标（在写时末尾闪一下）—— inline 内容塞进文本流 ⇒ 布局稳定（✗ 不因闪而抖） */
@Composable
fun TypingCursor() {
    val reduce = rememberReduceMotion()
    val a = if (reduce) 1f else blinkAlpha()
    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.BottomStart) {
        Box(
            Modifier
                .width(7.dp)
                .height(14.dp)
                .alpha(a)
                .clip(MaterialTheme.shapes.extraSmall)
                // ★★ r239：打字光标 = 纯装饰（读屏跳过）
                .a11yDecorative()
                .background(MaterialTheme.colorScheme.primary),
        )
    }
}

@Composable
private fun blinkAlpha(): Float {
    val t = rememberInfiniteTransition(label = "cursorBlink")
    val a by t.animateFloat(
        initialValue = 0.15f, targetValue = 1f,
        // 光标节律，不是页面过渡；减少动画时静止。
        animationSpec = infiniteRepeatable(tween(480, easing = Motion.Easing), RepeatMode.Reverse),
        label = "cursorAlpha",
    )
    return a
}

/**
 * ★ 流式文本（带光标）：**文字先到先显示** —— 文本原样渲染，光标只是尾部一个 inline 内容。
 *   · `streaming=true` ⇒ 末尾挂 [TypingCursor]；`false` ⇒ **光标收掉**（判据②）
 *   · ✗ 不为动画缓冲：不做任何节流/排队，传进来多少画多少
 */
@Composable
fun StreamingText(
    text: String,
    streaming: Boolean,
    modifier: Modifier = Modifier,
    fontSize: TextUnit = Neph.type.body.fontSize,
    color: Color = Neph.colors.text,
) {
    val inline = remember(streaming, fontSize) {
        if (streaming) {
            mapOf(
                "cursor" to InlineTextContent(
                    Placeholder(
                        width = 9.sp,
                        height = (fontSize.value + 3).sp,
                        placeholderVerticalAlign = PlaceholderVerticalAlign.TextBottom,
                    ),
                ) { TypingCursor() }
            )
        } else emptyMap()
    }
    val annotated: AnnotatedString = remember(text, streaming) {
        buildAnnotatedString {
            append(text)
            if (streaming) appendInlineContent("cursor")
        }
    }
    Text(annotated, modifier = modifier, style = Neph.type.body, fontSize = fontSize, color = color, inlineContent = inline)
}

/**
 * ★ 「上一条同类回复的形状」⇒ 骨架行数（判据①：骨架形状跟着上一条走）
 *   估法：真实换行数 ∪ 按每行约 22 字折算（中文一屏约 22~24 字/行）——
 *   只用来定**条数**（形状预告），✗ 不冒充实内容
 */
fun estReplyLines(text: String): Int {
    if (text.isBlank()) return 3          // 没有上一条 ⇒ 中性默认
    val byNewline = text.count { it == '\n' } + 1
    val byWidth = ceil(text.length / 22.0).toInt()
    return maxOf(byNewline, byWidth).coerceIn(1, 6)
}

/**
 * ★ 「等待中」的空壳（骨架 ＋ 说明）—— WaitingGate 的 content
 */
@Composable
fun WaitingBlock(lines: Int, modifier: Modifier = Modifier) {
    Column(modifier.fillMaxWidth()) {
        SkeletonBubble(lines)
    }
}

/**
 * ★★ 预渲染过渡闸（判据③/③b/④）
 *   · 快就快：**延迟 150ms 才显示**骨架 —— 首字比它快 ⇒ 骨架**一次都不闪**（✗ 不硬加动画）
 *   · 动画开：`AnimatedVisibility`（淡入 + 轻微上移）；减少动画：**直接显示**（✗ 无补间）
 *   · 切到真内容：淡出 120ms；减少动画 ⇒ 直接切换
 *
 * @param onShown 骨架真正显示出来时回调（验收日志用：「骨架显示了」）
 */
@Composable
fun WaitingGate(
    waiting: Boolean,
    onShown: () -> Unit = {},
    content: @Composable (Boolean) -> Unit,
) {
    val reduce = rememberReduceMotion()
    var armed by remember { mutableStateOf(false) }
    LaunchedEffect(waiting) {
        if (waiting) {
            armed = false
            delay(150)                     // ★ 150ms 内出现真内容 ⇒ 骨架不显示
            armed = true
            onShown()
        } else {
            armed = false
        }
    }
    val visible = waiting && armed
    if (reduce) {
        if (visible) content(reduce)       // ★ 减少动画 ⇒ 直接显示
    } else {
        AnimatedVisibility(
            visible = visible,
            enter = fadeIn(tween(Motion.DUR_BASE, easing = Motion.Easing)) + slideInVertically(tween(Motion.DUR_BASE, easing = Motion.Easing)) { it / 6 },
            exit = fadeOut(tween(Motion.DUR_EXIT, easing = Motion.Easing)),
        ) { content(reduce) }
    }
}
