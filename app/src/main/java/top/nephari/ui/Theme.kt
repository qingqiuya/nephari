package top.nephari.ui

import android.os.Build
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.animation.core.Animatable
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp

/**
 * ★ 兼容壳：老的「当前生效深色档」Compose 状态。
 *   ★★ r224（乙-34）：主题配置**唯一出处**已改为 `ThemeStore.current`（含颜色/背景/不透明度/多套）。
 *   这个对象只为兼容 r223 之前引用了它的极少数点，**不要再往它写业务**。
 */
object UiState {
    var darkMode by mutableStateOf(0)
}

/**
 * ★★ r228 暗色兼容：当前生效模式（亮/暗）。
 *   背景遮罩强度 / 玻璃厚度等“亮暗各存一份”的项，由此取对应那半。
 */
val LocalThemeDark = staticCompositionLocalOf { false }

/** ★ 面不透明度的**下限**：低不透明度时面也不会薄到读不出字（可读性判据⑥） */
private const val MIN_SURFACE_ALPHA = 0.55f

/**
 * 主题（★ r224 / 乙-34：A13 个性化主题 —— 从"只有明暗"扩到"颜色 + 背景 + 不透明度 + 多套"）
 *
 * ★ 依据 `20-UI图标规范` §二：颜色**不许写死**，跟随主题（本工程 UI 代码已全部走 colorScheme ✓）
 * ★ 颜色来源三档（`ThemeStore.current.paletteId`）：
 *   · `dynamic`（默认）⇒ Android 12+ Material You **动态取色**（跟壁纸）；低版用默认方案
 *   · 预设 / `custom` ⇒ ★ 用**种子色**经 `ThemeColor.schemeFromSeed` 生成**整套** ColorScheme
 *     （✗ 不写死任何界面色；换种子色 ⇒ 全 App 一起变 ✓）
 * ★ 三态模式：0 跟随系统 / 1 常暗 / 2 常亮
 * ★ **不透明度**（`opacity` 0~100）：把"面"这一族（卡片/气泡/抽屉/设置页）统一压 alpha ⇒ 透出背景层；
 *   ★ 100% ⇒ 原样实心色（**无 alpha 合成 ⇒ 走快路径**）；<100% ⇒ 有下限，字仍看得清。
 * ★ **切换有过渡**：把「颜色本身」插值过去 —— 界面**不重建**（滚动位置/输入框内容都保住）。
 */
@Composable
fun NephariTheme(content: @Composable () -> Unit) {
    val sysDark = isSystemInDarkTheme()
    val t = ThemeStore.current
    val wantDark = when (t.mode) {
        1 -> true
        2 -> false
        else -> sysDark
    }
    // ★★ beta 0.5.5：状态栏/导航栏图标跟着主题走（不这么做：浅色界面 + 浅色图标 = 看不见）
    val rootView = androidx.compose.ui.platform.LocalView.current
    androidx.compose.runtime.SideEffect { SystemBars.apply(rootView, wantDark) }
    val ctx = LocalContext.current

    // 亮/暗两套都备着（过渡要拿它们逐槽位插值）
    // ★★ r228：种子色 ＋ 中性面彩度 一起作 key（任一变 ⇒ 重新生成整套）
    val lightBase = remember(t.paletteId, t.seed, t.neutralChromaLight, t.textKind, t.textColorLight, ctx) {
        applyTextPrefs(ThemeColor.baseScheme(t, false, ctx), t, false)
    }
    val darkBase = remember(t.paletteId, t.seed, t.neutralChromaDark, t.textKind, t.textColorDark, ctx) {
        applyTextPrefs(ThemeColor.baseScheme(t, true, ctx), t, true)
    }
    val reduceMotion = rememberReduceMotion()

    val fade by animateFloatAsState(
        targetValue = if (wantDark) 1f else 0f,
        animationSpec = tween(durationMillis = if (reduceMotion) 0 else Motion.DUR_BASE, easing = Motion.Easing),
        label = "themeFade",
    )

    // 面不透明度：100% ⇒ 1.0（实心快路径）；否则 [MIN_SURFACE_ALPHA, 1)
    val op = (t.opacity.coerceIn(0, 100)) / 100f
    val surfaceAlpha = if (op >= 1f) 1f else (MIN_SURFACE_ALPHA + (1f - MIN_SURFACE_ALPHA) * op)

    // 全局背景层正在根节点被画 ⇒ 底色必须透明（否则会把背景盖住）
    val backdropAtRoot = t.hasBg && t.globalBg

    val lightScheme = remember(lightBase, surfaceAlpha, backdropAtRoot) {
        decorate(lightBase, surfaceAlpha, backdropAtRoot)
    }
    val darkScheme = remember(darkBase, surfaceAlpha, backdropAtRoot) {
        decorate(darkBase, surfaceAlpha, backdropAtRoot)
    }

    // 遮罩基色 = **未加透明**的底色（保证遮罩本身是不透明的主题色，花底上真能压住）
    val scrimBase = remember(lightBase, darkBase, fade) { lerpScheme(lightBase, darkBase, fade).background }

    // ★★ r228：自定义文字色（正文 onSurface / 次要 onSurfaceVariant）＋ 对比度自检 —— ★ 按模式取对应那份
    val merged = lerpScheme(lightScheme, darkScheme, fade)
    val themed = merged

    // ★★ r231（乙-42 · 动效统一）：主题/颜色切换 ⇒ **200ms 颜色插值**（✗ 硬切 ✗）—— 观感提升最大的一处。
    //   · 身份 = 一切决定「整套色板」的配置；**不含亮暗**（亮暗使用上面的 base fade，不叠加）
    //   · 身份没变 ⇒ 直接显示目标色板（亮暗 fade 照旧逐帧生效 ✓ 不回归 r228）
    //   · 系统「减少动画」开 ⇒ 直接切（✗ 无补间）
    //   ★ 唯一出处：本处（各处 ✗ 不许自己写颜色过渡）
    val colorIdentity = listOf(
        t.paletteId, t.seed, t.neutralChromaLight, t.neutralChromaDark,
        surfaceAlpha, backdropAtRoot, t.textKind, t.textColorLight, t.textColorDark,
    )
    val colorFrom = remember(colorIdentity) { ThemePrevScheme.prev ?: themed }
    val colorProgress = remember(colorIdentity) { Animatable(if (reduceMotion) 1f else 0f) }
    LaunchedEffect(colorIdentity) {
        if (!reduceMotion) colorProgress.animateTo(1f, tween(Motion.DUR_BASE, easing = Motion.Easing))
    }
    val shownScheme =
        if (colorProgress.value >= 1f) themed
        else lerpScheme(colorFrom, themed, colorProgress.value)
    SideEffect { ThemePrevScheme.prev = themed }

    // ★ 界面统一规范：语义 token（颜色由 shownScheme 派生；字阶固定）
    val nephColors = remember(shownScheme, wantDark) { NephColors(shownScheme, wantDark) }
    val nephType = remember { NephTypography() }
    CompositionLocalProvider(
        LocalThemeScrimBase provides scrimBase,
        LocalThemeDark provides wantDark,
        LocalNephColors provides nephColors,
        LocalNephTypography provides nephType,
    ) {
        MaterialTheme(
            colorScheme = shownScheme,
            typography = androidx.compose.material3.Typography(
                displayLarge = nephType.display, displayMedium = nephType.display, displaySmall = nephType.display,
                headlineLarge = nephType.h1, headlineMedium = nephType.h1, headlineSmall = nephType.h1,
                titleLarge = nephType.h1, titleMedium = nephType.h2, titleSmall = nephType.bodyStrong,
                bodyLarge = nephType.body, bodyMedium = nephType.body, bodySmall = nephType.caption,
                labelLarge = nephType.bodyStrong, labelMedium = nephType.labelStrong, labelSmall = nephType.micro,
            ),
            shapes = androidx.compose.material3.Shapes(
                extraSmall = androidx.compose.foundation.shape.RoundedCornerShape(ThemeStore.cornerRadii(t.radiusStyle)[0].dp),
                small = androidx.compose.foundation.shape.RoundedCornerShape(ThemeStore.cornerRadii(t.radiusStyle)[1].dp),
                medium = androidx.compose.foundation.shape.RoundedCornerShape(ThemeStore.cornerRadii(t.radiusStyle)[2].dp),
                large = androidx.compose.foundation.shape.RoundedCornerShape(ThemeStore.cornerRadii(t.radiusStyle)[3].dp),
                extraLarge = androidx.compose.foundation.shape.RoundedCornerShape(ThemeStore.cornerRadii(t.radiusStyle)[4].dp),
            ),
            content = content,
        )
    }
}

/** ★ r231：颜色插值的「上一次色板」暂存（✗ 不是 Compose 状态 —— 只在过渡起点读一次） */
private object ThemePrevScheme { var prev: ColorScheme? = null }

/**
 * ★★ r228：自定义文字色（★ 亮/暗各一份）。
 *   · 覆盖范围：**正文（onSurface）＋ 次要文字（onSurfaceVariant）**（✗ 不动按钮/胶囊上的字）
 *   · 对比度自检：正文 7:1，次文/主色 4.5:1；在透明装饰之前校验不透明调色板。
 *   · 玻璃与任意背景图的最终像素对比度仍需真机验收，不能由色板测试保证。
 */
private fun applyTextPrefs(s: ColorScheme, t: ThemeDef, dark: Boolean): ColorScheme {
    val chosen = t.textColor(dark)
    if (t.textKind != "custom" || chosen == 0L) return ThemeColor.readableScheme(s)
    val want = Color(chosen.toInt())
    return ThemeColor.readableScheme(s, want, lerp(want, s.background, 0.34f))
}

/** 面不透明度 + 底色透明（背景层需要时） */
private fun decorate(s: ColorScheme, alpha: Float, bgTransparent: Boolean): ColorScheme {
    var r = ThemeColor.applySurfaceAlpha(s, alpha)
    if (bgTransparent) r = r.copy(background = Color.Transparent)
    return r
}

/**
 * 逐槽位插值。
 * ⚠️ **每个槽位都要跟** —— 漏一个，过渡中途那一处就会"跳"一下（比不加动画还刺眼）。
 */
private fun lerpScheme(l: ColorScheme, d: ColorScheme, t: Float): ColorScheme {
    fun c(a: Color, b: Color): Color = lerp(a, b, t)
    return l.copy(
        primary = c(l.primary, d.primary),
        onPrimary = c(l.onPrimary, d.onPrimary),
        primaryContainer = c(l.primaryContainer, d.primaryContainer),
        onPrimaryContainer = c(l.onPrimaryContainer, d.onPrimaryContainer),
        inversePrimary = c(l.inversePrimary, d.inversePrimary),
        secondary = c(l.secondary, d.secondary),
        onSecondary = c(l.onSecondary, d.onSecondary),
        secondaryContainer = c(l.secondaryContainer, d.secondaryContainer),
        onSecondaryContainer = c(l.onSecondaryContainer, d.onSecondaryContainer),
        tertiary = c(l.tertiary, d.tertiary),
        onTertiary = c(l.onTertiary, d.onTertiary),
        tertiaryContainer = c(l.tertiaryContainer, d.tertiaryContainer),
        onTertiaryContainer = c(l.onTertiaryContainer, d.onTertiaryContainer),
        background = c(l.background, d.background),
        onBackground = c(l.onBackground, d.onBackground),
        surface = c(l.surface, d.surface),
        onSurface = c(l.onSurface, d.onSurface),
        surfaceVariant = c(l.surfaceVariant, d.surfaceVariant),
        onSurfaceVariant = c(l.onSurfaceVariant, d.onSurfaceVariant),
        surfaceTint = c(l.surfaceTint, d.surfaceTint),
        inverseSurface = c(l.inverseSurface, d.inverseSurface),
        inverseOnSurface = c(l.inverseOnSurface, d.inverseOnSurface),
        error = c(l.error, d.error),
        onError = c(l.onError, d.onError),
        errorContainer = c(l.errorContainer, d.errorContainer),
        onErrorContainer = c(l.onErrorContainer, d.onErrorContainer),
        outline = c(l.outline, d.outline),
        outlineVariant = c(l.outlineVariant, d.outlineVariant),
        scrim = c(l.scrim, d.scrim),
        surfaceBright = c(l.surfaceBright, d.surfaceBright),
        surfaceDim = c(l.surfaceDim, d.surfaceDim),
        surfaceContainer = c(l.surfaceContainer, d.surfaceContainer),
        surfaceContainerHigh = c(l.surfaceContainerHigh, d.surfaceContainerHigh),
        surfaceContainerHighest = c(l.surfaceContainerHighest, d.surfaceContainerHighest),
        surfaceContainerLow = c(l.surfaceContainerLow, d.surfaceContainerLow),
        surfaceContainerLowest = c(l.surfaceContainerLowest, d.surfaceContainerLowest),
    )
}
