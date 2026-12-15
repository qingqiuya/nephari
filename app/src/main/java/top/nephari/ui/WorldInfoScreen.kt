package top.nephari.ui

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephAlertDialog as AlertDialog
import top.nephari.ui.NephDropdownMenu as DropdownMenu
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import top.nephari.data.ConversationRepo
import top.nephari.data.PersonaStore
import top.nephari.data.WorldInfoRepo

/**
 * ★★ r237（乙-48 · A6）：**世界书（World Info / 设定集）** 管理页。
 *
 * 判据（开工单）：
 *   · 条目模型：关键词（主 ＋ 可选次）· 内容 · ★ 注入位置（系统提示**前 / 后**）· 优先级 · 启用 · 备注 ✓
 *   · 触发：按**最近消息**关键词匹配（★ 默认大小写不敏感；可选**正则** —— ★ 本页**明示**）✓
 *   · 多本管理 ＋ 挂载【全局 / 人格 / 会话】（★ **组合**）✓
 *   · ★ 导入导出：**SillyTavern World Info JSON**（与已有外部包导入并列，✗ 不改旧格式）✓
 *   · 落库 ⇒ 重启仍在 ✓；随备份走（`worldBooks` 键）✓
 *
 * ★★ 2026-12-05：**条目编辑由弹窗改为全屏子页**（见 [EntryEditScreen]）。
 *   旧 `EntryEditDialog` 把 11 个字段 ＋ 4 个开关 ＋ 3 个 chip ＋ 正则测试全塞在 AlertDialog 里，
 *   软键盘一弹只剩两行可视高度，且滑到框外一点就 dismiss ⇒ 长篇世界观直接丢。
 *   ⇒ 废除弹窗：独立全屏页（顶部常驻标题/返回/保存），三张卡片分层，页内**不会**因为点空白而关掉。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorldInfoScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    WorldInfoRepo.init(ctx)
    var tick by remember { mutableStateOf(0) }
    val books = remember(tick) { WorldInfoRepo.books() }
    var say by remember { mutableStateOf("") }

    var editBook by remember { mutableStateOf<BookDraft?>(null) }
    var editEntry by remember { mutableStateOf<EntryDraft?>(null) }
    var mountFor by remember { mutableStateOf<Long?>(null) }
    var menuFor by remember { mutableStateOf<Long?>(null) }
    var expanded by remember { mutableStateOf<MutableSet<Long>>(mutableSetOf()) }

    // ★ 导入（SillyTavern World Info JSON）：ACTION_OPEN_DOCUMENT
    val pickImport = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            if (bytes == null) { say = "读不到这个文件"; return@runCatching }
            val nameHint = (uri.lastPathSegment ?: "world").substringAfterLast('/').removeSuffix(".json")
            val id = WorldInfoRepo.importSt(String(bytes, Charsets.UTF_8), nameHint)
            say = "已导入新书 #$id（${WorldInfoRepo.entryCount(id)} 条）"
            tick++
        }.onFailure { say = "导入失败：${it.message}" }
    }
    // ★ 导出（SillyTavern 兼容 JSON）：ACTION_CREATE_DOCUMENT
    val exportFor = remember { mutableStateOf(0L) }
    val pickExport = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        runCatching {
            val b = WorldInfoRepo.book(exportFor.value) ?: return@runCatching
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(WorldInfoRepo.exportSt(b).toByteArray(Charsets.UTF_8)) }
            say = "已导出 ${b.name} → SillyTavern World Info JSON"
        }.onFailure { say = "导出失败：${it.message}" }
    }

    // ★★ 条目编辑：**整页切过去**（✗ 不叠弹窗，✗ 不会因点空白丢失输入）
    val entryInProgress = editEntry
    if (entryInProgress != null) {
        EntryEditScreen(
            draft = entryInProgress,
            onDiscard = { editEntry = null },
            onSave = { name, kw, sec, content, pos, pri, en, re, cs, depth, ca, dep ->
                if (entryInProgress.id == 0L) WorldInfoRepo.createEntry(
                    entryInProgress.bookId, name, WorldInfoRepo.kwList(kw), WorldInfoRepo.kwList(sec),
                    content, pos, pri, en, re, cs, depth, ca, dep,
                ) else WorldInfoRepo.updateEntry(
                    entryInProgress.id, name, WorldInfoRepo.kwList(kw), WorldInfoRepo.kwList(sec),
                    content, pos, pri, en, re, cs, depth, ca, dep,
                )
                editEntry = null; tick++
            },
        )
        return
    }

    Scaffold(
        topBar = {
            NephTopBar(
                title = "世界书 · ${books.size} 本",
                subtitle = "关键词命中即自动注入设定正文",
                onBack = onBack,
                actions = {
                    IconButton(onClick = { pickImport.launch(arrayOf("application/json", "text/plain", "*/*")) }) {
                        Icon(Icons.Default.Add, contentDescription = "导入世界书")
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            Text(
                "· 静态世界观设定：对话中命中关键词时自动注入（默认忽略大小写，支持正则表达式匹配）\n" +
                    "· 注入位置：系统提示词之前或之后；与动态检索记忆共享上下文预算\n" +
                    "· 作用范围：支持全局、绑定指定人格或绑定特定会话；支持 SillyTavern 兼容格式导入与导出",
                style = Neph.type.label, color = Neph.colors.muted,
                modifier = Modifier.padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space2),
            )
            if (say.isNotBlank()) {
                Text(
                    say, style = Neph.type.label, color = Neph.colors.primary,
                    modifier = Modifier.padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space1),
                )
            }
            FlowRow(
                Modifier.padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space1),
                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                TextButton(onClick = { editBook = BookDraft(0L, "", "", true, false, emptyList(), emptyList()) }) {
                    Text("＋ 新建空书")
                }
                TextButton(onClick = { pickImport.launch(arrayOf("application/json", "text/plain", "*/*")) }) {
                    Text("导入 ST JSON")
                }
            }
            if (books.isEmpty()) {
                EmptyState(IcBook, "还没有世界书", "新建空书，或导入 SillyTavern World Info JSON。")
            }
            LazyColumn(Modifier.fillMaxSize()) {
                items(books, key = { it.id }) { b ->
                    val isOpen = b.id in expanded
                    GlassRow(Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space1)) {
                        ListItem(
                            headlineContent = {
                                Row(verticalAlignment = Alignment.CenterVertically) {
                                    // ★★ r293（P4 · 图标第二批）：📖/📕 → 矢量（IcBook，启用/停用靠颜色分）
                                    Icon(
                                        IcBook,
                                        contentDescription = if (b.enabled) "世界书（已启用）" else "世界书（已停用）",
                                        modifier = Modifier.size(18.dp),
                                        tint = if (b.enabled) MaterialTheme.colorScheme.primary else Neph.colors.muted,
                                    )
                                    Spacer(Modifier.width(Neph.spacing.space2))
                                    Text(
                                        "${b.name}（${WorldInfoRepo.entryCount(b.id)} 条）",
                                        maxLines = 2, overflow = TextOverflow.Ellipsis, style = Neph.type.bodyStrong,
                                    )
                                }
                            },
                            supportingContent = {
                                Column {
                                    Text(b.mountLine(), style = Neph.type.label, color = Neph.colors.primary)
                                    if (b.description.isNotBlank())
                                        Text(b.description, style = Neph.type.caption, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Row(verticalAlignment = Alignment.CenterVertically) {
                                        SettingsToggleRow("启用世界书", b.enabled, { WorldInfoRepo.setBookEnabled(b.id, it); tick++ }, Modifier.weight(1f))
                                        Box {
                                            IconButton(onClick = { menuFor = b.id }) { Icon(Icons.Default.MoreVert, contentDescription = "更多") }
                                            DropdownMenu(expanded = menuFor == b.id, onDismissRequest = { menuFor = null }) {
                                                DropdownMenuItem(text = { Text("展开/收起条目") }, onClick = {
                                                    menuFor = null
                                                    expanded = expanded.toMutableSet().apply { if (isOpen) remove(b.id) else add(b.id) }
                                                })
                                                DropdownMenuItem(text = { Text("编辑") }, onClick = {
                                                    menuFor = null
                                                    editBook = BookDraft(b.id, b.name, b.description, b.enabled, b.mountGlobal, b.mountPersonas, b.mountConvs)
                                                })
                                                DropdownMenuItem(text = { Text("挂载…") }, onClick = { menuFor = null; mountFor = b.id })
                                                DropdownMenuItem(text = { Text("新增条目") }, onClick = {
                                                    menuFor = null
                                                    editEntry = EntryDraft(b.id, 0L, "", "", "", "", WorldInfoRepo.POS_AFTER, 100, true, false, false, WorldInfoRepo.DEFAULT_SCAN_DEPTH, false, 0)
                                                })
                                                DropdownMenuItem(text = { Text("导出 ST JSON") }, onClick = {
                                                    menuFor = null; exportFor.value = b.id; pickExport.launch("${b.name.ifBlank { "worldbook" }}.json")
                                                })
                                                DropdownMenuItem(text = { Text("删除本") }, onClick = {
                                                    menuFor = null; WorldInfoRepo.deleteBook(b.id); tick++
                                                })
                                            }
                                        }
                                    }
                                }
                            },
                            colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                            modifier = Modifier.heightIn(min = 56.dp).clickable {
                                expanded = expanded.toMutableSet().apply { if (isOpen) remove(b.id) else add(b.id) }
                            },
                        )
                    }
                    if (isOpen) {
                        val ents = WorldInfoRepo.entries(b.id)
                        if (ents.isEmpty()) {
                            Text(
                                "（本空 —— 点 ⋮ → 新增条目）", style = Neph.type.label, color = Neph.colors.muted,
                                modifier = Modifier.padding(start = Neph.spacing.space8, bottom = Neph.spacing.space1),
                            )
                        }
                        ents.forEach { e ->
                            GlassRow(Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space1)) {
                                ListItem(
                                    headlineContent = {
                                        Text(
                                            "${if (e.enabled) "•" else "○"} ${e.name.ifBlank { e.keywords.firstOrNull() ?: "条目" }}" +
                                                (if (e.constantActive) "〔常驻〕" else ""),
                                            style = Neph.type.body, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                        )
                                    },
                                    supportingContent = {
                                        Column {
                                            Text(
                                                "关键词：${e.keywords.joinToString("、").ifBlank { "（空）" }}" +
                                                    (if (e.secondaryKeywords.isNotEmpty()) " ＋ 次：${e.secondaryKeywords.joinToString("、")}" else "") +
                                                    (if (e.useRegex) "〔正则〕" else ""),
                                                style = Neph.type.caption, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                            )
                                            Text(
                                                "${e.posLabel()} · 优先级 ${e.priority} · 扫最近 ${e.scanDepth} 条 · ${e.content.length} 字",
                                                style = Neph.type.label, color = Neph.colors.muted,
                                            )
                                            Text(e.content, style = Neph.type.caption, maxLines = 3, overflow = TextOverflow.Ellipsis)
                                            SettingsToggleRow("启用条目", e.enabled, {
                                                WorldInfoRepo.updateEntry(e.id, e.name, e.keywords, e.secondaryKeywords, e.content, e.position, e.priority, it, e.useRegex, e.caseSensitive, e.scanDepth, e.constantActive, e.injectDepth); tick++
                                            })
                                            Row(verticalAlignment = Alignment.CenterVertically) {
                                                // ★ 编辑走全屏子页（✗ 弹窗）
                                                IconButton(onClick = {
                                                    editEntry = EntryDraft(b.id, e.id, e.name, e.keywords.joinToString(","), e.secondaryKeywords.joinToString(","), e.content, e.position, e.priority, e.enabled, e.useRegex, e.caseSensitive, e.scanDepth, e.constantActive, e.injectDepth)
                                                }, modifier = Modifier.a11yButton("编辑条目 \"${e.name}\"")) { Icon(Icons.Default.Edit, contentDescription = null, modifier = Modifier.size(18.dp)) }
                                                IconButton(onClick = { WorldInfoRepo.deleteEntry(e.id); tick++ }, modifier = Modifier.a11yButton("删除条目 \"${e.name}\"")) { Icon(Icons.Default.Delete, contentDescription = null, modifier = Modifier.size(24.dp), tint = Neph.colors.danger) }
                                            }
                                        }
                                    },
                                    colors = ListItemDefaults.colors(containerColor = androidx.compose.ui.graphics.Color.Transparent),
                                    modifier = Modifier.padding(start = Neph.spacing.space4).heightIn(min = 56.dp),
                                )
                            }
                        }
                    }
                    HorizontalDivider()
                }
            }
        }
    }

    editBook?.let { d ->
        BookEditDialog(d, onDismiss = { editBook = null }, onSave = { name, desc, en ->
            if (d.id == 0L) WorldInfoRepo.createBook(name, desc, en, d.mountGlobal, d.mountPersonas, d.mountConvs)
            else WorldInfoRepo.updateBook(d.id, name, desc, en, d.mountGlobal, d.mountPersonas, d.mountConvs)
            editBook = null; tick++
        })
    }
    mountFor?.let { bid ->
        val b = WorldInfoRepo.book(bid)
        if (b != null) MountDialog(b, onDismiss = { mountFor = null }, onSave = { g, ps, cs ->
            WorldInfoRepo.updateBook(b.id, b.name, b.description, b.enabled, g, ps, cs); mountFor = null; tick++
        })
    }
}

data class BookDraft(
    val id: Long, val name: String, val description: String, val enabled: Boolean,
    val mountGlobal: Boolean, val mountPersonas: List<Long>, val mountConvs: List<Long>,
)

data class EntryDraft(
    val bookId: Long, val id: Long, val name: String, val keywords: String, val secondary: String,
    val content: String, val position: String, val priority: Int, val enabled: Boolean,
    val useRegex: Boolean, val caseSensitive: Boolean, val scanDepth: Int, val constantActive: Boolean,
    /** ★★ 2026-12-05：仅「对话中」位置用（第 N 条之前插入）；其余位置忽略 */
    val injectDepth: Int = 0,
)

// ═════════════════════════ 条目编辑：全屏页（三卡分层） ═════════════════════════

/**
 * ★★ 世界书条目编辑页（全屏子页，取代旧 `EntryEditDialog`）。
 *
 * 为什么整页：
 *   · 弹窗在软键盘弹出的机型上可视区只剩两行，改字要盲滚；
 *   · 弹窗点空白即 dismiss，写了一半的世界观一个字都留不下。
 * 现在：顶部常驻 TopAppBar（返回 ＋ 保存），返回**先问一次**；底部随键盘抬升（imePadding）。
 *
 * 三张卡（全部走 Neph.spacing token，`spacedBy(space3)`，控件不贴边）：
 *   1 基础设定 —— 名称/主键 · 启用 · 设定正文（多行、内凹底色、舒适行高）
 *   2 触发规则与测试沙盒 —— 主/次关键词（标签化）· 正则 · 大小写 · 常驻 · 扫最近 N 条 · 实时命中判定
 *   3 上下文注入控制 —— 插入位置（前/后/对话中）· 注入深度 · 优先级权重
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun EntryEditScreen(
    draft: EntryDraft,
    onDiscard: () -> Unit,
    onSave: (String, String, String, String, String, Int, Boolean, Boolean, Boolean, Int, Boolean, Int) -> Unit,
) {
    var name by remember(draft) { mutableStateOf(draft.name) }
    var kw by remember(draft) { mutableStateOf(draft.keywords) }
    var sec by remember(draft) { mutableStateOf(draft.secondary) }
    var content by remember(draft) { mutableStateOf(draft.content) }
    var pos by remember(draft) { mutableStateOf(draft.position) }
    var pri by remember(draft) { mutableStateOf(draft.priority.toString()) }
    var en by remember(draft) { mutableStateOf(draft.enabled) }
    var re by remember(draft) { mutableStateOf(draft.useRegex) }
    var cs by remember(draft) { mutableStateOf(draft.caseSensitive) }
    var depth by remember(draft) { mutableStateOf(draft.scanDepth.toString()) }
    var ca by remember(draft) { mutableStateOf(draft.constantActive) }
    var dep by remember(draft) { mutableStateOf(draft.injectDepth.toString()) }
    // ★ 测试沙盒：用户手打一句话
    var probe by remember(draft) { mutableStateOf("") }
    var askDiscard by remember { mutableStateOf(false) }

    val kws = remember(kw) { WorldInfoRepo.kwList(kw) }
    val secs = remember(sec) { WorldInfoRepo.kwList(sec) }

    val canSave = content.isNotBlank() && (kws.isNotEmpty() || ca)
    val whyNot = when {
        canSave -> null
        content.isBlank() && kws.isEmpty() && !ca -> "还差：设定正文，以及主关键词（或勾选「常驻激活」）"
        content.isBlank() -> "还差：设定正文"
        else -> "还差：主关键词（或勾选「常驻激活」）"
    }
    val dirty = name != draft.name || kw != draft.keywords || sec != draft.secondary ||
        content != draft.content || pos != draft.position || pri != draft.priority.toString() ||
        en != draft.enabled || re != draft.useRegex || cs != draft.caseSensitive ||
        depth != draft.scanDepth.toString() || ca != draft.constantActive ||
        dep != draft.injectDepth.toString()

    fun doSave() {
        onSave(
            name.trim(), kw, sec, content, pos, pri.toIntOrNull() ?: 100, en, re, cs,
            depth.toIntOrNull() ?: WorldInfoRepo.DEFAULT_SCAN_DEPTH, ca,
            (dep.toIntOrNull() ?: 0).coerceIn(WorldInfoRepo.DEPTH_MIN, WorldInfoRepo.DEPTH_MAX).takeIf { pos == WorldInfoRepo.POS_DEPTH } ?: 0,
        )
    }

    // ★ 返回：脏了就问一句（✗ 直接丢）；干净就直接退
    fun requestExit() { if (dirty) askDiscard = true else onDiscard() }
    BackHandler(enabled = true) { requestExit() }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar(
                title = if (draft.id == 0L) "新增词条" else "编辑词条",
                subtitle = if (dirty) "有未保存的修改" else null,
                onBack = { requestExit() },
                actions = {
                    TextButton(enabled = canSave, onClick = { doSave() }) { Text("保存") }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState())
                .padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            // ─────────── 卡 1：基础设定 ───────────
            EditCard("基础设定", IcBook) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("词条名称（备注 / 主键）") },
                    placeholder = { Text("如：雾港城的来历") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                SettingsToggleRow(
                    "启用此词条", en, { en = it },
                    description = "关掉后不再参与关键词扫描，条目本身保留",
                )
                OutlinedTextField(
                    value = content, onValueChange = { content = it },
                    label = { Text("设定正文（命中后注入的内容）") },
                    placeholder = { Text("把要模型记住的世界观设定写在这里，越具体越好") },
                    textStyle = Neph.type.body,
                    minLines = 8, maxLines = 20,
                    modifier = Modifier.fillMaxWidth(),
                    colors = OutlinedTextFieldDefaults.colors(
                        focusedContainerColor = Neph.colors.surfaceSunken,
                        unfocusedContainerColor = Neph.colors.surfaceSunken,
                        focusedBorderColor = Neph.colors.primary,
                        unfocusedBorderColor = Neph.colors.outline,
                    ),
                    supportingText = {
                        Text(
                            "${content.length} 字 · 注入时单条上限约 ${WorldInfoRepo.WORLD_PER_ENTRY_TOKENS} token，超了按句截断（库里全文不删）",
                            style = Neph.type.footnote, color = Neph.colors.muted,
                        )
                    },
                )
            }

            // ─────────── 卡 2：触发规则与测试沙盒 ───────────
            EditCard("触发规则与测试沙盒", IcBulb) {
                OutlinedTextField(
                    value = kw, onValueChange = { kw = it },
                    label = { Text("主关键词（逗号 / 顿号 / 换行分隔）") },
                    placeholder = { Text("雾港, 灯塔, 灰潮") },
                    supportingText = { Text("命中任意一个即触发", style = Neph.type.footnote, color = Neph.colors.muted) },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (kws.isNotEmpty()) {
                    KeywordPills(kws)
                }
                OutlinedTextField(
                    value = sec, onValueChange = { sec = it },
                    label = { Text("次关键词（可选，同时满足才触发）") },
                    supportingText = { Text("留空 = 只看主关键词；填了就要求主、次都命中", style = Neph.type.footnote, color = Neph.colors.muted) },
                    modifier = Modifier.fillMaxWidth(),
                )
                if (secs.isNotEmpty()) {
                    KeywordPills(secs)
                }
                SettingsToggleRow(
                    "正则匹配", re, { re = it },
                    description = "关键词按正则表达式解释；写错的正则当「永不命中」处理，不会崩",
                )
                SettingsToggleRow(
                    "大小写敏感", cs, { cs = it },
                    description = "默认关闭（英文关键词大小写都算命中）",
                )
                SettingsToggleRow(
                    "常驻激活", ca, { ca = it },
                    description = "不看关键词，每次对话都注入（适合总纲、禁忌、写作口径）",
                )
                OutlinedTextField(
                    value = depth, onValueChange = { depth = it.filter { c -> c.isDigit() } },
                    label = { Text("扫描最近几条消息") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    supportingText = { Text("默认 ${WorldInfoRepo.DEFAULT_SCAN_DEPTH} 条；越大越容易命中，也越容易被旧话题误触", style = Neph.type.footnote, color = Neph.colors.muted) },
                )

                HorizontalDivider(color = Neph.colors.outline)
                Text("测试沙盒", style = Neph.type.labelStrong, color = Neph.colors.primary)
                OutlinedTextField(
                    value = probe, onValueChange = { probe = it },
                    label = { Text("手打一句，实时看能不能命中") },
                    placeholder = { Text("比如：灯塔的灰潮又涨上来了") },
                    minLines = 2, maxLines = 4,
                    modifier = Modifier.fillMaxWidth(),
                )
                ProbeVerdict(
                    probe = probe.trim(), kws = kws, secs = secs,
                    useRegex = re, caseSensitive = cs, constantActive = ca,
                )
            }

            // ─────────── 卡 3：上下文注入控制 ───────────
            EditCard("上下文注入控制", IcQueue) {
                Text("插入位置", style = Neph.type.labelStrong, color = Neph.colors.muted)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    FilterChip(
                        selected = pos == WorldInfoRepo.POS_BEFORE,
                        onClick = { pos = WorldInfoRepo.POS_BEFORE },
                        label = { Text("系统提示前") },
                    )
                    FilterChip(
                        selected = pos == WorldInfoRepo.POS_AFTER,
                        onClick = { pos = WorldInfoRepo.POS_AFTER },
                        label = { Text("系统提示后") },
                    )
                    FilterChip(
                        selected = pos == WorldInfoRepo.POS_DEPTH,
                        onClick = { pos = WorldInfoRepo.POS_DEPTH },
                        label = { Text("对话中") },
                    )
                }
                Text(
                    when (pos) {
                        WorldInfoRepo.POS_BEFORE -> "放在系统提示词前面：语气最硬，适合世界观总纲与硬约束。"
                        WorldInfoRepo.POS_DEPTH -> "插进对话里（模拟 after-story）：模型更容易当「近期发生的事实」用。"
                        else -> "放在系统提示词后面：设定在语气之后，冲突时不易压住人格。"
                    },
                    style = Neph.type.footnote, color = Neph.colors.muted,
                )
                if (pos == WorldInfoRepo.POS_DEPTH) {
                    OutlinedTextField(
                        value = dep, onValueChange = { dep = it.filter { c -> c.isDigit() } },
                        label = { Text("注入深度（第几条之前）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        supportingText = {
                            Text(
                                "1 = 紧贴当前这一轮；范围 ${WorldInfoRepo.DEPTH_MIN}–${WorldInfoRepo.DEPTH_MAX}，超范围按边界算",
                                style = Neph.type.footnote, color = Neph.colors.muted,
                            )
                        },
                    )
                }
                OutlinedTextField(
                    value = pri, onValueChange = { pri = it.filter { c -> c.isDigit() } },
                    label = { Text("优先级权重") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    supportingText = {
                        Text(
                            "数值大的先注入；同数值按所属本、条目创建顺序排。总预算 ${WorldInfoRepo.WORLD_MAX_TOKENS} token，超了从低优先级开始让位",
                            style = Neph.type.footnote, color = Neph.colors.muted,
                        )
                    },
                )
            }

            whyNot?.let {
                Text(it, style = Neph.type.label, color = Neph.colors.warning)
            }
            Spacer(Modifier.height(Neph.spacing.space6))
        }
    }

    if (askDiscard) {
        AlertDialog(
            onDismissRequest = { askDiscard = false },
            title = { Text("还有没保存的修改", style = Neph.type.h2) },
            text = { Text("返回会丢掉这次改的内容。", style = Neph.type.body) },
            confirmButton = {
                TextButton(enabled = canSave, onClick = { askDiscard = false; doSave() }) { Text("保存并退出") }
            },
            dismissButton = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    TextButton(onClick = { askDiscard = false; onDiscard() }) { Text("放弃修改", color = Neph.colors.danger) }
                    TextButton(onClick = { askDiscard = false }) { Text("继续编辑") }
                }
            },
        )
    }
}

/** 卡片外壳：玻璃底 ＋ space3 内边距 ＋ 卡片内 space3 行距（控件不贴边） */
@Composable
private fun EditCard(title: String, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
    GlassCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                Icon(icon, contentDescription = null, tint = Neph.colors.primary, modifier = Modifier.size(18.dp))
                Text(title, style = Neph.type.h2, color = Neph.colors.text)
            }
            content()
        }
    }
}

/** 关键词标签：解析出来的词一个个摆出来，点一下没用（纯展示，避免误改） */
@Composable
private fun KeywordPills(list: List<String>) {
    FlowRow(
        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
    ) {
        list.forEach { k ->
            Surface(
                shape = MaterialTheme.shapes.small,
                color = Neph.colors.primaryContainer,
                contentColor = Neph.colors.text,
            ) {
                Text(
                    k,
                    style = Neph.type.label,
                    modifier = Modifier.padding(horizontal = Neph.spacing.space2, vertical = Neph.spacing.space1),
                )
            }
        }
    }
}

/** 沙盒判定结果（口径与 [WorldInfoRepo.matchOne] / `triggered` 一致，不另造一套） */
@Composable
private fun ProbeVerdict(
    probe: String,
    kws: List<String>,
    secs: List<String>,
    useRegex: Boolean,
    caseSensitive: Boolean,
    constantActive: Boolean,
) {
    if (probe.isEmpty()) {
        Text("在上面打一句话，这里会实时告诉你会不会被注入。", style = Neph.type.label, color = Neph.colors.muted)
        return
    }
    val badRegex = if (useRegex) {
        kws.firstOrNull { k ->
            runCatching { Regex(k, if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)) }.isFailure
        }
    } else null
    val mainHits = if (badRegex == null) kws.filter { WorldInfoRepo.matchOne(it, probe, useRegex, caseSensitive) } else emptyList()
    val secHits = if (badRegex == null) secs.filter { WorldInfoRepo.matchOne(it, probe, useRegex, caseSensitive) } else emptyList()
    val hit = constantActive || (mainHits.isNotEmpty() && (secs.isEmpty() || secHits.isNotEmpty()))

    // ★ 命中片段在样本里高亮（正则/大小写规则与判定同一套；配色走 token，✗ 手写色值）
    val hlBg = Neph.colors.primaryContainer
    val hlFg = Neph.colors.text
    val shown = remember(probe, kws, secs, useRegex, caseSensitive, hlBg, hlFg) {
        highlightProbe(probe, mainHits + secHits, useRegex, caseSensitive, hlBg, hlFg)
    }

    GlassRow(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
        ) {
            Text(shown, style = Neph.type.body, color = Neph.colors.text)
            val (line, color) = when {
                badRegex != null -> "正则写错了：「$badRegex」⇒ 这条永远命中不了" to Neph.colors.danger
                constantActive -> "✓ 会注入 —— 常驻激活，不看关键词" to Neph.colors.positive
                kws.isEmpty() -> "✗ 不会注入 —— 还没填主关键词" to Neph.colors.muted
                mainHits.isNotEmpty() && secs.isNotEmpty() && secHits.isEmpty() ->
                    "✗ 不会注入 —— 主关键词「${mainHits.joinToString("、")}」命中了，但次关键词一个都没出现（要同时满足）" to Neph.colors.warning
                mainHits.isNotEmpty() -> "✓ 会注入 —— 命中「${mainHits.joinToString("、")}」" to Neph.colors.positive
                else -> "✗ 不会注入 —— 样本里没出现任何主关键词" to Neph.colors.muted
            }
            Text(line, style = Neph.type.label, color = color)
            if (secs.isNotEmpty() && badRegex == null && !constantActive) {
                Text(
                    "次关键词：" + (if (secHits.isEmpty()) "一个都没命中" else secHits.joinToString("、")),
                    style = Neph.type.footnote, color = Neph.colors.muted,
                )
            }
            Text(
                "沙盒只看这一个词条、只看这一句话；真实触发会扫最近 ${WorldInfoRepo.DEFAULT_SCAN_DEPTH} 条以上消息。",
                style = Neph.type.footnote, color = Neph.colors.muted,
            )
        }
    }
}

/** 把命中的词/正则片段在样本里标出来（找不到匹配就原样返回） */
private fun highlightProbe(
    text: String,
    patterns: List<String>,
    useRegex: Boolean,
    caseSensitive: Boolean,
    bg: Color,
    fg: Color,
): AnnotatedString {
    if (patterns.isEmpty()) return AnnotatedString(text)
    val ranges = mutableListOf<IntRange>()
    patterns.forEach { p ->
        val k = p.trim()
        if (k.isEmpty()) return@forEach
        if (useRegex) {
            val rx = runCatching {
                Regex(k, if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE))
            }.getOrNull() ?: return@forEach
            rx.findAll(text).take(8).forEach { m ->
                if (m.range.first <= m.range.last) ranges += m.range
            }
        } else {
            var from = 0
            var n = 0
            while (from <= text.length && n < 8) {
                val i = text.indexOf(k, from, ignoreCase = !caseSensitive)
                if (i < 0) break
                ranges += i until (i + k.length)
                from = i + k.length
                n++
            }
        }
    }
    if (ranges.isEmpty()) return AnnotatedString(text)
    val merged = ranges.sortedBy { it.first }.fold(mutableListOf<IntRange>()) { acc, r ->
        val last = acc.lastOrNull()
        if (last != null && r.first <= last.last + 1) acc[acc.lastIndex] = last.first..maxOf(last.last, r.last)
        else acc += r
        acc
    }
    return buildAnnotatedString {
        var cursor = 0
        merged.forEach { r ->
            val s = r.first.coerceIn(0, text.length)
            val e = (r.last + 1).coerceIn(s, text.length)
            if (s > cursor) append(text.substring(cursor, s))
            if (e > s) {
                withStyle(SpanStyle(background = bg, color = fg)) {
                    append(text.substring(s, e))
                }
            }
            cursor = e
        }
        if (cursor < text.length) append(text.substring(cursor))
    }
}

// ═════════════════════════ 世界书 / 挂载（保持弹窗：字段少，不丢长文） ═════════════════════════

@Composable
private fun BookEditDialog(d: BookDraft, onDismiss: () -> Unit, onSave: (String, String, Boolean) -> Unit) {
    var name by remember(d) { mutableStateOf(d.name) }
    var desc by remember(d) { mutableStateOf(d.description) }
    var en by remember(d) { mutableStateOf(d.enabled) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(if (d.id == 0L) "新建世界书" else "编辑世界书", style = Neph.type.h1) },
        text = {
            Column(
                Modifier.heightIn(max = dialogContentMaxHeight()).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                OutlinedTextField(value = name, onValueChange = { name = it }, label = { Text("名称") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                OutlinedTextField(value = desc, onValueChange = { desc = it }, label = { Text("说明（可选）") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                SettingsToggleRow("启用本", en, { en = it })
                Text("挂载在列表里点「⋮ → 挂载…」设置（全局 / 人格 / 会话）", style = Neph.type.label, color = Neph.colors.muted)
            }
        },
        confirmButton = { TextButton(enabled = name.isNotBlank(), onClick = { onSave(name, desc, en) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun MountDialog(
    b: WorldInfoRepo.Book,
    onDismiss: () -> Unit,
    onSave: (Boolean, List<Long>, List<Long>) -> Unit,
) {
    val ctx = LocalContext.current.applicationContext
    PersonaStore.init(ctx)
    ConversationRepo.init(ctx)
    var g by remember(b) { mutableStateOf(b.mountGlobal) }
    var ps by remember(b) { mutableStateOf(b.mountPersonas.toSet()) }
    var cv by remember(b) { mutableStateOf(b.mountConvs.toSet()) }
    val personas = remember { runCatching { PersonaStore.list() }.getOrDefault(emptyList()) }
    val convs = remember { runCatching { ConversationRepo.listAll() }.getOrDefault(emptyList()) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("挂载 · ${b.name}", style = Neph.type.h1) },
        text = {
            Column(Modifier.heightIn(max = dialogContentMaxHeight()).verticalScroll(rememberScrollState())) {
                Text("组合规则：满足任一条件即在本会话生效", style = Neph.type.label, color = Neph.colors.muted)
                SettingsCheckboxRow("全局（所有会话）", g, { g = it })
                NephSectionHeader("人格")
                if (personas.isEmpty()) Text("（无人格）", style = Neph.type.label, color = Neph.colors.muted)
                personas.forEach { p ->
                    SettingsCheckboxRow("${p.name}（#${p.id}）", p.id in ps,
                        { v -> ps = ps.toMutableSet().apply { if (v) add(p.id) else remove(p.id) } })
                }
                NephSectionHeader("会话")
                if (convs.isEmpty()) Text("（无会话）", style = Neph.type.label, color = Neph.colors.muted)
                convs.take(50).forEach { c ->
                    SettingsCheckboxRow("${c.title.ifBlank { "（无标题）" }}（#${c.id}）", c.id in cv,
                        { v -> cv = cv.toMutableSet().apply { if (v) add(c.id) else remove(c.id) } })
                }
            }
        },
        confirmButton = { TextButton(onClick = { onSave(g, ps.toList(), cv.toList()) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
