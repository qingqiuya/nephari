package top.nephari.ui

import android.content.Context
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.List
import androidx.compose.material.icons.filled.AccountCircle
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Face
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.Info
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Share
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.DrawerState
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalDrawerSheet
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import top.nephari.Prefs
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * ★★ r238（乙-49 · A9）：**统一导航（NAV）** —— 目标页 id（抽屉里每一项的唯一标识）
 *   ✗ 不新造路由：每个 id 都指向**既有**的 NavKey（见 [NavItem.route]），改动面最小。
 */
object NavDest {
    const val CHAT_LIST = "list"
    const val TAVERN = "tavern"
    const val FAVORITES = "favorites"
    const val SKILLS = "skills"
    const val MCP = "mcp"
    const val WORLDINFO = "worldinfo"
    const val MEMORY = "memory"
    const val DOCS = "docs"
    const val THEME = "theme"
    const val SETTINGS = "settings"
    // ★★ r275（P2）：人格页也作为抽屉一项（作者点名的抽屉覆盖清单里有「人格」）
    const val PERSONAS = "personas"
    // ★★ r274（P5）：抽屉顶部档案卡 ⇒ 点开「用户档案」页（SettingsRoute(profile)）
    const val PROFILE = "profile"
}

/**
 * 一个抽屉条目。`route` 是**既有**路由的登记名（给自检钩子/台账对账用，✗ 不参与真导航）。
 */
data class NavItem(
    val id: String,
    val label: String,
    val sub: String,
    val route: String,
    val icon: ImageVector,
)

/**
 * ★★ r238（乙-49）：抽屉清单 —— **唯一出处**（UI 渲染 ＋ 自检钩子/台账都读它，✗ 不各写一份）。
 *   形态选了 **① 侧滑抽屉**（页面已 8 大类，底部导航栏挤不下 ⇒ 见台账 §1）。
 *   ★ 与既有入口**不冲突**：会话顶栏的「收藏 ★ / 设置 ⚙」、设置页那一串入口**全部保留**
 *     （抽屉只是**多一条**统一入口，✗ 不挪走原有的）。
 */
object NavDrawer {
    val entries: List<NavItem> = listOf(
        NavItem(NavDest.CHAT_LIST, "全部会话", "会话历史、置顶与归档", "ListRoute", Icons.AutoMirrored.Filled.List),
        NavItem(NavDest.TAVERN, "酒馆桌面", "多人与 AI 一起跑团", "TavernRoute", Icons.Filled.PlayArrow),
        NavItem(NavDest.FAVORITES, "收藏记录", "重要消息与历史收藏", "FavoritesRoute", Icons.Filled.Star),
        NavItem(NavDest.SKILLS, "技能库", "快捷指令与工作流模板", "SkillsRoute", Icons.Filled.Build),
        NavItem(NavDest.MCP, "MCP 服务", "外部 MCP 协议扩展工具", "McpRoute", Icons.Filled.Share),
        NavItem(NavDest.WORLDINFO, "世界设定集", "设定集与世界观知识库", "WorldInfoRoute", Icons.Filled.Info),
        NavItem(NavDest.MEMORY, "记忆库", "长期记忆与常驻事实", "MemoryRoute", Icons.Filled.Favorite),
        NavItem(NavDest.PERSONAS, "助手人格", "形象、角色设定与系统提示词", "SettingsRoute(personas)", Icons.Filled.AccountCircle),
        NavItem(NavDest.THEME, "界面外观", "色彩、质感与显示风格", "SettingsRoute(theme)", Icons.Filled.Face),
        NavItem(NavDest.DOCS, "使用文档", "功能指引与常见问题", "DocsRoute", Icons.Filled.Menu),
        NavItem(NavDest.SETTINGS, "系统设置", "模型、特权与系统偏好", "SettingsRoute()", Icons.Filled.Settings),
    )

    /** 一行 dump（自检钩子 / 台账用）：`标签→路由` */
    fun line(): String = entries.joinToString("｜") { "${it.label}-${it.route}" }

    /** ★ 可选（判据⑤）：上次停留的目标页 id（持久化在 [Prefs.navLast]） */
    fun last(): String = Prefs.navLast

    fun markLast(id: String) {
        if (id.isNotBlank()) Prefs.navLast = id
    }

    /**
     * ★★ r249 补（作者 09:45）：「这一页是**从抽屉**进去的吗？」
     *   ⇒ true 时，返回列表页 ⇒ 抽屉自动**展开**（回到抽屉，方便接着选）。
     *   ⇒ false（点会话 / 顶栏入口 …）返回列表 ⇒ 抽屉**保持关**。
     *   内存态（进程内有效，重启即清零）—— ✗ 不持久化（避免下次冷启动莫名弹抽屉）。
     */
    @Volatile
    var fromDrawer: Boolean = false
}

/** ★ 按目标像素降采样解码（头像只要头像框那么大，✗ 把整张照片解进内存） */
private fun decodeSampled(path: String, targetPx: Int): android.graphics.Bitmap? {
    if (path.isBlank()) return null
    val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
    android.graphics.BitmapFactory.decodeFile(path, bounds)
    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
    var sample = 1
    while (bounds.outWidth / (sample * 2) >= targetPx && bounds.outHeight / (sample * 2) >= targetPx) sample *= 2
    val opts = android.graphics.BitmapFactory.Options().apply { inSampleSize = sample }
    return runCatching { android.graphics.BitmapFactory.decodeFile(path, opts) }.getOrNull()
}

/** App 版本（抽屉页眉显示；读不到就留空，✗ 不写死） */
private fun appVersion(ctx: Context): String = runCatching {
    ctx.packageManager.getPackageInfo(ctx.packageName, 0).versionName.orEmpty()
}.getOrDefault("")

/**
 * 抽屉分组：**一张玻璃卡片装一组入口**（标题在卡片外面，卡片里只有行）。
 *
 * ★ 为什么这里不用 `GlassCard`：抽屉整面本身已经是一层 [GlassSurface]（自带模糊），
 *   再套 N 张 GlassCard ⇒ 每张都按窗口大小画一块模糊副本，滑出时会成倍加主线程开销（这条踩过）。
 *   所以内层只用「主题面 @半透明 ＋ 极细描边」做出同一族的质感 —— 颜色全部来自主题，
 *   亮/暗/自定义背景都跟着走，✗ 不写死任何色值。
 */
@Composable
private fun DrawerGroup(
    items: List<NavItem>,
    currentId: String,
    lastId: String,
    onGo: (String) -> Unit,
) {
    val shape = MaterialTheme.shapes.large
    Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = Neph.spacing.space3)
            .clip(shape)
            .background(Neph.colors.surface.copy(alpha = 0.42f), shape)
            .border(1.dp, Neph.colors.outline.copy(alpha = 0.45f), shape)
            .padding(Neph.spacing.space1),
    ) {
        items.forEachIndexed { i, e ->
            if (i > 0) {
                HorizontalDivider(
                    color = Neph.colors.outline.copy(alpha = 0.35f),
                    modifier = Modifier.padding(start = Neph.spacing.space4, end = Neph.spacing.space2),
                )
            }
            DrawerRow(
                item = e,
                selected = e.id == currentId,
                showLast = e.id == lastId && e.id != currentId,
                onClick = { onGo(e.id) },
            )
        }
    }
}

/** 一行入口：图标徽章 ＋ 标题/副标题 ＋（上次）/› */
@Composable
private fun DrawerRow(
    item: NavItem,
    selected: Boolean,
    showLast: Boolean,
    onClick: () -> Unit,
) {
    val shape = MaterialTheme.shapes.small
    Row(
        Modifier.fillMaxWidth()
            .clip(shape)
            .background(if (selected) Neph.colors.selection else Color.Transparent, shape)
            .a11yButton(item.label, state = if (selected) "当前页" else null)
            .clickable { onClick() }
            .heightIn(min = 48.dp)
            .padding(horizontal = Neph.spacing.space2, vertical = Neph.spacing.space2),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
    ) {
        // 图标徽章：选中 ⇒ 主色实心（图标用 onPrimary，亮暗都够对比）；未选 ⇒ 下沉面
        Box(
            Modifier.size(32.dp).clip(MaterialTheme.shapes.extraSmall)
                .background(if (selected) Neph.colors.primary else Neph.colors.surfaceSunken),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                item.icon,
                contentDescription = null,
                tint = if (selected) Neph.colors.onPrimary else Neph.colors.muted,
                modifier = Modifier.size(18.dp).a11yDecorative(),
            )
        }
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    item.label,
                    style = if (selected) Neph.type.bodyStrong else Neph.type.body,
                    color = if (selected) Neph.colors.primary else Neph.colors.text,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                if (showLast) {
                    Spacer(Modifier.width(Neph.spacing.space2))
                    Badge("上次", BadgeKind.LABEL)
                }
            }
            Text(
                item.sub,
                style = Neph.type.label,
                color = Neph.colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            IcChevronRight,
            contentDescription = null,
            tint = if (selected) Neph.colors.primary else Neph.colors.faint,
            modifier = Modifier.size(18.dp).a11yDecorative(),
        )
    }
}

/**
 * ★★ r238：抽屉面板（放进 `ModalNavigationDrawer` 的 `drawerContent`）。
 *
 * 动效对齐 r231 `ui/Motion.kt`：打开时 **200ms 淡入 ＋ 8dp 上移**（✗ 不自造时长/曲线）。
 * 颜色全走 `MaterialTheme.colorScheme` / `Neph.colors`（✗ 不写死色）⇒ 亮/暗/毛玻璃背景下都清晰。
 */
@Composable
fun NephariDrawerContent(
    drawerState: DrawerState,
    currentId: String,
    onGo: (String) -> Unit,
) {
    val cs = MaterialTheme.colorScheme
    val reduce = rememberReduceMotion()
    val ctx = LocalContext.current
    // ★ 版本号：一次读、记住（原先每次重组都问一遍 PackageManager）
    val ver = remember { appVersion(ctx) }
    // ★ 上次停留页：磁盘读放到后台（组合期只读一次 state）
    val last by produceState("") { value = withContext(Dispatchers.IO) { NavDrawer.last() } }

    // ★★ 2026-11-29（侧栏滑出卡顿）：这轮只改了两处“确定不会白改”的：
    //   ① 玻璃位置改成绘制期读（Glass.kt）—— 抽屉平移不再每帧重组整个玻璃子树；
    //   ② 档案/头像/上次页 离开主线程（见 DrawerProfileCard）。
    //   “移动期冻结模糊”试过一版，实测安静时反而多一帧尖刺（p99 24→81ms）⇒ 已回退，不再加。

    // ★ 打开动画：0→1；减少动画 ⇒ 直接到位（✗ 无补间）。用 Motion 的时长/曲线。
    val p = remember { Animatable(0f) }
    LaunchedEffect(drawerState.isOpen) {
        if (drawerState.isOpen) {
            if (reduce) p.snapTo(1f)
            else { p.snapTo(0f); p.animateTo(1f, tween(Motion.DUR_BASE, easing = Motion.Emphasized)) }
        }
    }
    val dy = with(LocalDensity.current) { 8.dp.toPx() }
    val drawerShape = MaterialTheme.shapes.large.copy(
        topStart = androidx.compose.foundation.shape.ZeroCornerSize,
        bottomStart = androidx.compose.foundation.shape.ZeroCornerSize,
    )

    ModalDrawerSheet(
        // ★★ r275（P6）：抽屉不再是写死的实心面 —— 容器透明，玻璃层自己画（与全局玻璃参数联动）
        drawerContainerColor = Color.Transparent,
        drawerContentColor = cs.onSurface,
        drawerShape = drawerShape,
        drawerTonalElevation = 0.dp,
        // ★★ 2026-11-29（作者：「顶部和底部没铺满」）：M3 默认把 `DrawerDefaults.windowInsets` 加在 sheet 里，
        //   而我们把 sheet 底色设成了透明、真正可见的面是里面的 GlassSurface ⇒ insets 那两条缝隙
        //   露出的是遮罩（状态栏、手势条各一条）。这里把 sheet 的 insets 置 0，改成「内容自己让位」：
        //   面铺满整屏，字/图标仍然避开状态栏与导航栏（见下面 Column 的 windowInsetsPadding）。
        windowInsets = WindowInsets(0, 0, 0, 0),
        modifier = Modifier.widthIn(max = 320.dp),
    ) {
        // ★★ r275（P6）：抽屉内容裹进【玻璃】—— 玻璃开 ⇒ 透明/柔光；关 ⇒ 铺 plainColor（实心，无残影）
        GlassSurface(
            t = ThemeStore.current,
            shape = drawerShape,
            modifier = Modifier.fillMaxSize(),
            plainColor = cs.surface,
        ) {
            Column(
                Modifier.fillMaxSize()
                    // ★★ 2026-11-29：内容避开状态栏/导航栏（面已铺满，见 sheet 的 windowInsets = 0）
                    .windowInsetsPadding(WindowInsets.systemBars)
                    // ★★ r239（乙-50 · A10）：抽屉 = 一次遍历单元（读屏从上到下走，✗ 不乱跳）
                    .a11yTraversalGroup()
                    .graphicsLayer { alpha = p.value; translationY = (1f - p.value) * dy },
            ) {
                // ── 页眉：产品名 ＋ 版本胶囊 ＋ 一句话定位
                Column(
                    Modifier.fillMaxWidth().padding(
                        start = Neph.spacing.space5,
                        end = Neph.spacing.space5,
                        top = Neph.spacing.space4,
                        bottom = Neph.spacing.space2,
                    ),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Nephari", style = Neph.type.h1, color = Neph.colors.primary)
                        if (ver.isNotBlank()) {
                            Spacer(Modifier.width(Neph.spacing.space2))
                            Badge(ver, BadgeKind.LABEL)
                        }
                    }
                    Text(
                        "一切都在本机，随时接着上一句",
                        style = Neph.type.footnote,
                        color = Neph.colors.faint,
                    )
                }

                // ★★ r274（P5）：用户档案卡（页眉之下、分组之上）—— 整卡可点 ⇒ 用户档案页
                DrawerProfileCard(onClick = { onGo(NavDest.PROFILE) })

                Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                    val group1 = listOf(NavDest.CHAT_LIST, NavDest.TAVERN, NavDest.FAVORITES)
                    val group2 = listOf(NavDest.SKILLS, NavDest.MCP, NavDest.WORLDINFO, NavDest.MEMORY, NavDest.PERSONAS)
                    val group3 = listOf(NavDest.THEME, NavDest.DOCS, NavDest.SETTINGS)

                    /** 组标题：小字 ＋ 主色，和卡片左缘对齐（space5 = 卡片 space3 + 卡内 space2） */
                    @Composable
                    fun groupHeader(text: String, top: androidx.compose.ui.unit.Dp) {
                        Text(
                            text,
                            style = Neph.type.labelStrong,
                            color = Neph.colors.muted,
                            modifier = Modifier.padding(
                                start = Neph.spacing.space5,
                                end = Neph.spacing.space5,
                                top = top,
                                bottom = Neph.spacing.space2,
                            ),
                        )
                    }

                    groupHeader("对话与协作", Neph.spacing.space3)
                    DrawerGroup(NavDrawer.entries.filter { it.id in group1 }, currentId, last, onGo)

                    groupHeader("能力与知识", Neph.spacing.space4)
                    DrawerGroup(NavDrawer.entries.filter { it.id in group2 }, currentId, last, onGo)

                    groupHeader("外观与设置", Neph.spacing.space4)
                    DrawerGroup(NavDrawer.entries.filter { it.id in group3 }, currentId, last, onGo)

                    Spacer(Modifier.height(Neph.spacing.space4))
                    Text(
                        "长按会话可置顶 · 收藏与记忆都在本机",
                        style = Neph.type.footnote,
                        color = Neph.colors.faint,
                        modifier = Modifier.padding(horizontal = Neph.spacing.space5),
                    )
                    Spacer(Modifier.height(Neph.spacing.space4))
                }
            }
        }
    }
}

/**
 * ★★ r274（P5）：抽屉顶部**用户档案卡** —— 头像（缺省兜底）＋ 名字 ＋ 个性签名（一行小字，超长省略）。
 *   · 整卡可点 ⇒ [onClick]（去 SettingsRoute(profile)）
 *   · ★ 签名用现有 `UserProfile.bio`（✗ 不新增字段/存储）
 *   · 新控件语义走 `ui/A11y.kt`（[a11yButton]）—— 读得出「用户档案：<名字>」
 */
@Composable
private fun DrawerProfileCard(onClick: () -> Unit) {
    // ★★ 2026-11-29（侧栏滑出卡顿）：档案读取 ＋ 头像解码**离开主线程**，头像按目标尺寸**降采样**。
    //   原先在组合期（主线程）直接 UserProfileStore.get() + BitmapFactory.decodeFile 整图
    //   ⇒ 抽屉第一次滑出时主线程卡一下（头像原图越大越明显）。
    var prof by remember { mutableStateOf<top.nephari.data.UserProfile?>(null) }
    var avatar by remember { mutableStateOf<android.graphics.Bitmap?>(null) }
    val targetPx = with(LocalDensity.current) { 44.dp.toPx() }.toInt().coerceAtLeast(48)
    LaunchedEffect(targetPx) {
        val loaded = withContext(Dispatchers.IO) {
            val p = runCatching { top.nephari.data.UserProfileStore.get() }.getOrNull()
            val b = runCatching { p?.let { top.nephari.data.UserProfileStore.avatarFile(it) } }.getOrNull()
                ?.let { f -> decodeSampled(f.absolutePath, targetPx) }
            p to b
        }
        prof = loaded.first
        avatar = loaded.second
    }
    val p = prof ?: top.nephari.data.UserProfile()
    val bmp = avatar
    val name = p.call.ifBlank { p.name }.ifBlank { "还没有起名字" }
    val bio = p.bio.trim().ifBlank { "点这里写一句自我介绍" }
    val cardShape = MaterialTheme.shapes.large
    Row(
        Modifier.fillMaxWidth()
            .padding(horizontal = Neph.spacing.space3)
            .clip(cardShape)
            .background(Neph.colors.surface.copy(alpha = 0.42f), cardShape)
            .border(1.dp, Neph.colors.outline.copy(alpha = 0.45f), cardShape)
            .a11yButton("用户档案：$name")
            .clickable { onClick() }
            .heightIn(min = 64.dp)
            .padding(Neph.spacing.space3),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
    ) {
        Box(
            Modifier.size(44.dp).clip(CircleShape).background(Neph.colors.surfaceSunken)
                .border(1.dp, Neph.colors.primary.copy(alpha = 0.35f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            if (bmp != null) {
                Image(
                    bitmap = bmp.asImageBitmap(),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize().clip(CircleShape),
                )
            } else {
                Text(
                    name.take(1),
                    style = Neph.type.h2,
                    color = Neph.colors.primary,
                )
            }
        }
        Column(Modifier.weight(1f)) {
            Text(
                name,
                style = Neph.type.bodyStrong,
                color = Neph.colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Text(
                bio,
                style = Neph.type.label,
                color = Neph.colors.muted,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Icon(
            IcChevronRight,
            contentDescription = null,
            tint = Neph.colors.faint,
            modifier = Modifier.size(18.dp).a11yDecorative(),
        )
    }
}
