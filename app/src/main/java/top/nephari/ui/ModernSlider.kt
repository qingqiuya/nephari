package top.nephari.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.progressBarRangeInfo
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.setProgress
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.TextLayoutResult
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

/**
 * ★★ 拇指**填充色** —— ★ **集中取值处**（作者还在翻别的设计，回头微调只改这一处）。
 * ★★ r260（乙-64 · 对齐系统「显示与亮度」亮度滑杆）：**高对比白圆**（系统就是白圆＋主题色条）。
 *   取法：白圆本体用 `Color.White`；为在**浅底/未选段**上也看得出边界，
 *   在圆底垫一层极淡的`onSurface`半透明「软边」（半径 +1dp，✗ 不是 blur / ✗ 不是大阴影 ⇒ 不拖累帧率）。
 */
@Composable
fun thumbFill(): Color = Neph.colors.surfaceElevated

/** ★★ r235 起：形态基准值 —— **越界判据的口径就这几处**（✗ 别再散写数字）
 *  ★★ r260 调形：**条高 ≥ 圆头直径**（对齐系统亮度滑杆 ⇒ 圆头被「吞」进条里，四周留 ~3dp 包边） */
private val TRACK_BASE_H = 34.dp      // 轨道静止高（按下 38dp ⇒ 与拇指同比微胀）
private val TRACK_PRESS_H = 38.dp
/** ★★ r278（作者 2026-09-29 19:27 改口径）：**纯胶囊** —— **去掉细线、去掉圆头**。
 *   位置 ＝「已选段(主题色) / 未选段(浅色)」的**交界**；数值改走**文字**（拖动气泡 ＋ 行标签）。
 *   ⇒ ✗ 无圆头、✗ 无白线、✗ 无内缩（没有指示物要收进条内 ⇒ 两端不再留白）。 */

/**
 * ★★ r260（乙-64 · 滑杆「不跟手」真修 ＋ 圆头包裹）：**厚轨道（胶囊）把白圆头包在里面**。
 *
 * ★★ 真因（真机 + 插桩日志实证，见 内部设计文档）：
 *   · 拖动期间 `onValueChange` 被调用 **234 次**（值确实一路算到终点），但 **composition 一次都不跑**
 *     （`PctSlider compose` = 0；draw 每帧都在跑，但 `frac` 一直是旧值）⇒ **UI 不跟手**；
 *   · 根因 = 本组件的 `pointerInput(enabled, valueRange)` **key 不变 ⇒ 手势协程不重启**，
 *     于是它一直握着**首次组合时那支 `onValueChange` lambda**；
 *     而调用方 `PctSlider` 用 `remember(value){…}` ⇒ **value 一变就换了一个新的 state 对象**，
 *     composition 读的是**新**的，手势却往**旧的（已死）**里写 ⇒ 写不进画面，只有松手 `onCommit` 用旧 state 的终值提交。
 *     （⇒ 表现：**改过一次值之后，那个滑杆就再也不跟手，松手才跳一下**。）
 *   · ★ 修法：① 手势永远用**最新**回调 —— `rememberUpdatedState` ＋ **key 收窄为 `enabled`**；
 *             ② 调用方 `local` 改成 **只初始化一次**（详见 `ThemeScreen.PctSlider`）。
 *
 * ★ 形态（r260 定稿，对齐系统亮度滑杆）：
 *  · 轨道：★ **厚胶囊 32dp、全圆角**；已选段 = `primary`（**包住圆头左侧** ⇒ 一眼看出进度）、未选段 = `surfaceVariant`
 *  · 圆头：★ **高对比白圆 26dp**（✗ 竖直/胶囊头 ✗），★ **被条包住、四周留 ~3dp**、上下都不超出轨道
 *  · 按下/拖动：★ **整体略微膨胀**（轨道 32→36dp、圆头 26→28dp）⇒ 圆头**始终不顶出轨道**、四周仍有包边
 *  · 触达区：组件高 **56dp**；颜色**全走 `colorScheme`**（✗ 一个色都不写死）⇒ 换主题/亮暗自动跟
 *  · 拖动时圆头上方浮出**数值气泡**（松手 0.8s 淡出，非常驻；★ 文本只在其**字面变化时**才重新排版 ⇒ ✗ 不逐帧 measure）
 *
 * ★★ r235（乙-46）：**两端也包住圆头** —— 定位留白 = **拇指半径**（随动画半径走）
 *   ⇒ 0% 时拇指**左缘恰好贴轨道左端**、100% 时右缘贴右端，**永不越界** ✓（本棒保留、未改坏）
 *
 * 拖动只回调 [onValueChange]（调用方用本地 state 跟手），松手回调 [onValueChangeFinished] 一次。
 */
@Composable
fun ModernSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    onValueChangeFinished: (() -> Unit)? = null,
    valueFormatter: (Float) -> String = { it.roundToInt().toString() },
) {
    val cs = MaterialTheme.colorScheme
    val active = cs.primary            // 已选段（主题色实心）
    val inactive = cs.surfaceVariant   // 未选段（浅灰）
    val bubbleBg = cs.primary
    val bubbleFg = cs.onPrimary

    var dragging by remember { mutableStateOf(false) }
    var bubbleHeld by remember { mutableStateOf(false) }
    // 松手后气泡再停留 0.8s 才淡出
    LaunchedEffect(dragging) {
        if (dragging) bubbleHeld = true
        else if (bubbleHeld) { delay(800); bubbleHeld = false }
    }
    val reduce = rememberReduceMotion()
    val bubbleAlpha by animateFloatAsState(if (bubbleHeld) 1f else 0f, tween(if (reduce) 0 else Motion.DUR_FAST, easing = Motion.Easing), label = "ms_bubble")
    // ★ 按下/拖动：轨道与圆头**一起膨胀**（✗ 只放大圆头会顶出轨道）
    val trackH by animateFloatAsState(
        if (dragging) TRACK_PRESS_H.value else TRACK_BASE_H.value, tween(if (reduce) 0 else Motion.DUR_FAST, easing = Motion.Easing), label = "ms_track"
    )

    // ★★ r260 真修①：手势块永远读**最新**的回调/区间 —— ✗ 不再吃首次组合里那支已失效的 lambda
    //   （`pointerInput` 的 key 只留 `enabled` ⇒ ✗ 不再随 valueRange/局部 state 变化而重启/失效）
    val curOnValueChange by rememberUpdatedState(onValueChange)
    val curOnFinished by rememberUpdatedState(onValueChangeFinished)
    val curRange by rememberUpdatedState(valueRange)

    val tm = rememberTextMeasurer()
    val span = (valueRange.endInclusive - valueRange.start).takeIf { it != 0f } ?: 1f
    val frac = ((value - valueRange.start) / span).coerceIn(0f, 1f)

    // ★★ r260 顺手掐掉一处逐帧开销：气泡文本**只在字面变化时**排版一次（✗ 不再在 draw 里每帧 measure）
    val bubbleLabel = valueFormatter(value)
    val bubbleStyle = Neph.type.labelStrong.copy(color = bubbleFg)
    val bubbleLayout: TextLayoutResult? = remember(bubbleLabel, bubbleStyle) {
        tm.measure(
            AnnotatedString(bubbleLabel),
            style = bubbleStyle,
        )
    }

    Canvas(
        modifier
            .fillMaxWidth()
            .height(56.dp)                       // ★ 触达区 ≥44dp（视觉 32dp 厚轨道，手感区更大）
            // ★★ r239（乙-50 · A10）：自定义组件补语义 —— 报得出「是什么（滑杆）＋ 当前值」
            .semantics {
                stateDescription = valueFormatter(value)
                progressBarRangeInfo = ProgressBarRangeInfo(current = value, range = valueRange)
                if (enabled) {
                    setProgress { target ->
                        onValueChange(target.coerceIn(valueRange.start, valueRange.endInclusive))
                        true
                    }
                }
            }
            .pointerInput(enabled) {             // ★★ r260：key 收窄 ⇒ 手势块稳定，内部读 latest 回调
                if (!enabled) return@pointerInput
                awaitEachGesture {
                    val down = awaitFirstDown(requireUnconsumed = false)
                    down.consume()
                    // ★ r235：定位留白 = 拇指半径（两端各半个拇指）⇒ 与绘制口径一致
                    //   ★ r260：再加软边厚度 ⇒ 含软边的完整圆头也不出条
                    // ★★ r277：与绘制侧同一口径 —— 用**按下时的线宽**算留白 ⇒ 细线（含加粗）都不出条端
                    // ★★ r278：纯胶囊 ⇒ 全程可用，两端不再内缩
                    val usable = size.width.toFloat().coerceAtLeast(1f)
                    fun apply(x: Float) {
                        val range = curRange
                        val sp = (range.endInclusive - range.start).takeIf { it != 0f } ?: 1f
                        val f = (x / usable).coerceIn(0f, 1f)
                        curOnValueChange(range.start + f * sp)
                    }
                    dragging = true
                    apply(down.position.x)                       // 按下即定位（点按也能跳）
                    while (true) {
                        val ev = awaitPointerEvent()
                        val ch = ev.changes.firstOrNull { it.id == down.id } ?: break
                        if (!ch.pressed) { apply(ch.position.x); break }   // ★ 松手那一帧也定位一次（终点更准）
                        ch.consume()
                        apply(ch.position.x)
                    }
                    dragging = false
                    curOnFinished?.invoke()
                }
            }
    ) {
        val w = size.width
        val cy = size.height / 2f
        val th = trackH.dp.toPx()
        val half = th / 2f
        // ★★ r278：纯胶囊 —— 交界即位置；两端不再内缩
        val thumbX = (frac * w).coerceIn(0f, w)

        // ① 轨道：★ 厚胶囊（全圆角）—— 未选段铺满整条
        val cr = CornerRadius(half, half)
        drawRoundRect(inactive, Offset(0f, cy - half), Size(w, th), cr)
        // ★★ r263：给「条」补一道极淡描边 —— ★ 浅色主题下未选段几乎和背景同色 ⇒ 看不出"条"⇒ 才会觉得圆头没被包住
        //   （描边内缩半像素 ⇒ ✗ 不被画布边缘裁掉）
        val strokeHalf = 0.5.dp.toPx()
        drawRoundRect(
            color = cs.onSurface.copy(alpha = 0.13f),
            topLeft = Offset(strokeHalf, cy - half + strokeHalf),
            size = Size((w - 2 * strokeHalf).coerceAtLeast(0f), (th - 2 * strokeHalf).coerceAtLeast(0f)),
            cornerRadius = cr,
            style = Stroke(width = 1.dp.toPx()),
        )

        // ② 已选段 = primary —— 从最左一直包到**圆头中心**（⇒ 圆头左侧被主题色包住，进度一眼可见）
        drawRoundRect(active, Offset(0f, cy - half), Size(thumbX.coerceAtLeast(0f), th), cr)

        // ③ ★★ r278：**纯胶囊** —— 不再画圆头 / 不再画白线；位置＝②已选段与①未选段的交界。

        // ④ 拖动数值气泡（★ 仅拖动时浮出，非常驻；文本走**预排版**结果）
        if (bubbleAlpha > 0.01f) {
            val layout = bubbleLayout ?: return@Canvas
            val padH = 8.dp.toPx(); val padV = 4.dp.toPx()
            val bw = layout.size.width + padH * 2
            val bh = layout.size.height + padV * 2
            val bx = (thumbX - bw / 2f).coerceIn(0f, (w - bw).coerceAtLeast(0f))
            val by = (cy - half) - 4.dp.toPx() - bh
            drawRoundRect(
                bubbleBg.copy(alpha = bubbleAlpha),
                Offset(bx, by), Size(bw, bh), CornerRadius(bh / 2f, bh / 2f),
            )
            drawText(layout, color = bubbleFg.copy(alpha = bubbleAlpha), topLeft = Offset(bx + padH, by + padV))
        }
    }
}
