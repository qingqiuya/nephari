package top.nephari.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Menu
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Star
import androidx.compose.material3.*
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import top.nephari.ui.NephAlertDialog as AlertDialog
import top.nephari.ui.NephDropdownMenu as DropdownMenu
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.toggleableState
import androidx.compose.ui.state.ToggleableState
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.layout.onSizeChanged
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.nephari.data.ConvFolderRepo
import top.nephari.data.Conversation
import top.nephari.Prefs
import top.nephari.data.ConversationRepo
import top.nephari.data.FavoritesRepo
import top.nephari.export.SessionExport
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 会话列表（Step 2 · 聊天软件的骨架）
 *   新建 / 进入 / 删除；按最近更新排序
 * ★★ r229（乙-40 · A4）：**多选 ⇒ 批量导出**（单文件合并 或 zip，二选一）—— 保存走 SAF 自选目录
 * ★★ r232（乙-43 · A3）：**会话级组织** —— **置顶 / 归档 / 文件夹分组**（新建·改名·删除·移入）
 *      ＋ 顶栏「收藏」入口（消息级收藏列表）＋「文件夹管理」
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ConversationListScreen(
    onOpenConversation: (Long) -> Unit,
    /** ★★ 2026-10-17：带上消息 id（搜索命中 ⇒ 直接跳到那一条）；默认丢掉 id */
    onOpenAt: (Long, Long) -> Unit = { id, _ -> onOpenConversation(id) },
    onOpenSettings: () -> Unit,
    // ★★ r232（乙-43）：收藏列表入口
    onOpenFavorites: () -> Unit = {},
    // ★★ r238（乙-49 · A9）：统一导航抽屉 —— 点某项 ⇒ 去对应页（id 见 `NavDest`）
    onNav: (String) -> Unit = {},
    // ★★ r238（乙-49 · A9）：`--es go nav` ⇒ 冷启就把抽屉展开（MIUI 无 input tap 时的截图验收口）
    startDrawerOpen: Boolean = false,
) {
    // ★ 2026-09-25：模型池的启动兜底初始化（唯一正位在 MainActivity）。
    top.nephari.data.ModelStore.ensureInit(LocalContext.current.applicationContext)
    // ★★ r232（乙-43）：收藏 / 文件夹仓兜底初始化（唯一正位在 MainActivity）
    top.nephari.data.FavoritesRepo.init(LocalContext.current.applicationContext)
    top.nephari.data.ConvFolderRepo.init(LocalContext.current.applicationContext)

    val appCtx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }

    // ★★ r238（乙-49 · A9）：统一导航抽屉状态（边缘滑出 / 点顶栏汉堡都能开）
    val drawerState = rememberDrawerState(DrawerValue.Closed)
    LaunchedEffect(startDrawerOpen) { if (startDrawerOpen) drawerState.open() }
    // ★★ r249 补（作者 09:45）：**记住来源** —— 从【抽屉】进的页 ⇒ 返回列表时抽屉自动展开；
    //   从【其它入口】（点会话 / 顶栏 ⚙ …）进的 ⇒ 返回时保持关（✗ 不无脑弹）。
    //   系统返回手势 / 返回键 / App 内返回按钮 —— 三种都只是 pop 回列表 ⇒ 同一逻辑均生效 ✓
    LaunchedEffect(Unit) {
        if (!startDrawerOpen && NavDrawer.fromDrawer) {
            NavDrawer.fromDrawer = false
            drawerState.open()
        }
    }

    // ★★ r231（乙-42 · 动效统一）：列表项进出（新建 / 删除 / 排序）⇒ 淡入淡出 ＋ 轻微位移
    val reduceMotion = rememberReduceMotion()

    var list by remember { mutableStateOf<List<Conversation>>(emptyList()) }
    // ★★ r318：会话搜索（标题 ＋ 消息正文）—— 开关 + 关键词 + 命中片段
    var searchOn by remember { mutableStateOf(false) }
    var q by remember { mutableStateOf("") }
    var hits by remember { mutableStateOf<Map<Long, ConversationRepo.SearchHit>>(emptyMap()) }
    val searchActive = searchOn && q.isNotBlank()
    // 关键词一变就查（放 IO；✗ 不卡列表滚动）
    LaunchedEffect(q, searchOn) {
        val qq = q.trim()
        hits = if (!searchOn || qq.isBlank()) emptyMap()
        else withContext(Dispatchers.IO) {
            runCatching { ConversationRepo.searchHits(qq) }
                .getOrDefault(emptyList())
                .associateBy { it.convId }
        }
    }
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(tick) { list = ConversationRepo.list() }

    // ★★ r232：会话级组织（置顶 / 归档 / 文件夹）
    var folders by remember { mutableStateOf<List<ConvFolderRepo.Folder>>(emptyList()) }
    var showArchived by remember { mutableStateOf(false) }
    // ★★ r246（乙-57 · ③）：顶栏溢出菜单（⋮）—— 收藏/文件夹/显示归档/选择 都收在这里
    var overflow by remember { mutableStateOf(false) }
    var menuFor by remember { mutableStateOf<Long?>(null) }           // 哪一条的 ⋮ 菜单在开
    var folderMgr by remember { mutableStateOf(false) }               // 文件夹管理弹窗
    var assignFor by remember { mutableStateOf<Long?>(null) }         // 「移入文件夹」选谁
    var renameFor by remember { mutableStateOf<Long?>(null) }         // 「改名」选谁
    LaunchedEffect(tick) { folders = ConvFolderRepo.list() }

    fun refresh() { tick++ }

    // ★★ r229：多选导出
    var selecting by remember { mutableStateOf(false) }
    val selected = remember { mutableStateMapOf<Long, Boolean>() }
    var batchDialog by remember { mutableStateOf(false) }
    var pendingIds by remember { mutableStateOf<List<Long>>(emptyList()) }
    var batchFmt by remember { mutableStateOf(SessionExport.Fmt.MD) }

    fun selectedIds(): List<Long> = list.filter { selected[it.id] == true }.map { it.id }

    fun writeBatchToUri(uri: Uri, mode: SessionExport.BatchMode) {
        val ids = pendingIds
        val fmt = batchFmt
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val bytes = SessionExport.renderBatch(appCtx, ids, fmt, mode)
                    appCtx.contentResolver.openOutputStream(uri)?.use { SessionExport.writeTo(it, bytes) }
                        ?: return@runCatching "打不开目标文件"
                    "已批量导出 ${ids.size} 个会话 · ${bytes.size} B · ${mode.label}"
                }.getOrElse { "批量导出失败：${it.message}" }
            }
            snackbar.showSnackbar(r)
        }
    }

    val saveBatchMd = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri -> if (uri != null) writeBatchToUri(uri, SessionExport.BatchMode.MERGED) }
    val saveBatchTxt = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri -> if (uri != null) writeBatchToUri(uri, SessionExport.BatchMode.MERGED) }
    val saveBatchJson = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri -> if (uri != null) writeBatchToUri(uri, SessionExport.BatchMode.MERGED) }
    val saveBatchZip = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri -> if (uri != null) writeBatchToUri(uri, SessionExport.BatchMode.ZIP) }

    fun doBatchSave(fmt: SessionExport.Fmt, mode: SessionExport.BatchMode) {
        val ids = selectedIds()
        if (ids.isEmpty()) { scope.launch { snackbar.showSnackbar("没选会话") }; return }
        pendingIds = ids; batchFmt = fmt; batchDialog = false
        val name = SessionExport.suggestBatch(ids.size, fmt, mode)
        if (mode == SessionExport.BatchMode.ZIP) saveBatchZip.launch(name)
        else when (fmt) {
            SessionExport.Fmt.MD -> saveBatchMd.launch(name)
            SessionExport.Fmt.TXT -> saveBatchTxt.launch(name)
            SessionExport.Fmt.JSON -> saveBatchJson.launch(name)
        }
    }

    // ★★ r318：搜索中 ⇒ 只留命中的会话（后面照旧按「置顶 / 文件夹 / 未分组 / 已归档」分区）
    val shown = if (searchActive) list.filter { hits.containsKey(it.id) } else list
    // ★★ r232：列表按「置顶 / 文件夹 / 未分组 / 已归档」分区
    val active = shown.filter { !it.archived }
    val pinned = active.filter { it.pinned }
    val rest = active.filter { !it.pinned }
    val folderIds = folders.map { it.id }.toSet()
    val ungrouped = rest.filter { it.folderId == 0L || it.folderId !in folderIds }
    val archived = shown.filter { it.archived }

    ModalNavigationDrawer(
        drawerState = drawerState,
        // ★ 手势从边缘滑出（M3 默认）；✗ 不额外自造手势层
        drawerContent = {
            NephariDrawerContent(
                drawerState = drawerState,
                // ★ 抽屉挂在会话列表上 ⇒ 当前页恒为「会话」
                currentId = NavDest.CHAT_LIST,
                onGo = { id ->
                    scope.launch { drawerState.close() }
                    onNav(id)
                },
            )
        },
    ) {
    Scaffold(
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            // ★★ r275（P6）：会话列表顶栏（含多选态「已选 N 个」）也走**玻璃/透明度**那套（与全局玻璃联动）
            GlassSurface(
                t = ThemeStore.current,
                shape = RectangleShape,
                modifier = Modifier.fillMaxWidth(),
                plainColor = MaterialTheme.colorScheme.surface,
            ) {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(containerColor = Color.Transparent, scrolledContainerColor = Color.Transparent),
                // ★★ r238：统一导航入口（汉堡）—— r246 起它是顶栏左侧唯一按钮
                navigationIcon = {
                    IconButton(onClick = { scope.launch { drawerState.open() } }, modifier = Modifier.a11yButton("导航")) {
                        Icon(Icons.Default.Menu, contentDescription = null)
                    }
                },
                // ★★ r246（乙-57 · ①）：标题**恒单行 ＋ 省略号**（✗ 绝不许竖排断行）
                title = {
                    Text(
                        if (selecting) "已选 ${selected.count { it.value }} 个" else "Nephari 会话",
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                },
                // ★★ r246（乙-57 · ②③）：顶栏只留 ☰/标题/⋮ —— ★ 去掉了右侧 ⚙（与抽屉「设置」重复）
                //   收藏 / 文件夹 / 显示归档 / 选择 收进溢出菜单
                //   ★★ r249 补（作者 09:44）：★【新会话】从菜单里**移除** —— 右下 FAB 已有，✗ 不重复
                actions = {
                    // ★★ r318：搜索会话（标题 / 消息正文）—— 只在常规模式下出现
                    if (!selecting) {
                        IconButton(
                            onClick = {
                                searchOn = !searchOn
                                if (!searchOn) { q = ""; hits = emptyMap() }
                            },
                            modifier = Modifier.a11yButton(if (searchOn) "关闭搜索" else "搜索会话"),
                        ) { Icon(Icons.Default.Search, contentDescription = null) }
                    }
                    IconButton(onClick = { overflow = true }, modifier = Modifier.a11yButton("更多操作")) {
                        Icon(Icons.Default.MoreVert, contentDescription = null)
                    }
                    DropdownMenu(expanded = overflow, onDismissRequest = { overflow = false }) {
                        if (selecting) {
                            // —— 选择模式：全选 / 导出 / 退出（原语义不变，仅从顶栏挪到 ⋮）——
                            val allSel = list.isNotEmpty() && list.all { selected[it.id] == true }
                            DropdownMenuItem(
                                text = { Text(if (allSel) "取消全选" else "全选") },
                                onClick = { overflow = false; if (allSel) selected.clear() else list.forEach { selected[it.id] = true } },
                                modifier = Modifier.a11yButton(if (allSel) "取消全选" else "全选"),
                            )
                            DropdownMenuItem(
                                text = { Text("导出") },
                                enabled = selected.count { it.value } > 0,
                                onClick = { overflow = false; batchDialog = true },
                                modifier = Modifier.a11yButton("批量导出"),
                            )
                            DropdownMenuItem(
                                text = { Text("退出选择") },
                                onClick = { overflow = false; selecting = false; selected.clear() },
                                modifier = Modifier.a11yButton("退出选择"),
                            )
                        } else {
                            // —— 常规模式：原顶栏动作全数收进来（✗ 一个不丢）——
                            DropdownMenuItem(
                                text = { Text("收藏列表") },
                                onClick = { overflow = false; onOpenFavorites() },
                                leadingIcon = { Icon(Icons.Default.Star, contentDescription = null, modifier = Modifier.a11yDecorative()) },
                                modifier = Modifier.a11yButton("收藏列表"),
                            )
                            DropdownMenuItem(
                                text = { Text("文件夹管理") },
                                onClick = { overflow = false; folderMgr = true },
                                modifier = Modifier.a11yButton("文件夹管理"),
                            )
                            HorizontalDivider()
                            DropdownMenuItem(
                                text = { Text(if (showArchived) "隐藏归档" else "显示归档") },
                                onClick = { overflow = false; showArchived = !showArchived },
                                modifier = Modifier.a11yButton(
                                    if (showArchived) "隐藏归档" else "显示归档",
                                    state = if (showArchived) "当前已显示归档" else "当前已隐藏归档",
                                ),
                            )
                            DropdownMenuItem(
                                text = { Text("选择") },
                                onClick = { overflow = false; selecting = true },
                                modifier = Modifier.a11yButton("选择（多选）"),
                            )
                        }
                    }
                },
            )
            }
        },
        floatingActionButton = {
            if (!selecting) {
                ExtendedFloatingActionButton(onClick = {
                    val id = ConversationRepo.newConversation()
                    onOpenConversation(id)
                }) { Text("新会话") }
            }
        },
    ) { pad ->
        LazyColumn(Modifier.fillMaxSize().padding(pad)) {
            // ★★ r318：搜索框（点顶栏 🔍 出现；关掉即清空）
            if (searchOn) {
                item(key = "search-box") {
                    OutlinedTextField(
                        value = q,
                        onValueChange = { q = it },
                        label = { Text("搜索会话（标题 / 消息正文）") },
                        singleLine = true,
                        leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.a11yDecorative()) },
                        trailingIcon = {
                            if (q.isNotBlank()) IconButton(onClick = { q = "" }, modifier = Modifier.a11yButton("清空搜索")) {
                                Icon(Icons.Default.Close, contentDescription = null, modifier = Modifier.size(20.dp))
                            }
                        },
                        modifier = Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space2),
                    )
                }
            }
            if (searchActive) {
                item(key = "search-hdr") {
                    Text(
                        "搜索结果：${shown.size} 个会话命中「${q.trim()}」（标题 / 消息正文；只搜你的话和它的回复）",
                        Modifier.padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space2), style = Neph.type.label,
                        color = Neph.colors.muted,
                    )
                }
                if (shown.isEmpty()) {
                    item(key = "search-empty") {
                        EmptyState(
                            icon = Icons.Default.Search,
                            title = "没有命中",
                            description = "换个词，或者把 🔍 关掉回到全部会话",
                        )
                    }
                }
            }
            if (list.isEmpty() && !searchOn) {
                item {
                    EmptyState(
                        icon = Icons.Default.Add,
                        title = "还没有会话",
                        description = "点右下角「新会话」开始。\n（会话与消息都落库，关掉 App 不丢）",
                    )
                }
            }
            // 分区：置顶
            if (pinned.isNotEmpty()) {
                item(key = "hdr-pinned") { SectionHeader("置顶", IcPin) }
                sectionItems(pinned, selecting, selected, reduceMotion, menuFor, { menuFor = it }, { refresh() },
                    onOpenConversation, onOpenAt, { assignFor = it }, { renameFor = it }, snippets = hits.mapValues { it.value.snippet }, hitMsg = hits.mapValues { it.value.msgId })
            }
            // 分区：每个文件夹
            folders.forEach { f ->
                val inFolder = rest.filter { it.folderId == f.id }
                item(key = "hdr-folder-${f.id}") { SectionHeader(f.name, IcFolder) }
                if (inFolder.isEmpty()) {
                    item(key = "empty-folder-${f.id}") {
                        Text("这个文件夹还没有会话，长按会话即可移入", Modifier.padding(start = Neph.spacing.space4, top = Neph.spacing.space1, bottom = Neph.spacing.space2), style = Neph.type.footnote,
                            color = Neph.colors.faint)
                    }
                } else {
                    sectionItems(inFolder, selecting, selected, reduceMotion, menuFor, { menuFor = it }, { refresh() },
                        onOpenConversation, onOpenAt, { assignFor = it }, { renameFor = it }, snippets = hits.mapValues { it.value.snippet }, hitMsg = hits.mapValues { it.value.msgId })
                }
            }
            // 分区：未分组
            if (ungrouped.isNotEmpty()) {
                item(key = "hdr-ungrouped") { SectionHeader(if (folders.isEmpty()) "会话" else "未分组") }
                sectionItems(ungrouped, selecting, selected, reduceMotion, menuFor, { menuFor = it }, { refresh() },
                    onOpenConversation, onOpenAt, { assignFor = it }, { renameFor = it }, snippets = hits.mapValues { it.value.snippet }, hitMsg = hits.mapValues { it.value.msgId })
            }
            // 分区：已归档（默认隐藏，顶栏「显示归档」才展开）
            if (showArchived) {
                item(key = "hdr-archived") { SectionHeader("已归档（${archived.size}）", IcArchive) }
                if (archived.isEmpty()) {
                    item(key = "empty-archived") {
                        Text("还没有归档的会话", Modifier.padding(start = Neph.spacing.space4, top = Neph.spacing.space1, bottom = Neph.spacing.space2), style = Neph.type.footnote,
                            color = Neph.colors.faint)
                    }
                } else {
                    sectionItems(archived, selecting, selected, reduceMotion, menuFor, { menuFor = it }, { refresh() },
                        onOpenConversation, onOpenAt, { assignFor = it }, { renameFor = it },
                        archivedRow = true, snippets = hits.mapValues { it.value.snippet }, hitMsg = hits.mapValues { it.value.msgId })
                }
            }
        }
    }
    }

    if (batchDialog) {
        BatchExportDialog(
            count = selected.count { it.value },
            onDismiss = { batchDialog = false },
            onGo = { fmt, mode -> doBatchSave(fmt, mode) },
        )
    }

    // ★★ r232：文件夹管理（新建 / 改名 / 删除）
    if (folderMgr) {
        FolderManagerDialog(
            folders = folders,
            onDismiss = { folderMgr = false },
            onChanged = { refresh() },
        )
    }

    // ★★ r232：移入文件夹
    assignFor?.let { cid ->
        AssignFolderDialog(
            folders = folders,
            current = list.firstOrNull { it.id == cid }?.folderId ?: 0L,
            onDismiss = { assignFor = null },
            onPick = { fid ->
                ConvFolderRepo.moveConv(cid, fid)
                assignFor = null
                refresh()
            },
        )
    }

    // ★★ r232：改名
    renameFor?.let { cid ->
        RenameDialog(
            initial = list.firstOrNull { it.id == cid }?.title ?: "",
            onDismiss = { renameFor = null },
            onOk = { t -> ConversationRepo.rename(cid, t); renameFor = null; refresh() },
        )
    }
}

/* ---------------- 分区项 ---------------- */

private fun androidx.compose.foundation.lazy.LazyListScope.sectionItems(
    rows: List<Conversation>,
    selecting: Boolean,
    selected: MutableMap<Long, Boolean>,
    reduceMotion: Boolean,
    menuFor: Long?,
    onMenu: (Long?) -> Unit,
    refresh: () -> Unit,
    onOpenConversation: (Long) -> Unit,
    onOpenAt: (Long, Long) -> Unit,
    onAssign: (Long) -> Unit,
    onRename: (Long) -> Unit,
    archivedRow: Boolean = false,
    /** ★★ r318：搜索命中片段（convId → 片段）；空 = 不显示 */
    snippets: Map<Long, String> = emptyMap(),
    /** ★★ 2026-10-17：搜索命中的**消息 id**（0/缺 = 只有标题命中） */
    hitMsg: Map<Long, Long> = emptyMap(),
) {
    items(rows, key = { it.id }) { c ->
        // ★ 动效：animateItem 必须在 LazyItemScope（就是这里）才能调
        val anim = if (reduceMotion) Modifier else Modifier.animateItem(
            fadeInSpec = tween(Motion.DUR_BASE, easing = Motion.Easing),
            placementSpec = tween(Motion.DUR_BASE, easing = Motion.Easing),
            fadeOutSpec = tween(Motion.DUR_EXIT, easing = Motion.Easing),
        )
        ConversationRow(
            c = c,
            selecting = selecting,
            checked = selected[c.id] == true,
            modifier = anim,
            menuOpen = menuFor == c.id,
            onMenu = { open -> onMenu(if (open) c.id else null) },
            onToggleSelect = { selected[c.id] = !(selected[c.id] == true) },
            // ★★ 2026-10-17：搜索命中 ⇒ 直接跳到**那一条**（不是会话开头）
            onOpen = {
                val mid = hitMsg[c.id] ?: 0L
                if (mid > 0L) onOpenAt(c.id, mid) else onOpenConversation(c.id)
            },
            onPin = { ConversationRepo.setPinned(c.id, !c.pinned); onMenu(null); refresh() },
            onArchive = { ConversationRepo.setArchived(c.id, !c.archived); onMenu(null); refresh() },
            // ★★ r274（P2 · 标未读）：切换未读/已读
            onMarkUnread = { ConversationRepo.setUnread(c.id, !c.unread); onMenu(null); refresh() },
            onToggleMute = { Prefs.setConvMuted(c.id, !Prefs.convMuted(c.id)); onMenu(null); refresh() },
            onAssign = { onAssign(c.id) },
            onRename = { onRename(c.id) },
            onDelete = { ConversationRepo.delete(c.id); onMenu(null); refresh() },
            archivedRow = archivedRow,
            snippet = snippets[c.id],
        )
        HorizontalDivider()
    }
}

@Composable
private fun SectionHeader(text: String, icon: androidx.compose.ui.graphics.vector.ImageVector? = null) {
    Row(
        Modifier.fillMaxWidth().padding(start = Neph.spacing.space4, top = Neph.spacing.space4, bottom = Neph.spacing.space1),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) {
            Icon(
                icon, contentDescription = null,
                modifier = Modifier.size(14.dp).a11yDecorative(),
                tint = Neph.colors.primary,
            )
            Spacer(Modifier.width(Neph.spacing.space1))
        }
        Text(
            text,
            style = Neph.type.caption,
            color = Neph.colors.primary,
        )
    }
}

@OptIn(ExperimentalMaterial3Api::class, androidx.compose.foundation.ExperimentalFoundationApi::class)
@Composable
private fun ConversationRow(
    c: Conversation,
    selecting: Boolean,
    checked: Boolean,
    modifier: Modifier = Modifier,
    menuOpen: Boolean,
    onMenu: (Boolean) -> Unit,
    onToggleSelect: () -> Unit,
    onOpen: () -> Unit,
    onPin: () -> Unit,
    onArchive: () -> Unit,
    onMarkUnread: () -> Unit,
    onToggleMute: () -> Unit,
    onAssign: () -> Unit,
    onRename: () -> Unit,
    onDelete: () -> Unit,
    archivedRow: Boolean,
    /** ★★ r318：搜索命中片段（null = 不显示这一行） */
    snippet: String? = null,
) {
    val favCount = remember(c.id) { FavoritesRepo.countFor(c.id) }
    // ★★ r249 补：菜单锚定到**按下点**（点 ⋮ / 长按 ⇒ 菜单从手指那儿冒出来，✗ 不再固定贴容器左下）
    var touchAt by remember { mutableStateOf(Offset.Zero) }
    var hostH by remember { mutableIntStateOf(0) }
    // ★★ 2026-12-05：标签 / 会话小结的编辑弹窗（自包含在这里，不用往上层再穿一串回调）
    var noteOpen by remember(c.id) { mutableStateOf(false) }
    Box(Modifier.onSizeChanged { hostH = it.height }) {
        GlassRow(Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space1).heightIn(min = 56.dp)) {
        ListItem(
            colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
            leadingContent = if (selecting) {
                { Checkbox(checked = checked, onCheckedChange = null) }
            } else null,
            headlineContent = {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // ★★ r239：🗄/📌 = 装饰（状态改由下面 stateDescription 念，✗ 不让读屏念 emoji 名）
                    // ★★ r279（C10）：emoji → 矢量（图标规范：✗ 不用 emoji 当图标）
                    if (archivedRow) {
                        Icon(IcArchive, contentDescription = null, modifier = Modifier.size(13.dp).a11yDecorative(), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(Neph.spacing.space1))
                    } else if (c.pinned) {
                        Icon(IcPin, contentDescription = null, modifier = Modifier.size(13.dp).a11yDecorative(), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                        Spacer(Modifier.width(Neph.spacing.space1))
                    }
                    // ★★ r274（P2 · 标未读）：未读 ⇒ 小圆点（纯装饰，语义由 stateDescription 念「未读」）
                    if (c.unread) {
                        Box(Modifier.size(8.dp).clip(CircleShape).background(MaterialTheme.colorScheme.primary).a11yDecorative())
                        Spacer(Modifier.width(Neph.spacing.space2))
                    }
                    Text(
                        c.title,
                        style = Neph.type.bodyStrong,
                        fontWeight = if (c.unread) FontWeight.SemiBold else FontWeight.Medium,
                        maxLines = 1,
                    )
                }
            },
            supportingContent = {
                Column {
                    Text(
                        "${c.count} 条 · ${fmtTime(c.updatedAt)}" +
                            if (favCount > 0) " · ★$favCount" else "" +
                            (if (Prefs.convMuted(c.id)) " · 🔕" else ""),
                        style = Neph.type.label,
                        color = Neph.colors.muted,
                    )
                    // ★★ r318：为什么命中（搜索时才有）—— 如实给片段，✗ 不编
                    if (snippet != null) {
                        Text(
                            snippet, style = Neph.type.label, maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            color = Neph.colors.muted,
                        )
                    }
                }
            },
            trailingContent = {
                if (!selecting) {
                    IconButton(onClick = { onMenu(true) }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "更多")
                    }
                }
            },
            modifier = modifier
                .trackPress { touchAt = it }
                // ★★ r239（乙-50 · A10）：把「置顶/已归档」当成**状态**念出来（✗ 不靠 emoji）
                // ★★ r274（P2）：未读也一并念（「未读」）
                .semantics {
                    val parts = mutableListOf<String>()
                    if (selecting) {
                        role = Role.Checkbox
                        toggleableState = if (checked) ToggleableState.On else ToggleableState.Off
                        parts += if (checked) "已选中" else "未选中"
                    }
                    if (c.unread) parts += "未读"
                    if (archivedRow) parts += "已归档" else if (c.pinned) parts += "已置顶"
                    if (parts.isNotEmpty()) stateDescription = parts.joinToString("，")
                }
                .combinedClickable(
                    onClick = { if (selecting) onToggleSelect() else onOpen() },
                    // ★★ r232：长按会话 = 打开组织菜单（与空文件夹提示「长按会话 ⇒ 移入文件夹」一致）
                    onLongClick = { if (selecting) onToggleSelect() else onMenu(true) },
                ),
        )
        }
        DropdownMenu(expanded = menuOpen, onDismissRequest = { onMenu(false) }, offset = menuOffsetAt(touchAt, hostH)) {
            DropdownMenuItem(text = { Text(if (c.pinned) "取消置顶" else "置顶") }, onClick = onPin)
            DropdownMenuItem(text = { Text(if (c.archived) "取消归档" else "归档") }, onClick = onArchive)
            // ★★ r274（P2 · 标未读）：一条开关（未读 ⇄ 已读）
            DropdownMenuItem(text = { Text(if (c.unread) "标为已读" else "标为未读") }, onClick = onMarkUnread)
            // ★★ 2026-10-17（A2）：这个会话的"答完了"通知 静音/恢复
            DropdownMenuItem(
                text = { Text(if (Prefs.convMuted(c.id)) "恢复通知" else "静音通知") },
                onClick = onToggleMute,
            )
            DropdownMenuItem(text = { Text("移入文件夹…") }, onClick = onAssign)
            // ★★ 2026-12-05：标签 / 小结（检索优先用它们；原来只有 history_note 工具能写，界面没入口）
            DropdownMenuItem(text = { Text("标签 / 小结…") }, onClick = { noteOpen = true; onMenu(false) })
            DropdownMenuItem(text = { Text("改名…") }, onClick = onRename)
            HorizontalDivider()
            DropdownMenuItem(text = { Text("删除", color = Neph.colors.danger) }, onClick = onDelete)
        }
    }
    if (noteOpen) ConversationNoteDialog(c.id) { noteOpen = false }
}

/**
 * ★★ 2026-12-05：会话的**标签 / 小结 / 关键词**编辑。
 * 这些东西**不发给模型**，只影响会话检索（`history_search` 的标签/小结两路）。
 * 清空小结 = 删掉这一行（`saveNote` 的语义），不会留一份空壳。
 */
@Composable
private fun ConversationNoteDialog(convId: Long, onDismiss: () -> Unit) {
    val note = remember(convId) { ConversationRepo.noteOf(convId) }
    var tags by remember(convId) { mutableStateOf(ConversationRepo.tagsOf(convId)) }
    var summary by remember(convId) { mutableStateOf(note?.summary.orEmpty()) }
    var keywords by remember(convId) { mutableStateOf(note?.keywords.orEmpty()) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("标签 / 会话小结", style = Neph.type.h1) },
        text = {
            Column {
                OutlinedTextField(
                    value = tags, onValueChange = { tags = it },
                    label = { Text("标签（逗号分隔）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = summary, onValueChange = { summary = it },
                    label = { Text("会话小结（检索时优先用它，比正文片段准）") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp), maxLines = 6,
                )
                OutlinedTextField(
                    value = keywords, onValueChange = { keywords = it },
                    label = { Text("关键词（逗号分隔 · 可选）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "这些都不发给模型，只影响会话检索；小结留空 = 删掉这条小结。",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = {
                ConversationRepo.setTags(convId, tags)
                ConversationRepo.saveNote(convId, summary, keywords)
                onDismiss()
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/* ---------------- 三个弹窗 ---------------- */

/** 文件夹管理：新建 / 改名 / 删除（删除 ⇒ 里面的会话退回未分组，✗ 不删会话） */
@Composable
private fun FolderManagerDialog(
    folders: List<ConvFolderRepo.Folder>,
    onDismiss: () -> Unit,
    onChanged: () -> Unit,
) {
    var newName by remember { mutableStateOf("") }
    var tick by remember { mutableStateOf(0) }
    val fs = remember(folders, tick) { ConvFolderRepo.list() }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("文件夹") },
        text = {
            Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newName, onValueChange = { newName = it },
                        label = { Text("新建文件夹") }, singleLine = true,
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(Neph.spacing.space2))
                    Button(
                        enabled = newName.isNotBlank(),
                        onClick = { ConvFolderRepo.create(newName); newName = ""; tick++; onChanged() },
                    ) { Text("新建") }
                }
                Spacer(Modifier.height(Neph.spacing.space2))
                if (fs.isEmpty()) {
                    Text("（还没有文件夹）", style = Neph.type.caption, color = Neph.colors.muted)
                }
                fs.forEach { f ->
                    var editing by remember(f.id) { mutableStateOf(false) }
                    var name by remember(f.id) { mutableStateOf(f.name) }
                    Row(Modifier.fillMaxWidth().padding(vertical = Neph.spacing.space1), verticalAlignment = Alignment.CenterVertically) {
                        if (editing) {
                            OutlinedTextField(
                                value = name, onValueChange = { name = it }, singleLine = true,
                                modifier = Modifier.weight(1f),
                            )
                            TextButton(onClick = {
                                ConvFolderRepo.rename(f.id, name); editing = false; tick++; onChanged()
                            }) { Text("存") }
                        } else {
                            Row(Modifier.weight(1f), verticalAlignment = Alignment.CenterVertically) {
                                Icon(IcFolder, contentDescription = null, modifier = Modifier.size(14.dp).a11yDecorative(), tint = MaterialTheme.colorScheme.onSurfaceVariant)
                                Spacer(Modifier.width(Neph.spacing.space2))
                                Text("${f.name}（${f.count}）", style = Neph.type.body)
                            }
                            TextButton(onClick = { editing = true }) { Text("改名") }
                        }
                        TextButton(onClick = {
                            ConvFolderRepo.delete(f.id); tick++; onChanged()
                        }) { Text("删除", color = Neph.colors.danger) }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("完成") } },
    )
}

/** 移入文件夹（含「未分组」） */
@Composable
private fun AssignFolderDialog(
    folders: List<ConvFolderRepo.Folder>,
    current: Long,
    onDismiss: () -> Unit,
    onPick: (Long) -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("移入文件夹") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                SettingsRadioRow("未分组", current == 0L, { onPick(0L) })
                folders.forEach { f ->
                    SettingsRadioRow(f.name, current == f.id, { onPick(f.id) })
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/** 改名 */
@Composable
private fun RenameDialog(initial: String, onDismiss: () -> Unit, onOk: (String) -> Unit) {
    var v by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("重命名会话") },
        text = { OutlinedTextField(value = v, onValueChange = { v = it }, singleLine = true) },
        confirmButton = { TextButton(enabled = v.isNotBlank(), onClick = { onOk(v.trim()) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/** ★★ r229：批量导出弹窗（格式 × 单文件合并/zip） */
@Composable
private fun BatchExportDialog(
    count: Int,
    onDismiss: () -> Unit,
    onGo: (SessionExport.Fmt, SessionExport.BatchMode) -> Unit,
) {
    var fmt by remember { mutableStateOf(SessionExport.Fmt.MD) }
    var mode by remember { mutableStateOf(SessionExport.BatchMode.MERGED) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("批量导出 $count 个会话", style = Neph.type.h1) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                NephSectionHeader("格式")
                Column(Modifier.selectableGroup()) {
                    SessionExport.Fmt.entries.forEach { f ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(fmt == f, role = Role.RadioButton) { fmt = f }.padding(vertical = Neph.spacing.space1), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = fmt == f, onClick = null)
                            Spacer(Modifier.width(Neph.spacing.space2)); Text(f.label, style = Neph.type.body)
                        }
                    }
                }
                Spacer(Modifier.height(Neph.spacing.space2))
                HorizontalDivider()
                Spacer(Modifier.height(Neph.spacing.space2))
                NephSectionHeader("打包方式")
                Column(Modifier.selectableGroup()) {
                    SessionExport.BatchMode.entries.forEach { m ->
                        Row(Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(mode == m, role = Role.RadioButton) { mode = m }.padding(vertical = Neph.spacing.space1), verticalAlignment = Alignment.CenterVertically) {
                            RadioButton(selected = mode == m, onClick = null)
                            Spacer(Modifier.width(Neph.spacing.space2))
                            Column(Modifier.weight(1f)) {
                                Text(m.label, style = Neph.type.body)
                                Text(
                                    if (m == SessionExport.BatchMode.ZIP) "每个会话一个文件 + manifest.json" else "全部拼进一个文件",
                                    style = Neph.type.label, color = Neph.colors.muted,
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onGo(fmt, mode) }) { Text("导出…") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private val fmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
private fun fmtTime(ms: Long): String = fmt.format(Date(ms))
