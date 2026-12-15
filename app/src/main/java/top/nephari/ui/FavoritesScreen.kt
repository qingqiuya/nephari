package top.nephari.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import top.nephari.ui.NephDropdownMenu as DropdownMenu
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.nephari.Prefs
import top.nephari.data.FavoritesRepo
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ★★ r232（乙-43 · A3）：**收藏列表页**。
 *
 * 判据（开工单）：
 *   · 长按消息收藏 ⇒ 这里出现该条 ✓
 *   · 取消收藏 ⇒ 这里消失 ✓
 *   · 可按**会话** / **时间**筛 ✓（会话下拉 + 排序口径）
 *   · 点收藏项 ⇒ **跳回原会话并定位到那条** ✓（回调 onOpenFavorite(convId, msgId)）
 *   · 杀进程重启后仍在 ✓（读的是库里 favorites 表，✗ 不是内存）
 *
 * ★★ r254（乙-65）：**排序**——
 *   · 右上角 ⋮ ⇒ 菜单**锚定到按下点**（r249 的 MenuAnchor）弹出排序菜单：最新在前 / 最早在前 / 按会话 ✓
 *   · 选的口径**落盘**（`Prefs.favSort`）⇒ **退出 App 再进仍是上次选的** ✓
 *   · 「按会话」⇒ 同一会话的收藏**归到一组**，分组头显示**会话名** ✓
 *   · 切换**即时生效**（改的是 Compose 状态，✗ 不用重进页）✓
 *   · 无障碍语义全走 `ui/A11y.kt`（r239 规矩）✓
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
fun FavoritesScreen(
    onBack: () -> Unit,
    onOpenFavorite: (convId: Long, msgId: Long) -> Unit,
) {
    top.nephari.data.FavoritesRepo.init(LocalContext.current.applicationContext)

    var tick by remember { mutableStateOf(0) }
    var convFilter by remember { mutableStateOf<Long?>(null) }      // null = 全部会话
    // ★★ r254：排序口径**从盘上读**（唯一出处 Prefs.favSort）⇒ 退出再进仍是上次选的
    var sort by remember {
        mutableStateOf(FavoritesRepo.sortFromKey(runCatching { Prefs.favSort }.getOrNull()))
    }
    var menuOpen by remember { mutableStateOf(false) }
    var convOpen by remember { mutableStateOf(false) }
    // ★★ r249：把 ⋮ 菜单**锚定到按下点** —— 手指点哪儿，菜单从哪儿冒出来
    var touchAt by remember { mutableStateOf(Offset.Zero) }
    var hostH by remember { mutableStateOf(0) }

    /** 选一档排序：即时生效（Compose 状态）＋ 落盘（退出再进仍生效） */
    fun pickSort(s: FavoritesRepo.Sort) {
        sort = s
        runCatching { Prefs.favSort = s.key }
        menuOpen = false
    }

    val list = remember(tick, convFilter, sort) { FavoritesRepo.list(convFilter, sort) }
    val convs = remember(tick) { FavoritesRepo.conversationsWithFavs() }
    val total = remember(tick) { FavoritesRepo.count() }

    val filterLabel = convFilter?.let { id -> convs.firstOrNull { it.first == id }?.second ?: "会话" } ?: "全部会话"

    Scaffold(
        topBar = {
            NephTopBar(
                title = "收藏 · $total",
                onBack = onBack,
                actions = {
                    // ★★ r254：排序入口（右上角 ⋮）—— 菜单锚定到按下点（r249 MenuAnchor）
                    Box(Modifier.onSizeChanged { hostH = it.height }) {
                        IconButton(
                            onClick = { menuOpen = true },
                            modifier = Modifier
                                .trackPress { touchAt = it }
                                // ★ r239：读得出名字 + **当前排序档**（状态念出来，✗ 靠图标猜）
                                .a11yButton("排序", state = sort.label),
                        ) {
                            Icon(Icons.Default.MoreVert, contentDescription = null)
                        }
                        DropdownMenu(
                            expanded = menuOpen,
                            onDismissRequest = { menuOpen = false },
                            offset = menuOffsetAt(touchAt, hostH),
                        ) {
                            FavoritesRepo.Sort.entries.forEach { s ->
                                DropdownMenuItem(
                                    text = { Text((if (sort == s) "✓ " else "　") + s.label) },
                                    onClick = { pickSort(s) },
                                    // ★ r239：把「已选中」当状态念出来（✗ 靠勾勾符号）
                                    modifier = Modifier.a11yRoleButton(state = if (sort == s) "已选中" else null),
                                )
                            }
                        }
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            // ---- 筛选行：会话下拉 ＋ 当前排序（常显，一眼看得见）----
            FlowRow(
                Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space1),
                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
            ) {
                Box {
                    AssistChip(
                        onClick = { convOpen = true },
                        label = { Text("会话：$filterLabel", style = Neph.type.body, maxLines = 2) },
                        modifier = Modifier.a11yRoleButton(),
                    )
                    DropdownMenu(expanded = convOpen, onDismissRequest = { convOpen = false }) {
                        DropdownMenuItem(
                            text = { Text("全部会话") },
                            onClick = { convFilter = null; convOpen = false },
                        )
                        convs.forEach { (id, title, n) ->
                            DropdownMenuItem(
                                text = { Text("${title.ifBlank { "（无标题）" }}（$n）", maxLines = 1) },
                                onClick = { convFilter = id; convOpen = false },
                            )
                        }
                    }
                }
                Text(
                    "排序：${sort.label}",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
            }
            HorizontalDivider()

            if (list.isEmpty()) {
                EmptyState(
                    IcBook,
                    if (total == 0) "还没有收藏" else "没有匹配的收藏",
                    if (total == 0) "在会话里长按一条消息，即可收藏。" else "试试选择其他会话。",
                )
            }

            LazyColumn(Modifier.fillMaxSize()) {
                if (sort == FavoritesRepo.Sort.BY_CONV) {
                    // ★★ r254：按会话**分组** —— 同一会话的收藏归到一起，分组头显示会话名
                    val groups = list.groupBy { it.convId }
                    groups.forEach { (cid, rows) ->
                        val title = rows.firstOrNull()?.convTitle?.ifBlank { "会话#$cid" } ?: "会话#$cid"
                        stickyHeader(key = "h_$cid") {
                            // 分组头：吸顶要用**实色**（玻璃在吸顶时看不出层次），字阶降到 caption，条数用胶囊
                            Row(
                                Modifier.fillMaxWidth()
                                    .background(Neph.colors.surface)
                                    .padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space2),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                            ) {
                                Text(
                                    title,
                                    modifier = Modifier.weight(1f),
                                    style = Neph.type.caption,
                                    color = Neph.colors.text,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                NephStatusPill("${rows.size} 条", NephTone.IDLE)
                            }
                        }
                        items(rows, key = { "f_" + it.id }) { f ->
                            FavRow(f, onOpenFavorite) {
                                FavoritesRepo.remove(f.convId, f.msgId); tick++
                            }
                        }
                    }
                } else {
                    items(list, key = { "f_" + it.id }) { f ->
                        FavRow(f, onOpenFavorite) {
                            FavoritesRepo.remove(f.convId, f.msgId); tick++
                        }
                    }
                }
            }
        }
    }
}

/** 收藏列表里的一行（两种排序共用；点开跳原会话 / 取消收藏 行为不变） */
@Composable
private fun FavRow(
    f: FavoritesRepo.Fav,
    onOpen: (convId: Long, msgId: Long) -> Unit,
    onRemove: () -> Unit,
) {
    val timeStr = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault()).format(Date(f.createdAt))
    GlassRow(Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space1)) {
        ListItem(
            headlineContent = {
                Text(f.excerpt.ifBlank { "（空）" }, maxLines = 2, style = Neph.type.body)
            },
            supportingContent = {
                // 出处拆两段：谁说的 ＋ 哪个会话（长会话名截断，时间单独弱化一档）
                Column(verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                    ) {
                        NephStatusPill(if (f.role == "user") "我说的" else "助手说的", NephTone.IDLE)
                        Text(
                            f.convTitle.ifBlank { "会话#" + f.convId },
                            style = Neph.type.label, color = Neph.colors.muted,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                    Text(timeStr, style = Neph.type.footnote, color = Neph.colors.faint)
                }
            },
            trailingContent = {
                IconButton(onClick = onRemove, modifier = Modifier.a11yButton("取消收藏")) {
                    Icon(Icons.Default.Star, contentDescription = null, tint = Neph.colors.primary)
                }
            },
            modifier = Modifier.heightIn(min = 56.dp).clickable { onOpen(f.convId, f.msgId) },
        )
    }
    HorizontalDivider()
}
