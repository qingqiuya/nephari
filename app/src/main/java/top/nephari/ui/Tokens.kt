package top.nephari.ui

import androidx.compose.material3.ColorScheme
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * ★★ 2026-11-28 界面统一设计规范：token 层（颜色 / 字阶 / 间距）
 *
 * 语义 token 而非字面量：外部调用 `Neph.colors.text` / `Neph.type.body`，
 * 不许写 `Color(0x…)` / `fontSize = N.sp`（除极少数装饰符号）。
 *
 * 颜色全部派生自 `ColorScheme`（种子色 / 动态取色 / 自定义文字色继续生效），
 * 只有 positive/warning 是固定色（但种子色接近时会色相偏移避免混淆）。
 */

// ============ 颜色 ============

/**
 * Nephari 颜色 token。全部由 `ColorScheme` 派生，外部统一用 `Neph.colors.xxx`。
 * ★ 不许直接构造此对象；只在 `NephariTheme` 里由 scheme 生成。
 */
@Immutable
data class NephColors(
    // 底色与层级
    val background: Color,         // 页面底色（带一丝暖/冷倾向的纸/墨色）
    val surface: Color,            // 卡片/行底（第一层）
    val surfaceElevated: Color,    // 弹窗/菜单/底部面板（第二层，亮色+阴影/暗色靠明度）
    val surfaceSunken: Color,      // 输入框内凹、代码块底（比 background 更暗/更亮）
    val outline: Color,            // 分隔线、卡片描边

    // 文字
    val text: Color,               // 正文（onSurface）
    val muted: Color,              // 次要文字、元数据（onSurfaceVariant）
    val faint: Color,              // 占位、禁用文字（onSurfaceVariant@60%）

    // 主题色与强调
    val primary: Color,            // 主操作、链接、开关、当前态
    val onPrimary: Color,          // 主色上的字
    val primaryContainer: Color,   // 选中底、轻强调块
    val accent: Color,             // 次强调（徽标、新功能点）

    // 语义色（固定色，但接近主题色时会偏移）
    val positive: Color,           // 成功、在线、已启用
    val warning: Color,            // 警告、需注意的权限
    val danger: Color,             // 删除、错误、停止

    // 派生
    val selection: Color,          // 选中行底（primary@12%亮 / @20%暗）
    val scrim: Color,              // 弹窗遮罩（@40%亮 / @60%暗）
)

/**
 * 从 ColorScheme 派生 NephColors。
 * ★ 种子色、动态取色、自定义文字色全部通过 ColorScheme 传入，这里只映射槽位。
 */
fun NephColors(scheme: ColorScheme, dark: Boolean): NephColors {
    // 语义色固定值（需要与主题色区分，色相偏移逻辑见下方）
    val positiveBase = if (dark) Color(0xFF6FD79A) else Color(0xFF1E8E4E)
    val warningBase = if (dark) Color(0xFFFFB74D) else Color(0xFFA85F00)
    val dangerBase = if (dark) Color(0xFFFF8A80) else Color(0xFFC62828)

    // ★ positive/warning 若与 primary 色相相近（<25°），向远离方向偏 15°
    val primary = scheme.primary
    fun stateText(base: Color): Color {
        var tone = adjustHueIfClose(base, primary, 25.0, 15.0)
        // 状态会用于纸面、卡片和浮层上的短文字，不能只靠“颜色像成功”判断可读。
        for (surface in listOf(scheme.background, scheme.surfaceContainerLow, scheme.surfaceContainerHigh)) {
            tone = ThemeColor.ensureContrast(tone, surface, 4.5).first
        }
        return tone
    }
    val positive = stateText(positiveBase)
    val warning = stateText(warningBase)

    // 派生色
    val selectionAlpha = if (dark) 0.20f else 0.12f
    val scrimAlpha = if (dark) 0.60f else 0.40f

    return NephColors(
        background = scheme.background,
        surface = scheme.surfaceContainerLow,
        surfaceElevated = scheme.surfaceContainerHigh,
        surfaceSunken = if (dark) scheme.surfaceContainerLowest else scheme.surfaceDim,
        outline = scheme.outlineVariant,

        text = scheme.onSurface,
        muted = scheme.onSurfaceVariant,
        faint = ThemeColor.ensureContrast(
            androidx.compose.ui.graphics.lerp(scheme.surfaceContainerLow.copy(alpha = 1f), scheme.onSurfaceVariant, 0.60f),
            scheme.surfaceContainerLow, 3.0,
        ).first,

        primary = scheme.primary,
        onPrimary = scheme.onPrimary,
        primaryContainer = scheme.primaryContainer,
        accent = scheme.tertiary,

        positive = positive,
        warning = warning,
        danger = dangerBase,

        selection = scheme.primary.copy(alpha = selectionAlpha),
        scrim = Color.Black.copy(alpha = scrimAlpha),
    )
}

/**
 * 若 target 与 reference 色相接近（<threshold°），则把 target 向远离 reference 方向偏移 shift°。
 * 保持明度与彩度，只改色相（OKLCH 空间）。
 */
private fun adjustHueIfClose(target: Color, reference: Color, threshold: Double, shift: Double): Color {
    val tLch = ThemeColor.seedToLch(target.toArgb().toLong() and 0xFFFFFFFFL)
    val rLch = ThemeColor.seedToLch(reference.toArgb().toLong() and 0xFFFFFFFFL)
    val tHue = tLch[2]
    val rHue = rLch[2]
    var diff = tHue - rHue
    if (diff > 180) diff -= 360
    if (diff < -180) diff += 360
    if (kotlin.math.abs(diff) >= threshold) return target  // 足够远，不调整

    // 向远离方向偏移
    val newHue = if (diff > 0) tHue + shift else tHue - shift
    return ThemeColor.lchToColor(tLch[0], tLch[1], (newHue + 360) % 360)
}

/** CompositionLocal，外部通过 `Neph.colors` 访问 */
val LocalNephColors = staticCompositionLocalOf<NephColors> {
    error("NephColors not provided")
}

// ============ 字阶 ============

/**
 * Nephari 字阶 token。中文为主，行高 1.5 EM。
 * 外部统一用 `Neph.type.body` / `Neph.type.h1` 等，不许手写 `fontSize = N.sp`。
 */
@Immutable
data class NephTypography(
    val display: TextStyle,      // 26/39sp Bold   - 空状态标题、引导页
    val h1: TextStyle,           // 20/30sp SemiBold - 对话框标题、页面大标题
    val h2: TextStyle,           // 16/24sp SemiBold - 二级标题、节头
    val body: TextStyle,         // 14/21sp Normal - 正文、按钮、输入框、列表主文字（最常用）
    val bodyStrong: TextStyle,   // 14/21sp Medium - 加重正文、关键术语
    val caption: TextStyle,      // 13/19.5sp Medium - 卡片内副标题、开关旁文字
    val label: TextStyle,        // 12/18sp Normal - 元数据、时间戳、状态文字
    val labelStrong: TextStyle,  // 12/18sp Medium - 加重元数据、徽标数字
    val footnote: TextStyle,     // 11/16.5sp Normal - 次要说明、长路径、辅助提示
    val micro: TextStyle,        // 10/15sp Normal - 徽标、版本号、极短元数据（≤4字，慎用）
)

/**
 * 构建默认字阶。fontFamily = null（系统默认），platformStyle 保留 M3 惯例。
 */
fun NephTypography(): NephTypography {
    fun ts(size: Int, lineHeight: Float, weight: FontWeight) = TextStyle(
        fontSize = size.sp,
        lineHeight = lineHeight.sp,
        fontWeight = weight,
        fontFamily = null,
    )
    return NephTypography(
        display = ts(26, 39f, FontWeight.Bold),
        h1 = ts(20, 30f, FontWeight.SemiBold),
        h2 = ts(16, 24f, FontWeight.SemiBold),
        body = ts(14, 21f, FontWeight.Normal),
        bodyStrong = ts(14, 21f, FontWeight.Medium),
        caption = ts(13, 19.5f, FontWeight.Medium),
        label = ts(12, 18f, FontWeight.Normal),
        labelStrong = ts(12, 18f, FontWeight.Medium),
        footnote = ts(11, 16.5f, FontWeight.Normal),
        micro = ts(10, 15f, FontWeight.Normal),
    )
}

/** CompositionLocal，外部通过 `Neph.type` 访问 */
val LocalNephTypography = staticCompositionLocalOf<NephTypography> {
    error("NephTypography not provided")
}

// ============ 间距 ============

/**
 * Nephari 间距 token（4dp 网格）。用于 padding / spacedBy / Arrangement。
 * ★ 尺寸（size/width/height）不走此 token，按组件契约固定（图标 18/20/24dp、头像 38/40dp、触达区 48dp 等）。
 */
object NephSpacing {
    val space0: Dp = 0.dp
    val space1: Dp = 4.dp   // 图标与文字、徽标内边距
    val space2: Dp = 8.dp   // 行内元素间隙、小按钮内边距
    val space3: Dp = 12.dp  // 卡片/列表项内边距（标准，最常用）
    val space4: Dp = 16.dp  // 页面边距、节间距
    val space5: Dp = 20.dp  // 大节间距
    val space6: Dp = 24.dp  // 页面顶部留白
    val space8: Dp = 32.dp  // 空状态垂直留白
}

// ============ 统一访问入口 ============

/**
 * Nephari design token 统一访问入口。用法：
 * ```
 * Text("标题", style = Neph.type.h2, color = Neph.colors.text)
 * Box(modifier = Modifier.padding(Neph.spacing.space3))
 * ```
 */
object Neph {
    val colors: NephColors
        @androidx.compose.runtime.Composable
        @androidx.compose.runtime.ReadOnlyComposable
        get() = LocalNephColors.current

    val type: NephTypography
        @androidx.compose.runtime.Composable
        @androidx.compose.runtime.ReadOnlyComposable
        get() = LocalNephTypography.current

    val spacing get() = NephSpacing
}
