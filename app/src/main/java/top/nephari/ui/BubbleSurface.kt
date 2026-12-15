package top.nephari.ui

import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified

/**
 * ★★ 2026-12-05：**发言气泡的统一容器**（聊天页 · 酒馆页共用同一套视觉）。
 *
 * 来历：酒馆 v2 起初自己画了一套气泡，作者一句「气泡什么的可以参照聊天嘛」——
 * 于是把聊天页 `Bubble` 里那层**纯视觉**（`Surface` + 配色 + 大圆角 + 最大宽度）抽到这里，
 * 两边都走它。以后调圆角 / 宽度 / 底色**只改这一处**，别再各画一套长得像的。
 *
 * 只管「长什么样」，不管交互：长按菜单、流式光标、收藏、分支切换都留在各自页面。
 */

// ── 宽度断点（★ 破除 320dp 死值的自适应口径）────────────────────────
/** 屏宽 ≥ 此值按「宽屏 / 平板」处理（与 Material 窗口宽度断点同口径） */
private val WideScreenBreakpoint: Dp = 600.dp

/** 手机上气泡的宽度上限：一句话不被拉成满屏，但比 320dp 宽裕 */
private val BubbleMaxPhone: Dp = 420.dp

/** 宽屏 / 平板下气泡的宽度上限：约 40–56 个汉字一行，长段落不来回甩眼 */
private val BubbleMaxWide: Dp = 560.dp

/** 气泡占屏宽的比例（剩下的留给头像、左右页边距） */
private const val BubbleScreenRatio: Float = 0.85f

/**
 * 调用方**不传** `maxWidth` 的哨兵值 ⇒ 走自适应计算。
 * ★ 用 `Dp.Unspecified` 而不是另开重载，`maxWidth: Dp` 的签名与位置/命名调用口径原样不动；
 *   显式传了宽度（含老的 320.dp）的调用方行为**完全不变**。
 */
private val BubbleAutoWidth: Dp = Dp.Unspecified

/**
 * 按屏宽算气泡的最大宽度：
 * ```
 * 手机（< 600dp）   ⇒ min(屏宽 × 85%, 420dp)
 * 宽屏 / 平板（≥ 600dp）⇒ min(屏宽 × 85%, 560dp)
 * ```
 * ★ 老逻辑是恒定 `320.dp`（宽屏右侧一大片空白）；现在窄屏比 320dp 略宽裕、
 *   宽屏最高吃到 560dp，同时始终不超过屏宽 85%（不会顶到屏幕边缘）。
 */
@Composable
@ReadOnlyComposable
private fun bubbleAutoMaxWidth(): Dp {
    val screenW = LocalConfiguration.current.screenWidthDp.dp
    val cap = if (screenW >= WideScreenBreakpoint) BubbleMaxWide else BubbleMaxPhone
    return (screenW * BubbleScreenRatio).coerceAtMost(cap)
}

@Composable
fun BubbleSurface(
    mine: Boolean,
    modifier: Modifier = Modifier,
    /** ★ 不传 ⇒ 按屏宽自适应；显式传 Dp（含老代码的 320.dp）⇒ 照旧生效 */
    maxWidth: Dp = BubbleAutoWidth,
    color: Color = if (mine) Neph.colors.primaryContainer else Neph.colors.surface,
    content: @Composable () -> Unit,
) {
    val limit = if (maxWidth.isSpecified) maxWidth else bubbleAutoMaxWidth()
    Surface(
        color = color,
        shape = MaterialTheme.shapes.large,
        modifier = modifier.widthIn(max = limit),
    ) { content() }
}
