package top.nephari.ui

import android.content.Context
import android.os.Build
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import kotlin.math.atan2
import kotlin.math.cbrt
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * ★★ r224（乙-34 · A13 个性化主题）：**从一个种子色生成一整套 Material3 调色板**
 *
 * 硬口径（task 卡片）：
 *   ★ 「颜色不许写死，跟随主题」⇒ 这里**一个像素都不写死**：所有槽位都由种子色的
 *     色相/彩度推导（色相定"偏什么色"，彩度分主色/次色/中性几档，明度按 M3 的 tone 表）。
 *   ★ ✗ 不引第三方色库（构建机离线）：OKLab/OKLCH 数学**纯 Kotlin 实现**（约 100 行）。
 *
 * 为什么用 OKLCH 而不是沿用 M3 的 HCT：两者都是"感知均匀"的色彩空间，
 *   都满足"明度线性 += 观感线性变亮"；OKLab 数学更紧凑、无需切比雪夫近似，
 *   在"给用户一个好看的整套主题"这个目标上等价，且**完全可复现**（无随机）。
 *
 * 用法：`ThemeColor.schemeFromSeed(0xFF6C4AB6, dark = false)` ⇒ 一整套 ColorScheme。
 */
object ThemeColor {

    // ---------------- sRGB ↔ 线性 ----------------

    private fun srgbToLin(c: Double): Double =
        if (c <= 0.04045) c / 12.92 else Math.pow((c + 0.055) / 1.055, 2.4)

    private fun linToSrgb(c: Double): Double {
        val v = if (c <= 0.0031308) 12.92 * c else 1.055 * Math.pow(c, 1.0 / 2.4) - 0.055
        return v
    }

    // ---------------- 线性 RGB → OKLab ----------------

    private class Lab(val L: Double, val a: Double, val b: Double)

    private fun linToOklab(r: Double, g: Double, b: Double): Lab {
        val l = 0.4122214708 * r + 0.5363325363 * g + 0.0514459929 * b
        val m = 0.2119034982 * r + 0.6806995451 * g + 0.1073969566 * b
        val s = 0.0883024619 * r + 0.2817188376 * g + 0.6299787005 * b
        val l_ = cbrt(l); val m_ = cbrt(m); val s_ = cbrt(s)
        return Lab(
            0.2104542553 * l_ + 0.7936177850 * m_ - 0.0040720468 * s_,
            1.9779984951 * l_ - 2.4285922050 * m_ + 0.4505937099 * s_,
            0.0259040371 * l_ + 0.7827717662 * m_ - 0.8086757660 * s_,
        )
    }

    private fun oklabToLin(L: Double, a: Double, b: Double): DoubleArray {
        val l_ = L + 0.3963377774 * a + 0.2158037573 * b
        val m_ = L - 0.1055613458 * a - 0.0638541728 * b
        val s_ = L - 0.0894841775 * a - 1.2914855480 * b
        val l = l_ * l_ * l_; val m = m_ * m_ * m_; val s = s_ * s_ * s_
        return doubleArrayOf(
            4.0767416621 * l - 3.3077115913 * m + 0.2309699292 * s,
            -1.2684380046 * l + 2.6097574011 * m - 0.3413193965 * s,
            -0.0041960863 * l - 0.7034186147 * m + 1.7076147010 * s,
        )
    }

    /** 种子 ARGB → OKLCH：返回 [L, C, H]（H 单位度 0..360，L/C 为 OKLab 量纲） */
    fun seedToLch(argb: Long): DoubleArray {
        val r = srgbToLin(((argb shr 16) and 0xFF) / 255.0)
        val g = srgbToLin(((argb shr 8) and 0xFF) / 255.0)
        val b = srgbToLin((argb and 0xFF) / 255.0)
        val lab = linToOklab(r, g, b)
        val c = sqrt(lab.a * lab.a + lab.b * lab.b)
        var h = Math.toDegrees(atan2(lab.b, lab.a))
        if (h < 0) h += 360.0
        return doubleArrayOf(lab.L, c, h)
    }

    /**
     * OKLCH → sRGB 颜色。★ 出界时**二分把彩度收进 sRGB 色域**（保持明度与色相，
     * 只降饱和 —— 这是"在给定明度下取尽可能鲜艳且能显示"的标准做法）。
     */
    fun lchToColor(L: Double, C: Double, H: Double): Color {
        val h = Math.toRadians(H)
        val l = L.coerceIn(0.0, 1.0)
        fun inGamut(c: Double): Boolean {
            val rgb = oklabToLin(l, c * cos(h), c * sin(h))
            return rgb[0] >= -0.002 && rgb[0] <= 1.002 &&
                rgb[1] >= -0.002 && rgb[1] <= 1.002 &&
                rgb[2] >= -0.002 && rgb[2] <= 1.002
        }
        var chroma = C.coerceAtLeast(0.0)
        if (!inGamut(chroma)) {
            var lo = 0.0
            var hi = chroma
            repeat(20) {
                val mid = (lo + hi) / 2.0
                if (inGamut(mid)) lo = mid else hi = mid
            }
            chroma = lo
        }
        val rgb = oklabToLin(l, chroma * cos(h), chroma * sin(h))
        fun q(v: Double) = (linToSrgb(v.coerceIn(0.0, 1.0)) * 255.0).roundToInt().coerceIn(0, 255)
        return Color(q(rgb[0]), q(rgb[1]), q(rgb[2]))
    }

    /**
     * M3 的 tone（CIE L* 0..100）→ OKLab 明度 L。
     * 灰阶下 OKLab 的 L 恰等于相对亮度 Y 的立方根，而 Y 与 CIE L* 的关系是分段函数 ⇒
     * 由 `L* = tone` 反解 `Y` 再开立方，得到与 M3 tone 表一致的观感明度。
     */
    fun toneL(tone: Double): Double {
        val lStar = tone.coerceIn(0.0, 100.0)
        val y = if (lStar <= 8.0) lStar / 903.2962962 else {
            val t = (lStar + 16.0) / 116.0
            t * t * t
        }
        return cbrt(y).coerceIn(0.0, 1.0)
    }

    // ---------------- 由种子生成整套方案 ----------------

    /**
     * @param seed 种子色（ARGB Long）
     * @param dark true = 暗色方案
     */
    fun schemeFromSeed(seed: Long, dark: Boolean, neutralChroma: Int = 40): ColorScheme {
        val lch = seedToLch(seed)
        val hue = lch[2]
        // 主色彩度：夹到"能显示又不荧光"的区间
        val seedC = lch[1].coerceIn(0.035, 0.135)
        val hue2 = (hue + 18.0) % 360.0       // 次色：同族微偏
        val hue3 = (hue + 60.0) % 360.0       // 第三色：跨色相（M3 惯例）
        // ★★ r228（乙-39）：中性面彩度 0..100 ⇒ 背景/卡片/分隔线"带主题色"的程度
        // ★ 暗色兼容：亮/暗**分别算** —— 暗色下同一档要给更多彩度才看得出（且不刺眼）
        val nsRaw = neutralChroma.coerceIn(0, 100) / 100.0
        val ns = if (dark) (nsRaw * 1.20).coerceAtMost(1.0) else nsRaw
        val neut = (0.002 + ns * 0.045).coerceIn(0.0, 0.055)   // 大面（背景/卡片底）
        val neutV = (0.006 + ns * 0.075).coerceIn(0.0, 0.090)  // 中性变体（描边/次级容器）
        // 大面积档：彩度越高，面也略压暗/提亮一点 ⇒ 肉眼更看得出"整页带色"
        val bgT = 99.0 - ns * 3.0
        val cLow = 96.0 - ns * 3.0; val cMid = 94.0 - ns * 4.0
        val cHigh = 92.0 - ns * 4.0; val cHighest = 90.0 - ns * 4.0
        val cBright = 98.0 - ns * 3.0; val cDim = 87.0 - ns * 3.0; val cLowest = 100.0 - ns * 2.0
        // 暗色侧：底色往亮一点点（暗面才有"彩度"可显）
        val dBg = 10.0 + ns * 4.0
        val dLow = 10.0 + ns * 4.0; val dMid = 12.0 + ns * 5.0
        val dHigh = 17.0 + ns * 5.0; val dHighest = 22.0 + ns * 5.0
        val dBright = 24.0 + ns * 4.0; val dDim = 6.0 + ns * 3.0; val dLowest = 4.0 + ns * 3.0

        fun c(tone: Int, chroma: Double, h: Double = hue): Color =
            lchToColor(toneL(tone.toDouble()), chroma, h)

        return if (!dark) lightColorScheme(
            primary = c(40, seedC),
            onPrimary = c(100, 0.0),
            primaryContainer = c(90, seedC * 0.85),
            onPrimaryContainer = c(10, seedC * 0.9),
            inversePrimary = c(80, seedC),
            secondary = c(40, seedC * 0.5, hue2),
            onSecondary = c(100, 0.0),
            secondaryContainer = c(90, seedC * 0.45, hue2),
            onSecondaryContainer = c(10, seedC * 0.5, hue2),
            tertiary = c(40, seedC * 0.8, hue3),
            onTertiary = c(100, 0.0),
            tertiaryContainer = c(90, seedC * 0.7, hue3),
            onTertiaryContainer = c(10, seedC * 0.8, hue3),
            background = c(bgT.roundToInt(), neut),
            onBackground = c(10, neut),
            surface = c(bgT.roundToInt(), neut),
            onSurface = c(10, neut),
            surfaceVariant = c(90, neutV),
            onSurfaceVariant = c(30, neutV),
            surfaceTint = c(40, seedC),
            inverseSurface = c(20, neut),
            inverseOnSurface = c(95, neut),
            error = c(40, 0.16, 25.0),
            onError = c(100, 0.0),
            errorContainer = c(90, 0.09, 25.0),
            onErrorContainer = c(10, 0.16, 25.0),
            outline = c(50, neutV),
            outlineVariant = c(80, neutV),
            scrim = c(0, 0.0),
            surfaceBright = c(cBright.roundToInt(), neut),
            surfaceDim = c(cDim.roundToInt(), neut),
            surfaceContainer = c(cMid.roundToInt(), neut),
            surfaceContainerHigh = c(cHigh.roundToInt(), neut),
            surfaceContainerHighest = c(cHighest.roundToInt(), neut),
            surfaceContainerLow = c(cLow.roundToInt(), neut),
            surfaceContainerLowest = c(cLowest.roundToInt(), neut),
        ) else darkColorScheme(
            primary = c(80, seedC),
            onPrimary = c(20, seedC),
            primaryContainer = c(30, seedC),
            onPrimaryContainer = c(90, seedC * 0.85),
            inversePrimary = c(40, seedC),
            secondary = c(80, seedC * 0.5, hue2),
            onSecondary = c(20, seedC * 0.5, hue2),
            secondaryContainer = c(30, seedC * 0.5, hue2),
            onSecondaryContainer = c(90, seedC * 0.45, hue2),
            tertiary = c(80, seedC * 0.8, hue3),
            onTertiary = c(20, seedC * 0.8, hue3),
            tertiaryContainer = c(30, seedC * 0.8, hue3),
            onTertiaryContainer = c(90, seedC * 0.7, hue3),
            background = c(dBg.roundToInt(), neut),
            onBackground = c(90, neut),
            surface = c(dBg.roundToInt(), neut),
            onSurface = c(90, neut),
            surfaceVariant = c(30, neutV),
            onSurfaceVariant = c(80, neutV),
            surfaceTint = c(80, seedC),
            inverseSurface = c(90, neut),
            inverseOnSurface = c(20, neut),
            error = c(80, 0.15, 25.0),
            onError = c(20, 0.15, 25.0),
            errorContainer = c(30, 0.13, 25.0),
            onErrorContainer = c(90, 0.09, 25.0),
            outline = c(60, neutV),
            outlineVariant = c(30, neutV),
            scrim = c(0, 0.0),
            surfaceBright = c(dBright.roundToInt(), neut),
            surfaceDim = c(dDim.roundToInt(), neut),
            surfaceContainer = c(dMid.roundToInt(), neut),
            surfaceContainerHigh = c(dHigh.roundToInt(), neut),
            surfaceContainerHighest = c(dHighest.roundToInt(), neut),
            surfaceContainerLow = c(dLow.roundToInt(), neut),
            surfaceContainerLowest = c(dLowest.roundToInt(), neut),
        )
    }

    /**
     * ★★ r228：按主题配置取"底色方案"（亮/暗各一份）。
     *   预设/自定义 ⇒ 种子色生成整套；dynamic ⇒ 系统动态取色（API31+）。
     */
    fun baseScheme(t: ThemeDef, dark: Boolean, ctx: Context): ColorScheme {
        val useSeed = t.paletteId != "dynamic"
        return if (useSeed) schemeFromSeed(t.seed, dark, t.neutralChroma(dark))
        else if (Build.VERSION.SDK_INT >= 31) {
            if (dark) dynamicDarkColorScheme(ctx) else dynamicLightColorScheme(ctx)
        } else if (dark) darkColorScheme() else lightColorScheme()
    }

    /** Opaque palette guard, before surface alpha/backdrop decoration. */
    fun readableScheme(s: ColorScheme, text: Color = s.onSurface, muted: Color = s.onSurfaceVariant): ColorScheme {
        val fg = ensureContrast(text, s.background, 7.0).first
        val secondary = ensureContrast(muted, s.surfaceContainerLow, 4.5).first
        val primary = ensureContrast(s.primary, s.surfaceContainerLow, 4.5).first
        return s.copy(
            onSurface = fg, onBackground = fg, onSurfaceVariant = secondary,
            primary = primary,
            onPrimary = ensureContrast(s.onPrimary, primary, 4.5).first,
        )
    }

    // ---------------- ★★ r228：自定义文字色 + 对比度自检 ----------------

    /** WCAG 相对亮度 */
    fun relLum(c: Color): Double {
        fun ch(v: Float): Double {
            val x = v.toDouble()
            return if (x <= 0.03928) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4)
        }
        return 0.2126 * ch(c.red) + 0.7152 * ch(c.green) + 0.0722 * ch(c.blue)
    }

    /** WCAG 对比度 1..21 */
    fun contrastRatio(a: Color, b: Color): Double {
        val la = relLum(a); val lb = relLum(b)
        val hi = maxOf(la, lb); val lo = minOf(la, lb)
        return (hi + 0.05) / (lo + 0.05)
    }

    /**
     * ★ 保证可读：若 [fg] 对 [bg] 对比度 < [target]，把字色往黑/白（对比更高的一侧）推，
     *   直到达标（或推到端点）。返回 (可用字色, 是否被自动调整过)。
     */
    fun ensureContrast(fg: Color, bg: Color, target: Double): Pair<Color, Boolean> {
        if (contrastRatio(fg, bg) >= target) return fg to false
        val black = Color(0xFF000000)
        val white = Color(0xFFFFFFFF)
        val toward = if (contrastRatio(white, bg) >= contrastRatio(black, bg)) white else black
        var best = fg
        var i = 1
        while (i <= 20) {
            val c = lerp(fg, toward, i / 20f)
            best = c
            if (contrastRatio(c, bg) >= target) return c to true
            i++
        }
        return best to true
    }

    /**
     * ★★ 全局不透明度：把"面"这一族的 alpha 统一压到 [alpha]。
     *   · alpha = 1.0（100%）⇒ 原样返回（**实心色**，无透明合成 ⇒ 走快路径）
     *   · alpha < 1.0 ⇒ 卡片/气泡/抽屉/设置页**一起**变成半透明（全局，不是单页）
     *   ★ 只动"面"，不动"字/图标"（onXxx）—— 保证文字始终满对比。
     */
    fun applySurfaceAlpha(s: ColorScheme, alpha: Float): ColorScheme {
        if (alpha >= 0.999f) return s
        fun a(c: Color) = c.copy(alpha = alpha)
        return s.copy(
            surface = a(s.surface),
            surfaceVariant = a(s.surfaceVariant),
            surfaceContainer = a(s.surfaceContainer),
            surfaceContainerHigh = a(s.surfaceContainerHigh),
            surfaceContainerHighest = a(s.surfaceContainerHighest),
            surfaceContainerLow = a(s.surfaceContainerLow),
            surfaceContainerLowest = a(s.surfaceContainerLowest),
            surfaceBright = a(s.surfaceBright),
            surfaceDim = a(s.surfaceDim),
            background = a(s.background),
            inverseSurface = a(s.inverseSurface),
        )
    }
}
