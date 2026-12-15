package top.nephari.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephAlertDialog as AlertDialog
import top.nephari.ui.NephDropdownMenu as DropdownMenu
import top.nephari.ui.NephTextField as OutlinedTextField
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import top.nephari.data.McpRepo
import top.nephari.net.McpOAuth
import top.nephari.tools.McpTools

/**
 * ★★ r236（乙-47）：**MCP 服务器**设置页（HTTP/SSE 型远程 MCP）。
 *
 * 判据：
 *   · 新增 / 编辑 / 删除 / 启用停用 ✓
 *   · 连上 ⇒ `initialize` + `tools/list` 列出工具（名称/说明/参数 schema）✓
 *   · ★ 状态可视：已连接 / 连接失败（**失败原因显示出来** ✗ 不静默）✓
 *   · ★ 地址显示在 UI（便于核对）；★ token 走 Keystore 保险柜（UI ✗ 不回显明文）✓
 *
 * ★★ 2026-12-05（推倒重做）：**编辑由小弹窗改为全屏三卡子页**（[McpEditScreen]）。
 *   旧 `McpEditDialog` 把名称/地址/认证/工具清单全塞进 AlertDialog，且三个功能性死角：
 *     ① 「测试连接」的结果没渲染 ⇒ 用户看不到成功/失败；
 *     ② 新建服务器 id 尚未入库 ⇒ OAuth 授权按钮恒灰，必须退出重进；
 *     ③ `tools/list` 的原始 JSON Schema 直接糊在页面上。
 *   ⇒ 现在：全屏页（常驻顶栏：返回 / 保存 / 保存并测试）；
 *     卡片 1 基础连接 · 卡片 2 认证授权（新建时「去授权」先自动落库再发起）·
 *     卡片 3 连通性测试（显式绿色/红色 Banner）＋ 工具卡片（Schema 折叠进「查看参数」等宽面板）。
 *   数据层接口（McpRepo / McpTools / McpOAuth）零改动，只重排 UI。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun McpScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    McpRepo.init(ctx)
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    val list = remember(tick) { McpRepo.list() }

    var editing by remember { mutableStateOf<McpDraft?>(null) }
    var busy by remember { mutableStateOf<Long?>(null) }
    var listResult by remember { mutableStateOf<TestState?>(null) }
    var confirmDelete by remember { mutableStateOf<McpRepo.Server?>(null) }

    // ★ 编辑走整页（不叠弹窗）：返回时由子页自己问「脏了要不要保存」
    val editingNow = editing
    if (editingNow != null) {
        McpEditScreen(
            draft = editingNow,
            onExit = { editing = null },
            onPersist = { d, token, clearTok ->
                val id = if (d.id == 0L) {
                    McpRepo.create(d.name, d.url, d.authKind, d.authHeader, d.note, d.enabled, McpRepo.TP_AUTO, token)
                } else {
                    McpRepo.update(d.id, d.name, d.url, d.authKind, d.authHeader, d.note, d.enabled, McpRepo.TP_AUTO, token)
                    d.id
                }
                if (clearTok) McpRepo.clearToken(id)
                tick++
                id
            },
            onConnected = { id, server ->
                // 子页测试成功后把状态同步回列表（下一次进入列表 tick 已变）
                listResult = TestState.Ok(server.tools().size)
                tick++
            },
        )
        return
    }

    fun testFromList(s: McpRepo.Server) {
        busy = s.id
        scope.launch {
            val ok = withContext(Dispatchers.IO) { McpTools.connect(s.id) }
            listResult = if (ok != null) TestState.Ok(ok.tools().size)
            else TestState.Failed(McpRepo.get(s.id)?.statusDetail?.ifBlank { "服务器没有返回原因" } ?: "服务器已不存在")
            busy = null
            tick++
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar(
                title = "MCP 服务器 · ${list.size}",
                subtitle = "把远程 MCP 服务的工具接进对话",
                onBack = onBack,
                actions = {
                    IconButton(onClick = { editing = McpDraft(0L, "", "", McpRepo.AUTH_NONE, "", "", true) }) {
                        Icon(Icons.Default.Add, contentDescription = "新增 MCP 服务器")
                    }
                },
            )
        },
    ) { pad ->
        if (list.isEmpty()) {
            Box(Modifier.fillMaxSize().padding(pad), contentAlignment = Alignment.Center) {
                EmptyState(
                    icon = IcExtension,
                    title = "还没有 MCP 服务器",
                    description = "添加一个远程 MCP 服务（HTTP/SSE），连上后它的工具就能在对话里被模型调用。\n" +
                        "受手机端运行环境限制，只支持远程服务；凭据加密保存在系统保险柜里。",
                    action = {
                        Button(onClick = { editing = McpDraft(0L, "", "", McpRepo.AUTH_NONE, "", "", true) }) {
                            Text("添加 MCP 服务器")
                        }
                    },
                )
            }
        } else {
            LazyColumn(
                Modifier.fillMaxSize().padding(pad),
                contentPadding = PaddingValues(Neph.spacing.space4),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                listResult?.let { st -> item(key = "result") { McpTestBanner(st) } }
                items(list, key = { it.id }) { s ->
                    McpServerCard(
                        s = s,
                        busy = busy == s.id,
                        onOpen = { editing = McpDraft(s.id, s.name, s.url, s.authKind, s.authHeader, s.note, s.enabled) },
                        onTest = { testFromList(s) },
                        onDelete = { confirmDelete = s },
                        onToggle = { on -> McpRepo.setEnabled(s.id, on); tick++ },
                    )
                }
                item(key = "footnote") {
                    Text(
                        "点卡片进入编辑页：改配置、选认证、测试连接、查看该服务器的工具清单。\n" +
                            "新增服务器选 OAuth 时，「去授权」会先自动保存这条服务器再发起浏览器授权。",
                        style = Neph.type.label,
                        color = Neph.colors.muted,
                        modifier = Modifier.padding(top = Neph.spacing.space2),
                    )
                }
            }
        }
    }

    confirmDelete?.let { s ->
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("删除「${s.name}」？", style = Neph.type.h2) },
            text = { Text("这条服务器配置、它的工具缓存，以及保险柜里保存的凭据都会一起删除。", style = Neph.type.body) },
            confirmButton = {
                TextButton(onClick = {
                    McpRepo.delete(s.id); confirmDelete = null; listResult = null; tick++
                }) { Text("删除", color = Neph.colors.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("取消") } },
        )
    }
}

// ============ 列表卡片 ============

@Composable
private fun McpServerCard(
    s: McpRepo.Server,
    busy: Boolean,
    onOpen: () -> Unit,
    onTest: () -> Unit,
    onDelete: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    var menu by remember(s.id) { mutableStateOf(false) }
    val toolCount = remember(s.id, s.toolsJson) { runCatching { s.tools().size }.getOrDefault(0) }

    GlassCard(Modifier.fillMaxWidth().clickable { onOpen() }) {
        Column(
            Modifier.padding(Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(
                    Modifier.weight(1f),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                ) {
                    Text(
                        s.name, style = Neph.type.bodyStrong, color = Neph.colors.text,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        s.url, style = Neph.type.label, color = Neph.colors.muted,
                        maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                }
                StatusChip(s.status, toolCount)
                Box {
                    IconButton(onClick = { menu = true }) {
                        Icon(Icons.Default.MoreVert, contentDescription = "更多操作")
                    }
                    DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        DropdownMenuItem(
                            text = { Text(if (busy) "测试中…" else "测试连接") },
                            enabled = !busy,
                            onClick = { menu = false; onTest() },
                        )
                        DropdownMenuItem(text = { Text("编辑配置") }, onClick = { menu = false; onOpen() })
                        DropdownMenuItem(
                            text = { Text("删除", color = Neph.colors.danger) },
                            onClick = { menu = false; onDelete() },
                        )
                    }
                }
            }
            Text(
                authSummary(s), style = Neph.type.label, color = Neph.colors.muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
            if (s.note.isNotBlank()) {
                Text(
                    s.note, style = Neph.type.footnote, color = Neph.colors.muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            if (s.status == "failed" && s.statusDetail.isNotBlank()) {
                Text(
                    "上次失败：${s.statusDetail}", style = Neph.type.footnote, color = Neph.colors.danger,
                    maxLines = 3, overflow = TextOverflow.Ellipsis,
                )
            }
            SettingsToggleRow(
                "启用", s.enabled, onToggle,
                description = "关掉后它的工具对模型不可见",
            )
        }
    }
}

/** 认证方式摘要（✗ 不回显明文凭据，只说有没有存） */
private fun authSummary(s: McpRepo.Server): String {
    val stored = runCatching { McpRepo.hasToken(s.id) }.getOrDefault(false)
    return when (s.authKind) {
        McpRepo.AUTH_BEARER -> "认证：Bearer Token" + if (stored) "（凭据已保存）" else "（还没填凭据）"
        McpRepo.AUTH_HEADER -> "认证：API Key · 请求头「${s.authHeader.ifBlank { "未填" }}」" +
            if (stored) "（凭据已保存）" else "（还没填凭据）"
        McpRepo.AUTH_OAUTH -> "认证：OAuth" +
            if (runCatching { McpOAuth.hasGrant(s.id) }.getOrDefault(false)) "（已授权）" else "（未授权）"
        else -> "认证：无"
    }
}

/** 状态小标签：带色点，颜色取自语义 token（正/负/中性） */
@Composable
private fun StatusChip(status: String, toolCount: Int) {
    val (txt, tone) = when (status) {
        "connected" -> "已连接 · ${toolCount} 工具" to Neph.colors.positive
        "failed" -> "连接失败" to Neph.colors.danger
        "connecting" -> "连接中…" to Neph.colors.muted
        else -> "未连接" to Neph.colors.muted
    }
    Surface(color = Neph.colors.surfaceSunken, shape = MaterialTheme.shapes.small) {
        Row(
            Modifier.padding(horizontal = Neph.spacing.space2, vertical = Neph.spacing.space1),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
        ) {
            Box(Modifier.size(6.dp).background(tone, CircleShape))
            Text(txt, style = Neph.type.label, color = tone)
        }
    }
}

// ============ 测试状态（页内显式反馈） ============

private sealed interface TestState {
    data object Idle : TestState
    data object Running : TestState
    data class Ok(val toolCount: Int) : TestState
    data class Failed(val detail: String) : TestState
}

@Composable
private fun McpTestBanner(state: TestState) {
    when (state) {
        TestState.Idle -> Text(
            "还没测试过。点「测试连接」握手并拉取工具清单。",
            style = Neph.type.label, color = Neph.colors.muted,
        )
        TestState.Running -> Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
            Text("正在连接并拉取工具清单…", style = Neph.type.label, color = Neph.colors.muted)
        }
        is TestState.Ok -> Surface(
            color = Neph.colors.positive.copy(alpha = 0.12f),
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text(
                if (state.toolCount > 0) "✓ 连接成功 · 发现 ${state.toolCount} 个工具"
                else "✓ 连接成功 · 服务器没有报任何工具",
                style = Neph.type.bodyStrong, color = Neph.colors.positive,
                modifier = Modifier.padding(Neph.spacing.space3),
            )
        }
        is TestState.Failed -> Surface(
            color = Neph.colors.danger.copy(alpha = 0.12f),
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Column(
                Modifier.padding(Neph.spacing.space3),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
            ) {
                Text("✕ 连接失败", style = Neph.type.bodyStrong, color = Neph.colors.danger)
                Text(state.detail, style = Neph.type.footnote, color = Neph.colors.danger)
            }
        }
    }
}

// ============ 草稿 ============

data class McpDraft(
    val id: Long,
    val name: String,
    val url: String,
    val authKind: String,
    val authHeader: String,
    val note: String,
    val enabled: Boolean,
)

// ============ 全屏编辑页 ============

/**
 * MCP 服务器全屏编辑页（三卡布局，✗ 不再用小弹窗）。
 *
 * ★ 关键修正：
 *   · 「测试连接」结果直接渲染在卡片 3（成功绿 / 失败红带原因）；
 *   · 新建服务器点「去授权」⇒ **先自动保存拿到 id**，再发起 OAuth 发现与浏览器授权（不再恒灰）；
 *   · 工具以「名称 + 说明」卡片展示，raw JSON Schema 折叠进「查看参数」等宽面板。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun McpEditScreen(
    draft: McpDraft,
    onExit: () -> Unit,
    onPersist: (McpDraft, String, Boolean) -> Long,
    onConnected: (Long, McpRepo.Server) -> Unit,
) {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()

    var savedId by remember(draft) { mutableStateOf(draft.id) }
    var name by remember(draft) { mutableStateOf(draft.name) }
    var url by remember(draft) { mutableStateOf(draft.url) }
    var authKind by remember(draft) { mutableStateOf(draft.authKind) }
    var authHeader by remember(draft) { mutableStateOf(draft.authHeader) }
    var note by remember(draft) { mutableStateOf(draft.note) }
    var enabled by remember(draft) { mutableStateOf(draft.enabled) }
    var token by remember(draft) { mutableStateOf("") }
    var hadToken by remember(draft) { mutableStateOf(draft.id != 0L && runCatching { McpRepo.hasToken(draft.id) }.getOrDefault(false)) }
    var clearTok by remember(draft) { mutableStateOf(false) }

    var testState by remember(draft) { mutableStateOf<TestState>(TestState.Idle) }
    var tools by remember(draft) {
        mutableStateOf(if (draft.id != 0L) runCatching { McpRepo.get(draft.id)?.tools().orEmpty() }.getOrDefault(emptyList()) else emptyList())
    }
    var pageNote by remember { mutableStateOf("") }
    var askDiscard by remember { mutableStateOf(false) }
    var oauthMsg by remember { mutableStateOf("") }
    var oauthBusy by remember { mutableStateOf(false) }
    var grantTick by remember { mutableStateOf(0) }

    // 授权在浏览器里完成，回到 App 时刷一次授权状态
    val owner = LocalLifecycleOwner.current
    DisposableEffect(owner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) grantTick++ }
        owner.lifecycle.addObserver(obs)
        onDispose { owner.lifecycle.removeObserver(obs) }
    }
    val granted = remember(savedId, grantTick) {
        savedId != 0L && runCatching { McpOAuth.hasGrant(savedId) }.getOrDefault(false)
    }

    fun current(): McpDraft = McpDraft(
        savedId, name.trim(), url.trim(), authKind, authHeader.trim(), note.trim(), enabled,
    )
    var baseline by remember(draft) { mutableStateOf(current()) }

    val dirty = current() != baseline || token.isNotBlank() || clearTok
    val urlLooksOk = url.trim().startsWith("http://") || url.trim().startsWith("https://")
    val canSave = name.isNotBlank() && url.isNotBlank()
    val whyNot = when {
        canSave -> null
        name.isBlank() && url.isBlank() -> "还差：服务器名称与服务地址"
        name.isBlank() -> "还差：服务器名称"
        else -> "还差：服务地址（URL）"
    }

    fun persist(): Long {
        val d = current()
        val id = onPersist(d, token, clearTok && token.isBlank())
        savedId = id
        baseline = d.copy(id = id)
        hadToken = runCatching { McpRepo.hasToken(id) }.getOrDefault(false)
        token = ""
        clearTok = false
        return id
    }

    fun saveAndTest() {
        if (!canSave) { pageNote = whyNot ?: ""; return }
        if (!urlLooksOk) { pageNote = "地址需要以 http:// 或 https:// 开头"; return }
        pageNote = ""
        testState = TestState.Running
        scope.launch {
            val id = runCatching { withContext(Dispatchers.IO) { persist() } }.getOrElse {
                testState = TestState.Failed("保存失败：${it.message}")
                return@launch
            }
            testState = TestState.Running
            val s = withContext(Dispatchers.IO) { McpTools.connect(id) }
            if (s != null) {
                tools = runCatching { s.tools() }.getOrDefault(emptyList())
                testState = TestState.Ok(tools.size)
                onConnected(id, s)
            } else {
                testState = TestState.Failed(
                    runCatching { McpRepo.get(id)?.statusDetail }.getOrNull()?.ifBlank { "服务器没有返回原因" }
                        ?: "服务器已不存在",
                )
            }
        }
    }

    fun authorize() {
        val u = url.trim()
        if (u.isBlank()) { oauthMsg = "先填写服务地址"; return }
        oauthBusy = true
        oauthMsg = "正在保存配置…"
        scope.launch {
            val id = runCatching { withContext(Dispatchers.IO) { persist() } }.getOrElse {
                oauthBusy = false
                oauthMsg = "保存失败：${it.message}"
                return@launch
            }
            oauthMsg = "正在发现授权服务器…"
            val r = withContext(Dispatchers.IO) { runCatching { McpOAuth.begin(ctx, id, u) } }
            r.onSuccess { link ->
                runCatching { McpOAuth.openBrowser(ctx, link) }
                    .onSuccess { oauthMsg = "已打开浏览器，授权完成后回来点「刷新状态」" }
                    .onFailure { oauthMsg = "打开浏览器失败：${it.message}" }
            }.onFailure { oauthMsg = "发起授权失败：${it.message}" }
            oauthBusy = false
            grantTick++
        }
    }

    fun requestExit() { if (dirty) askDiscard = true else onExit() }
    BackHandler(onBack = { requestExit() })

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar(
                title = if (draft.id == 0L) "新增 MCP 服务器" else "编辑 MCP 服务器",
                subtitle = if (dirty) "有未保存的修改" else null,
                onBack = { requestExit() },
                actions = {
                    TextButton(enabled = canSave, onClick = {
                        runCatching { persist() }
                            .onSuccess { pageNote = ""; onExit() }
                            .onFailure { pageNote = "保存失败：${it.message}" }
                    }) { Text("保存") }
                    TextButton(enabled = canSave && testState !is TestState.Running, onClick = { saveAndTest() }) {
                        Text(if (testState is TestState.Running) "测试中…" else "保存并测试")
                    }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState())
                .padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            // ─────────── 卡 1：基础连接 ───────────
            McpCard("基础连接", IcPlace) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("服务器名称") },
                    placeholder = { Text("如：本地文件服务") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = url, onValueChange = { url = it },
                    label = { Text("服务地址（SSE / HTTP 端点）") },
                    placeholder = { Text("https://example.com/mcp") },
                    singleLine = true,
                    isError = url.isNotBlank() && !urlLooksOk,
                    supportingText = {
                        Text(
                            if (url.isNotBlank() && !urlLooksOk) "地址需要以 http:// 或 https:// 开头"
                            else "填服务器提供的 MCP 端点，不是网页首页",
                            style = Neph.type.footnote,
                            color = if (url.isNotBlank() && !urlLooksOk) Neph.colors.danger else Neph.colors.muted,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = note, onValueChange = { note = it },
                    label = { Text("备注（可选）") },
                    placeholder = { Text("如：跑在 NAS 上的文件工具") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                SettingsToggleRow(
                    "启用这个服务器", enabled, { enabled = it },
                    description = "启用后它的工具才会出现在模型的工具清单里",
                )
            }

            // ─────────── 卡 2：认证授权 ───────────
            McpCard("认证授权", IcBulb) {
                SettingsRadioRow(
                    "无认证", authKind == McpRepo.AUTH_NONE,
                    { authKind = McpRepo.AUTH_NONE },
                    description = "公开端点，或凭据由网络层自带",
                )
                SettingsRadioRow(
                    "API Key（自定义请求头）", authKind == McpRepo.AUTH_HEADER,
                    {
                        authKind = McpRepo.AUTH_HEADER
                        if (authHeader.isBlank()) authHeader = "X-API-Key"
                    },
                    description = "按「头名: 密钥」放进请求，最常见的 API Key 方式",
                )
                SettingsRadioRow(
                    "Bearer Token", authKind == McpRepo.AUTH_BEARER,
                    { authKind = McpRepo.AUTH_BEARER },
                    description = "放进 Authorization: Bearer 头",
                )
                SettingsRadioRow(
                    "OAuth（浏览器授权）", authKind == McpRepo.AUTH_OAUTH,
                    { authKind = McpRepo.AUTH_OAUTH },
                    description = "自动发现授权服务器，在浏览器里同意后回填令牌",
                )

                if (authKind == McpRepo.AUTH_HEADER) {
                    OutlinedTextField(
                        value = authHeader, onValueChange = { authHeader = it },
                        label = { Text("请求头名称") },
                        placeholder = { Text("X-API-Key") },
                        singleLine = true,
                        supportingText = { Text("密钥会放进这个请求头，值不进数据库", style = Neph.type.footnote, color = Neph.colors.muted) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
                if (authKind == McpRepo.AUTH_HEADER || authKind == McpRepo.AUTH_BEARER) {
                    OutlinedTextField(
                        value = token, onValueChange = { token = it },
                        label = { Text(if (hadToken) "密钥 / Token（留空 = 不改动已存的）" else "密钥 / Token") },
                        singleLine = true,
                        visualTransformation = PasswordVisualTransformation(),
                        supportingText = { Text("保存后写入系统保险柜，界面不再回显明文", style = Neph.type.footnote, color = Neph.colors.muted) },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    if (hadToken) {
                        SettingsCheckboxRow("清除已保存的凭据", clearTok, { clearTok = it })
                    }
                }
                if (authKind == McpRepo.AUTH_OAUTH) {
                    HorizontalDivider(color = Neph.colors.outline)
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        Button(
                            enabled = url.isNotBlank() && !oauthBusy,
                            onClick = { authorize() },
                        ) { Text(if (granted) "重新授权" else "去授权", style = Neph.type.body) }
                        if (oauthBusy) CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        TextButton(onClick = { grantTick++ }) { Text("刷新状态", style = Neph.type.label) }
                    }
                    Text(
                        if (granted) "已授权：令牌存于系统保险柜，可随时重新授权或清除"
                        else "未授权：点「去授权」在浏览器里同意即可",
                        style = Neph.type.label,
                        color = if (granted) Neph.colors.positive else Neph.colors.muted,
                    )
                    if (savedId == 0L) {
                        Text(
                            "新建服务器还没保存，点「去授权」会先自动保存这条配置再发起授权。",
                            style = Neph.type.footnote, color = Neph.colors.muted,
                        )
                    }
                    if (oauthMsg.isNotBlank()) {
                        Text(oauthMsg, style = Neph.type.footnote, color = Neph.colors.primary)
                    }
                }
            }

            // ─────────── 卡 3：连通性测试与工具清单 ───────────
            McpCard("连通性测试与工具清单", IcExtension) {
                McpTestBanner(testState)
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Button(
                        enabled = urlLooksOk && testState !is TestState.Running,
                        onClick = { saveAndTest() },
                    ) {
                        Text(if (testState is TestState.Running) "测试中…" else "测试连接", style = Neph.type.body)
                    }
                    Text(
                        "测试会先保存当前配置，再握手并拉取工具。",
                        style = Neph.type.footnote, color = Neph.colors.muted,
                    )
                }

                if (tools.isNotEmpty()) {
                    HorizontalDivider(color = Neph.colors.outline)
                    Text(
                        "工具 ${tools.size} 个",
                        style = Neph.type.labelStrong,
                        color = Neph.colors.primary,
                    )
                    tools.forEach { t -> McpToolCard(t) }
                    Text(
                        "这些工具在对话里以 mcp__${savedId}__工具名 的形式暴露给模型。",
                        style = Neph.type.footnote, color = Neph.colors.muted,
                    )
                } else if (testState is TestState.Ok) {
                    Text("服务器连上了，但没有返回任何工具。", style = Neph.type.label, color = Neph.colors.muted)
                }
            }

            (pageNote.ifBlank { null } ?: whyNot)?.let {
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
                TextButton(
                    enabled = canSave,
                    onClick = {
                        runCatching { persist() }
                            .onSuccess { askDiscard = false; onExit() }
                            .onFailure { askDiscard = false; pageNote = "保存失败：${it.message}" }
                    },
                ) { Text("保存并退出") }
            },
            dismissButton = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    TextButton(onClick = { askDiscard = false; onExit() }) {
                        Text("放弃修改", color = Neph.colors.danger)
                    }
                    TextButton(onClick = { askDiscard = false }) { Text("继续编辑") }
                }
            },
        )
    }
}

/** 卡片外壳：玻璃底 ＋ space3 内边距 ＋ 卡内 space3 行距（与全 App 其它编辑页同款） */
@Composable
private fun McpCard(title: String, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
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

/** 单个工具卡片：名称 + 中文可用描述；参数 Schema 默认折叠，点开是等宽面板 */
@Composable
private fun McpToolCard(t: McpRepo.Tool) {
    var open by remember(t.name, t.inputSchema) { mutableStateOf(false) }
    val prettySchema = remember(t.inputSchema) {
        runCatching { JSONObject(t.inputSchema).toString(2) }.getOrDefault(t.inputSchema)
    }
    Surface(color = Neph.colors.surfaceSunken, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            Text(t.name, style = Neph.type.bodyStrong, color = Neph.colors.text)
            Text(
                t.description.ifBlank { "服务器没有提供这个工具的说明" },
                style = Neph.type.label,
                color = Neph.colors.muted,
            )
            TextButton(
                onClick = { open = !open },
                contentPadding = PaddingValues(horizontal = Neph.spacing.space2, vertical = Neph.spacing.space1),
            ) {
                Text(if (open) "收起参数" else "查看参数", style = Neph.type.label, color = Neph.colors.primary)
            }
            if (open) {
                Surface(
                    color = Neph.colors.background,
                    shape = MaterialTheme.shapes.extraSmall,
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text(
                        prettySchema,
                        style = Neph.type.footnote.copy(fontFamily = FontFamily.Monospace),
                        color = Neph.colors.muted,
                        modifier = Modifier.padding(Neph.spacing.space2),
                    )
                }
            }
        }
    }
}
