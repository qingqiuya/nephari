package top.nephari.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import top.nephari.ui.NephButton as Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp

/**
 * ★★ 2026-11-28 界面统一规范：§5 组件层 —— 全 App 共用组件（按钮/徽标/空状态/顶栏/节标题）
 *
 * 一处定义，处处一致 —— 外观/字阶/间距/圆角全部由此统一；各页面只负责调用。
 * ★ 原则：走 token（`Neph.colors` / `Neph.type` / `Neph.spacing`），禁止手写 `fontSize` / `Color(0x…)` / `N.dp`。
 */

// ============ 按钮 ============

/**
 * 危险按钮：删除/清空/重置等破坏性操作。
 * 底色 `danger`，图标必带；浅色 danger 底上的白字不足 4.5:1 时自动转深。
 */
@Composable
fun DangerButton(
    onClick: () -> Unit,
    icon: ImageVector,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
    content: @Composable () -> Unit,
) {
    Button(
        onClick = onClick,
        enabled = enabled,
        colors = ButtonDefaults.buttonColors(
            containerColor = Neph.colors.danger,
            contentColor = ThemeColor.ensureContrast(Neph.colors.text, Neph.colors.danger, 4.5).first,
        ),
        modifier = modifier,
    ) {
        Icon(icon, contentDescription = null, modifier = Modifier.size(18.dp))
        Spacer(Modifier.width(Neph.spacing.space2))
        content()
    }
}

// ============ 徽标 ============

enum class BadgeKind {
    UNREAD,   // 未读数，底色 danger
    NEW,      // 新功能点，底色 accent
    LABEL,    // 普通标签，底色 primaryContainer
}

/**
 * 徽标：未读数 / 新功能点 / 标签。
 * 圆角 r1(2dp)，字 micro(10sp)，内边距 horizontal=4dp, vertical=2dp。
 */
@Composable
fun Badge(
    text: String,
    kind: BadgeKind,
    modifier: Modifier = Modifier,
) {
    val bgColor = when (kind) {
        BadgeKind.UNREAD -> Neph.colors.danger
        BadgeKind.NEW -> Neph.colors.accent
        BadgeKind.LABEL -> Neph.colors.primaryContainer
    }
    val textColor = when (kind) {
        BadgeKind.UNREAD -> ThemeColor.ensureContrast(Neph.colors.text, bgColor, 4.5).first
        BadgeKind.NEW -> ThemeColor.ensureContrast(Neph.colors.text, bgColor, 4.5).first
        BadgeKind.LABEL -> ThemeColor.ensureContrast(Neph.colors.text, bgColor, 4.5).first
    }
    Box(
        modifier = modifier
            .background(bgColor, MaterialTheme.shapes.extraSmall)
            .padding(horizontal = 4.dp, vertical = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(text, style = Neph.type.micro, color = textColor)
    }
}

/**
 * ★ 状态胶囊（已允许 / 未开启 / 可用 / 已关闭 …）：给权限、通道这类页面一个统一的「状态徽章」。
 *   · 字阶 labelStrong，内边距 h=8dp v=2dp，底色 = 语义色 @14%（跟随主题明暗，不写死颜色）
 *   · 只在「一眼看状态」的位置用；长句说明仍走普通文字
 */
enum class NephTone { OK, WARN, BAD, INFO, IDLE }

@Composable
fun NephStatusPill(text: String, tone: NephTone, modifier: Modifier = Modifier) {
    val fg = when (tone) {
        NephTone.OK -> Neph.colors.positive
        NephTone.WARN -> Neph.colors.warning
        NephTone.BAD -> Neph.colors.danger
        NephTone.INFO -> Neph.colors.primary
        NephTone.IDLE -> Neph.colors.muted
    }
    Box(
        modifier = modifier
            .background(fg.copy(alpha = 0.14f), MaterialTheme.shapes.extraSmall)
            .padding(horizontal = Neph.spacing.space2, vertical = 2.dp),
    ) {
        Text(text, style = Neph.type.labelStrong, color = fg, maxLines = 1)
    }
}

// ============ 空状态 ============

/**
 * 空状态：垂直居中展示"无数据"。
 * 图标 48dp + 标题 h2 + 说明 body(muted) + 可选操作按钮。
 */
@Composable
fun EmptyState(
    icon: ImageVector,
    title: String,
    description: String,
    modifier: Modifier = Modifier,
    action: (@Composable () -> Unit)? = null,
) {
    Column(
        modifier = modifier.fillMaxWidth().padding(Neph.spacing.space8),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space4, Alignment.CenterVertically),
    ) {
        Icon(
            icon,
            contentDescription = null,
            modifier = Modifier.size(48.dp).a11yDecorative(),
            tint = Neph.colors.faint,
        )
        Text(title, style = Neph.type.h2, color = Neph.colors.text)
        if (description.isNotBlank()) {
            Text(description, style = Neph.type.body, color = Neph.colors.muted)
        }
        if (action != null) {
            Spacer(Modifier.height(Neph.spacing.space2))
            action()
        }
    }
}

// ============ 顶栏 ============

/**
 * 统一顶栏：h2 标题(16sp SemiBold) + 可选副标题(label/muted) + 返回按钮。
 * 替换全 App 27 处 `TopAppBar` 手写标题的场景。
 *
 * ★ subtitle：副标题（如会话名、路径、状态）—— 两行式顶栏，副标题按 label + muted 排，
 *   只保留一行 display 层级，避免「标题永远挤一坨」。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun NephTopBar(
    title: String,
    onBack: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    actions: @Composable () -> Unit = {},
) {
    TopAppBar(
        title = {
            Column {
                Text(title, style = Neph.type.h2, color = Neph.colors.text, maxLines = 1)
                subtitle?.takeIf { it.isNotBlank() }?.let {
                    Text(
                        it,
                        style = Neph.type.label,
                        color = Neph.colors.muted,
                        maxLines = 1,
                        overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                    )
                }
            }
        },
        navigationIcon = {
            if (onBack != null) {
                IconButton(onClick = onBack) {
                    Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                }
            }
        },
        actions = { actions() },
        modifier = modifier,
    )
}

/**
 * ★ 可折叠卡片：默认收起，点标题整行展开（右侧箭头翻转）。
 *   用途：把「底层/开发者细节」收起来，页面只留主干（权限、配对向导这类页常用）。
 */
@Composable
fun NephFoldCard(
    title: String,
    subtitle: String? = null,
    initiallyOpen: Boolean = false,
    modifier: Modifier = Modifier,
    content: @Composable ColumnScope.() -> Unit,
) {
    var open by remember { mutableStateOf(initiallyOpen) }
    GlassCard(modifier.fillMaxWidth()) {
        Column(Modifier.padding(Neph.spacing.space3)) {
            Row(
                Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open = !open },
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                    Text(title, style = Neph.type.bodyStrong, color = Neph.colors.text)
                    subtitle?.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = Neph.type.label, color = Neph.colors.muted)
                    }
                }
                Icon(
                    IcChevronRight, contentDescription = null,
                    modifier = Modifier.size(20.dp).rotate(if (open) 90f else 0f).a11yDecorative(),
                    tint = Neph.colors.muted,
                )
            }
            if (open) {
                HorizontalDivider(Modifier.padding(top = Neph.spacing.space3))
                Column(
                    Modifier.padding(top = Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    content = content,
                )
            }
        }
    }
}

/**
 * 二级页外壳（带 Scaffold + NephTopBar）：供 SettingsScreen 二级页统一用。
 * 替换原 `SettingsSubPage`，所有二级页自动统一顶栏字阶。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SubPageScaffold(
    title: String,
    onBack: () -> Unit,
    modifier: Modifier = Modifier,
    content: @Composable (PaddingValues) -> Unit,
) {
    Scaffold(
        modifier = modifier.fillMaxSize().imePadding(),
        topBar = { NephTopBar(title, onBack) },
        content = content,
    )
}

// ============ 弹窗尺寸 ============

/**
 * 弹窗内容区最大高度：跟随屏幕高度（默认 68%）—— 小屏 / 横屏不会被固定大高度顶爆。
 * 用法：`Column(Modifier.heightIn(max = dialogContentMaxHeight()).verticalScroll(...))`
 */
@Composable
internal fun dialogContentMaxHeight(fraction: Float = 0.68f): Dp =
    (LocalConfiguration.current.screenHeightDp * fraction).dp

// ============ 节标题 ============

/**
 * 节标题：caption(13sp Medium) + primary 色，上 16dp 下 4dp。
 * 用于设置页分组头、长表单节间分隔。
 */
@Composable
fun NephSectionHeader(
    text: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.padding(top = Neph.spacing.space4, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
    ) {
        if (icon != null) {
            Icon(icon, contentDescription = null, tint = Neph.colors.primary,
                modifier = Modifier.size(14.dp))
        }
        Text(
            text,
            style = Neph.type.caption.copy(fontWeight = FontWeight.Medium),
            color = Neph.colors.primary,
        )
    }
}

// ============ 导航行（带箭头的设置入口行）============

/**
 * 导航行：标题 + 副标题 + ›，用于设置入口。
 * 包裹在 GlassRow 里，点击整行触发导航。
 * 最小高度 56dp（a11y 触达标准）。
 */
@Composable
fun NavRow(
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    GlassRow(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small,
        modifier = modifier.fillMaxWidth().clickable { onClick() },
    ) {
        Row(
            Modifier.padding(Neph.spacing.space3).height(56.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.Center) {
                Text(title, style = Neph.type.bodyStrong, color = Neph.colors.text)
                Text(subtitle, style = Neph.type.label, color = Neph.colors.muted)
            }
            Icon(
                IcChevronRight,
                contentDescription = null,
                modifier = Modifier.size(20.dp).a11yDecorative(),
                tint = Neph.colors.muted,
            )
        }
    }
}

// ============ 关于页行（左标题右值）============

/**
 * AboutRow：左标题右值的信息展示行，用于关于页 / 状态页。
 * 标题 body，值 label + muted。
 */
@Composable
fun NephAboutRow(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    Row(
        modifier = modifier.fillMaxWidth().padding(vertical = Neph.spacing.space2),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(label, style = Neph.type.body, color = Neph.colors.text)
        Text(value, style = Neph.type.label, color = Neph.colors.muted)
    }
}
