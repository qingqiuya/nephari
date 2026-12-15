package top.nephari.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import java.io.File
import java.io.InputStream

/**
 * ★★ r224（乙-34 · A13 个性化主题）：**全 App 背景层**（纯色 / 渐变 / 图片）
 *
 * 口径（task 卡片 + 09-28 追加细化）：
 *   · ★ 背景是**全局**一层（`ThemeStore.current.globalBg`），画在 NavDisplay **底下**；
 *     主题色的"面"（Scaffold 底色 / 卡片 / 气泡）在背景**上面** ⇒ 不透明度 < 100% 时透出背景 ✓
 *   · ★ 不拖性能：① 图片**降采样**解码（按屏宽，`inSampleSize`）② 结果进 **LruCache**
 *     ③ 渐变 Brush、遮罩 Brush 都 `remember` ⇒ **不逐帧重绘 / 不逐帧解码** ✓
 *   · ★ 可读性：背景上压一层**主题底色遮罩**（强度可调）⇒ 浅底 / 花底上字仍看得清 ✓
 *   · ★ 100% + 纯色 ⇒ `solidFastPath`：直接铺不透明色，无 alpha 合成（省性能）✓
 *
 * ★ A14 接口预留：色调层（tint）／玻璃层将来接在"背景之上、内容之下"这一带；
 *   `ThemeDef.tint/tintAmount` 字段已就位，本棒不画（✗ 不做 blur）。
 */
object BgImageCache {
    // 6 张够用（用户一般一两套背景）；键 = 引用 + 目标尺寸
    private val lru = object : android.util.LruCache<String, ImageBitmap>(6) {}

    /** 命中计数（自检可读"有没有真的只解一次"） */
    @Volatile var hits: Int = 0; private set
    @Volatile var loads: Int = 0; private set

    fun load(ctx: Context, ref: String, reqW: Int, reqH: Int): ImageBitmap? {
        if (ref.isBlank()) return null
        val key = "$ref@${reqW}x$reqH"
        lru.get(key)?.let { hits++; return it }
        return runCatching {
            // ① 只读边界（不解像素）
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            open(ctx, ref)?.use { BitmapFactory.decodeStream(it, null, bounds) }
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
            // ② 算降采样：宽高都不小于目标的一半就算够（省内存、又不糊）
            var sample = 1
            val w = reqW.coerceAtLeast(1); val h = reqH.coerceAtLeast(1)
            while (bounds.outWidth / (sample * 2) >= w && bounds.outHeight / (sample * 2) >= h) sample *= 2
            val opts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val bmp = open(ctx, ref)?.use { BitmapFactory.decodeStream(it, null, opts) } ?: return null
            val ib = bmp.asImageBitmap()
            lru.put(key, ib)
            loads++
            ib
        }.getOrNull()
    }

    private fun open(ctx: Context, ref: String): InputStream? = runCatching {
        if (ref.startsWith("content://")) ctx.contentResolver.openInputStream(Uri.parse(ref))
        else File(ref).inputStream()
    }.getOrNull()

    fun clear() { lru.evictAll() }
}

/** ★ 主题遮罩基色（由 `NephariTheme` 提供 —— 是**未加透明**的底色，保证遮罩本身不透明） */
val LocalThemeScrimBase = androidx.compose.runtime.staticCompositionLocalOf { Color(0xFF101014) }

@Composable
fun ThemedBackdrop(t: ThemeDef, modifier: Modifier = Modifier) {
    if (!t.hasBg) return
    val ctx = LocalContext.current
    val cfg = LocalConfiguration.current
    val op = (t.opacity.coerceIn(0, 100)) / 100f
    val scrimBase = LocalThemeScrimBase.current

    Box(modifier.fillMaxSize()) {
        when (t.bgKind) {
            BgKind.SOLID -> {
                // ★ 100% ⇒ 直接铺不透明色（快路径）
                Box(Modifier.fillMaxSize().background(Color(t.bg1).copy(alpha = op)))
            }
            BgKind.GRADIENT -> {
                val brush = remember(t.bg1, t.bg2, op) {
                    Brush.verticalGradient(listOf(Color(t.bg1).copy(alpha = op), Color(t.bg2).copy(alpha = op)))
                }
                Box(Modifier.fillMaxSize().background(brush))
            }
            BgKind.IMAGE -> {
                val pw = cfg.screenWidthDp; val ph = cfg.screenHeightDp
                val bmp = remember(t.bgImage, pw, ph) {
                    BgImageCache.load(ctx, t.bgImage, pw * 2, ph * 2)
                }
                if (bmp != null) {
                    Image(
                        bitmap = bmp,
                        contentDescription = null,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                        alpha = op,
                    )
                } else {
                    // 图读不到 ⇒ 如实退成底色（不当成"没设背景"）
                    Box(Modifier.fillMaxSize().background(Color(t.bg1).copy(alpha = op)))
                }
            }
            BgKind.NONE -> Unit
        }

        // ★ 可读性遮罩：主题底色压一层（强度可调）——★ r228：亮/暗各一档（按模式取）
        val scrimNow = t.scrim(LocalThemeDark.current)
        if (scrimNow > 0) {
            val f = (scrimNow.coerceIn(0, 100)) / 100f
            val brush = remember(scrimBase, f) {
                Brush.verticalGradient(
                    listOf(scrimBase.copy(alpha = 0.55f * f), scrimBase.copy(alpha = 0.80f * f)),
                )
            }
            Box(Modifier.fillMaxSize().background(brush))
        }
    }
}

/**
 * ★★ r278（P0-2 · 修作者 19:29 报的「预测性返回半滑时两页互透」）：**每个路由入口各铺自己那层背景**。
 *
 * 根因（已核实，见 内部设计文档 §10）：全局背景只在根节点铺了一层；
 * 二级页是**覆盖层**叠在底页之上，预测性返回手势期间**两页同时绘制**；页内容半透明（玻璃开/不透明度<100%）
 * ⇒ 上层页透出**下一层页面的内容** = 「两页叠一起」。
 *
 * 修法：本组件放在**页面内容之下**（页面的第一个子节点），画一层**属于本页**的背景：
 *   · 画法 = 根节点 [ThemedBackdrop] 的**窗口对齐副本**（[GlassBackdropCopy]）：随页面位移**反向移动**
 *     ⇒ 视觉上背景不动、只有内容滑 ⇒ 与下层页面的背景**逐像素对齐**（✗ 不出现重影/错位）。
 *   · ✗ 没有自定义背景时 → 铺**主题底色**（不透明）⇒ 同样挡住下层内容。
 *   · ✗ 不把“玻璃该透”做没：透出的仍是**背景**，不再是上一页的内容。
 *
 * ★ 两种入口都能用：
 *   · 页内级（设置二级 / 记忆三级）：其位移是 `graphicsLayer.translationX`，传 [offsetX] 显式给出；
 *   · 路由级（Nav3 切换）：位移由 NavDisplay 控制，取不到值 ⇒ 用本组件自己的 `positionInWindow` 自动反推。
 *
 * @param offsetX 本页相对窗口的水平位移（px）；null ⇒ 自动读取自身 `positionInWindow`（路由级用）。
 */
@Composable
fun PageBackdrop(
    offsetX: (() -> Float)? = null,
    modifier: Modifier = Modifier,
) {
    val t = ThemeStore.current
    var autoX by remember { mutableStateOf(0f) }
    val base = modifier.fillMaxSize().clipToBounds()
    Box(
        if (offsetX == null) base.onGloballyPositioned { autoX = it.positionInWindow().x } else base,
    ) {
        if (t.hasBg && t.globalBg) {
            GlassBackdropCopy(
                t = t,
                winOffsetAt = { Offset(offsetX?.invoke() ?: autoX, 0f) },
                modifier = Modifier.fillMaxSize(),
            )
        } else {
            // ✗ 没有自定义背景 ⇒ 铺主题底色（不透明）就行（与根节点一致）
            Box(Modifier.fillMaxSize().background(LocalThemeScrimBase.current))
        }
    }
}
