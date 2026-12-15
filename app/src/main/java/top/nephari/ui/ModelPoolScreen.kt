package top.nephari.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Favorite
import androidx.compose.material.icons.filled.FavoriteBorder
import androidx.compose.material3.*
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import top.nephari.ui.NephAlertDialog as AlertDialog
import top.nephari.ui.NephDropdownMenu as DropdownMenu
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.nephari.Prefs
import top.nephari.auth.ChatGptAuth
import top.nephari.data.Capability
import top.nephari.data.CapabilityStore
import top.nephari.data.CapValue
import top.nephari.data.Connection
import top.nephari.data.FetchedModel
import top.nephari.data.ModelEntry
import top.nephari.data.ModelStore
import top.nephari.data.SlotRef
import top.nephari.data.SlotRole

/**
 * 设置页 · 二级页【模型（池）】—— 资源侧的管理界面（**三级**）
 *
 * 依据 `10-模型岗位设计.md` + 作者 2026-09-25 18:57 定调，★ r277（2026-09-29）按
 * 改造（提供商列表 / 模型列表 / 可用模型选择 / 连接详情）：
 *
 *   `供应商`（从连接 URL 推、可改）→ **连接**（用户命名，可多份） → **模型列表**
 *   岗位侧（岗位分配）在设置页主页面，选的就是这里的引用（★ 只存引用，不复制）。
 *
 * ★ 三条底线（本页负责前两条 + 空池引导）：
 *   ① apiKey 用**密码框**输入、**绝不进日志**；显示走 `maskKey`；★ 👁 明文只在对话框内、退出即回掩码
 *   ② 显示一律 `连接名 / model_id`（防重名：池里可以有两个 `deepseek-chat`）
 *   ③ **池子为空** ⇒ 明确引导「先加一条连接」，别白屏
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelPoolScreen(onBack: () -> Unit) {
    ModelStore.ensureInit(LocalContext.current.applicationContext)

    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { if (adoptLegacyMainIfNeeded()) tick++ }

    val scope = rememberCoroutineScope()
    var notice by remember { mutableStateOf<String?>(null) }

    // ---- ★ r277 三级导航（在池页内部）：列表 → 模型列表 → 可用模型选择 ----
    var openConnId by remember { mutableStateOf<String?>(null) }
    var showAvailable by remember { mutableStateOf(false) }
    var q by remember { mutableStateOf("") }

    // ★ 子页返回：优先于设置页那层预测性返回（注册更晚 ⇒ 优先级更高）
    PredictiveBackHandler(enabled = openConnId != null) { progress ->
        try {
            progress.collect { }
            showAvailable = false
            openConnId = null
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
    }

    val conns = remember(tick) { ModelStore.connections() }
    val openConn = openConnId?.let { id -> remember(tick, id) { ModelStore.connection(id) } }

    val editing = remember { mutableStateOf<Connection?>(null) }
    val adding = remember { mutableStateOf(false) }
    val confirmDelete = remember { mutableStateOf<Connection?>(null) }
    // ★★ r318：「用 ChatGPT 登录」对话框（null = 关着；字符串 = 账号标签预填）
    val chatGptLogin = remember { mutableStateOf<String?>(null) }

    // ★★ 2026-12-06：连接编辑升级为**全屏三卡子页**（✗ 不再叠在小弹窗里，键盘也不压字段）。
    //   插在所有 remember 之后 ⇒ 开关编辑页时列表/子页的导航状态不会被重置。
    val editTarget = editing.value
    if (editTarget != null || adding.value) {
        ConnEditScreen(
            initial = editTarget,
            onDismiss = { editing.value = null; adding.value = false },
            onNotice = { notice = it },
            onDone = { editing.value = null; adding.value = false; tick++ },
            onRelogin = { acc -> editing.value = null; adding.value = false; chatGptLogin.value = acc },
        )
        return
    }

    if (openConn == null) {
        // ==================== 第一步：提供商（连接）列表页 ====================
        Scaffold(
            modifier = Modifier.fillMaxSize().imePadding(),
            topBar = {
                NephTopBar("提供商", onBack)
            },
        ) { pad ->
            Box(Modifier.fillMaxSize().padding(pad)) {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(Neph.spacing.space4),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    item { CurrentMainModelCard(tick = tick, onChanged = { tick++ }, onNotice = { notice = it }) }

                    // ★ 第二步 2：搜索框（按供应商名 / 模型名过滤，实时）
                    item {
                        OutlinedTextField(
                            value = q, onValueChange = { q = it },
                            label = { Text("搜索提供商 / 模型名") },
                            leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(24.dp).a11yDecorative()) },
                            trailingIcon = {
                                if (q.isNotBlank()) IconButton(onClick = { q = "" }) {
                                    Icon(Icons.Default.Close, contentDescription = "清空")
                                }
                            },
                            singleLine = true, modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    val filtered = conns.filter { c ->
                        q.isBlank() || c.name.contains(q, true) ||
                            c.vendorDisplay.contains(q, true) ||
                            c.models.any { it.modelId.contains(q, true) }
                    }

                    if (conns.isEmpty()) {
                        item { EmptyPoolCard(onAdd = { adding.value = true }) }
                    } else if (filtered.isEmpty()) {
                        item {
                            Text(
                                "没有匹配「$q」的提供商 / 模型（共 ${conns.size} 条连接）",
                                style = Neph.type.body, color = Neph.colors.muted,
                            )
                        }
                    } else {
                        items(filtered, key = { it.id }) { c ->
                            ProviderRow(
                                c = c,
                                onOpen = { openConnId = c.id },
                                onEdit = { editing.value = c },
                                onChanged = { tick++ },
                                onNotice = { notice = it },
                                onRequestDelete = { confirmDelete.value = c },
                            )
                        }
                    }

                    item {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                            TextButton(onClick = { adding.value = true }) { Text("＋ 新增连接", style = Neph.type.body) }
                            // ★★ r318：ChatGPT 套餐额度（登录，不用 API Key —— 与 home-agent 同一套 OAuth）
                            TextButton(onClick = { chatGptLogin.value = "" }) {
                                Text("🔑 Continue with ChatGPT", style = Neph.type.body)
                            }
                        }
                    }
                    notice?.let { item { Text(it, style = Neph.type.label, color = Neph.colors.primary) } }
                }
            }
        }
    } else {
        // ==================== 第二步：模型列表页 / 第三步：可用模型选择页 ====================
        val c = openConn
        if (showAvailable) {
            AvailableModelsPage(
                conn = c,
                onBack = { showAvailable = false; tick++ },
                onChanged = { tick++ },
                onNotice = { notice = it },
            )
        } else {
            ModelListPage(
                conn = c,
                onBack = { openConnId = null },
                onEditConn = { editing.value = c },
                onAddModel = { showAvailable = true },
                onChanged = { tick++ },
                onNotice = { notice = it },
            )
        }
    }

    // ★★ r318：ChatGPT 登录（套餐额度）
    chatGptLogin.value?.let { prefill ->
        ChatGptLoginDialog(
            prefill = prefill,
            onDismiss = { chatGptLogin.value = null },
            onNotice = { notice = it },
            onDone = { chatGptLogin.value = null; tick++ },
        )
    }

    // ---- 删除连接：二次确认 ----
    confirmDelete.value?.let { c ->
        AlertDialog(
            onDismissRequest = { confirmDelete.value = null },
            title = { Text("删除这条连接？", style = Neph.type.h1) },
            text = {
                Text(
                    "「${c.name.ifBlank { "（未命名）" }}」会连同它的 ${c.models.size} 个模型一起删掉，删了不可恢复。\n" +
                        "被岗位引用的连接无法删除（将提示使用者）。",
                    style = Neph.type.body,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val refs = ModelStore.removeConnection(c.id)
                    confirmDelete.value = null
                    if (refs.isEmpty()) { notice = "已删除「${c.name}」"; tick++ }
                    else notice = "无法删除：「${c.name}」当前正被 ${refs.joinToString("、") { it.label }} 引用（请先在模型分工中解绑）"
                }) { Text("删除", color = Neph.colors.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete.value = null }) { Text("取消") } },
        )
    }

    // scope 供子组件用（保留引用，避免告警）
    if (false) scope.launch { }
}

/**
 * ★ ①旧数据平滑的 **UI 侧唯一入口**（幂等）：
 *   主配置（`Prefs.model/baseUrl/apiKey`）有值、而池子的「主模型」岗位**还没绑** ⇒
 *   自动补成池里一条连接 + 模型 + 绑 MAIN。别让用户重配。
 */
internal fun adoptLegacyMainIfNeeded(): Boolean {
    if (ModelStore.refOf(SlotRole.MAIN) != null) return false
    if (Prefs.model.isBlank()) return false
    return ModelStore.adoptMainIntoPool(Prefs.model, Prefs.baseUrl, Prefs.apiKey, "我的模型") != null
}

// ═══════════════════════ 通用小件 ═══════════════════════

private fun logoInitial(name: String): String {
    val t = name.trim().ifBlank { "?" }
    val f = t.first()
    return if (f.code in 0x61..0x7a) f.uppercaseChar().toString() else f.toString()
}

@Composable
internal fun AvatarLogo(name: String, size: Int = 40) {
    Box(
        Modifier.size(size.dp).background(Neph.colors.primaryContainer, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            logoInitial(name),
            color = ThemeColor.ensureContrast(Neph.colors.text, Neph.colors.primaryContainer, 4.5).first,
            style = if (size >= 38) Neph.type.h1 else Neph.type.bodyStrong,
        )
    }
}

/** 低彩度状态标签；文字明确区分启用/停用与能力三态，不只靠颜色。 */
@Composable
private fun Pill(text: String, fg: Color) {
    Box(
        Modifier.background(Neph.colors.surfaceSunken, MaterialTheme.shapes.extraSmall)
            .padding(horizontal = Neph.spacing.space1, vertical = Neph.spacing.space1),
    ) {
        Text(text, color = ThemeColor.ensureContrast(fg, Neph.colors.surfaceSunken, 4.5).first,
            style = Neph.type.labelStrong, maxLines = 1, softWrap = false)
    }
}

@Composable
internal fun PillGreen(text: String) = Pill(text, Neph.colors.positive)
@Composable
internal fun PillGray(text: String) = Pill(text, Neph.colors.muted)
@Composable
internal fun PillBlue(text: String) = Pill(text, Neph.colors.primary)

@Composable
internal fun CapPill(text: String, state: Int) {
    Pill(text, if (state == 1) Neph.colors.positive else Neph.colors.muted)
}

/**
 * ★ r277（第 13 条）：一个模型的**能力胶囊规格**（一处定义）——
 *   模型列表页与「切模型」浮层**共用**（✗ 不各写一份）；state：1=支持 2=不支持 0=未知（灰）。
 *   只认 `CapabilityStore`；「推理」格不存在 ⇒ 一律未知（✗ 不瞎标）。
 */
internal fun capPillSpecs(provider: String, baseUrl: String, modelId: String): List<Pair<String, Int>> {
    val modal = CapabilityStore.get(provider, baseUrl, modelId, Capability.IMAGE_IN)
    val tools = CapabilityStore.get(provider, baseUrl, modelId, Capability.TOOLS)
    val modalSpec = when (modal?.value) {
        true -> "图+文 → 文" to 1
        false -> "纯文本" to 1
        null -> "模态未知" to 0
    }
    val toolSpec = when (tools?.value) {
        true -> "工具" to 1
        false -> "无工具" to 2
        null -> "工具未知" to 0
    }
    return listOf("聊天" to 1, modalSpec, toolSpec, "推理未知" to 0)
}

// ═══════════════════════ 第一步：提供商列表 ═══════════════════════

@Composable
private fun EmptyPoolCard(onAdd: () -> Unit) {
    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(Neph.spacing.space4), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
            Text("尚未添加模型服务连接", style = Neph.type.h2)
            Text(
                "对话的模型切换与「模型分工」都从模型服务中读取；当前还没有任何连接，请先添加一条。",
                style = Neph.type.body, color = Neph.colors.muted,
            )
            Button(onClick = onAdd, modifier = Modifier.fillMaxWidth()) { Text("＋ 新增连接") }
        }
    }
}

/** 一行提供商（连接）：logo ＋ 名字 ＋ 状态胶囊 ＋ ⋮（启用/停用 · 编辑 · 复制 · 删除） */
@Composable
private fun ProviderRow(
    c: Connection,
    onOpen: () -> Unit,
    onEdit: () -> Unit,
    onChanged: () -> Unit,
    onNotice: (String) -> Unit,
    onRequestDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    GlassRow(Modifier.fillMaxWidth().clickable { onOpen() }) {
        Row(Modifier.heightIn(min = 56.dp).padding(Neph.spacing.space3), verticalAlignment = Alignment.CenterVertically) {
            AvatarLogo(c.vendorDisplay, size = 40)
            Spacer(Modifier.width(Neph.spacing.space3))
            Column(Modifier.weight(1f)) {
                Text(c.name.ifBlank { "（未命名）" }, style = Neph.type.bodyStrong)
                Spacer(Modifier.height(Neph.spacing.space1))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                    if (c.enabled) PillGreen("启用") else PillGray("停用")
                    PillBlue("${c.models.count { it.enabled }} 个模型")
                }
                // ★★ r318：**Key 的三种状态要分开说**（有密文解不开 ≠ 没设过）
                val keyText = when {
                    c.authKind == ChatGptAuth.KIND ->
                        "ChatGPT 登录" + if (ChatGptAuth.available(c.authAccount.ifBlank { "default" })) "（已授权）" else "（未登录 ⚠️）"
                    ModelStore.keyState(c.id) == ModelStore.KeyState.BROKEN ->
                        "Key 解不开 ⚠️（重装 / 换签名会让密钥保险柜失效）—— 编辑里重填一次"
                    else -> "Key " + maskKey(c.apiKey)
                }
                Text(
                    "${c.vendorDisplay} · ${shortBase(c.baseUrl)} · $keyText",
                    style = Neph.type.label,
                    color = if (keyText.contains("⚠️")) Neph.colors.danger else Neph.colors.muted,
                )
            }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "更多")
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(if (c.enabled) "停用" else "启用") },
                        onClick = {
                            menu = false
                            ModelStore.setConnectionEnabled(c.id, !c.enabled)
                            onNotice(
                                if (c.enabled) "已停用「${c.name}」，其模型不再进入候选清单"
                                else "已启用「${c.name}」"
                            )
                            onChanged()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("编辑") },
                        onClick = { menu = false; onEdit() },
                    )
                    DropdownMenuItem(
                        text = { Text("复制这条连接") },
                        onClick = {
                            menu = false
                            val nc = ModelStore.duplicateConnection(c.id)
                            if (nc != null) { onNotice("已复制成「${nc.name}」"); onChanged() }
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("删除", color = Neph.colors.danger) },
                        onClick = { menu = false; onRequestDelete() },
                    )
                }
            }
        }
    }
}

// ═══════════════════════ 第二步：模型列表 ═══════════════════════

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelListPage(
    conn: Connection,
    onBack: () -> Unit,
    onEditConn: () -> Unit,
    onAddModel: () -> Unit,
    onChanged: () -> Unit,
    onNotice: (String) -> Unit,
) {
    val addable = remember(conn.id, conn.models.size) { ModelStore.addableCount(conn.id) }
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            TopAppBar(
                title = {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        AvatarLogo(conn.vendorDisplay, size = 26)
                        Spacer(Modifier.width(Neph.spacing.space2))
                        Text(conn.name.ifBlank { "（未命名）" }, style = Neph.type.h2, maxLines = 1, overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis)
                    }
                },
                navigationIcon = {
                    IconButton(onClick = onBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回")
                    }
                },
                actions = { TextButton(onClick = onEditConn) { Text("编辑连接") } },
            )
        },
        bottomBar = {
            // ★ 第二步 10：底部大按钮「＋ 添加新模型」＋ 角标（可添加数 = 上次拉取）
            Box(Modifier.fillMaxWidth().padding(Neph.spacing.space4)) {
                Button(
                    onClick = onAddModel,
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                ) {
                    Icon(Icons.Default.Add, contentDescription = null)
                    Spacer(Modifier.width(Neph.spacing.space2))
                    Text("添加新模型", style = Neph.type.body)
                    if (addable > 0) {
                        Spacer(Modifier.width(Neph.spacing.space2))
                        Badge(if (addable > 999) "999+" else "$addable", BadgeKind.UNREAD)
                    }
                }
            }
        },
    ) { pad ->
        Box(Modifier.fillMaxSize().padding(pad)) {
            if (conn.models.isEmpty()) {
                EmptyState(
                    icon = Icons.Default.Search,
                    title = "这条连接还没有模型",
                    description = "点底部「＋ 添加新模型」从 /models 获取列表，或手动填写模型 ID。",
                    modifier = Modifier.fillMaxSize().verticalScroll(rememberScrollState()),
                )
            } else {
                LazyColumn(
                    Modifier.fillMaxSize(),
                    contentPadding = PaddingValues(Neph.spacing.space4),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    items(conn.models, key = { it.modelId }) { m ->
                        ModelRow(
                            conn = conn, m = m,
                            onChanged = onChanged, onNotice = onNotice,
                            onOpenAvailable = onAddModel,
                        )
                    }
                }
            }
        }
    }
}

/** 一个模型一行：logo ＋ 名字 ＋ 能力胶囊（聊天 / 模态 / 工具 / 推理）＋ ⋮（停用该模型 / 删除） */
@Composable
private fun ModelRow(
    conn: Connection,
    m: ModelEntry,
    onChanged: () -> Unit,
    onNotice: (String) -> Unit,
    onOpenAvailable: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    var promptEdit by remember { mutableStateOf(false) }
    GlassRow(Modifier.fillMaxWidth()) {
        Row(Modifier.heightIn(min = 56.dp).padding(Neph.spacing.space3), verticalAlignment = Alignment.CenterVertically) {
            AvatarLogo(conn.vendorDisplay, size = 38)
            Spacer(Modifier.width(Neph.spacing.space3))
            Column(Modifier.weight(1f)) {
                Text(m.modelId, style = Neph.type.bodyStrong,
                    color = if (m.enabled) Neph.colors.text else Neph.colors.muted)
                Spacer(Modifier.height(Neph.spacing.space1))
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                    capPillSpecs(conn.provider, conn.baseUrl, m.modelId).forEach { (label, st) -> CapPill(label, st) }
                }
            }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "更多")
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(
                        text = { Text(if (m.enabled) "停用该模型" else "启用该模型") },
                        onClick = {
                            menu = false
                            ModelStore.setModelEnabled(conn.id, m.modelId, !m.enabled)
                            onNotice(
                                if (m.enabled) "已停用「${m.modelId}」，不进入模型清单（不删）"
                                else "已启用「${m.modelId}」"
                            )
                            onChanged()
                        },
                    )
                    DropdownMenuItem(
                        text = { Text("模型提示词…") },
                        onClick = { menu = false; promptEdit = true },
                    )
                    DropdownMenuItem(
                        text = { Text("删除", color = Neph.colors.danger) },
                        onClick = {
                            menu = false
                            val refs = ModelStore.removeModel(conn.id, m.modelId)
                            if (refs.isEmpty()) { onNotice("已删除「${m.modelId}」"); onChanged() }
                            else onNotice("无法删除：「${m.modelId}」当前正被 ${refs.joinToString("、") { it.label }} 引用（请先在模型分工中解绑）")
                        },
                    )
                }
            }
        }
    }
    if (promptEdit) {
        ModelPromptDialog(conn.id, m.modelId) { promptEdit = false }
    }
}

/** ★★ 2026-12-05：模型级提示词编辑（只对这一个模型；追加到 system 末尾） */
@Composable
private fun ModelPromptDialog(connId: String, modelId: String, onDismiss: () -> Unit) {
    var text by remember(connId, modelId) { mutableStateOf(Prefs.modelPrompt(connId, modelId)) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("模型提示词 · $modelId", style = Neph.type.h1) },
        text = {
            Column {
                OutlinedTextField(
                    value = text, onValueChange = { text = it },
                    label = { Text("仅对这个模型追加到 system 末尾（例：只用中文回答）") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp), maxLines = 8,
                )
                Text(
                    "与人格提示词分开存储；换模型就换，不影响其他人格 / 其他模型。留空 = 清除。",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
            }
        },
        confirmButton = {
            TextButton(onClick = { Prefs.setModelPrompt(connId, modelId, text); onDismiss() }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

// ═══════════════════════ 第三步：可用模型选择页 ═══════════════════════

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AvailableModelsPage(
    conn: Connection,
    onBack: () -> Unit,
    onChanged: () -> Unit,
    onNotice: (String) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var pulling by remember { mutableStateOf(false) }
    var report by remember { mutableStateOf<ModelStore.FetchReport?>(null) }
    var list by remember { mutableStateOf(ModelStore.availableModels(conn.id)) }
    var manual by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf("") }
    var tick by remember { mutableStateOf(0) }

    val inConn: Set<String> = remember(conn.id, tick) {
        ModelStore.connection(conn.id)?.models?.map { it.modelId }?.toSet() ?: emptySet()
    }

    fun pull() {
        pulling = true
        report = null
        scope.launch {
            // ★★ r318：ChatGPT 登录的连接**没有 apiKey** —— 现取一个可用 token（过期会自动续）
            //   ★ 取不到就如实报（别拿空 key 去撞 401，然后把"格式不对"的锅甩给用户）
            var key = conn.apiKey
            var tokenErr: String? = null
            if (conn.authKind == ChatGptAuth.KIND) {
                val acc = conn.authAccount.ifBlank { "default" }
                val t = withContext(Dispatchers.IO) { runCatching { ChatGptAuth.accessToken(acc) } }
                key = t.getOrNull().orEmpty()
                tokenErr = t.exceptionOrNull()?.message
            }
            val r = if (tokenErr != null) {
                ModelStore.FetchReport(
                    top.nephari.data.joinUrlPath(conn.baseUrl, "/models"),
                    "没拿到 ChatGPT 授权", tokenErr, emptyList(), ok = false,
                )
            } else {
                ModelStore.fetchAvailable(conn.baseUrl, key)
            }
            pulling = false
            report = r
            if (r.ok) {
                list = r.models
                ModelStore.setAvailableModels(conn.id, r.models)
                // ★ 供应商正路来源（与旧「加模型」一致）
                ModelStore.recordVendorFromApi(conn.id, r.models.map { it.ownedBy })
            }
            onChanged()
        }
    }

    fun addOne(id: String) {
        ModelStore.addModel(conn.id, id)
        tick++
        onChanged()
    }
    fun removeOne(id: String) {
        val refs = ModelStore.removeModel(conn.id, id)
        if (refs.isEmpty()) { tick++; onChanged() }
        else onNotice("移不掉：「$id」正被 ${refs.joinToString("、") { it.label }} 引用")
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar("可用模型", onBack,
                actions = { TextButton(enabled = !pulling, onClick = { pull() }) { Text(if (pulling) "拉取中…" else "重新拉取") } },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            // 顶部：全选（N）＋ 手填兜底
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space2),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val candidates = list.filter { it.id.contains(filter, true) && it.id !in inConn }
                TextButton(
                    enabled = candidates.isNotEmpty(),
                    onClick = {
                        val n = ModelStore.addModels(conn.id, candidates.map { it.id })
                        onNotice("已加入 $n 条（全选 ${candidates.size}）")
                        tick++; onChanged()
                    },
                ) { Text("全选（${candidates.size}）") }
                Spacer(Modifier.weight(1f))
                Text("可用 ${list.size} · 已在连接 ${inConn.size}", style = Neph.type.label, color = Neph.colors.muted)
            }

            // 手填兜底
            Row(
                Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space4),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OutlinedTextField(
                    value = manual, onValueChange = { manual = it },
                    label = { Text("模型 ID（手动输入）") },
                    singleLine = true, modifier = Modifier.weight(1f),
                )
                Spacer(Modifier.width(Neph.spacing.space2))
                TextButton(enabled = manual.isNotBlank(), onClick = {
                    addOne(manual.trim()); manual = ""
                }) { Text("加入") }
            }

            // ★ 拉不到/报错 ⇒ 给请求与响应原文（✗ 不静默、✗ 不假装）
            report?.let { r ->
                val okMsg = "请求：GET ${r.requestUrl}\n响应：${r.status}"
                val bad = !r.ok
                Text(
                    if (bad) "拉取失败，原文如下：\n$okMsg\n${r.rawBody}" else okMsg,
                    style = Neph.type.label,
                    color = if (bad) Neph.colors.danger else Neph.colors.muted,
                    modifier = Modifier.padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space1)
                        .heightIn(max = 160.dp).verticalScroll(rememberScrollState()),
                )
            }

            HorizontalDivider(Modifier.padding(vertical = Neph.spacing.space2), color = Neph.colors.outline)

            // 列表：logo ＋ 名字 ＋ 能力胶囊 ＋ 右侧 ＋ / ✕
            val shown = list.filter { it.id.contains(filter, true) }
            if (list.isEmpty()) {
                EmptyState(
                    icon = Icons.Default.Search,
                    title = "还没有可用模型",
                    description = "点右上「重新拉取」从 ${shortBase(conn.baseUrl)}/models 拉一份；拉不到也没关系：上面可直接手动填模型 ID。",
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                )
            } else if (shown.isEmpty()) {
                EmptyState(
                    icon = Icons.Default.Search,
                    title = "没有匹配的模型",
                    description = "试试其他关键词，或清空底部筛选。",
                    modifier = Modifier.weight(1f).verticalScroll(rememberScrollState()),
                )
            } else {
                LazyColumn(Modifier.weight(1f), contentPadding = PaddingValues(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space1)) {
                    items(shown, key = { it.id }) { fm ->
                        val has = fm.id in inConn
                        Row(
                            Modifier.fillMaxWidth().padding(vertical = Neph.spacing.space1),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            AvatarLogo(conn.vendorDisplay, size = 34)
                            Spacer(Modifier.width(Neph.spacing.space3))
                            Column(Modifier.weight(1f)) {
                                Text(fm.id, style = Neph.type.body)
                                if (fm.ownedBy.isNotBlank()) {
                                    Text("owned_by: ${fm.ownedBy}", style = Neph.type.label, color = Neph.colors.muted)
                                }
                            }
                            if (has) {
                                IconButton(onClick = { removeOne(fm.id) }) {
                                    Icon(Icons.Default.Close, contentDescription = "已在连接里（点=移出）", tint = MaterialTheme.colorScheme.primary)
                                }
                            } else {
                                IconButton(onClick = { addOne(fm.id) }) {
                                    Icon(Icons.Default.Add, contentDescription = "加入", tint = MaterialTheme.colorScheme.primary)
                                }
                            }
                        }
                    }
                }
            }

            // 底部：输入框搜索筛选
            OutlinedTextField(
                value = filter, onValueChange = { filter = it },
                label = { Text("搜索筛选") },
                leadingIcon = { Icon(Icons.Default.Search, contentDescription = null, modifier = Modifier.size(24.dp).a11yDecorative()) },
                singleLine = true,
                modifier = Modifier.fillMaxWidth().padding(Neph.spacing.space4),
            )
        }
    }
}

// ═══════════════════════ 顶部【当前主模型】卡（保留 r275 能力，防回归） ═══════════════════════

@Composable
private fun CurrentMainModelCard(tick: Int, onChanged: () -> Unit, onNotice: (String) -> Unit) {
    val model = Prefs.model.trim()
    val base = Prefs.baseUrl.trim().trimEnd('/')
    val key = Prefs.apiKey
    val inPool = remember(tick, model, base) {
        ModelStore.connections().firstOrNull { c ->
            c.baseUrl.trim().trimEnd('/') == base && c.models.any { it.modelId == model }
        }
    }
    // ★★ r318：判"配没配"要看**三种来源**（主配置 key / 连接 key / ChatGPT 登录），
    //   不能只看 Prefs.apiKey —— 池子里的连接才是 key 的常态存放处
    val chatgpt = inPool?.authKind == ChatGptAuth.KIND
    val loggedIn = chatgpt && ChatGptAuth.available(inPool?.authAccount?.ifBlank { "default" } ?: "default")
    val keyOk = key.isNotBlank() || inPool?.apiKey?.isNotBlank() == true
    val configured = model.isNotBlank() && (chatgpt || keyOk)
    val keyBroken = !keyOk && !chatgpt &&
        (ModelStore.mainKeyState() == ModelStore.KeyState.BROKEN ||
            (inPool != null && ModelStore.keyState(inPool.id) == ModelStore.KeyState.BROKEN))

    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
            Text("当前主模型", style = Neph.type.bodyStrong)
            Text(
                when {
                    model.isBlank() -> "未选择模型 ⚠️（请前往「设置 → 模型分工」配置）"
                    chatgpt && !loggedIn -> "「${inPool?.name ?: "ChatGPT"}」登录已失效 ⚠️（进这条连接点「重新登录」）"
                    configured && inPool != null -> "${inPool.name} / $model"
                    configured -> "$model · Key ${maskKey(key)}"
                    keyBroken -> "Key 解不开 ⚠️（重装 / 换签名会让密钥保险柜失效）—— 去这条连接里重填一次"
                    else -> "Key 未设置 ⚠️（去设置页配，或进这条连接里填）"
                },
                style = Neph.type.body,
                color = if (!configured) Neph.colors.danger else Neph.colors.text,
            )
            Text(
                "分工：${SlotRole.MAIN.label} · " +
                    if (inPool != null) "已在模型服务中" else "仅在主配置中生效，未加入模型服务",
                style = Neph.type.label, color = Neph.colors.muted,
            )
            if (configured && inPool == null) {
                TextButton(onClick = {
                    ModelStore.upsertConnection(
                        Connection(
                            id = ModelStore.newConnectionId(),
                            name = "我的模型",
                            baseUrl = base, apiKey = key,
                            models = listOf(ModelEntry(model)),
                        )
                    )
                    onNotice("已把当前主模型保存成一条连接")
                    onChanged()
                }) { Text("一键：存成一条连接", style = Neph.type.body) }
            }
        }
    }
}

// ═══════════════════════ 切模型浮层 ═══════════════════════
// 注：新增 / 编辑连接已升级为**全屏三卡页** ConnEditScreen（见 ConnEditScreen.kt）

/**
 * ★★ r277（第 13 条）：**「切模型」浮层** —— 结构：
 *   顶部搜索框 · 按供应商分组（组头右侧显示该家**余额**，没开/拉不到 ⇒ **完全不显示**）·
 *   模型行 `logo＋名字＋能力胶囊＋右侧 ♡ 收藏` · 底部供应商筛选胶囊（横向可滑）· 当前选中行整行高亮。
 *   ★ **复用既有「会话级切模型」语义**：调用方用 `Prefs.convModel/setConvModel`（✗ 未新造第二套覆盖机制）。
 *   ✗ 不破：岗位表选模型 / 能力位判断 / 「连接名 / model_id」显示底线（本浮层属资源侧浏览，行上显 model_id）。
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalFoundationApi::class)
@Composable
internal fun ModelPickerDialog(
    currentModel: String,
    onPick: (String) -> Unit,   // "" = 用主配置（清覆盖）
    onDismiss: () -> Unit,
    /** ★★ r279（A6）：搜索无结果时「去提供商页添加」的跳转 */
    onOpenProviders: () -> Unit = {},
) {
    ModelStore.ensureInit(LocalContext.current.applicationContext)
    var q by remember { mutableStateOf("") }
    var vendorFilter by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableStateOf(0) }
    var sel by remember { mutableStateOf(currentModel) }
    var balances by remember { mutableStateOf<Map<String, String>>(emptyMap()) }

    val groups = remember(tick) { ModelStore.groupsByVendor(onlyEnabled = true) }

    // ★ 余额：只对“开了余额”的连接拉一次；拉不到 ⇒ 不进 map（✗ 不留占位、✗ 不显假数字）
    LaunchedEffect(tick) {
        val res = HashMap<String, String>()
        groups.forEach { (_, cs) ->
            cs.forEach { c ->
                if (c.fetchBalance) {
                    val v = ModelStore.fetchBalance(c.baseUrl, c.apiKey, c.balancePath, c.balanceJsonPath).getOrNull()
                    if (!v.isNullOrBlank()) res[c.id] = v
                }
            }
        }
        balances = res
    }

    val scope = rememberCoroutineScope()
    val listState = rememberLazyListState()
    // ★★ r279（A3）：不再按 vendorFilter **藏别家** —— 筛选胶囊改成「滚到那一组」（✗ 不筛掉）
    val visible = groups.map { (vendor, cs) ->
        vendor to cs.flatMap { c -> c.models.map { c to it } }
            .filter { (c, m) -> q.isBlank() || m.modelId.contains(q, true) || c.name.contains(q, true) }
    }.filter { it.second.isNotEmpty() }
    val groupStart = run {
        val m = HashMap<String, Int>(); var i = 0
        visible.forEach { (v, ms) -> m[v] = i; i += 1 + ms.size }
        m
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("这条会话用哪个模型", style = Neph.type.h1) },
        text = {
            Column(Modifier.heightIn(max = dialogContentMaxHeight())) {
                OutlinedTextField(
                    value = q, onValueChange = { q = it },
                    label = { Text("输入模型名称搜索") },
                    leadingIcon = { Icon(Icons.Default.Search, null, modifier = Modifier.size(18.dp)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(Neph.spacing.space2))
                if (visible.isEmpty()) {
                    Column(Modifier.fillMaxWidth().padding(vertical = Neph.spacing.space4), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("没有匹配的模型", style = Neph.type.h2, color = Neph.colors.muted)
                        Spacer(Modifier.height(Neph.spacing.space2))
                        TextButton(onClick = { onDismiss(); onOpenProviders() }) { Text("去提供商页添加") }
                    }
                } else {
                LazyColumn(Modifier.heightIn(max = 320.dp), state = listState) {
                    visible.forEach { (vendor, models) ->
                        // ★★ r279（A2）：组头**吸顶**（供应商 ＋ 余额；余额可点一下刷新）
                        stickyHeader(key = "h_" + vendor) {
                            Row(
                                Modifier.fillMaxWidth()
                                    .background(MaterialTheme.colorScheme.surface)
                                    .padding(top = Neph.spacing.space2, bottom = Neph.spacing.space1),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                Text(vendor, style = Neph.type.caption, color = Neph.colors.primary)
                                Spacer(Modifier.weight(1f))
                                val bal = models.firstNotNullOfOrNull { (c, _) -> balances[c.id] }
                                if (bal != null) {
                                    Row(
                                        Modifier.clip(MaterialTheme.shapes.small).clickable { tick++ }
                                            .padding(Neph.spacing.space1),
                                        verticalAlignment = Alignment.CenterVertically,
                                    ) {
                                        Text("余额 $bal", style = Neph.type.label, color = Neph.colors.muted)
                                        Spacer(Modifier.width(Neph.spacing.space1))
                                        Text("↻", style = Neph.type.body, color = Neph.colors.primary)
                                    }
                                }
                            }
                        }
                        items(models, key = { it.first.id + "|" + it.second.modelId }) { (c, m) ->
                            val isSel = sel == m.modelId
                            Row(
                                Modifier.fillMaxWidth()
                                    .clip(MaterialTheme.shapes.medium)
                                    .background(
                                        if (isSel) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.18f)
                                        else MaterialTheme.colorScheme.surfaceVariant,
                                    )
                                    .combinedClickable(
                                        onClick = { sel = m.modelId },
                                        onLongClick = { onPick(m.modelId) },   // ★★ r279（A5）：长按 ⇒ 直接设为本会话模型
                                    )
                                    .padding(horizontal = Neph.spacing.space2, vertical = Neph.spacing.space2),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                // ★★ r279（A1）：选中 ⇒ 左侧 **3dp 主题色指示条**（✗ 不再整块主题色底 —— 深底会压糊能力胶囊）
                                Box(
                                    Modifier.width(3.dp).height(40.dp).clip(MaterialTheme.shapes.extraSmall)
                                        .background(if (isSel) MaterialTheme.colorScheme.primary else Color.Transparent),
                                )
                                Spacer(Modifier.width(Neph.spacing.space1))
                                AvatarLogo(c.vendorDisplay, size = 30)
                                Spacer(Modifier.width(Neph.spacing.space2))
                                Column(Modifier.weight(1f)) {
                                    Text(
                                        m.modelId, style = if (isSel) Neph.type.bodyStrong else Neph.type.body,
                                    )
                                    // ★★ r279（A6）：搜索时顺带显**来源是哪家**
                                    if (q.isNotBlank()) {
                                        Text("来源：${c.name}", style = Neph.type.label, color = Neph.colors.muted)
                                    }
                                    Spacer(Modifier.height(Neph.spacing.space1))
                                    // ★★ r279：胶囊行**可横滑**（窄屏放不下 4 颗时不裁掉最后一颗）
                                    Row(
                                        Modifier.horizontalScroll(rememberScrollState()),
                                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                                    ) {
                                        capPillSpecs(c.provider, c.baseUrl, m.modelId)
                                            .forEach { (label, st) -> CapPill(label, st) }
                                    }
                                }
                                if (isSel) {
                                    Icon(
                                        Icons.Default.Check, contentDescription = "已选中",
                                        modifier = Modifier.size(16.dp), tint = MaterialTheme.colorScheme.primary,
                                    )
                                }
                                // 48dp 触达区 + 24dp 图标；能力标签保持横滑，不把窄屏内容挤出。
                                Box(
                                    Modifier.size(48.dp).clip(CircleShape)
                                        .a11yButton(if (m.favorite) "取消收藏" else "收藏")
                                        .clickable { ModelStore.toggleFavorite(c.id, m.modelId); tick++ },
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(
                                        if (m.favorite) Icons.Default.Favorite else Icons.Default.FavoriteBorder,
                                        contentDescription = null,
                                        modifier = Modifier.size(24.dp).a11yDecorative(),
                                        tint = if (m.favorite) Neph.colors.primary else Neph.colors.muted,
                                    )
                                }
                            }
                        }
                    }
                }
                }
                Spacer(Modifier.height(Neph.spacing.space2))
                // ★ 底部供应商筛选胶囊（横向可滑）——「全部」＋各家；点一家 ⇒ **滚到该组**
                LazyRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    item {
                        FilterChip(
                            selected = vendorFilter == null,
                            onClick = { vendorFilter = null; scope.launch { listState.scrollToItem(0) } },
                            label = { Text("全部", style = Neph.type.body) },
                        )
                    }
                    items(visible.map { it.first }) { v ->
                        FilterChip(
                            selected = vendorFilter == v,
                            onClick = {
                                vendorFilter = v
                                scope.launch { runCatching { listState.scrollToItem(groupStart[v] ?: 0) } }
                            },
                            label = { Text(v, style = Neph.type.body) },
                        )
                    }
                }
                Spacer(Modifier.height(Neph.spacing.space1))
                Text(
                    "当前：${sel.ifBlank { "（用主配置）" }}",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onPick(sel) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = { onPick("") }) { Text("用主配置") } },
    )
}

/** 能力位的人话（只读）—— 岗位表选型也要用，故 internal */
internal fun capLabel(v: CapValue?): String = when {
    v == null -> "看图：未探测"
    v.value -> "看图：✅ 支持（来源 ${v.sourceLabel}）"
    else -> "看图：不支持（来源 ${v.sourceLabel}）"
}

/**
 * ★★ r318（2026-10-17）：「Continue with ChatGPT」—— 用 ChatGPT 账号登录，走**套餐额度**（不用 API Key）。
 *
 * 官方流程（`siwc/token-sharing-open-source/sign-in`），这里按手机 App 的方式落地：
 *   ① App 在 **127.0.0.1** 上起一个**一次性**回调服务
 *      —— 官方硬要求：`redirect_uri` 必须是 `http://127.0.0.1:<port>/auth/callback`
 *      （**路径不能变**、**不能用 localhost**；只有端口可以变）
 *   ② 把授权页交给系统浏览器；你在浏览器里登录、勾选权限、点继续
 *   ③ 浏览器跳回 127.0.0.1 ⇒ 本机收回调 ⇒ 用 PKCE 换 token（**没有 client secret**）
 *   ④ 建一条连接（接入点 = `api.openai.com/v1/responses`）＋ 顺手拉一次模型清单
 *
 * ★ 三条底线：
 *   · 屏幕上看得到的只有邮箱/到期时间这类**非机密**信息；token 只进保险柜（Android Keystore）
 *   · 失败**如实说**（哪一步、什么原因），✗ 不假装成功
 *   · ✗ **绝不**偷偷改用按量计费的 API Key 顶上（那是另一笔钱）
 */
@Composable
private fun ChatGptLoginDialog(
    prefill: String,
    onDismiss: () -> Unit,
    onNotice: (String) -> Unit,
    onDone: () -> Unit,
) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var account by remember { mutableStateOf(prefill.ifBlank { "default" }) }
    var busy by remember { mutableStateOf(false) }
    var step by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var err by remember { mutableStateOf<String?>(null) }
    var tick by remember { mutableStateOf(0) }
    val logged = remember(tick) { ChatGptAuth.accounts() }

    fun startLogin() {
        val label = account.trim().ifBlank { "default" }
        busy = true; err = null; url = ""; step = "正在 127.0.0.1 上起一次性的回调服务…"
        val main = android.os.Looper.getMainLooper()
        // ⚠️ 用**普通线程**而不是 rememberCoroutineScope：登录是"等浏览器回来"的阻塞调用，
        //   对话框被关掉时会话就被取消了 —— 那会让"授权其实成功了、连接却建不出来"。
        Thread {
            var cred: ChatGptAuth.Cred? = null
            var why: String? = null
            try {
                cred = ChatGptAuth.login(
                    account = label,
                    open = { u ->
                        android.os.Handler(main).post {
                            url = u
                            step = "已把授权页交给浏览器 —— 去那里登录并点「继续」"
                        }
                        android.os.Handler(main).post {
                            runCatching {
                                ctx.startActivity(
                                    android.content.Intent(
                                        android.content.Intent.ACTION_VIEW,
                                        android.net.Uri.parse(u),
                                    ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                                )
                            }.onFailure {
                                err = "本机没有能打开网页的浏览器 —— 链接已在下面，复制到浏览器里打开"
                            }
                        }
                    },
                )
            } catch (t: Throwable) {
                why = t.message ?: t.javaClass.simpleName
            }
            val c = cred
            if (c == null) {
                android.os.Handler(main).post {
                    busy = false; step = ""
                    err = why ?: "登录失败（未知原因）"
                }
                return@Thread
            }

            // ---- 登录成功：建连接 + 拉模型（网络，留在后台线程）----
            var models: List<Pair<String, String>> = emptyList()
            var modelErr: String? = null
            try {
                models = ChatGptAuth.models(label)
            } catch (t: Throwable) {
                modelErr = t.message ?: t.javaClass.simpleName
            }
            android.os.Handler(main).post {
                busy = false
                val conn = Connection(
                    id = ModelStore.newConnectionId(),
                    name = "ChatGPT 套餐" + (if (c.email.isNotBlank()) " · " + c.email else ""),
                    baseUrl = "https://api.openai.com/v1",
                    apiKey = "",
                    vendor = "ChatGPT 套餐",
                    apiPath = "/responses",
                    authKind = ChatGptAuth.KIND,
                    authAccount = label,
                )
                ModelStore.upsertConnection(conn)
                if (models.isNotEmpty()) {
                    ModelStore.setAvailableModels(conn.id, models.map { FetchedModel(it.first) })
                    ModelStore.addModels(conn.id, models.map { it.first })
                    // ★ 主模型空着才自动绑（别覆盖用户已经挑好的）
                    if (ModelStore.refOf(SlotRole.MAIN) == null) {
                        val mid = models.first().first
                        ModelStore.bind(SlotRole.MAIN, SlotRef(conn.id, mid))
                        Prefs.baseUrl = conn.baseUrl
                        Prefs.model = mid
                    }
                }
                onNotice(
                    "已用 ChatGPT 登录（" + c.email.ifBlank { label } + "）" +
                        when {
                            models.isNotEmpty() -> "；已加入 ${models.size} 个模型"
                            modelErr != null -> "；模型没拉到：$modelErr（进这条连接点「重新拉取」）"
                            else -> "；模型清单是空的 —— 进这条连接点「重新拉取」"
                        },
                )
                tick++
                onDone()
            }
        }.start()
    }

    AlertDialog(
        // ★ 等待期也允许关掉：登录在后台线程继续，成了照样建连接（不会白等）
        onDismissRequest = onDismiss,
        title = { Text("Continue with ChatGPT", style = Neph.type.h1) },
        text = {
            Column(
                Modifier.heightIn(max = dialogContentMaxHeight()).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                Text(
                    "使用 ChatGPT 账号登录以使用套餐额度，不消耗按量计费的 API Key 余额。\n" +
                        "点击下方按钮前往系统浏览器登录并授权，完成后将自动跳回应用（回调地址为 127.0.0.1，" +
                        "授权完成前请勿关闭应用）。",
                    style = Neph.type.body,
                )
                OutlinedTextField(
                    value = account, onValueChange = { account = it },
                    label = { Text("账号标签（多账号时区分用；字母/数字/_/-）") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    enabled = !busy,
                )
                if (logged.isNotEmpty()) {
                    Text("本机已登录：", style = Neph.type.bodyStrong)
                    logged.forEach { a ->
                        Column(Modifier.fillMaxWidth().padding(vertical = Neph.spacing.space1)) {
                            Text("· $a —— " + ChatGptAuth.statusLine(a), style = Neph.type.label,
                                color = Neph.colors.muted)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                                TextButton(enabled = !busy, onClick = { account = a }) { Text("沿用这个标签", style = Neph.type.body) }
                                TextButton(enabled = !busy, onClick = {
                                    scope.launch {
                                        val ok = withContext(Dispatchers.IO) {
                                            runCatching { ChatGptAuth.logout(a) }.getOrDefault(false)
                                        }
                                        onNotice(
                                            if (ok) "已退出 ChatGPT 登录（$a）"
                                            else "本地已退出（$a）；远端撤销没确认 —— 去 ChatGPT 设置里断开 Nephari",
                                        )
                                        tick++
                                    }
                                }) { Text("退出登录", style = Neph.type.body, color = Neph.colors.danger) }
                            }
                        }
                    }
                }
                step.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = Neph.type.label, color = Neph.colors.primary)
                }
                // ★ 兜底：浏览器没被拉起 / 装到了别的设备 ⇒ 链接给人自己复制
                if (url.isNotBlank()) {
                    Text(url, style = Neph.type.label, color = Neph.colors.muted)
                }
                err?.let {
                    Spacer(Modifier.height(Neph.spacing.space2))
                    Text(it, style = Neph.type.caption, color = Neph.colors.danger)
                }
                Spacer(Modifier.height(Neph.spacing.space2))
                Text(
                    "凭据安全存于本机密钥保险柜，自动续期；不会备份、不记入日志。更换设备或重装需重新登录。\n" +
                        "此线路固定对接 responses（store:false 与 stream:true），所以这条连接不走 chat/completions。",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
            }
        },
        confirmButton = {
            TextButton(enabled = !busy, onClick = { startLogin() }) {
                Text(if (busy) "等待授权…" else "Continue with ChatGPT")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) { Text(if (busy) "关闭（后台继续等）" else "取消") }
        },
    )
}

private fun shortBase(u: String): String {
    val t = u.trim().removePrefix("https://").removePrefix("http://")
    return if (t.length <= 40) t else t.take(37) + "…"
}
