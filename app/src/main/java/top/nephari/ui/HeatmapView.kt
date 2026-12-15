package top.nephari.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import top.nephari.data.Heatmap

/**
 * ★★ 2026-12-05：**日历热力图**（用量页）。
 *
 * 画法：一列 = 一周（周一在上、周日在下），一格 = 一天；颜色 0 灰、1~4 由浅到深。
 * ★ 用 Canvas 一格一格画（300 多个小块，不用 300 个 Composable）；
 *   ✗ 不引图表库、✗ 不加第三方依赖。
 * ★ 不做悬浮提示（手机上没 hover）——数据说话靠下面的汇总文字。
 */
@Composable
fun HeatmapView(
    heat: Heatmap,
    modifier: Modifier = Modifier,
    cell: androidx.compose.ui.unit.Dp = 10.dp,
    gap: androidx.compose.ui.unit.Dp = 2.dp,
) {
    val empty = Neph.colors.surfaceSunken
    val base = Neph.colors.primary
    val colors = listOf(
        empty,
        base.copy(alpha = 0.25f),
        base.copy(alpha = 0.45f),
        base.copy(alpha = 0.70f),
        base.copy(alpha = 1.00f),
    )
    val cols = heat.weeks.size
    Column(modifier) {
        Box(Modifier.fillMaxWidth().heightIn(min = 84.dp)) {
            Canvas(
                Modifier
                    .widthIn(max = 700.dp)
                    .height((cell + gap) * 7)
                    .fillMaxWidth(),
            ) {
                val cw = cell.toPx()
                val gp = gap.toPx()
                val step = cw + gp
                // 列太宽时整体靠左；超过可用宽度就按比例缩（手机上 26 周 × 12dp ≈ 312dp，够）
                heat.weeks.forEachIndexed { col, week ->
                    week.forEachIndexed { row, cellData ->
                        val x = col * step
                        val y = row * step
                        val color: Color = when {
                            cellData == null -> Color.Transparent
                            else -> colors[cellData.level.coerceIn(0, 4)]
                        }
                        if (color != Color.Transparent) {
                            drawRoundRect(
                                color = color,
                                topLeft = Offset(x, y),
                                size = Size(cw, cw),
                                cornerRadius = CornerRadius(cw * 0.22f, cw * 0.22f),
                            )
                        }
                    }
                }
                if (cols == 0) {
                    drawRoundRect(
                        color = empty,
                        topLeft = Offset.Zero,
                        size = Size(step, step),
                        cornerRadius = CornerRadius(cw * 0.22f, cw * 0.22f),
                    )
                }
            }
        }
        Spacer(Modifier.height(Neph.spacing.space1))
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
        ) {
            Text("少", style = Neph.type.label, color = Neph.colors.muted)
            colors.forEach { c ->
                Canvas(Modifier.width(10.dp).height(10.dp)) {
                    drawRoundRect(
                        color = c,
                        size = Size(size.width, size.height),
                        cornerRadius = CornerRadius(size.width * 0.22f, size.height * 0.22f),
                    )
                }
            }
            Text("多", style = Neph.type.label, color = Neph.colors.muted)
        }
    }
}

/** 一句话汇总（空图也给话，别让人对着灰格子猜） */
fun heatmapSummary(heat: Heatmap, unit: String = "token"): String = if (heat.total <= 0L) {
    "过去 ${heat.from} ~ ${heat.to} 没有记录"
} else {
    "过去 ${java.time.temporal.ChronoUnit.DAYS.between(heat.from, heat.to) + 1} 天" +
        " · 共 ${heat.total} $unit · 有活动 ${heat.activeDays} 天 · 最活跃一天 ${heat.max} $unit"
}
