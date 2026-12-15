package top.nephari.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.BlurredEdgeTreatment
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.roundToInt

/**
 * ★★ r300（高级设计工坊）：个性化主题
 *
 * 四个板块：色彩与明暗 / 背景与视觉质感 / 气泡与排版细节 / 预置方案管理。
 * 顶部是一张**所见即所得**的微缩聊天预览：用户气泡（右）＋助手气泡（左，带说明文字）＋操作胶囊，
 * 背后实时铺当前背景（纯色/渐变/相册图）与可读性遮罩 ⇒ 调什么立刻看到什么。
 *
 * ★ 一切改动走 `ThemeStore.patch/update`（持久化 + Compose 生效态一起写）⇒ 全 App 立刻重组。
 * ★ 间距一律 `Neph.spacing.space1..space6`（4dp 网格），不再手写 8/12/16dp。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ThemePageScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val t = ThemeStore.current
    ThemeStore.rev   // 订阅：换背景图等强制刷新
    // 亮/暗两套参数分开存（字色 / 中性面彩度 / 遮罩 / 玻璃厚度）
    val sysDark = isSystemInDarkTheme()
    val effDark = when (t.mode) { 1 -> true; 2 -> false; else -> sysDark }
    var editDark by remember { mutableStateOf(effDark) }
    LaunchedEffect(effDark) { editDark = effDark }

    SettingsSubPage("个性化主题", onBack) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space4),
        ) {
            // ═════════ 实时预览（所见即所得） ═════════
            NephSectionHeader("实时预览")
            ThemeChatPreview(t, editDark)
            Text(
                "预览里的气泡、胶囊与背景都取当前主题的真实参数；改下面的选项，这张图会立刻跟着变。",
                style = Neph.type.label, color = Neph.colors.muted,
            )

            // ═════════ 板块 1 · 色彩与明暗模式 ═════════
            NephSectionHeader("色彩与明暗模式")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3)) {
                    Text("明暗模式", style = Neph.type.bodyStrong)
                    MotionPillSelector(
                        options = listOf("跟随系统", "常暗", "常亮"),
                        selectedIndex = t.mode.coerceIn(0, 2),
                        onSelect = { v ->
                            ThemeStore.patch { it.copy(mode = v) }
                            editDark = when (v) { 1 -> true; 2 -> false; else -> sysDark }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    HorizontalDivider()

                    Text(
                        "正在编辑：${if (editDark) "暗色" else "亮色"}的一套参数",
                        style = Neph.type.bodyStrong,
                    )
                    MotionPillSelector(
                        options = listOf("亮色", "暗色"),
                        selectedIndex = if (editDark) 1 else 0,
                        onSelect = { editDark = it == 1 },
                        modifier = Modifier.width(160.dp),
                    )
                    Text(
                        "亮色与暗色的文字颜色、中性面彩度、遮罩与玻璃厚度分别保存，建议两套都调一遍。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )

                    HorizontalDivider()

                    Text("调色板预设", style = Neph.type.bodyStrong)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        ThemeStore.presets.forEach { p ->
                            val selected = t.paletteId == p.id
                            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                                Box(
                                    Modifier.size(40.dp).clip(MaterialTheme.shapes.medium)
                                        .background(if (p.id == "dynamic") MaterialTheme.colorScheme.surfaceVariant else Color(p.seed))
                                        .border(
                                            width = if (selected) 3.dp else 1.dp,
                                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                                            shape = MaterialTheme.shapes.medium,
                                        )
                                        .clickable {
                                            ThemeStore.patch {
                                                it.copy(paletteId = p.id, seed = if (p.seed != 0L) p.seed else it.seed)
                                            }
                                        },
                                )
                                Text(p.label.take(4), style = Neph.type.micro, color = Neph.colors.muted, maxLines = 1)
                            }
                        }
                    }
                    Text(
                        if (t.paletteId == "dynamic") "当前：跟随壁纸动态取色（Android 12+）"
                        else "当前：" + (if (t.paletteId == "custom") "自定义" else ThemeStore.paletteOf(t.paletteId).label) +
                            " · 种子 #" + ThemeStore.hex(t.seed),
                        style = Neph.type.label, color = Neph.colors.muted,
                    )

                    var showCustom by remember { mutableStateOf(t.paletteId == "custom") }
                    TextButton(onClick = { showCustom = !showCustom }) {
                        Text(if (showCustom) "收起自定义色" else "自定义种子色", style = Neph.type.body)
                    }
                    if (showCustom) {
                        HsvPicker("种子色", t.seed) { c ->
                            ThemeStore.patch { it.copy(paletteId = "custom", seed = c) }
                        }
                    }

                    HorizontalDivider()

                    PctSlider(
                        if (editDark) t.neutralChromaDark else t.neutralChromaLight,
                        label = { "中性面彩度（${if (editDark) "暗色" else "亮色"}）：$it%" },
                    ) { v ->
                        ThemeStore.patch { if (editDark) it.copy(neutralChromaDark = v) else it.copy(neutralChromaLight = v) }
                    }
                    Text(
                        "数值越大，背景与卡片的底色越偏向主题色；仅预设与自定义种子色生效，动态取色不受影响。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }

            // ═════════ 板块 2 · 背景与视觉质感 ═════════
            NephSectionHeader("背景与视觉质感")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3)) {
                    Text("背景类型", style = Neph.type.bodyStrong)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        BgKind.entries.forEach { k ->
                            FilterChip(
                                selected = t.bgKind == k,
                                onClick = { ThemeStore.patch { it.copy(bgKind = k) } },
                                label = { Text(bgKindLabel(k), style = Neph.type.body) },
                            )
                        }
                    }

                    when (t.bgKind) {
                        BgKind.NONE -> Text(
                            "不铺自定义背景，使用主题自身底色。",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                        BgKind.SOLID -> HsvPicker("背景色", t.bg1) { c -> ThemeStore.patch { it.copy(bg1 = c) } }
                        BgKind.GRADIENT -> {
                            HsvPicker("渐变色 A（上）", t.bg1) { c -> ThemeStore.patch { it.copy(bg1 = c) } }
                            HsvPicker("渐变色 B（下）", t.bg2) { c -> ThemeStore.patch { it.copy(bg2 = c) } }
                        }
                        BgKind.IMAGE -> {
                            // 选图走相册（Photo Picker），选完立刻落盘到私有目录 ⇒ 即时生效、跨重启可用
                            val picker = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri ->
                                if (uri != null) {
                                    val path = copyPickedImageToPrivate(ctx, uri, "theme", "bg_")
                                    if (path != null) ThemeStore.patch { it.copy(bgKind = BgKind.IMAGE, bgImage = path) }
                                }
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        if (t.bgImage.isBlank()) "未选择背景图片"
                                        else "已选：" + t.bgImage.takeLast(40),
                                        style = Neph.type.body,
                                        color = if (t.bgImage.isBlank()) Neph.colors.muted else Neph.colors.text,
                                    )
                                }
                                TextButton(onClick = {
                                    picker.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                                }) { Text(if (t.bgImage.isBlank()) "从相册选图" else "重新选择", style = Neph.type.body) }
                                if (t.bgImage.isNotBlank()) {
                                    TextButton(onClick = { ThemeStore.patch { it.copy(bgImage = "") } }) {
                                        Text("清除", style = Neph.type.body)
                                    }
                                }
                            }
                        }
                    }

                    HorizontalDivider()

                    PctSlider(t.opacity, label = { "背景不透明度：$it%" }) { v -> ThemeStore.patch { it.copy(opacity = v) } }
                    Text(
                        "100% 为实色渲染（性能最好）；调低能透出主题底色，更有层次。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )

                    PctSlider(
                        if (editDark) t.scrimDark else t.scrimLight,
                        label = { "可读性遮罩（${if (editDark) "暗色" else "亮色"}）：$it%" },
                    ) { v ->
                        ThemeStore.patch { if (editDark) it.copy(scrimDark = v) else it.copy(scrimLight = v) }
                    }
                    Text(
                        "花底或浅底上压一层主题底色，文字才读得清；调太高会盖掉背景。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )

                    SettingsToggleRow(
                        "全应用全局背景", t.globalBg,
                        { v -> ThemeStore.patch { it.copy(globalBg = v) } },
                        description = if (t.globalBg) "开：会话列表、聊天与设置都铺这层背景"
                            else "关：只在聊天页铺背景",
                    )

                    HorizontalDivider()

                    // ---- 玻璃质感 ----
                    SettingsToggleRow(
                        "玻璃质感", t.glassOn,
                        { v -> ThemeStore.patch { it.copy(glassOn = v) } },
                        description = if (t.glassOn) "开：输入框、顶栏与重点卡片是玻璃层，叠在背景之上"
                            else "关：回到普通的半透明/纯色面板",
                    )
                    Text(glassSupportLine(), style = Neph.type.label, color = Neph.colors.muted)

                    if (t.glassOn) {
                        // ★★ 2026-12-06（作者："做成两版 透明和磨砂，程度还能在设置里调"）
                        //   ① 质感双版卡片：点一下套用推荐组合 ② 下面两个滑杆再微调透明度 / 磨砂程度
                        Text("质感版式", style = Neph.type.bodyStrong)
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                        ) {
                            GlassStyleCard(
                                modifier = Modifier.weight(1f),
                                style = GlassStyle.CLEAR,
                                selected = t.glassStyle() == GlassStyle.CLEAR,
                                onClick = { ThemeStore.applyGlassStyle(GlassStyle.CLEAR) },
                            )
                            GlassStyleCard(
                                modifier = Modifier.weight(1f),
                                style = GlassStyle.FROSTED,
                                selected = t.glassStyle() == GlassStyle.FROSTED,
                                onClick = { ThemeStore.applyGlassStyle(GlassStyle.FROSTED) },
                            )
                        }
                        Text(
                            "两版只是一键套用推荐值（透明＝不糊底 + 清掉色调；磨砂＝真模糊 + 略厚）。已存的主题也能随时切过来，下面还能自己微调。",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )

                        // ② 透明度（卡片自身的厚度：大 ⇒ 更实、更不透）
                        NumSlider(
                            (if (editDark) t.glassAlphaDark else t.glassAlphaLight).toFloat(),
                            range = 10f..80f,
                            label = { "透明度（${if (editDark) "暗色" else "亮色"}）：$it%" },
                        ) { v ->
                            ThemeStore.patch { if (editDark) it.copy(glassAlphaDark = v) else it.copy(glassAlphaLight = v) }
                        }
                        Text(
                            "10% 最透（背景和壁纸直接透上来），80% 最厚（多盖一层，字最稳）；亮暗两套分开存，建议各调一遍。",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )

                        // ③ 磨砂程度（模糊半径）—— 只有磨砂版才有意义
                        if (t.glassBlur) {
                            NumSlider(
                                t.blurRadius(),
                                range = ThemeDef.BLUR_MIN.toFloat()..ThemeDef.BLUR_MAX.toFloat(),
                                unit = "dp",
                                label = { "磨砂程度：${it}dp" },
                                describe = { v ->
                                    when {
                                        v <= 8 -> "轻雾：还能看出背景轮廓"
                                        v <= 18 -> "适中：柔化但保留色彩层次"
                                        v <= 26 -> "浓磨砂：背景只剩颜色"
                                        else -> "极浓：背景几乎完全化开"
                                    }
                                },
                            ) { v -> ThemeStore.patch { it.copy(blurRadiusDp = v) } }
                            Text(
                                if (blurUsable()) "数值越大糊得越狠（4dp 只是轻雾，32dp 是浓郁深磨砂）；真屏上拖一下就能看出差别。"
                                else "本机不支持真模糊，已如实降级为半透明 —— 这个数值会存下来，换到支持的机子上就能看到效果。",
                                style = Neph.type.label, color = Neph.colors.muted,
                            )
                        } else {
                            Text(
                                "当前是纯净透明版：卡片只透不糊，没有磨砂程度可调；想要柔光毛玻璃就点上面的「朦胧磨砂」。",
                                style = Neph.type.label, color = Neph.colors.muted,
                            )
                        }

                        Text("色调", style = Neph.type.bodyStrong)
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                        ) {
                            listOf("none" to "无", "tea" to "茶色", "primary" to "主题色", "custom" to "自定义").forEach { (k, label) ->
                                FilterChip(
                                    selected = t.tintKind == k,
                                    onClick = { ThemeStore.patch { it.copy(tintKind = k) } },
                                    label = { Text(label, style = Neph.type.body) },
                                )
                            }
                        }
                        if (t.tintKind == "custom") {
                            HsvPicker("色调色", if (t.tint != 0L) t.tint else 0xFFA9714B) { c ->
                                ThemeStore.patch { it.copy(tint = c) }
                            }
                        }
                        if (t.tintKind != "none") {
                            PctSlider(t.tintAmount, label = { "色调浓度：$it%" }) { v ->
                                ThemeStore.patch { it.copy(tintAmount = v) }
                            }
                        }

                        // 现场样张：这块面板本身就是玻璃
                        GlassSurface(
                            t = t,
                            shape = MaterialTheme.shapes.large,
                            modifier = Modifier.fillMaxWidth().height(72.dp),
                            plainColor = MaterialTheme.colorScheme.surfaceContainerHighest,
                        ) {
                            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                                Text("玻璃上的文字：浅底、花底都要看得清", style = Neph.type.body, color = Neph.colors.text)
                            }
                        }
                    }
                }
            }

            // ═════════ 板块 3 · 气泡与排版细节 ═════════
            NephSectionHeader("气泡与排版细节")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3)) {
                    Text("圆角风格", style = Neph.type.bodyStrong)
                    MotionPillSelector(
                        options = listOf("圆润", "标准", "方正"),
                        selectedIndex = t.radiusStyle.coerceIn(0, 2),
                        onSelect = { v -> ThemeStore.patch { it.copy(radiusStyle = v) } },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "气泡、输入框与卡片统一跟这套圆角走（一处定样，全 App 一致）。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )

                    HorizontalDivider()

                    Text("文字颜色", style = Neph.type.bodyStrong)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        FilterChip(
                            selected = t.textKind != "custom",
                            onClick = { ThemeStore.patch { it.copy(textKind = "follow") } },
                            label = { Text("跟随主题", style = Neph.type.body) },
                        )
                        FilterChip(
                            selected = t.textKind == "custom",
                            onClick = {
                                ThemeStore.patch {
                                    val cur0 = if (editDark) it.textColorDark else it.textColorLight
                                    val d = if (cur0 != 0L) cur0 else 0xFF1B1B1F
                                    if (editDark) it.copy(textKind = "custom", textColorDark = d)
                                    else it.copy(textKind = "custom", textColorLight = d)
                                }
                            },
                            label = { Text("自定义文字色", style = Neph.type.body) },
                        )
                    }
                    if (t.textKind == "custom") {
                        val cur = if (t.textColor(editDark) != 0L) t.textColor(editDark) else 0xFF1B1B1F
                        HsvPicker("文字色（${if (editDark) "暗色" else "亮色"}）", cur) { c ->
                            ThemeStore.patch {
                                if (editDark) it.copy(textKind = "custom", textColorDark = c)
                                else it.copy(textKind = "custom", textColorLight = c)
                            }
                        }
                        // WCAG 对比度智能自检（正文目标 7:1），对「正在编辑那一套」的底色算
                        val bg = ThemeColor.baseScheme(t, editDark, ctx).background
                        val ratio = ThemeColor.contrastRatio(Color(cur.toInt()), bg)
                        if (ratio < 7.0) {
                            Text(
                                "对比度不足 %.2f:1（正文建议 ≥ 7:1），显示时会自动压深或提亮".format(ratio),
                                style = Neph.type.label, color = Neph.colors.danger,
                            )
                        } else {
                            Text("对比度达标 %.2f:1".format(ratio), style = Neph.type.label, color = Neph.colors.positive)
                        }
                    }
                    Text(
                        "覆盖正文与次要文字，不改按钮和胶囊上的字。正文建议 7:1、次要文字 4.5:1；" +
                            "玻璃与背景图的最终效果仍需目测。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }

            // 输入框与对话样式（原「个性化」并入此处）
            PersonalizationSection()

            // ═════════ 板块 4 · 预置方案管理 ═════════
            NephSectionHeader("预置方案管理")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3)) {
                    // ★★ 2026-12-05：四套签名级内置方案 —— 老用户存档里没有也能一键载入
                    Text("内置签名方案", style = Neph.type.bodyStrong)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        ThemeStore.builtins.forEach { b ->
                            FilterChip(
                                selected = t.id == b.id,
                                onClick = { ThemeStore.loadBuiltin(b.id) },
                                label = { Text(b.name, style = Neph.type.body) },
                            )
                        }
                    }
                    Text(
                        "出厂调过的完整方案（明暗、背景、玻璃、圆角一起设好）；点一下即载入，这套上的手动改动会回到出厂值。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )

                    HorizontalDivider()

                    Text("已保存的主题", style = Neph.type.bodyStrong)
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        ThemeStore.all.forEach { th ->
                            FilterChip(
                                selected = th.id == t.id,
                                onClick = { ThemeStore.switchTo(th.id) },
                                label = { Text(th.name, style = Neph.type.body) },
                            )
                        }
                    }
                    var newName by remember { mutableStateOf("") }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        OutlinedTextField(
                            value = newName, onValueChange = { newName = it },
                            label = { Text("新主题名称") }, singleLine = true,
                            modifier = Modifier.weight(1f),
                        )
                        Spacer(Modifier.width(Neph.spacing.space2))
                        Button(onClick = {
                            ThemeStore.saveAs(newName.ifBlank { "主题 ${ThemeStore.all.size + 1}" })
                            newName = ""
                        }) { Text("保存为新主题", style = Neph.type.body) }
                    }
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        OutlinedButton(onClick = { ThemeStore.reset() }) {
                            Text("恢复默认", style = Neph.type.body)
                        }
                        if (ThemeStore.all.size > 1 && ThemeStore.all.any { it.id == t.id }) {
                            OutlinedButton(onClick = { ThemeStore.delete(t.id) }) {
                                Text("删除当前主题", style = Neph.type.body)
                            }
                        }
                    }
                }
            }

            Text(
                "主题配色由种子色动态计算生成；不透明度 100% 时走实色高效渲染，背景图片自动降采样并缓存。" +
                    "Android 12 以下设备会自动把柔光玻璃降级为半透明显示。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }
}

/** 背景类型的中文短标签（枚举自身的 label 更长，芯片上放不下） */
private fun bgKindLabel(k: BgKind): String = when (k) {
    BgKind.NONE -> "无背景"
    BgKind.SOLID -> "纯色"
    BgKind.GRADIENT -> "渐变"
    BgKind.IMAGE -> "相册图片"
}

/**
 * ★ 微缩聊天预览：真正像一段对话，而不是三个色块。
 * 用户气泡（右，primaryContainer）＋ 助手气泡（左，surface，带说明文字）＋ 操作胶囊；
 * 背后铺当前背景与可读性遮罩 ⇒ 配色、玻璃、遮罩一眼可见。
 */
@Composable
private fun ThemeChatPreview(t: ThemeDef, dark: Boolean) {
    val shape = MaterialTheme.shapes.extraLarge
    Box(
        Modifier.fillMaxWidth().heightIn(min = 232.dp).clip(shape)
            .background(MaterialTheme.colorScheme.background)
            .border(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f), shape),
    ) {
        if (t.hasBg) ThemedBackdrop(t, Modifier.matchParentSize())
        Column(
            Modifier.fillMaxSize().padding(Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("对话预览", style = Neph.type.labelStrong, color = Neph.colors.muted, modifier = Modifier.weight(1f))
                Text(if (dark) "暗色" else "亮色", style = Neph.type.micro, color = Neph.colors.muted)
            }

            // 用户消息（右，primaryContainer）
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                Column(
                    Modifier.widthIn(max = 250.dp).clip(MaterialTheme.shapes.large)
                        .background(MaterialTheme.colorScheme.primaryContainer)
                        .padding(horizontal = Neph.spacing.space3, vertical = Neph.spacing.space2),
                ) {
                    Text(
                        "帮我把这页的配色调柔和一点。",
                        style = Neph.type.body,
                        color = MaterialTheme.colorScheme.onPrimaryContainer,
                    )
                }
            }

            // 助手回复（左，surface，带一条精致的说明文字）
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                GlassSurface(
                    t = t,
                    shape = MaterialTheme.shapes.large,
                    modifier = Modifier.widthIn(max = 268.dp),
                    plainColor = MaterialTheme.colorScheme.surface,
                ) {
                    Column(Modifier.padding(horizontal = Neph.spacing.space3, vertical = Neph.spacing.space2)) {
                        Text(
                            "好了，我降低了彩度、留足了对比度，现在读起来很舒服。",
                            style = Neph.type.body, color = Neph.colors.text,
                        )
                        Text(
                            "对比度 %.1f:1 · 正文达标".format(7.4),
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                    }
                }
            }

            // 小操作胶囊
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
                Box(
                    Modifier.clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary.copy(alpha = 0.12f))
                        .border(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.35f), CircleShape)
                        .padding(horizontal = Neph.spacing.space3, vertical = Neph.spacing.space1),
                ) {
                    Text("应用这组搭配", style = Neph.type.label, color = Neph.colors.primary)
                }
            }
        }
    }
}

/**
 * ★★ 2026-12-06：**质感版式卡片** —— 小样张＋名字＋一句话，点一下一键套用该版式的推荐组合。
 *
 * ★ 样张用真实参数画：透明版⇒背景彩条保持清彻、玻璃面很薄；磨砂版⇒彩条先糊一层再盖玻璃面
 *   （用当前磨砂程度的 40% 缩放，免得 40dp 高的小卡被涂成一片灰）⇒ 两版一眼分得清。
 */
@Composable
private fun GlassStyleCard(
    modifier: Modifier,
    style: GlassStyle,
    selected: Boolean,
    onClick: () -> Unit,
) {
    val shape = MaterialTheme.shapes.large
    val accent = MaterialTheme.colorScheme.primary
    Column(
        modifier
            .clip(shape)
            .background(if (selected) accent.copy(alpha = 0.10f) else MaterialTheme.colorScheme.surfaceContainerLow)
            .border(if (selected) 2.dp else 1.dp, if (selected) accent else MaterialTheme.colorScheme.outlineVariant, shape)
            .clickable(onClick = onClick)
            .padding(Neph.spacing.space2),
        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
    ) {
        GlassStyleSwatch(style, Modifier.fillMaxWidth().height(40.dp))
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("${style.emoji} ${style.title}", style = Neph.type.bodyStrong, color = if (selected) accent else Neph.colors.text)
        }
        Text(style.hint, style = Neph.type.label, color = Neph.colors.muted)
        Text(
            if (selected) "当前使用中" else "点一下切换",
            style = Neph.type.micro,
            color = if (selected) accent else Neph.colors.muted,
        )
    }
}

/** 版式样张：一条渐变彩条 ＋ 一块半透明面板（磨砂版把彩条先糊一下） */
@Composable
private fun GlassStyleSwatch(style: GlassStyle, modifier: Modifier) {
    val shape = MaterialTheme.shapes.small
    val r = (ThemeStore.current.blurRadius() * 0.4f).coerceIn(0f, 10f)
    Box(modifier.clip(shape)) {
        Box(
            Modifier.matchParentSize()
                .let {
                    if (style.blurs && blurUsable() && r > 0f)
                        it.blur(r.dp, edgeTreatment = BlurredEdgeTreatment.Rectangle)
                    else it
                }
                .background(
                    Brush.linearGradient(
                        listOf(Color(0xFF6FA8E8), Color(0xFF9B7FE0), Color(0xFFE89B6F)),
                    ),
                ),
        )
        Box(
            Modifier.align(Alignment.Center).fillMaxWidth(0.66f).fillMaxHeight(0.60f)
                .clip(shape)
                .background(
                    MaterialTheme.colorScheme.surface.copy(
                        alpha = when (style) {
                            GlassStyle.CLEAR -> 0.18f
                            GlassStyle.FROSTED -> 0.38f
                        },
                    ),
                )
                .border(1.dp, MaterialTheme.colorScheme.outline.copy(alpha = 0.35f), shape),
        )
    }
}

/**
 * 带本地态的数值滑杆 —— 拖动中只改本地 state（不写 store ⇒ 跟手），松手才提交一次。
 * 外部改（快捷档 / 钩子 / 亮暗切换）由 [LaunchedEffect] 单向同步进来。
 *
 * ★ 2026-12-06：`unit` 从写死的 `%` 拆出来 ⇒ 磨砂程度（dp）也能用同一根滑杆；
 *   `describe` 给一句人话（当前数值什么感觉），不传就不显示。
 */
@Composable
private fun NumSlider(
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    label: (Int) -> String,
    unit: String = "%",
    describe: ((Int) -> String)? = null,
    onCommit: (Int) -> Unit,
) {
    var local by remember { mutableStateOf(value) }
    LaunchedEffect(value) { local = value }
    val shown = local.roundToInt()
    Text(label(shown), style = Neph.type.body)
    ModernSlider(
        value = local,
        valueRange = range,
        onValueChange = { local = it },
        onValueChangeFinished = { onCommit(local.roundToInt()) },
        valueFormatter = { "${it.roundToInt()}$unit" },
    )
    if (describe != null) {
        Text(describe(shown), style = Neph.type.label, color = Neph.colors.muted)
    }
}

/** 百分比滑杆（默认 0..100 的 [NumSlider] 短写法） */
@Composable
private fun PctSlider(
    value: Int,
    range: ClosedFloatingPointRange<Float> = 0f..100f,
    label: (Int) -> String,
    onCommit: (Int) -> Unit,
) = NumSlider(value.toFloat(), range, label, "%", null, onCommit)

/**
 * 极简取色器：H / S / V 三滑杆 + 色块预览 + 色码输入（不引第三方取色库）。
 * 拖动中只改本地 h/s/v（不写 store ⇒ 不整页重组），松手才提交一次。
 */
@Composable
private fun HsvPicker(label: String, value: Long, onChange: (Long) -> Unit) {
    val hsv0 = remember { FloatArray(3).also { android.graphics.Color.colorToHSV(value.toInt(), it) } }
    var h by remember { mutableStateOf(hsv0[0]) }
    var s by remember { mutableStateOf(hsv0[1]) }
    var v by remember { mutableStateOf(hsv0[2]) }
    LaunchedEffect(value) {
        val a = FloatArray(3).also { android.graphics.Color.colorToHSV(value.toInt(), it) }
        if (h != a[0] || s != a[1] || v != a[2]) { h = a[0]; s = a[1]; v = a[2] }
    }
    fun cur() = android.graphics.Color.HSVToColor(floatArrayOf(h, s, v)).toLong() and 0xFFFFFFFFL

    // 色码输入（#RRGGBB）：拖滑杆 ⇒ 色码跟着变；输色码 ⇒ 滑杆动（双向同步）
    var hexText by remember { mutableStateOf(ThemeStore.hex(cur())) }
    var hexErr by remember { mutableStateOf("") }
    var hexEditing by remember { mutableStateOf(false) }
    LaunchedEffect(h, s, v) { if (!hexEditing) hexText = ThemeStore.hex(cur()) }

    Column(verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Box(
                Modifier.size(28.dp).clip(MaterialTheme.shapes.small)
                    .background(Color(android.graphics.Color.HSVToColor(floatArrayOf(h, s, v))))
                    .border(1.dp, MaterialTheme.colorScheme.outline, MaterialTheme.shapes.small),
            )
            Spacer(Modifier.width(Neph.spacing.space3))
            Text(label, style = Neph.type.caption, color = Neph.colors.muted)
            Spacer(Modifier.weight(1f))
            OutlinedTextField(
                value = hexText,
                onValueChange = { raw ->
                    hexText = raw
                    val parsed = ThemeStore.parseHex(raw)
                    if (parsed != null) {
                        hexErr = ""
                        val a = FloatArray(3).also { android.graphics.Color.colorToHSV(parsed.toInt(), it) }
                        h = a[0]; s = a[1]; v = a[2]
                        onChange(parsed)
                    } else {
                        hexErr = "色码要 6 位十六进制（如 #A9714B），未改色"
                    }
                },
                singleLine = true,
                isError = hexErr.isNotEmpty(),
                prefix = { Text("#", style = Neph.type.body) },
                textStyle = Neph.type.body,
                modifier = Modifier.width(120.dp).onFocusChanged { hexEditing = it.isFocused },
            )
        }
        if (hexErr.isNotEmpty()) {
            Text(hexErr, style = Neph.type.caption, color = Neph.colors.danger)
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("色相", modifier = Modifier.width(40.dp), style = Neph.type.caption)
            ModernSlider(
                value = h, valueRange = 0f..360f,
                onValueChange = { h = it }, onValueChangeFinished = { onChange(cur()) },
                valueFormatter = { "${it.roundToInt()}°" }, modifier = Modifier.weight(1f),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("饱和", modifier = Modifier.width(40.dp), style = Neph.type.caption)
            ModernSlider(
                value = s, valueRange = 0f..1f,
                onValueChange = { s = it }, onValueChangeFinished = { onChange(cur()) },
                valueFormatter = { "${(it * 100).roundToInt()}%" }, modifier = Modifier.weight(1f),
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text("明度", modifier = Modifier.width(40.dp), style = Neph.type.caption)
            ModernSlider(
                value = v, valueRange = 0.05f..1f,
                onValueChange = { v = it }, onValueChangeFinished = { onChange(cur()) },
                valueFormatter = { "${(it * 100).roundToInt()}%" }, modifier = Modifier.weight(1f),
            )
        }
    }
}
