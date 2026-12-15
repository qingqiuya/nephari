package top.nephari.ui

import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.Easing
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.FiniteAnimationSpec
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * ★★ r231（乙-42 · 动效统一）—— **全 App 动效参数的唯一出处**。
 *
 * 作者 2026-09-28 15:27：「加上动效会不会好看点 但是我不太懂」⇒ 定规矩在前（✗ 不许"到处乱加动画"）：
 *  ① ★ **只为"让状态变化看得懂"**：列表进出 / 页面切换 / 按下反馈 / 展开收起。✗ 装饰性动画
 *  ② ★ **时长短**：150~250ms（✗ >300ms 显慢）
 *  ③ ★ **曲线自然**：M3 `FastOutSlowInEasing`（页面切换用 Emphasized 曲线）—— ✗ 不用线性
 *  ④ ★ **必须能被关掉**：一律经 [rememberReduceMotion]（系统「减少动画 / ANIMATOR_DURATION_SCALE=0」）
 *      ⇒ 关了 = **直接切换**（✗ 无补间）
 *  ⑤ ★ **只动便宜属性**：`alpha` / `scale` / `translation`（✗ 不动会触发布局的尺寸）⇒ 保 60fps
 *  ⑥ ★ **一处定义**：下面的常量/曲线/spec 是唯一来源 —— ✗ 各处自由发挥（不许再散落 `tween(180)` 之类）
 *
 * 用法：
 * ```kotlin
 * val reduce = rememberReduceMotion()
 * val a by animateFloatAsState(if (x) 1f else 0f, Motion.spec(), label = "x")
 * ```
 */
object Motion {
    /** 小元素：按下反馈 / 展开收起 */
    const val DUR_FAST = 150

    /** 标准：页面切换 / 列表进出 / 消息出现 / 颜色插值 */
    const val DUR_BASE = 200

    /** 退出：比进入略快（M3 口径） */
    const val DUR_EXIT = 150

    /**
     * ★ r249（乙-60 · 返回统一）：**页面级**「进/出」时长 —— 路由级（Nav3 `NavDisplay`）与
     * 页内级（设置二级 / 记忆三级）**共用这一个**（✗ 不各写一个，见 `ui/BackNav`）。
     */
    const val DUR_NAV = 220

    /** ★ M3 标准曲线（默认） */
    val Easing: Easing = FastOutSlowInEasing

    /** ★ M3 强调曲线（页面切换 / 入场） */
    val Emphasized: Easing = CubicBezierEasing(0.2f, 0f, 0f, 1f)

    /** 通用 spec（默认 200ms ＋ 标准曲线） */
    fun <T> spec(ms: Int = DUR_BASE, easing: Easing = Easing): FiniteAnimationSpec<T> =
        tween(durationMillis = ms, easing = easing)

    /** 新内容进入：淡入 200ms */
    fun enter(): EnterTransition = fadeIn(tween(DUR_BASE, easing = Easing))

    /** 内容退出：淡出 150ms */
    fun exit(): ExitTransition = fadeOut(tween(DUR_EXIT, easing = Easing))
}

/**
 * ★ r231：按下反馈（按钮 / 胶囊 / 圆键）——按住缩到 [pressed]，松开弹回，150ms。
 *
 * 只动 `scale`（graphicsLayer 绘制层，✗ 不触发布局）⇒ 60fps。
 * 用法：
 * ```kotlin
 * val ia = remember { MutableInteractionSource() }
 * Modifier.pressScale(ia).clickable(interactionSource = ia, indication = LocalIndication.current) { … }
 * ```
 * ★ 减少动画开 ⇒ 不缩放（仍能点）。
 */
@Composable
fun Modifier.pressScale(
    interaction: MutableInteractionSource,
    pressed: Float = 0.97f,
): Modifier {
    val reduce = rememberReduceMotion()
    val isPressed by interaction.collectIsPressedAsState()
    val s by animateFloatAsState(
        targetValue = if (isPressed && !reduce) pressed else 1f,
        animationSpec = tween(Motion.DUR_FAST, easing = Motion.Easing),
        label = "pressScale",
    )
    return this.scale(s)
}

/**
 * ★ r231：可展开区（工具药丸 / 记忆卡 / 玻璃预览）——**高度动画 150ms**。
 * ★ 减少动画开 ⇒ 不补间（直接变）。
 */
@Composable
fun Modifier.motionSize(): Modifier {
    val reduce = rememberReduceMotion()
    return if (reduce) this else this.animateContentSize(tween(Motion.DUR_FAST, easing = Motion.Easing))
}

/**
 * ★ r231：新内容「淡入 ＋ 轻微上浮」的唯一实现（消息出现 / 列表项进入）。
 * 返回 0→1 的进度（调用方自己映射到 alpha / translationY）。
 * ★ 只给**刚出现的那一条**用（`appear=true`）⇒ 滚动回来**不重播**。
 */
@Composable
fun rememberAppear(appear: Boolean): Float {
    val reduce = rememberReduceMotion()
    val p = remember { Animatable(0f) }
    LaunchedEffect(appear, reduce) {
        if (appear && !reduce) {
            p.snapTo(0f)
            p.animateTo(1f, tween(Motion.DUR_BASE, easing = Motion.Easing))
        } else {
            p.snapTo(1f)          // ★ 非"新出现"/减少动画 ⇒ 直接到位（✗ 无补间）
        }
    }
    return p.value
}

/**
 * ★ r231：胶囊切换（r216 药丸家族）—— **指示器滑动**（位移 200ms），✗ 不做硬切背景。
 * 用于「多选一」的胶囊组（主题页 亮/暗 等）。等宽布局 ⇒ 指示器用分数定位（✗ 不逐项测量）。
 * ★ 减少动画 ⇒ 指示器直接到位。
 */
@Composable
fun MotionPillSelector(
    options: List<String>,
    selectedIndex: Int,
    onSelect: (Int) -> Unit,
    modifier: Modifier = Modifier,
) {
    val reduce = rememberReduceMotion()
    val cs = MaterialTheme.colorScheme
    val density = LocalDensity.current
    val n = options.size.coerceAtLeast(1)
    var widthPx by remember { mutableIntStateOf(0) }
    var heightPx by remember { mutableIntStateOf(0) }
    val idx = selectedIndex.coerceIn(0, n - 1)
    val slide by animateFloatAsState(
        targetValue = idx.toFloat(),
        animationSpec = tween(if (reduce) 0 else Motion.DUR_BASE, easing = Motion.Easing),
        label = "pillSlide",
    )
    val itemW = with(density) { (widthPx / n).toDp() }
    val itemH = with(density) { heightPx.toDp() }
    Box(
        modifier
            .clip(androidx.compose.foundation.shape.CircleShape)
            .background(cs.surfaceVariant)
            .border(1.dp, cs.outlineVariant, androidx.compose.foundation.shape.CircleShape)
            .padding(4.dp),
    ) {
        Box(Modifier.fillMaxWidth().onSizeChanged { widthPx = it.width; heightPx = it.height }) {
            // 指示器（唯一会动的：位移；✗ 不动尺寸）
            if (widthPx > 0) {
                Box(
                    Modifier
                        .offset { IntOffset((slide * widthPx / n).toInt(), 0) }
                        .width(itemW)
                        .height(itemH)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(cs.secondaryContainer),
                )
            }
            Row(Modifier.fillMaxWidth().selectableGroup()) {
                options.forEachIndexed { i, label ->
                    Box(
                        Modifier
                            .weight(1f)
                            .heightIn(min = 48.dp)
                            .clip(androidx.compose.foundation.shape.CircleShape)
                            .selectable(i == idx, role = Role.RadioButton) { onSelect(i) }
                            .padding(horizontal = 4.dp, vertical = 8.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            label,
                            style = Neph.type.body,
                            fontWeight = if (i == idx) FontWeight.Medium else FontWeight.Normal,
                            color = ThemeColor.ensureContrast(
                                if (i == idx) cs.onSecondaryContainer else cs.onSurfaceVariant,
                                if (i == idx) cs.secondaryContainer else cs.surfaceVariant, 4.5,
                            ).first,
                        )
                    }
                }
            }
        }
    }
}
