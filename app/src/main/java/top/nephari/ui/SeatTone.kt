package top.nephari.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp

/**
 * ★★ 2026-12-05：**座位色** —— 酒馆里每个人的发言气泡用不同底色（作者：「不同的人气泡颜色不一样」）。
 *
 * 为什么不用写死的六色调色板：
 *   · 全 App 的颜色都派生自 `ColorScheme`（主题色 / 动态取色 / 自定义文字色都会变），
 *     写死 hex 换主题时就突然刺眼；
 *   · `tools/check-ui-tokens.py` 也不许出现字面 `Color(0x…)`。
 * 所以只拿 M3 已有的 primary/secondary/tertiary 三族做色相跳档，再用与 `surface` 的
 * 混合比例拉开第 4～6 档 —— 六个座位在深浅两套主题下都能分辨，但都不会刺眼。
 *
 * 两个色各管一件事：
 *   · [SeatTone.mark]  座位标识（座位圆点、发言人名字）—— 当文字用，已过 4.5:1 对比；
 *   · [SeatTone.bubble] 气泡底色 —— 刻意调浅，正文继续走 `RichBody` 的主题色，不用另配正文色。
 */
data class SeatTone(val mark: Color, val bubble: Color)

@Composable
fun seatTone(seatNumber: Int): SeatTone {
    val cs = MaterialTheme.colorScheme
    val i = ((seatNumber - 1) % SEAT_TONES + SEAT_TONES) % SEAT_TONES
    val strong = when (i % 3) {
        0 -> cs.primary
        1 -> cs.secondary
        else -> cs.tertiary
    }
    val container = when (i % 3) {
        0 -> cs.primaryContainer
        1 -> cs.secondaryContainer
        else -> cs.tertiaryContainer
    }
    // 前 3 档保留容器色本身（略压向 surface 以免抢眼），后 3 档混得更淡 ⇒ 同一族里再分一层
    val bubble = if (i < 3) {
        lerp(container, cs.surface, 0.35f)
    } else {
        lerp(container, cs.surface, 0.72f)
    }
    val mark = ThemeColor.ensureContrast(strong, cs.background, 4.5).first
    return SeatTone(mark = mark, bubble = bubble)
}

/** 座位色只准备这么多档（按 6 座取；座位更多时按座位数取模）。 */
private const val SEAT_TONES = 6
