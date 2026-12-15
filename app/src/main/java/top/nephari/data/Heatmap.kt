package top.nephari.data

import java.time.DayOfWeek
import java.time.LocalDate

/**
 * ★★ 2026-12-05：**日历热力图**（GitHub 贡献图那种）的纯逻辑。
 *
 * 只做三件事，全部纯函数（单测直接打，不碰 Android）：
 *   ① 按「今天往前 N 天」排出周列（列是周、行是周一到周日，**周一在最上面**）
 *   ② 把每天的计数折算成 0~4 档（0 = 没活动；1~4 用非零天的**四分位**，别让一个爆量日压死其余）
 *   ③ 汇总：总量、最活跃一天、有活动的天数
 *
 * 口径：
 *   · 窗口从 [days] 天前开始，但首列会补到**周一**（前面几天是 null，界面上不画）
 *   · 今天之后不填（未来格 = null）
 *   · 没有数据也返回一个结构完整的空图（界面能正常画灰格子，不用特判）
 */
data class HeatCell(
    val date: LocalDate,
    val count: Long,
    /** 0 = 没活动；1..4 = 由浅到深 */
    val level: Int,
)

data class Heatmap(
    /** 每一列是一周，7 行固定（周一…周日）；null = 窗口外/未来 */
    val weeks: List<List<HeatCell?>>,
    val total: Long,
    val max: Long,
    val activeDays: Int,
    val from: LocalDate,
    val to: LocalDate,
) {
    val levelCounts: List<Int> get() = (0..4).map { lv -> weeks.sumOf { w -> w.count { it?.level == lv } } }
}

/** 四分位（线性插值；`sorted` 必须非空） */
internal fun quantile(sorted: List<Long>, p: Double): Long {
    if (sorted.isEmpty()) return 0L
    if (sorted.size == 1) return sorted[0]
    val pos = (sorted.size - 1) * p
    val lo = pos.toInt()
    val hi = (lo + 1).coerceAtMost(sorted.size - 1)
    val frac = pos - lo
    return (sorted[lo] * (1 - frac) + sorted[hi] * frac).toLong()
}

/**
 * @param counts  日期 → 计数（缺的日期按 0 处理；窗口外的不算）
 * @param today   窗口的最后一天（默认今天；单测注入固定日期）
 * @param days    往前看多少天（含今天）
 */
fun buildHeatmap(
    counts: Map<LocalDate, Long>,
    today: LocalDate = LocalDate.now(),
    days: Int = 182,
): Heatmap {
    val span = days.coerceIn(7, 730)
    val from = today.minusDays((span - 1).toLong())
    val alignedStart = from.minusDays((from.dayOfWeek.value - DayOfWeek.MONDAY.value).toLong())
    val inWindow = counts.filterKeys { !it.isBefore(from) && !it.isAfter(today) && (counts[it] ?: 0L) > 0 }
    val nonZero = inWindow.values.sorted()
    val t1 = quantile(nonZero, 0.25)
    val t2 = quantile(nonZero, 0.5)
    val t3 = quantile(nonZero, 0.75)
    val total = inWindow.values.sum()
    val max = nonZero.lastOrNull() ?: 0L

    fun level(c: Long): Int = when {
        c <= 0L -> 0
        c <= t1 -> 1
        c <= t2 -> 2
        c <= t3 -> 3
        else -> 4
    }

    // 首列补到周一：窗口之前的那几天是 null（界面不画，也不计入"真格子"）
    val cells = ArrayList<HeatCell?>()
    var d = alignedStart
    while (!d.isAfter(today)) {
        cells += if (d.isBefore(from)) {
            null
        } else {
            val c = (counts[d] ?: 0L).coerceAtLeast(0L)
            HeatCell(d, c, level(c))
        }
        d = d.plusDays(1)
    }
    val weeks = cells.chunked(7).map { week -> week + List(7 - week.size) { null } }
    return Heatmap(
        weeks = weeks,
        total = total,
        max = max,
        activeDays = nonZero.size,
        from = from,
        to = today,
    )
}
