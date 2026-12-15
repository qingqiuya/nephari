package top.nephari.ui

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.Prefs

/**
 * ★★ r224（乙-34 · A13 个性化主题）：主题模型 + 存储 + 多套
 *
 * 存的是一份 JSON（`Prefs.themeState`）：
 *   { "active": "<id>", "themes": [ {…ThemeDef…}, … ] }
 *
 * ★ 为什么是 Compose 状态（`by mutableStateOf`）：SharedPreferences 的读不是 Compose 状态，
 *   改它不会触发重组（2026-09-24 作者报过的坑，见 Theme.kt 顶注）。⇒ **持久化 + 生效态两个一起写**。
 */
enum class BgKind(val id: String, val label: String) {
    NONE("none", "无（跟随主题）"),
    SOLID("solid", "纯色"),
    GRADIENT("gradient", "渐变（两色）"),
    IMAGE("image", "图片（本地）");

    companion object {
        fun of(id: String?): BgKind = entries.firstOrNull { it.id == id } ?: NONE
    }
}

/** 一套主题 */
data class ThemeDef(
    val id: String,
    val name: String,
    /** 0 跟随系统 / 1 常暗 / 2 常亮 */
    val mode: Int = 0,
    /** "dynamic" = 动态取色（跟随壁纸）；否则是预设 id 或 "custom" */
    val paletteId: String = "dynamic",
    /** 种子色 ARGB（paletteId != dynamic 时生效） */
    val seed: Long = 0xFF4C6FE8,
    val bgKind: BgKind = BgKind.NONE,
    val bg1: Long = 0xFF12141A,
    val bg2: Long = 0xFF2A1E4A,
    /** content:// 或文件绝对路径 */
    val bgImage: String = "",
    /** 背景层不透明度 0..100 */
    val opacity: Int = 100,
    /** true = 全 App（作者 09-28 追加细化：全局化）；false = 仅聊天页 */
    val globalBg: Boolean = true,
    /** ★★ r228 暗色兼容：遮罩强度**亮/暗各一档**（同一张图两种模式需要的遮罩不同） */
    val scrimLight: Int = 40,
    val scrimDark: Int = 40,
    // ★★ A14 预留接口 → r225（乙-35）已启用：② 色调层 tint ＋ ① 玻璃层 glass
    /** 自定义色调色 ARGB（tintKind=="custom" 时生效；0 = 未设） */
    val tint: Long = 0L,
    /** 色调浓度 0~100（玻璃【偏什么色】的浓淡） */
    val tintAmount: Int = 0,
    /** 色调类型：none | tea（茶色）| custom（自定义色） */
    val tintKind: String = "none",
    /** 玻璃层开关（false ⇒ 完全回到 A13 的半透明/纯色，不留残影） */
    val glassOn: Boolean = false,
    /** true = 柔光玻璃（真模糊）；false = 透明玻璃（无模糊） */
    val glassBlur: Boolean = true,
    /** 玻璃层自身不透明度 5..85（大 ⇒ 更"实"、更看不清底）—— ★ 暗色下另给一档（否则发光/发黑） */
    val glassAlphaLight: Int = 32,
    val glassAlphaDark: Int = 32,
    /**
     * ★★ 2026-12-06（质感双版）：**磨砂程度** —— 模糊半径 dp，[BLUR_MIN]..[BLUR_MAX]，默认 16。
     *   · 只有「朦胧磨砂」（glassBlur=true）才真正作用到 `Modifier.blur`；纯透明版不看它。
     *   · 老存档没有这个键 ⇒ [ThemeStore.decode] 取默认 16（**向后兼容**，不破坏既有主题）。
     */
    val blurRadiusDp: Int = 16,
    // ★★ r228（乙-39）：大面积换色 ＋ 字体颜色 —— ★ 四项均**亮/暗分开存、分开算**
    /** ★ 中性面彩度 0..100（背景/卡片/分隔线带主题色的程度）—— 亮/暗各一档 */
    val neutralChromaLight: Int = 40,
    val neutralChromaDark: Int = 40,
    /** ★ 文字色档 —— "follow"（跟随主题，默认）/ "custom"（自定义文字色） */
    val textKind: String = "follow",
    /** ★ 自定义正文字色 ARGB —— ★ 亮/暗各一份（否则亮色配的深字切到暗色 ⇒ 看不见） */
    val textColorLight: Long = 0L,
    val textColorDark: Long = 0L,
    /** ★★ r300（设计工坊）：圆角风格 —— 0 圆润 / 1 标准 / 2 方正。气泡、输入框与卡片统一跟随 */
    val radiusStyle: Int = 1,
) {
    // ★★ r228 暗色兼容：按模式取"当前该用"的那一份
    fun neutralChroma(dark: Boolean): Int = if (dark) neutralChromaDark else neutralChromaLight
    fun scrim(dark: Boolean): Int = if (dark) scrimDark else scrimLight
    fun glassAlpha(dark: Boolean): Int = if (dark) glassAlphaDark else glassAlphaLight
    /** ★ 实际用于模糊的半径（夹到 4..32dp ⇒ 滑杆/老存档给什么怪值都不会糊成一团或没反应） */
    fun blurRadius(): Float = blurRadiusDp.coerceIn(BLUR_MIN, BLUR_MAX).toFloat()
    fun textColor(dark: Boolean): Long = if (dark) textColorDark else textColorLight
    val hasBg: Boolean get() = bgKind != BgKind.NONE
    /** 是否走"实心快路径"（100% 且纯色 ⇒ 直接铺不透明色，无 alpha 合成） */
    val solidFastPath: Boolean get() = hasBg && opacity >= 100

    companion object {
        /** 磨砂程度（模糊半径 dp）下限：再低就只剩描边、看不出柔化 */
        const val BLUR_MIN = 4
        /** 磨砂程度上限：再高整块糊成一片灰、还会明显掉帧 */
        const val BLUR_MAX = 32
        const val BLUR_DEFAULT = 16
    }
}

/**
 * ★★ 2026-12-06（作者："做成两版 透明和磨砂"）：**质感双版** —— 只此两版，用户一眼选完再微调。
 *
 * · [CLEAR]   ✨ 纯净透明：不糊底（glassBlur=false）、不加色调、卡片很透 ⇒ 背景与壁纸直接透上来
 * · [FROSTED] 🌫️ 朦胧磨砂：真模糊（Modifier.blur，API 31+）+ 略厚的半透明 ⇒ 温润柔光、文字更稳
 *
 * ★ 两版都只是**一组推荐参数**，点完照样能用下面的滑杆把透明度/磨砂程度调成自己的口味；
 *   内部仍是老的三件套（glassOn / glassBlur / glassAlpha + tintKind）⇒ **不动持久化格式**。
 */
enum class GlassStyle(
    val id: String,
    val emoji: String,
    val title: String,
    val hint: String,
    /** true = 这版带真模糊（磨砂程度滑杆才有意义） */
    val blurs: Boolean,
) {
    CLEAR(
        id = "clear",
        emoji = "✨",
        title = "纯净透明",
        hint = "高通透、不糊底，背景与壁纸直接透上来",
        blurs = false,
    ),
    FROSTED(
        id = "frosted",
        emoji = "🌫️",
        title = "朦胧磨砂",
        hint = "硬件加速毛玻璃，温润柔光，读字更稳更沉浸",
        blurs = true,
    );

    companion object {
        fun of(id: String?): GlassStyle = entries.firstOrNull { it.id == id } ?: FROSTED
    }
}

/** 当前这套属于哪一版（只看 glassBlur ⇒ 老主题也能正确落到某一版） */
fun ThemeDef.glassStyle(): GlassStyle = if (glassBlur) GlassStyle.FROSTED else GlassStyle.CLEAR

/**
 * 套用某一版的**推荐组合**（一键）：清透版顺手清掉色调层（否则不算"纯净"），磨砂版保住用户已选的模糊半径。
 * ★ 纯函数 ⇒ 单测直接断言，不必起 Compose。
 */
fun ThemeDef.withGlassStyle(style: GlassStyle): ThemeDef = when (style) {
    GlassStyle.CLEAR -> copy(
        glassOn = true,
        glassBlur = false,
        tintKind = "none",
        tintAmount = 0,
        glassAlphaLight = 22,
        glassAlphaDark = 26,
    )
    GlassStyle.FROSTED -> copy(
        glassOn = true,
        glassBlur = true,
        glassAlphaLight = 38,
        glassAlphaDark = 36,
        // 已经调过的半径保留；从没调过（或是脏值）⇒ 回到默认 16
        blurRadiusDp = if (blurRadiusDp in ThemeDef.BLUR_MIN..ThemeDef.BLUR_MAX) blurRadiusDp else ThemeDef.BLUR_DEFAULT,
    )
}

/** 预设调色板：名字 + 种子色（"dynamic" 不在此列 —— 那是"跟随壁纸"） */
data class Palette(val id: String, val label: String, val seed: Long)

object ThemeStore {

    /**
     * 预设调色板（★ 都是"种子色"，不是"写死的界面色" —— 整套方案仍由它生成）
     *
     * ★★ 2026-12-05（主题调优）：色名与种子色重新调过 —— 名字要能一眼认出气质，
     *   种子色统一往"低荧光、可长时间看"的方向压（色相不动，只收彩度/明度）。
     *   ★ `id` 一字未改 ⇒ 已存主题的 `paletteId` 照旧命中，不破坏既有持久化。
     */
    val presets: List<Palette> = listOf(
        Palette("dynamic", "动态取色（壁纸原生）", 0L),
        Palette("blue", "纯净海蓝", 0xFF1B6FD8),
        Palette("violet", "星夜紫", 0xFF7B4FD6),
        Palette("teal", "极客青", 0xFF0E9C9B),
        Palette("green", "松烟墨绿", 0xFF2E6B4F),
        Palette("amber", "琥珀暖阳", 0xFFC07818),
        Palette("crimson", "绯红微光", 0xFFC23B49),
        Palette("pink", "晚樱粉", 0xFFB84A76),
        Palette("espresso", "暖木茶褐", 0xFF8A6146),
        Palette("graphite", "冷雾石墨", 0xFF5A6570),
    )

    // ---------------- ★★ 2026-12-05：四套签名级内置主题 ----------------

    /** 内置主题固定 id（前缀 `builtin-` ⇒ 与用户自存主题 `t<base36>` 不会撞） */
    const val BUILTIN_ICE = "builtin-ice"
    const val BUILTIN_VIOLET = "builtin-violet"
    const val BUILTIN_GRAPHITE = "builtin-graphite"
    const val BUILTIN_PAPER = "builtin-paper"

    /**
     * 四套内置签名方案：**首次初始化（或恢复出厂）时全部注入 [all]，并默认激活【纯白极客】**。
     * 每套都是**完整定义**（不只是种子色）—— 明暗模式、背景层、玻璃厚度、中性面彩度、圆角一起给，
     * 因为"质感"来自这些参数的组合，光换一个种子色做不出来。
     *
     * ① 纯白极客：常亮 · 冷白微蓝 · 微透柔光玻璃 + 极细描边（致敬纯白海景房旗舰）
     * ② 星夜紫罗兰：常暗 · 深邃暗紫墨底渐变 · 蓝紫微光 + 柔和玻璃（专属风格）
     * ③ 深空石墨：常暗 · OLED 纯黑底 + 极客青碧强调（极简省电）
     * ④ 温暖纸质：常亮 · 暖木米白底 + 茶褐柔和对比（长阅读世界书/文档）
     */
    val builtins: List<ThemeDef> = listOf(
        ThemeDef(
            id = BUILTIN_ICE,
            name = "纯白极客",
            mode = 2, // 常亮
            paletteId = "blue",
            seed = 0xFFE8F1FF, // 近白的冷蓝：彩度极低 ⇒ 只在描边/强调色上透出一点微蓝
            bgKind = BgKind.GRADIENT,
            bg1 = 0xFFFDFEFF,
            bg2 = 0xFFEEF4FC,
            opacity = 96, // <100 ⇒ 玻璃层才生效（100% 是实心快路径，会自动关掉模糊）
            scrimLight = 8,
            scrimDark = 42,
            glassOn = true,
            glassBlur = true,
            glassAlphaLight = 20,
            glassAlphaDark = 38,
            tintKind = "custom",
            tint = 0xFF7FA8E8,
            tintAmount = 12,
            neutralChromaLight = 14,
            neutralChromaDark = 24,
            radiusStyle = 1,
        ),
        ThemeDef(
            id = BUILTIN_VIOLET,
            name = "星夜紫罗兰",
            mode = 1, // 常暗
            paletteId = "violet",
            seed = 0xFF9B6CFF,
            bgKind = BgKind.GRADIENT,
            bg1 = 0xFF151020, // 暗紫墨底 → 深紫
            bg2 = 0xFF2A1B45,
            opacity = 94,
            scrimLight = 30,
            scrimDark = 26,
            glassOn = true,
            glassBlur = true,
            glassAlphaLight = 34,
            glassAlphaDark = 30,
            tintKind = "primary",
            tintAmount = 16,
            neutralChromaLight = 30,
            neutralChromaDark = 52, // 暗色下要给更多彩度才看得见紫
            radiusStyle = 0, // 圆润：配合柔和紫光更优雅
        ),
        ThemeDef(
            id = BUILTIN_GRAPHITE,
            name = "深空石墨",
            mode = 1,
            paletteId = "teal",
            seed = 0xFF12C2B4,
            bgKind = BgKind.SOLID,
            bg1 = 0xFF000000, // 真纯黑（OLED 省电：黑像素不发光）
            opacity = 100, // 实心快路径：无 alpha 合成，最省
            scrimLight = 40,
            scrimDark = 20,
            glassOn = false, // 纯黑底不开玻璃（开了也只会发灰）
            neutralChromaLight = 10,
            neutralChromaDark = 20,
            radiusStyle = 2, // 方正：极客感
        ),
        ThemeDef(
            id = BUILTIN_PAPER,
            name = "温暖纸质",
            mode = 2,
            paletteId = "espresso",
            seed = 0xFF9A6B45,
            bgKind = BgKind.SOLID,
            bg1 = 0xFFF7EFE2, // 暖木米白，不是刺眼的纯白
            opacity = 100,
            scrimLight = 10,
            scrimDark = 46,
            glassOn = false,
            neutralChromaLight = 30, // 让卡片/分隔线带一点纸褐色，长看不发青
            neutralChromaDark = 30,
            radiusStyle = 1,
        ),
    )

    fun paletteOf(id: String?): Palette = presets.firstOrNull { it.id == id } ?: presets[0]

    /** 种子色偏移：明暗两套共享同一色相 */
    private fun defaultTheme(id: String = "default", name: String = "默认") = ThemeDef(id = id, name = name)

    // ---------------- Compose 生效态 ----------------

    /** 当前生效主题（唯一读口；改它 = 立即重组） */
    var current: ThemeDef by mutableStateOf(defaultTheme())
        private set

    /** 已保存的主题（含当前那套） */
    var all: List<ThemeDef> by mutableStateOf(listOf(defaultTheme()))
        private set

    /** 变更计数：改的是"同一 id"但需要强制刷新缓存（如换背景图）时 +1 */
    var rev: Int by mutableStateOf(0)
        private set

    private var inited = false

    fun init(ctx: Context) {
        if (inited) return
        inited = true
        val raw = Prefs.themeState
        // ★ 首次启动（无存档）⇒ 直接注入四套签名方案，默认【纯白极客】
        if (raw.isBlank()) { adoptBuiltins(); persist(); return }
        var parsedEmpty = false
        runCatching {
            val root = JSONObject(raw)
            val list = mutableListOf<ThemeDef>()
            val arr = root.optJSONArray("themes") ?: JSONArray()
            for (i in 0 until arr.length()) list.add(decode(arr.getJSONObject(i)))
            if (list.isEmpty()) {
                // ★ 存档在但里面一套都没有（只剩 active 之类）⇒ 视同首次初始化
                parsedEmpty = true
                return@runCatching
            }
            val act = root.optString("active", "")
            val cur = list.firstOrNull { it.id == act } ?: list[0]
            all = list
            current = cur
        }.onFailure {
            // 解析坏了 ⇒ 回默认，但**不覆盖**用户数据（下次成功写入才覆盖）
            all = listOf(defaultTheme()); current = all[0]
        }
        if (parsedEmpty) { adoptBuiltins(); persist() }
    }

    /** 首次初始化 / 恢复出厂：四套内置方案全进 [all]，激活【纯白极客】 */
    private fun adoptBuiltins() {
        all = builtins
        current = builtins.firstOrNull { it.id == BUILTIN_ICE } ?: builtins[0]
    }

    /**
     * ★ 载入某套内置签名方案（"加载预置方案"入口）。
     *   · 已在 [all] 里 ⇒ **按出厂定义覆盖**（用户在这套上的手动改动会被重置 —— 按钮文案已说明）；
     *   · 不在（老用户存档里没有内置套）⇒ 追加进 [all] 再切过去。
     * @return false = 没有这个 id
     */
    fun loadBuiltin(id: String): Boolean {
        val t = builtins.firstOrNull { it.id == id } ?: return false
        all = if (all.any { it.id == id }) all.map { if (it.id == id) t else it } else all + t
        current = t
        persist()
        rev++
        return true
    }

    /**
     * 改当前主题（生效态立即写；★ `persist=true` 才落盘）。
     * ★★ r228：拖滑杆时 `persist=false` —— **只改内存，不写盘** ⇒ 跟手、不卡；松手再 `persistNow()`。
     */
    fun update(t: ThemeDef, persist: Boolean = true) {
        current = t
        val idx = all.indexOfFirst { it.id == t.id }
        all = if (idx >= 0) all.toMutableList().also { it[idx] = t } else all + t
        if (persist) persistNow()
    }

    /**
     * 只改某几项（便捷）。
     * ★★ r228：`persist=false` ⇒ 只更新 Compose 生效态（拖动中用）；松手时调 `persistNow()` 落盘。
     */
    fun patch(persist: Boolean = true, block: (ThemeDef) -> ThemeDef) {
        update(block(current), persist)
        rev++
    }

    /** ★★ r228：把内存里的当前状态落盘（滑杆松手 / 一次性时机调） */
    fun persistNow() { persist() }

    /** ★★ 2026-12-06：一键套用质感版式（纯净透明 / 朦胧磨砂）—— 立刻生效并落盘 */
    fun applyGlassStyle(style: GlassStyle) {
        patch { it.withGlassStyle(style) }
    }

    /** 当前这套属于哪一版（设置页选中态用） */
    fun currentGlassStyle(): GlassStyle = current.glassStyle()

    /** 另存为新的一套并切过去 */
    fun saveAs(name: String) {
        val t = current.copy(id = "t" + System.currentTimeMillis().toString(36), name = name.ifBlank { "未命名" })
        all = all + t
        current = t
        persist()
    }

    /** 切到已存的一套 */
    fun switchTo(id: String) {
        val t = all.firstOrNull { it.id == id } ?: return
        current = t
        persist()
        rev++
    }

    /** 删除一套（当前那套被删 ⇒ 切到第一套） */
    fun delete(id: String) {
        if (all.size <= 1) return
        all = all.filterNot { it.id == id }
        if (current.id == id) current = all[0]
        persist()
        rev++
    }

    /** 恢复出厂：主题列表回到四套内置签名方案，并激活【纯白极客】 */
    fun reset() {
        adoptBuiltins()
        persist()
        rev++
    }

    private fun persist() {
        runCatching {
            val root = JSONObject()
            root.put("active", current.id)
            val arr = JSONArray()
            all.forEach { arr.put(encode(it)) }
            root.put("themes", arr)
            Prefs.themeState = root.toString()
        }
    }

    // ---------------- 一行 dump（设置页 / 自检共用） ----------------

    fun line(): String {
        val t = current
        val mode = when (t.mode) { 1 -> "常暗"; 2 -> "常亮"; else -> "跟随系统" }
        val pal = if (t.paletteId == "dynamic") "动态取色" else {
            val p = paletteOf(t.paletteId)
            if (t.paletteId == "custom") "自定义 #" + hex(t.seed) else p.label + " #" + hex(t.seed)
        }
        val bg = when (t.bgKind) {
            BgKind.NONE -> "无"
            BgKind.SOLID -> "纯色 #" + hex(t.bg1)
            BgKind.GRADIENT -> "渐变 #" + hex(t.bg1) + " → #" + hex(t.bg2)
            BgKind.IMAGE -> "图片 " + t.bgImage.takeLast(32)
        }
        val tk = when (t.tintKind) { "tea" -> "茶色"; "primary" -> "主题色"; "custom" -> "自定义#" + hex(if (t.tint != 0L) t.tint else 0xFFA9714B); else -> "无" }
        val gl = if (!t.glassOn) "关" else
            (if (t.glassBlur) "朦胧磨砂" else "纯净透明") +
                (if (t.glassBlur) "/模糊=${t.blurRadiusDp}dp" else "") +
                " · 厚度=亮${t.glassAlphaLight}/暗${t.glassAlphaDark}% · 色调=$tk · 浓度=${t.tintAmount}%"
        val tx = if (t.textKind == "custom")
            "自定义 亮#" + hex(t.textColorLight) + "/暗#" + hex(t.textColorDark) else "跟随主题"
        return "「${t.name}」模式=$mode · 调色板=$pal · 背景=$bg · 不透明度=${t.opacity}% · " +
            "遮罩=亮${t.scrimLight}/暗${t.scrimDark}% · 中性面彩度=亮${t.neutralChromaLight}/暗${t.neutralChromaDark}% · 文字=$tx · " +
            (if (t.globalBg) "全局" else "仅聊天页") +
            " · 玻璃=$gl · 共 ${all.size} 套"
    }

    fun hex(argb: Long): String = "%06X".format(argb and 0xFFFFFF)

    /**
     * ★★ r275（P4）：解析 6 位色码 —— 接受 `#RRGGBB` / `RRGGBB`（# 可选、大小写都行）⇒ ARGB Long；
     *   非法（长度不对 / 非十六进制）⇒ **返回 null**（调用方如实提示，✗ 不改色）。
     */
    fun parseHex(s: String): Long? {
        val h = s.trim().removePrefix("#").trim()
        if (h.length != 6) return null
        if (!h.all { it.isDigit() || it.lowercaseChar() in 'a'..'f' }) return null
        return 0xFF000000L or h.toLong(16)
    }

    // ---------------- JSON 编解码 ----------------

    // ★ 2026-12-06：改成 internal ⇒ 单测可断言「老存档缺 blurRadiusDp 也取默认 16」（向后兼容回归）
    internal fun encode(t: ThemeDef): JSONObject = JSONObject().apply {
        put("id", t.id); put("name", t.name); put("mode", t.mode)
        put("paletteId", t.paletteId); put("seed", t.seed)
        put("bgKind", t.bgKind.id); put("bg1", t.bg1); put("bg2", t.bg2)
        put("bgImage", t.bgImage); put("opacity", t.opacity)
        put("globalBg", t.globalBg)
        put("scrimLight", t.scrimLight); put("scrimDark", t.scrimDark)
        put("tint", t.tint); put("tintAmount", t.tintAmount); put("tintKind", t.tintKind)
        put("glassOn", t.glassOn); put("glassBlur", t.glassBlur)
        put("glassAlphaLight", t.glassAlphaLight); put("glassAlphaDark", t.glassAlphaDark)
        put("blurRadiusDp", t.blurRadiusDp)
        put("neutralChromaLight", t.neutralChromaLight); put("neutralChromaDark", t.neutralChromaDark)
        put("textKind", t.textKind)
        put("textColorLight", t.textColorLight); put("textColorDark", t.textColorDark)
        put("radiusStyle", t.radiusStyle)
    }

    internal fun decode(o: JSONObject): ThemeDef = ThemeDef(
        id = o.optString("id", "default"),
        name = o.optString("name", "默认"),
        mode = o.optInt("mode", 0),
        paletteId = o.optString("paletteId", "dynamic"),
        seed = o.optLong("seed", 0xFF4C6FE8),
        bgKind = BgKind.of(o.optString("bgKind", "none")),
        bg1 = o.optLong("bg1", 0xFF12141A),
        bg2 = o.optLong("bg2", 0xFF2A1E4A),
        bgImage = o.optString("bgImage", ""),
        opacity = o.optInt("opacity", 100),
        globalBg = o.optBoolean("globalBg", true),
        scrimLight = o.optInt("scrimLight", o.optInt("scrim", 40)),
        scrimDark = o.optInt("scrimDark", o.optInt("scrim", 40)),
        tint = o.optLong("tint", 0L),
        tintAmount = o.optInt("tintAmount", 0),
        tintKind = o.optString("tintKind", "none"),
        glassOn = o.optBoolean("glassOn", false),
        glassBlur = o.optBoolean("glassBlur", true),
        glassAlphaLight = o.optInt("glassAlphaLight", o.optInt("glassAlpha", 32)),
        glassAlphaDark = o.optInt("glassAlphaDark", o.optInt("glassAlpha", 32)),
        // ★ 向后兼容：老存档没这个键（也接受将来的旧名 blurRadius）⇒ 默认 16dp，并夹进合法区间
        blurRadiusDp = o.optInt("blurRadiusDp", o.optInt("blurRadius", ThemeDef.BLUR_DEFAULT)).coerceIn(ThemeDef.BLUR_MIN, ThemeDef.BLUR_MAX),
        neutralChromaLight = o.optInt("neutralChromaLight", o.optInt("neutralChroma", 40)),
        neutralChromaDark = o.optInt("neutralChromaDark", o.optInt("neutralChroma", 40)),
        textKind = o.optString("textKind", "follow"),
        textColorLight = o.optLong("textColorLight", o.optLong("textColor", 0L)),
        textColorDark = o.optLong("textColorDark", o.optLong("textColor", 0L)),
        radiusStyle = o.optInt("radiusStyle", 1),
    )

    /** ★★ r300：圆角档位 ⇒ 各尺寸圆角半径（dp）。0 圆润 / 1 标准 / 2 方正 */
    fun cornerRadii(style: Int): List<Float> = when (style.coerceIn(0, 2)) {
        0 -> listOf(4f, 14f, 18f, 24f, 32f)   // extraSmall, small, medium, large, extraLarge
        2 -> listOf(2f, 4f, 5f, 6f, 8f)
        else -> listOf(2f, 8f, 10f, 14f, 20f)
    }

    /** 便捷：Color ↔ ARGB Long */
    fun Color.argb(): Long = this.toArgb().toLong() and 0xFFFFFFFFL
}
