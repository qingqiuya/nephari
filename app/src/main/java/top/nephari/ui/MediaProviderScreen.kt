package top.nephari.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import top.nephari.ui.NephAlertDialog as AlertDialog
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephDropdownMenu as DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephTextButton as TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.nephari.Prefs
import top.nephari.data.CapValue
import top.nephari.data.CapabilityStore
import top.nephari.data.Connection
import top.nephari.data.MediaKind
import top.nephari.data.ModelStore
import top.nephari.data.SlotRef
import top.nephari.data.SlotRole
import top.nephari.data.VideoApi
import top.nephari.data.effectiveVideoApi
import top.nephari.data.guessMediaKind
import top.nephari.data.mediaKindsOf
import top.nephari.data.mediaModelCount
import top.nephari.data.mediaProviders
import top.nephari.data.mediaSummary

/**
 * 设置 · 二级页【媒体（图 / 视频）】— 2026-12-05
 *
 * 这是「Media provider 管理页」：同类的**管理面**，但**存储不新造**：
 *   · provider = 模型池里的一条连接（同一个 key 保险柜、同一套代理/自定义头/停用）
 *   · 某个模型被标成「能出图 / 能出视频」（CapabilityStore 的 IMAGE_OUT / VIDEO_OUT）⇒ 这条连接算媒体 provider
 *   · 顶部两张岗位卡：生图模型 / 视频模型（绑池子里的引用；配额各自可调）
 *
 * 三条口径（本页负责执行）：
 *   ① 只列**有标记**的连接 —— 池子里每条都跑进媒体页 = 等于没筛
 *   ② 标记一律 MANUAL（人工锁）：自动/声明都盖不过它；点胶囊循环「未知 → 能 → 不能 → 未知」
 *   ③ 配额默认：生图 20 / 天、生视频 5 / 天（视频贵得多）；用完**如实拒绝**，不静默超额
 *
 * ✗ 不做：单独的 key 存储、单独的 provider 列表、把 `/chat/completions` 当媒体路径用。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MediaProviderScreen(onBack: () -> Unit) {
    ModelStore.ensureInit(LocalContext.current.applicationContext)

    var tick by remember { mutableStateOf(0) }
    var notice by remember { mutableStateOf<String?>(null) }
    var openConnId by remember { mutableStateOf<String?>(null) }
    var editing by remember { mutableStateOf<Connection?>(null) }
    var adding by remember { mutableStateOf(false) }
    var confirmDelete by remember { mutableStateOf<Connection?>(null) }
    var picking by remember { mutableStateOf<SlotRole?>(null) }

    PredictiveBackHandler(enabled = openConnId != null) { progress ->
        try {
            progress.collect { }
            openConnId = null
        } catch (_: kotlinx.coroutines.CancellationException) {
        }
    }

    val conns = remember(tick) { ModelStore.connections() }
    // ★ 媒体供应商只算一次（LazyColumn 里的 lambda 不是 @Composable，remember 不能写进去）
    val provs = remember(tick, conns) { mediaProviders(conns) }
    val openConn = openConnId?.let { id -> remember(tick, id) { ModelStore.connection(id) } }

    // ★★ 2026-12-06：连接编辑升级为**全屏三卡子页**（✗ 不再叠在小弹窗里；媒体连接提示走 mediaHint）
    if (adding || editing != null) {
        ConnEditScreen(
            initial = if (adding) null else editing,
            onDismiss = { adding = false; editing = null },
            onNotice = { notice = it },
            onDone = { adding = false; editing = null; tick++ },
            mediaHint = true,
        )
        return
    }

    if (openConn == null) {
        Scaffold(
            modifier = Modifier.fillMaxSize().imePadding(),
            topBar = {
                NephTopBar(
                    "多媒体模型",
                    onBack,
                    actions = {
                        IconButton(onClick = { adding = true }) {
                            Icon(Icons.Default.Add, contentDescription = "新增媒体连接")
                        }
                    },
                )
            },
        ) { pad ->
            LazyColumn(
                Modifier.fillMaxSize().padding(pad),
                contentPadding = PaddingValues(Neph.spacing.space4),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                item { MediaRoleCard(MediaKind.IMAGE, tick, onPick = { picking = MediaKind.IMAGE.role }, onChanged = { tick++ }) }
                item { MediaRoleCard(MediaKind.VIDEO, tick, onPick = { picking = MediaKind.VIDEO.role }, onChanged = { tick++ }) }

                item {
                    NephSectionHeader("多媒体模型连接")
                    Text(
                        "只列出含「可出图 / 可出视频」模型的连接；同一个连接可同时承担两类生成。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }

                if (provs.isEmpty()) {
                    item {
                        GlassCard(Modifier.fillMaxWidth()) {
                            Column(
                                Modifier.padding(Neph.spacing.space4),
                                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                            ) {
                                Text("还没有多媒体模型连接", style = Neph.type.h2)
                                Text(
                                    "先添加一条模型服务连接，再在它的模型行上标记「能出图 / 能出视频」。",
                                    style = Neph.type.body, color = Neph.colors.muted,
                                )
                                Button(onClick = { adding = true }, modifier = Modifier.fillMaxWidth()) {
                                    Text("＋ 新增连接")
                                }
                            }
                        }
                    }
                } else {
                    items(provs, key = { it.id }) { c ->
                        MediaProviderRow(
                            c = c,
                            onOpen = { openConnId = c.id },
                            onChanged = { tick++ },
                            onNotice = { notice = it },
                            onRequestDelete = { confirmDelete = c },
                        )
                    }
                }

                item {
                    TextButton(onClick = { adding = true }) { Text("＋ 新增连接", style = Neph.type.body) }
                }
                notice?.let { item { Text(it, style = Neph.type.label, color = Neph.colors.primary) } }
            }
        }
    } else {
        MediaProviderDetail(
            conn = openConn,
            tick = tick,
            notice = notice,
            onBack = { openConnId = null },
            onChanged = { tick++ },
            onNotice = { notice = it },
            onEdit = { editing = it },
            onRequestDelete = { confirmDelete = it },
        )
    }

    // ---------------- 对话框：删除确认 / 岗位选模型 ----------------
    confirmDelete?.let { c ->
        val refs = remember(tick, c.id) { ModelStore.refsToConnection(c.id) }
        AlertDialog(
            onDismissRequest = { confirmDelete = null },
            title = { Text("删除「${c.name}」？", style = Neph.type.h1) },
            text = {
                Text(
                    if (refs.isEmpty()) "这条连接和它的 key 会一起删掉（媒体页也会少一行）。"
                    else "无法删除：正被 ${refs.joinToString("、") { it.first.label }} 引用 —— 请先在「模型分工」中解绑。",
                    style = Neph.type.body,
                )
            },
            confirmButton = {
                TextButton(
                    enabled = refs.isEmpty(),
                    onClick = {
                        val removed = ModelStore.removeConnection(c.id)
                        if (removed.isEmpty()) notice = "已删除「${c.name}」" else
                            notice = "删不掉：正被 ${removed.joinToString("、") { it.label }} 引用"
                        confirmDelete = null
                        tick++
                    },
                ) { Text("删除", color = Neph.colors.danger) }
            },
            dismissButton = { TextButton(onClick = { confirmDelete = null }) { Text("取消") } },
        )
    }
    picking?.let { role ->
        MediaModelPicker(
            role = role,
            tick = tick,
            onDismiss = { picking = null },
            onPick = { ref ->
                ModelStore.bind(role, ref)
                notice = "已设为「${role.label}」：${ModelStore.display(ref)}"
                picking = null
                tick++
            },
        )
    }
}

// ═══════════════════════ 岗位卡（生图 / 视频） ═══════════════════════

@Composable
private fun MediaRoleCard(
    kind: MediaKind,
    tick: Int,
    onPick: () -> Unit,
    onChanged: () -> Unit,
) {
    val ref = remember(tick) { ModelStore.refOf(kind.role) }
    val limit = remember(tick) {
        if (kind == MediaKind.IMAGE) Prefs.genDailyLimit else Prefs.videoDailyLimit
    }
    val quota = remember(tick) {
        if (kind == MediaKind.IMAGE) Prefs.genQuota() else Prefs.videoQuota()
    }
    val unit = if (kind == MediaKind.IMAGE) "张" else "条"
    val tool = if (kind == MediaKind.IMAGE) "image_gen" else "video_gen"

    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text("${kind.mark} ${kind.label}模型", style = Neph.type.bodyStrong)
                    Text(
                        if (kind == MediaKind.IMAGE) "文字 → 图片（同步请求 /images/generations）"
                        else "文字 → 视频（异步任务 /videos/generations → 轮询）",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
                if (ref != null) {
                    TextButton(onClick = { ModelStore.bind(kind.role, null); onChanged() }) {
                        Text("清空", style = Neph.type.label)
                    }
                }
                TextButton(onClick = onPick) { Text(if (ref == null) "选一个" else "换一个", style = Neph.type.body) }
            }
            Text(
                if (ref == null) "未配置 · 暂不支持生成多媒体内容"
                else ModelStore.display(ref) + if (kind == MediaKind.VIDEO) {
                    val c = ref.let { ModelStore.connection(it.connectionId) }
                    if (c != null) "（接口：${videoApiLine(c)}）" else ""
                } else "",
                style = if (ref == null) Neph.type.label else Neph.type.body,
                color = if (ref == null) Neph.colors.muted else Neph.colors.text,
                maxLines = 2, overflow = TextOverflow.Ellipsis,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "每日上限 $limit $unit · 今日 ${quota.used}/${quota.limit} $unit",
                    style = Neph.type.label, color = Neph.colors.muted, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = {
                    if (kind == MediaKind.IMAGE) Prefs.genDailyLimit = (limit - 1).coerceAtLeast(0)
                    else Prefs.videoDailyLimit = (limit - 1).coerceAtLeast(0)
                    onChanged()
                }) { Text("−") }
                TextButton(onClick = {
                    if (kind == MediaKind.IMAGE) Prefs.genDailyLimit = (limit + 1).coerceAtMost(200)
                    else Prefs.videoDailyLimit = (limit + 1).coerceAtMost(200)
                    onChanged()
                }) { Text("＋") }
            }
        }
    }
}

// ═══════════════════════ 供应商列表 ═══════════════════════

@Composable
private fun MediaProviderRow(
    c: Connection,
    onOpen: () -> Unit,
    onChanged: () -> Unit,
    onNotice: (String) -> Unit,
    onRequestDelete: () -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    GlassRow(Modifier.fillMaxWidth().clickable { onOpen() }) {
        Row(
            Modifier.heightIn(min = 56.dp).padding(Neph.spacing.space3),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            AvatarLogo(c.vendorDisplay, size = 40)
            Spacer(Modifier.width(Neph.spacing.space3))
            Column(Modifier.weight(1f)) {
                Text(c.name.ifBlank { "（未命名）" }, style = Neph.type.bodyStrong)
                Spacer(Modifier.height(Neph.spacing.space1))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                ) {
                    if (c.enabled) PillGreen("启用") else PillGray("停用")
                    PillBlue(mediaSummary(c))
                }
                Text(
                    "${c.vendorDisplay} · ${shortUrl(c.baseUrl)} · 视频 ${videoApiLine(c)} · ${keyLine(c)}",
                    style = Neph.type.label, color = Neph.colors.muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
            Box {
                IconButton(onClick = { menu = true }) {
                    Icon(Icons.Default.MoreVert, contentDescription = "更多")
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    DropdownMenuItem(text = { Text(if (c.enabled) "停用" else "启用") }, onClick = {
                        menu = false
                        ModelStore.setConnectionEnabled(c.id, !c.enabled)
                        onNotice(if (c.enabled) "已停用「${c.name}」—— 它的模型不再出现在多媒体模型候选里" else "已启用「${c.name}」")
                        onChanged()
                    })
                    DropdownMenuItem(text = { Text("编辑") }, onClick = { menu = false; onOpen() })
                    DropdownMenuItem(text = { Text("删除", color = Neph.colors.danger) }, onClick = {
                        menu = false; onRequestDelete()
                    })
                }
            }
        }
    }
}

// ═══════════════════════ 详情：模型标记 + 绑定 ═══════════════════════

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun MediaProviderDetail(
    conn: Connection,
    tick: Int,
    notice: String?,
    onBack: () -> Unit,
    onChanged: () -> Unit,
    onNotice: (String) -> Unit,
    onEdit: (Connection) -> Unit,
    onRequestDelete: (Connection) -> Unit,
) {
    var pulling by remember { mutableStateOf(false) }
    var addModel by remember { mutableStateOf(false) }
    var apiMenu by remember { mutableStateOf(false) }
    var paramsEdit by remember { mutableStateOf(false) }
    val fresh = remember(tick, conn.id) { ModelStore.connection(conn.id) ?: conn }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar(
                fresh.name.ifBlank { "（未命名）" },
                onBack,
                subtitle = "${fresh.vendorDisplay} · ${shortUrl(fresh.baseUrl)}",
                actions = { IconButton(onClick = { pulling = true }) { Icon(Icons.Default.Add, contentDescription = "拉模型") } },
            )
        },
    ) { pad ->
        LazyColumn(
            Modifier.fillMaxSize().padding(pad),
            contentPadding = PaddingValues(Neph.spacing.space4),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            item {
                GlassCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                        Text(keyLine(fresh), style = Neph.type.label, color = Neph.colors.muted)
                        // ★★ 2026-12-05：视频接口规范（空 = 按 Base URL 自动推断；不对就手动选）
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text("视频接口：${videoApiLine(fresh)}", style = Neph.type.body)
                            }
                            Box {
                                TextButton(onClick = { apiMenu = true }) { Text("改", style = Neph.type.label) }
                                DropdownMenu(expanded = apiMenu, onDismissRequest = { apiMenu = false }) {
                                    VideoApi.entries.forEach { api ->
                                        val on = api == effectiveVideoApi(fresh.videoApi, fresh.baseUrl)
                                        DropdownMenuItem(
                                            text = {
                                                Text(
                                                    if (api == VideoApi.AUTO) api.label
                                                    else "${api.label} · ${api.hint}",
                                                    color = if (on) Neph.colors.primary else Neph.colors.text,
                                                )
                                            },
                                            onClick = {
                                                apiMenu = false
                                                ModelStore.setVideoApi(fresh.id, if (api == VideoApi.AUTO) "" else api.name)
                                                onNotice(
                                                    "视频接口：" + (
                                                        if (api == VideoApi.AUTO) "自动（识别为 ${inferVideoApiLabel(fresh.baseUrl)}）"
                                                        else api.label
                                                        )
                                                )
                                                onChanged()
                                            },
                                        )
                                    }
                                }
                            }
                        }
                        val apiNow = effectiveVideoApi(fresh.videoApi, fresh.baseUrl)
                        if (apiNow == VideoApi.MINIMAX) {
                            Text(
                                "MiniMax 老接口要 GroupId=…（点「附加参数」填）",
                                style = Neph.type.label, color = Neph.colors.warning,
                            )
                        } else if (apiNow == VideoApi.KLING) {
                            Text(
                                "官方可灵要 ak/sk 签 JWT；这里只支持 Bearer 中转站",
                                style = Neph.type.label, color = Neph.colors.warning,
                            )
                        }
                        FlowRow(

                            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                        ) {
                            OutlinedButton(onClick = { onEdit(fresh) }) { Text("编辑连接") }
                            TextButton(onClick = { ModelStore.setConnectionEnabled(fresh.id, !fresh.enabled); onChanged() }) {
                                Text(if (fresh.enabled) "停用" else "启用")
                            }
                            TextButton(onClick = { addModel = true }) { Text("手动添加模型") }
                            TextButton(onClick = { paramsEdit = true }) { Text("附加参数") }
                            TextButton(onClick = { onRequestDelete(fresh) }) { Text("删除", color = Neph.colors.danger) }
                        }
                        Text(
                            "模型行右侧菜单可标记生成能力、指定用途或删除模型。",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                    }
                }
            }
            notice?.takeIf { it.isNotBlank() }?.let { n ->
                item { Text(n, style = Neph.type.label, color = Neph.colors.primary) }
            }
            if (fresh.models.isEmpty()) {
                item {
                    Text("这条连接还没有模型，可点右上角 ＋ 从 /models 拉取，或手动添加。",
                        style = Neph.type.body, color = Neph.colors.muted)
                }
            } else {
                items(fresh.models, key = { it.modelId }) { m ->
                    MediaModelRow(
                        conn = fresh,
                        modelId = m.modelId,
                        onChanged = onChanged,
                        onNotice = onNotice,
                    )
                }
            }
        }
    }

    if (pulling) {
        PullModelsDialog(
            conn = fresh,
            onDismiss = { pulling = false },
            onAdded = { n ->
                onNotice(if (n > 0) "加了 $n 个模型" else "没有新模型（已存在）")
                pulling = false
                onChanged()
            },
        )
    }
    if (paramsEdit) {
        MediaParamsDialog(
            initial = fresh.mediaParams,
            onDismiss = { paramsEdit = false },
            onSave = { p ->
                ModelStore.setMediaParams(fresh.id, p)
                onNotice(if (p.isBlank()) "已清空附加参数" else "附加参数已保存（拼在提交/轮询 URL 后面）")
                paramsEdit = false
                onChanged()
            },
        )
    }
    if (addModel) {
        AddModelDialog(
            onDismiss = { addModel = false },
            onAdd = { id ->
                ModelStore.addModel(fresh.id, id)
                addModel = false
                onChanged()
            },
        )
    }
}

@Composable
private fun MediaModelRow(
    conn: Connection,
    modelId: String,
    onChanged: () -> Unit,
    onNotice: (String) -> Unit,
) {
    var menu by remember { mutableStateOf(false) }
    // ★ 不 remember：点完胶囊要靠父层的 tick 重组把新值读出来（能力位就在 SharedPreferences 里）
    val caps: Map<MediaKind, CapValue?> = MediaKind.entries.associateWith { k ->
        CapabilityStore.get(conn.provider, conn.baseUrl, modelId, k.cap)
    }
    val guess = remember(modelId) { guessMediaKind(modelId) }

    GlassRow(Modifier.fillMaxWidth()) {
        Row(
            Modifier.heightIn(min = 52.dp).padding(Neph.spacing.space3),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(modelId, style = Neph.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                Spacer(Modifier.height(Neph.spacing.space1))
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                ) {
                    MediaKind.entries.forEach { k ->
                        MediaCapPill(
                            kind = k,
                            cap = caps[k],
                            onCycle = {
                                val next = when (caps[k]?.value) {
                                    null -> true
                                    true -> false
                                    false -> null
                                }
                                if (next == null) {
                                    CapabilityStore.clear(conn.provider, conn.baseUrl, modelId, k.cap)
                                    onNotice("已清除「$modelId」的 ${k.label} 标记（回到未知）")
                                } else {
                                    CapabilityStore.setManual(conn.provider, conn.baseUrl, modelId, k.cap, next)
                                    onNotice(
                                        if (next) "已标记「$modelId」能出${k.label}（手动标记）"
                                        else "已标记「$modelId」不能出${k.label}（手动标记）"
                                    )
                                }
                                onChanged()
                            },
                        )
                    }
                }
                if (guess != null && caps.values.all { it == null }) {
                    Text(
                        "按模型名推测可能支持${guess.label}生成（仅供参考，未写入能力标记）",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }
            Box {
                IconButton(onClick = { menu = true }) { Icon(Icons.Default.MoreVert, contentDescription = "更多") }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                    MediaKind.entries.forEach { k ->
                        DropdownMenuItem(
                            text = { Text("用「$modelId」做${k.label}模型") },
                            onClick = {
                                menu = false
                                // 设为岗位模型 ⇒ 顺手确认它能出这种媒体（MANUAL），不然岗位选中却能力 false 会自相矛盾
                                CapabilityStore.setManual(conn.provider, conn.baseUrl, modelId, k.cap, true)
                                ModelStore.bind(k.role, SlotRef(conn.id, modelId))
                                onNotice("已设为${k.label}模型：${conn.name} / $modelId")
                                onChanged()
                            },
                        )
                    }
                    DropdownMenuItem(
                        text = { Text("删除这个模型", color = Neph.colors.danger) },
                        onClick = {
                            menu = false
                            val refs = ModelStore.removeModel(conn.id, modelId)
                            onNotice(
                                if (refs.isEmpty()) "已删除模型「$modelId」"
                                else "删不掉：正被 ${refs.joinToString("、") { it.label }} 引用"
                            )
                            onChanged()
                        },
                    )
                }
            }
        }
    }
}

/** 能力胶囊：未知 / 能 / 不能（点一下循环；来源写在后面，让人知道是不是人工锁） */
@Composable
private fun MediaCapPill(kind: MediaKind, cap: CapValue?, onCycle: () -> Unit) {
    val fg = when {
        cap == null -> Neph.colors.muted
        cap.value -> Neph.colors.positive
        else -> Neph.colors.danger
    }
    val base = when {
        cap == null -> "${kind.mark} ${kind.label}？"
        cap.value -> "${kind.mark} 能出${kind.label}"
        else -> "${kind.mark} 不能"
    }
    val src = when (cap?.source?.name) {
        "MANUAL" -> " · 人工"
        "PROBED" -> " · 实测"
        "RUNTIME" -> " · 运行时"
        "DECLARED" -> " · 声明"
        else -> ""
    }
    val label = base + src
    Box(
        Modifier
            .clickable { onCycle() }
            .padding(horizontal = Neph.spacing.space1, vertical = Neph.spacing.space1),
    ) {
        Text(label, style = Neph.type.label, color = fg)
    }
}

// ═══════════════════════ 岗位选模型（只列媒体候选） ═══════════════════════

@Composable
private fun MediaModelPicker(
    role: SlotRole,
    tick: Int,
    onDismiss: () -> Unit,
    onPick: (SlotRef) -> Unit,
) {
    val kind = MediaKind.ofRole(role) ?: MediaKind.IMAGE
    val candidates = remember(tick) { ModelStore.candidatesFor(role) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("选择${kind.label}模型", style = Neph.type.h1) },
        text = {
            if (candidates.isEmpty()) {
                Text(
                    "暂无可用多媒体模型候选。请先前往「模型服务」添加连接，并开启对应的 ${kind.label} 支持。",
                    style = Neph.type.body,
                )
            } else {
                Column(Modifier.heightIn(max = dialogContentMaxHeight(0.45f)).verticalScroll(rememberScrollState())) {
                    candidates.forEach { (c, m, cap) ->
                        Row(
                            Modifier.fillMaxWidth().clickable { onPick(SlotRef(c.id, m.modelId)) }
                                .padding(vertical = Neph.spacing.space2),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f)) {
                                Text(m.modelId, style = Neph.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${c.name} · ${capLabelFor(cap)}",
                                    style = Neph.type.label, color = Neph.colors.muted,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                            Icon(Icons.Default.Check, contentDescription = null, tint = Neph.colors.primary)
                        }
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

private fun capLabelFor(cap: CapValue?): String = when {
    cap == null -> "能力未探测"
    cap.value -> "支持"
    else -> "不支持"
}

// ═══════════════════════ 拉 / 加模型 ═══════════════════════

@Composable
private fun PullModelsDialog(
    conn: Connection,
    onDismiss: () -> Unit,
    onAdded: (Int) -> Unit,
) {
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(true) }
    var err by remember { mutableStateOf("") }
    var list by remember { mutableStateOf<List<String>>(emptyList()) }
    var sel by remember { mutableStateOf<Set<String>>(emptySet()) }
    val have = remember(conn.id) { conn.models.map { it.modelId }.toSet() }

    LaunchedEffect(conn.id) {
        busy = true
        // ★ fetchModels 自己已经返回 Result（内部 runCatching + IO），× 别再套一层（那会变成 Result<Result<…>>）
        val r = withContext(Dispatchers.IO) { ModelStore.fetchModels(conn.baseUrl, conn.apiKey) }
        busy = false
        r.onSuccess { fetched ->
            list = fetched.map { it.id }.filter { it.isNotBlank() }
            if (list.isEmpty()) err = "拉到了，但是空列表"
            else ModelStore.recordVendorFromApi(conn.id, fetched.map { it.ownedBy })
        }.onFailure { err = it.message ?: it.javaClass.simpleName }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("从 /models 拉模型", style = Neph.type.h1) },
        text = {
            Column(Modifier.heightIn(max = dialogContentMaxHeight())) {
                when {
                    busy -> Text("正在拉…", style = Neph.type.body)
                    err.isNotBlank() -> Text("拉取失败：$err（该服务商可能不支持此接口，可手动添加）", style = Neph.type.body)
                    else -> Column(Modifier.verticalScroll(rememberScrollState())) {
                        Text("勾选要添加的模型（已存在的会标出）", style = Neph.type.label, color = Neph.colors.muted)
                        list.forEach { id ->
                            val exists = id in have
                            Row(
                                Modifier.fillMaxWidth()
                                    .clickable(enabled = !exists) {
                                        sel = if (id in sel) sel - id else sel + id
                                    }
                                    .padding(vertical = Neph.spacing.space2),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                if (exists) PillGray("已有") else if (id in sel) PillGreen("选中") else PillBlue("＋")
                                Spacer(Modifier.width(Neph.spacing.space2))
                                Text(id, style = Neph.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = !busy && err.isBlank() && sel.isNotEmpty(),
                onClick = { onAdded(ModelStore.addModels(conn.id, sel.toList())) },
            ) { Text("加入 ${sel.size} 个") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun MediaParamsDialog(initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by remember { mutableStateOf(initial) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("附加参数（查询串）", style = Neph.type.h1) },
        text = {
            Column {
                OutlinedTextField(
                    value = text, onValueChange = { text = it },
                    label = { Text("每行一个参数，如 GroupId=123456") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 72.dp), maxLines = 4,
                )
                Text(
                    "会原样拼接到提交与轮询 URL 之后；值中含 & 或 = 时请自行编码。",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
            }
        },
        confirmButton = { TextButton(onClick = { onSave(text.trim()) }) { Text("保存") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

@Composable
private fun AddModelDialog(onDismiss: () -> Unit, onAdd: (String) -> Unit) {
    var id by remember { mutableStateOf("") }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("手动添加模型", style = Neph.type.h1) },
        text = {
            Column {
                OutlinedTextField(
                    value = id, onValueChange = { id = it },
                    label = { Text("模型 ID（如 grok-imagine-video-1.5）") },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                )
                Text(
                    "部分服务商的 /models 接口不可用，可直接手动填写模型 ID。",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
            }
        },
        confirmButton = {
            TextButton(enabled = id.isNotBlank(), onClick = { onAdd(id.trim()) }) { Text("添加") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

// ═══════════════════════ 小工具 ═══════════════════════

/** 视频接口的一句话（含是不是自动推断出来的） */
private fun videoApiLine(c: Connection): String {
    val api = effectiveVideoApi(c.videoApi, c.baseUrl)
    return api.label + if (c.videoApi.isBlank()) "（自动）" else ""
}

private fun inferVideoApiLabel(baseUrl: String): String = effectiveVideoApi("", baseUrl).label

private fun keyLine(c: Connection): String = "Key " + when {
    c.apiKey.isNotBlank() -> maskKey(c.apiKey)
    ModelStore.keyState(c.id) == ModelStore.KeyState.BROKEN -> "解不开 ⚠️（重装 / 换签名让保险柜失效）—— 编辑里重填"
    else -> "未设置 ⚠️"
}

private fun shortUrl(u: String): String {
    val s = u.trim().removePrefix("https://").removePrefix("http://").trimEnd('/')
    return if (s.length <= 42) s else s.take(40) + "…"
}
