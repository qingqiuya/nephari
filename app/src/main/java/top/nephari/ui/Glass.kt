package top.nephari.ui

import android.os.Build
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInWindow
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * ★★ r225（乙-35 · A14）**玻璃层** —— 柔光玻璃 / 透明玻璃 / 茶色玻璃
 *   ★ r235：UI 文案把「毛玻璃」改叫「**柔光玻璃**」（✗ 内部 id `glassBlur`/`tintKind` 一字未动 ⇒ 已存主题照旧）
 *
 * 层级模型（**必须照这个来**，作者 09-28 原话）：
 * ```
 *   ③ 内容层（文字/卡片/气泡）          ← 最上
 *   ② 色调层 tint（无/茶色/自定义 ＋ 浓度）   ← 玻璃【偏什么色】
 *   ① 玻璃层（模糊可选 ＋ 半透明 ＋ 描边 ＋ 高光） ← "玻璃感"
 *      底色层（★ A13 的自定义颜色/渐变/背景图）   ← 玻璃"糊"的就是它
 * ```
 * ⇒ ★ **玻璃与自定义颜色【叠加】**（✗ 不是二选一）：改颜色 ⇒ 玻璃还在；改玻璃 ⇒ 颜色还在 ✓
 *
 * ★ 实现口径（**自研，✗ 不代码，只学"糊背景"的思路**）：
 *   · 玻璃元素底下画的，是**底色层（A13 主题底色 ＋ 自定义背景）按本元素窗口位置裁出来的那一块**，
 *     再对它加模糊 ⇒ 正是上面层级模型里"糊的是底色层" ✓（不是把 App 内容糊掉）
 *   · 模糊用 Compose `Modifier.blur`（API 31+ 走 RenderEffect）⇒ **API<31 / ROM 不支持 ⇒ 如实降级为半透明** ✓
 *   · 作用范围：★ **只用在少数元素**（输入框 / 顶栏 / 卡片）；大面积走 A13 的"半透明 ＋ 色调"（✗ 不真 blur）✓
 */
object GlassDebug {
    /**
     * ★ 验收用：模拟"本机不支持真模糊"（低版本 / ROM 不支持）⇒ 看降级路径。
     * ✗ 不落库（只影响本次运行），设置页与自检都会**如实标注这是模拟**。
     */
    var forceFallback by mutableStateOf(false)
}

/** ★ 本机是否支持真模糊（RenderEffect 是 API 31+ 才有） */
fun blurSupported(): Boolean = Build.VERSION.SDK_INT >= 31

/** ★ 本次运行里"真模糊"到底能不能用（本机支持 && ✗ 没被模拟降级） */
fun blurUsable(): Boolean = blurSupported() && !GlassDebug.forceFallback

/** ★ 茶色（茶色玻璃的色调） */
val GlassTea: Color = Color(0xFFA9714B)

/** 由主题派生的玻璃配置（渲染层只读它，✗ 不直接读 ThemeDef 一堆字段） */
data class GlassSpec(
    val on: Boolean,
    val blur: Boolean,
    /** 实际能不能真模糊（选了柔光玻璃 且 本机支持 且 没被模拟降级） */
    val blurActive: Boolean,
    /** 半透明的"厚度"（玻璃层自身不透明度 0..1，大 ⇒ 更实） */
    val alpha: Float,
    val tint: Color?,
    val tintAlpha: Float,
    val tintKind: String,
    /** ★★ 2026-12-06：磨砂程度（模糊半径 dp，已夹到 4..32）—— 由主题参数带入 ⇒ 滑杆一动模糊就真变 */
    val blurRadiusDp: Float,
    /** ★★ r228：底"实心"（不透明度 100%）⇒ 自动关 blur、玻璃层不抢戏 */
    val solid: Boolean,
)

// ★★ r228：色调色 —— "primary"=主题强调色（由调用方传入 accent；✗ 不再是写死茶色）
fun tintColorOf(kind: String, custom: Long, accent: Color): Color? = when (kind) {
    "tea" -> GlassTea
    "primary" -> accent
    "custom" -> if (custom != 0L) Color(custom) else GlassTea
    else -> null
}

fun ThemeDef.glassSpec(dark: Boolean, accent: Color): GlassSpec {
    val tint = tintColorOf(tintKind, this.tint, accent)
    // ★ r228：底实心（不透明度 100%）⇒ 无透明合成可看 ⇒ 自动关 blur、且不加高光（不抢戏）
    val solid = opacity >= 100
    val a = (glassAlpha(dark).coerceIn(5, 85)) / 100f
    // 浓度 0..100 ⇒ 色调叠加上限 0.75（★ 看得出色，但底仍透）
    val ta = (tintAmount.coerceIn(0, 100)) / 100f * 0.75f
    return GlassSpec(
        on = glassOn,
        blur = glassBlur,
        blurActive = glassOn && glassBlur && blurUsable() && !solid,
        alpha = a,
        tint = tint,
        tintAlpha = if (tint == null) 0f else ta,
        tintKind = tintKind,
        blurRadiusDp = blurRadius(),
        solid = solid,
    )
}

/** 一行说明（设置页 / 自检共用；★ 不支持时如实说） */
fun glassSupportLine(): String = when {
    blurSupported() && !GlassDebug.forceFallback ->
        "本机 API ${Build.VERSION.SDK_INT}，支持真柔光玻璃（模糊）；低版本会自动降级为半透明"
    !blurSupported() ->
        "本机 API ${Build.VERSION.SDK_INT} < 31，不支持真模糊，柔光玻璃已如实降级为半透明（不假装）"
    else ->
        "已模拟「不支持真模糊」，如实降级为半透明（验收用 · 不假装）"
}

/**
 * ★ 玻璃容器：**一个入口**，两种元素（输入框 / 顶栏 / 卡片）都用它 ⇒ 风格一致、只此一处实现。
 *
 * @param plainColor  玻璃【关】时铺的底色（= 原来的 Surface 色）⇒ 关掉后**完全回到原样、不留残影** ✓
 * @param plainBorder 玻璃【关】时的描边（= 原来外面那句 `.border(...)`）
 *
 * ★★ 2026-11-29（侧栏滑出卡顿）：玻璃位置改成**绘制期读**（`posState` + lambda 传进 [BlurredBackdrop]）。
 *   原本是 `var pos by remember`：`onGloballyPositioned` 在抽屉平移时每帧回调 ⇒ 每帧把**组合期读的**
 *   state 写一遍 ⇒ 整个玻璃子树（连带抽屉十几行）每帧重组，描边/高光/色调层全部重建。
 *   现在拖一下只重绘、不重组。
 *   ★ 实测留痕（测试机 test-device，手势导航，5 次开合，同一台机同一套操作）：
 *     修前 legacy 6.15% / p95 10ms；带「冻结模糊」那版 8.56% / p95 13ms / p99 81ms；
 *     ⇒ 这台机玻璃是关的、没背景图、没头像，**本来就不卡**，差异在噪声内；
 *     而冻结版在落位时反而多一帧尖刺，已回退。真正被修的是「玻璃开 / 有大头像」时的主线程开销。
 */
@Composable
fun GlassSurface(
    t: ThemeDef,
    shape: Shape,
    modifier: Modifier = Modifier,
    plainColor: Color,
    plainBorder: Color? = null,
    content: @Composable () -> Unit,
) {
    val spec = t.glassSpec(LocalThemeDark.current, MaterialTheme.colorScheme.primary)
    // ★ 位置用 State 存、绘制期读（不引子组合）；✗ 不用 `var pos by` —— 那样一移动就重组
    val posState = remember { mutableStateOf(Offset.Zero) }

    Box(
        modifier
            .clip(shape)
            .onGloballyPositioned { posState.value = it.positionInWindow() },
    ) {
        if (spec.on) {
            // ① 玻璃层 —— 糊的是「底色层」（A13 主题底色 + 自定义背景），按本元素在窗口的位置裁出那一块
            //   ★ r228：实心（不透明度 100%）/ 不支持真模糊 ⇒ blurActive=false ⇒ ✗ 不画模糊
            //   ★ 2026-12-06：模糊半径取**主题里的磨砂程度**（GlassSpec.blurRadiusDp）⇒ 设置页滑杆能真调粗细
            if (spec.blurActive) BlurredBackdrop(t, { posState.value }, spec.blurRadiusDp)
            // ② 半透明（面本身）
            Box(Modifier.matchParentSize().background(MaterialTheme.colorScheme.surface.copy(alpha = spec.alpha)))
            // ③ 色调层（无/茶色/★ 主题色/自定义 ＋ 浓度）
            if (spec.tint != null && spec.tintAlpha > 0f) {
                Box(Modifier.matchParentSize().background(spec.tint.copy(alpha = spec.tintAlpha)))
            }
            // ④ 高光（上亮下透 ⇒ 玻璃的边缘感）—— ★ 实心时跳过（玻璃层不抢戏）
            if (!spec.solid) {
                val hi = remember { Brush.verticalGradient(listOf(Color.White.copy(alpha = 0.13f), Color.Transparent)) }
                Box(Modifier.matchParentSize().background(hi))
            }
            // ⑤ 描边
            Box(
                Modifier.matchParentSize()
                    .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), shape),
            )
        } else {
            // ★ 关 ⇒ 完全回到 A13：铺原色 ＋ 原描边（判据⑤ 不留残影）
            Box(Modifier.matchParentSize().background(plainColor))
            if (plainBorder != null) {
                Box(Modifier.matchParentSize().border(1.dp, plainBorder, shape))
            }
        }
        Surface(
            color = Color.Transparent,
            contentColor = MaterialTheme.colorScheme.onSurface,
            shape = shape,
            modifier = Modifier,
            content = content,
        )
    }
}

/**
 * ★★ r247（乙-58 · **全局玻璃化**）：**统一玻璃卡片 / 玻璃行** —— 建在 r225 的 [GlassSurface] 之上。
 *
 * ★ 口径：★ **一处新样处处一致** —— 全 App 的卡片（原 `Card`）与行（原 `Surface(色=surfaceVariant)`）
 *   都改走这两个壳 ⇒ 玻璃参数**唯一出处**仍是主题（玻璃厚度 `glassAlpha` / 色调 `tint`＋浓度 `tintAmount`），
 *   ✗ 不许每个页面各写一套玻璃参数。
 *
 * · 【玻璃开】⇒ 走 [GlassSurface]：模糊 ＋ 半透明(厚度) ＋ 色调(浓度) ＋ 高光 ＋ 描边 ✓
 * · 【玻璃关】⇒ 只铺 `color`（＝原来的 Card/Surface 色）⇒ **完全回原样·不留残影**（判据「关无残影」）✓
 * · 描边**只由玻璃层自己画**（开时才有）⇒ 关的时候 ✗ 不给原卡片多描一条边（不回归）
 */
@Composable
fun GlassCard(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.medium,
    color: Color = MaterialTheme.colorScheme.surfaceContainerLow,
    content: @Composable () -> Unit,
) = GlassSurface(
    t = ThemeStore.current,
    shape = shape,
    modifier = modifier,
    plainColor = color,
    content = content,
)

/** ★★ r247：统一**玻璃行**（原 `Surface(color=surfaceVariant, shape=shapes.small)` 那种「标题＋一句话＋›」行） */
@Composable
fun GlassRow(
    modifier: Modifier = Modifier,
    shape: Shape = MaterialTheme.shapes.small,
    color: Color = MaterialTheme.colorScheme.surfaceVariant,
    content: @Composable () -> Unit,
) = GlassSurface(
    t = ThemeStore.current,
    shape = shape,
    modifier = modifier,
    plainColor = color,
    content = content,
)

/**
 * ★ 玻璃底下的「底色层副本」：把**窗口尺寸**的底色层（A13 主题底色 ＋ 自定义背景）
 * 按元素在窗口的位置平移后，裁进元素内、再整层加模糊。
 *
 * ★ 为什么用 Canvas 直接画、而不是放一个大 Box 再 translate：实测「整窗大图层 + 平移」这条组合
 *   在真机上模糊不生效（层太大/越界）；改成「按窗口偏移直接画进元素大小的 Canvas」后正常 ✓。
 *
 * |pos| = 本元素左上角在**窗口**里的坐标；底色层画在窗口原点 ⇒ 平移 -pos 即对齐。
 */
@Composable
private fun BoxScope.BlurredBackdrop(t: ThemeDef, posAt: () -> Offset, radiusDp: Float) {
    // ★ 只有「柔光玻璃」才加模糊；透明玻璃/茶色玻璃只透不糊（✗ 别把 clear 也糊了）
    val canBlur = t.glassBlur && blurUsable()
    Box(Modifier.matchParentSize().clipToBounds()) {
        GlassBackdropCopy(
            t = t,
            winOffsetAt = posAt,
            modifier = Modifier
                .fillMaxSize()
                .let { if (canBlur && radiusDp > 0f) it.blur(radiusDp.dp, edgeTreatment = BlurredEdgeTreatment.Rectangle) else it },
        )
    }
}

/** ★ 按窗口偏移把 A13 底色层画进本元素大小的一块（画法跟根节点 `ThemedBackdrop` 对齐）
 *  ★★ r278：`winOffset` 改成**取值函数** `winOffsetAt` —— 在 draw 期读 ⇒ 拖动时只重绘／不重组（P0-2 叠影修）。*/
@Composable
fun GlassBackdropCopy(t: ThemeDef, winOffsetAt: () -> Offset, modifier: Modifier = Modifier) {
    val ctx = LocalContext.current
    val cfg = LocalConfiguration.current
    val win = LocalWindowInfo.current.containerSize
    val winSize = Size(win.width.toFloat().coerceAtLeast(1f), win.height.toFloat().coerceAtLeast(1f))
    val op = (t.opacity.coerceIn(0, 100)) / 100f
    val scrimBase = LocalThemeScrimBase.current
    val scrimNow = t.scrim(LocalThemeDark.current)   // ★ r228：亮/暗各一档
    val bmp = if (t.bgKind == BgKind.IMAGE && t.bgImage.isNotBlank()) {
        remember(t.bgImage, cfg.screenWidthDp, cfg.screenHeightDp) {
            BgImageCache.load(ctx, t.bgImage, cfg.screenWidthDp.coerceAtLeast(1) * 2, cfg.screenHeightDp.coerceAtLeast(1) * 2)
        }
    } else null

    Canvas(modifier) {
        val wo = winOffsetAt()
        val off = Offset(-wo.x, -wo.y)
        // ① 主题底色（打底，不透明；跟根节点一致）
        drawRect(color = scrimBase, topLeft = off, size = winSize)
        // ② 自定义背景（纯色 / 渐变 / 图，alpha = 不透明度）
        when (t.bgKind) {
            BgKind.SOLID ->
                drawRect(color = Color(t.bg1).copy(alpha = op), topLeft = off, size = winSize)
            BgKind.GRADIENT ->
                drawRect(
                    brush = Brush.verticalGradient(
                        listOf(Color(t.bg1).copy(alpha = op), Color(t.bg2).copy(alpha = op)),
                        startY = off.y, endY = off.y + winSize.height,
                    ),
                    topLeft = off, size = winSize,
                )
            BgKind.IMAGE -> if (bmp != null) {
                // 复刻 Image(ContentScale.Crop)：等比放大到铺满窗口、居中裁切
                val s = max(winSize.width / bmp.width, winSize.height / bmp.height)
                val dw = bmp.width * s
                val dh = bmp.height * s
                drawImage(
                    image = bmp,
                    dstOffset = IntOffset((off.x + (winSize.width - dw) / 2f).roundToInt(), (off.y + (winSize.height - dh) / 2f).roundToInt()),
                    dstSize = IntSize(dw.roundToInt(), dh.roundToInt()),
                    filterQuality = FilterQuality.Low,
                    alpha = op,
                )
            } else {
                drawRect(color = Color(t.bg1).copy(alpha = op), topLeft = off, size = winSize)
            }
            BgKind.NONE -> Unit
        }
        // ③ 可读性遮罩（跟根节点一致：上浅下深）—— ★ 按模式取对应那一档
        if (scrimNow > 0) {
            val f = (scrimNow.coerceIn(0, 100)) / 100f
            drawRect(
                brush = Brush.verticalGradient(
                    listOf(scrimBase.copy(alpha = 0.55f * f), scrimBase.copy(alpha = 0.80f * f)),
                    startY = off.y, endY = off.y + winSize.height,
                ),
                topLeft = off, size = winSize,
            )
        }
    }
}
