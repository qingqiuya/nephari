package top.nephari.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import top.nephari.ui.NephAlertDialog as AlertDialog
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephDropdownMenu as DropdownMenu
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephTextField as OutlinedTextField
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.nephari.data.ModelStore
import top.nephari.tavern.free.TableModelConfig
import top.nephari.tavern.free.FreeTableSession
import top.nephari.tavern.free.FreeTableStore
import top.nephari.tavern.free.HostMode
import top.nephari.tavern.free.LineKind
import top.nephari.tavern.free.TableConfig
import top.nephari.tavern.free.TableLine
import top.nephari.tavern.free.TableSeat
import top.nephari.tavern.free.seatFaction
import top.nephari.tavern.free.visibleLines

/**
 * ★★ 2026-12-05：**桌游 · 纯桌面**（作者定调：「狼人杀只是场景之一，不用固定角色，只提供功能；
 *   规则和工具交给人或者模型」）
 *
 * 这一页**不判任何规则**：
 *   · 座位（你 + 若干 AI）
 *   · 一条公开记录 + 密谈（只进指定座位）
 *   · 推进一回合，让每个 AI 座位依次开口；可选 AI 裁判先叙述/推进
 *   · 每句落盘，进程被杀最多丢当前这句；回来能续
 *
 * 谁是狼、谁死了、投谁 —— 全由桌上的发言说定；App 不替你判。
 * 老的引擎（六人局那套 Pack/Event）还在仓库里、也还有测试，但这一页不用它。
 *
 * ★★ 2026-12-06（UI/UX 重构）：只改**排版与文案**——
 *   落盘 key、会话状态、引擎调用（speak/faction/whisper/rule/nextBeat）与判据一字未动；
 *   把「上一局还没结束」「第 N 拍」「加一条规则（裁判）」「说 / 加上」这类工程口吻换成桌面上的说法。
 */
@Composable
fun TavernScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var config by remember { mutableStateOf<TableConfig?>(null) }
    var session by remember { mutableStateOf<FreeTableSession?>(null) }
    var editing by remember { mutableStateOf(false) }
    var hasLog by remember { mutableStateOf(false) }
    var notice by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    LaunchedEffect(Unit) {
        val c = withContext(Dispatchers.IO) { FreeTableStore.config(ctx) }
        config = c
        hasLog = withContext(Dispatchers.IO) { FreeTableStore.lines(ctx).isNotEmpty() }
        if (c == null) editing = true
    }
    DisposableEffect(Unit) { onDispose { session?.close() } }

    fun modelClient(): top.nephari.engine.ChatApi? = runCatching {
        ModelStore.ensureInit(ctx)
        TableModelConfig.client()
    }.getOrNull()

    fun start(resume: Boolean) {
        val c = config ?: return
        if (!resume) FreeTableStore.clearLog(ctx)
        val aiSeats = c.seats.indices.count { it != c.mySeat && c.seats[it].ai }
        val api = modelClient()
        if (aiSeats > 0 && api == null) {
            notice = "还没有可用的主模型：先去「设置 → 模型」配好并启用，AI 座位才有人演。"
            return
        }
        notice = ""
        session = FreeTableSession(c, api, FreeTableStore.logIo(ctx), resume).also { it.start() }
    }

    SubPageScaffold(
        title = "桌游 · " + (config?.title?.trim()?.takeIf { it.isNotEmpty() } ?: "新桌面"),
        onBack = { session?.close(); onBack() },
    ) { pad ->
        when {
            editing -> TableSetupEditor(
                initial = config,
                onSave = { c ->
                    FreeTableStore.saveConfig(ctx, c)
                    config = c
                    editing = false
                    // 读日志是 IO：丢到协程里，别在主线程读文件
                    scope.launch {
                        hasLog = withContext(Dispatchers.IO) { FreeTableStore.lines(ctx).isNotEmpty() }
                    }
                    notice = "桌面已保存：「${c.title}」"
                },
                onBack = { if (config != null) editing = false },
            )
            session == null -> TableLobby(
                modifier = Modifier.padding(pad),
                config = config!!,
                hasLog = hasLog,
                notice = notice,
                onNew = { start(false) },
                onResume = { start(true) },
                onEdit = { editing = true },
            )
            else -> TableBoard(
                modifier = Modifier.padding(pad),
                config = config!!,
                session = session!!,
                notice = notice,
            )
        }
    }
}

/** 发到哪里：公开 / 我的阵营 / 密谈某个座位 */
private sealed interface SendTo {
    data object Public : SendTo
    data class Faction(val faction: String) : SendTo
    data class Seat(val seat: Int) : SendTo
}

/** 桌面上的小标签（座位数 / 你的座位 / 裁判）：语义色 @14% 底，跟着主题亮暗走 */
@Composable
private fun TableChip(text: String, tone: NephTone = NephTone.IDLE) {
    NephStatusPill(text, tone)
}

// ═════════════════════════ 大堂 ═════════════════════════

@Composable
private fun TableLobby(
    modifier: Modifier,
    config: TableConfig,
    hasLog: Boolean,
    notice: String,
    onNew: () -> Unit,
    onResume: () -> Unit,
    onEdit: () -> Unit,
) {
    Column(
        modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(Neph.spacing.space4),
        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
    ) {
        // ── 一、房间与世界观
        GlassCard(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(Neph.spacing.space4),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                Text(
                    "这张桌子",
                    style = Neph.type.labelStrong,
                    color = Neph.colors.primary,
                )
                Text(
                    config.title.ifBlank { "未命名的桌面" },
                    style = Neph.type.h1,
                    color = Neph.colors.text,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    config.premise.ifBlank { "还没有写下我们在哪、要做什么。" },
                    style = Neph.type.body,
                    color = Neph.colors.muted,
                )
                Row(
                    Modifier.fillMaxWidth().padding(top = Neph.spacing.space1),
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TableChip("${config.seats.size} 个座位")
                    TableChip("你坐 ${config.seatName(config.mySeat)}", NephTone.INFO)
                    TableChip(
                        if (config.hostMode == HostMode.AI) "AI 裁判" else "自己推进",
                        if (config.hostMode == HostMode.AI) NephTone.OK else NephTone.IDLE,
                    )
                }
                TextButton(enabled = true, onClick = onEdit) {
                    Text("调整桌面与席位", style = Neph.type.body)
                }
            }
        }

        // ── 二、本桌规则
        GlassCard(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(Neph.spacing.space4),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        "本桌规则",
                        style = Neph.type.labelStrong,
                        color = Neph.colors.primary,
                        modifier = Modifier.weight(1f),
                    )
                    Text(
                        if (config.rules.isBlank()) "还没有" else "已写下",
                        style = Neph.type.label,
                        color = Neph.colors.muted,
                    )
                }
                Text(
                    config.rules.ifBlank { "规则由裁判定，开局后也能随时补一条。" },
                    style = if (config.rules.isBlank()) Neph.type.caption else Neph.type.body,
                    color = if (config.rules.isBlank()) Neph.colors.faint else Neph.colors.text,
                )
                Text(
                    "写下来的规则会同时进裁判和每个座位的上下文 —— 但推进由桌上的发言决定，App 不替你裁决。",
                    style = Neph.type.footnote,
                    color = Neph.colors.muted,
                )
            }
        }

        // ── 三、续局：这一局还开着
        if (hasLog) {
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space4),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TableChip("未完成", NephTone.WARN)
                        Spacer(Modifier.width(Neph.spacing.space2))
                        Text("这一局还开着", style = Neph.type.bodyStrong, color = Neph.colors.text)
                    }
                    Text(
                        "刚刚说到的地方都存好了，回去还是同一张桌子、同一群人。",
                        style = Neph.type.caption,
                        color = Neph.colors.muted,
                    )
                    Button(onClick = onResume, modifier = Modifier.fillMaxWidth()) {
                        Text("继续本局对战")
                    }
                    TextButton(enabled = true, onClick = onNew) {
                        Text("重新开局", style = Neph.type.body, color = Neph.colors.muted)
                    }
                    Text(
                        "重新开局会清掉上一局的桌面记录，桌面与席位保留。",
                        style = Neph.type.footnote,
                        color = Neph.colors.faint,
                    )
                }
            }
        } else {
            Button(onClick = onNew, modifier = Modifier.fillMaxWidth()) {
                Text("开一局")
            }
        }

        if (notice.isNotBlank()) {
            Text(
                notice,
                style = Neph.type.caption,
                color = Neph.colors.warning,
                modifier = Modifier.padding(horizontal = Neph.spacing.space1),
            )
        }

        Text(
            "这一页只管「坐下、说话、密谈、存档」。谁是狼、谁出局、投谁 —— 都由桌上的发言说定。",
            style = Neph.type.footnote,
            color = Neph.colors.faint,
            modifier = Modifier.padding(horizontal = Neph.spacing.space1),
        )
    }
}

// ═════════════════════════ 桌面 ═════════════════════════

@Composable
private fun TableBoard(
    modifier: Modifier,
    config: TableConfig,
    session: FreeTableSession,
    notice: String,
) {
    val st by session.state.collectAsState()
    val list = rememberLazyListState()
    var text by remember { mutableStateOf("") }
    /** 发到哪里：公开 / 我的阵营 / 密谈某个座位 */
    var channel by remember { mutableStateOf<SendTo>(SendTo.Public) }
    var channelMenu by remember { mutableStateOf(false) }
    var ruleDialog by remember { mutableStateOf(false) }
    var ruleText by remember { mutableStateOf("") }
    val myFaction = seatFaction(config, config.mySeat)
    // ★ 只画「我这个座位看得到」的：别人的密谈、别人的阵营频道一律不进屏幕
    val shown = remember(st.lines, config, myFaction) { visibleLines(config, st.lines, config.mySeat) }

    LaunchedEffect(shown.size) {
        if (shown.isNotEmpty()) list.animateScrollToItem(shown.size - 1)
    }

    Column(modifier.fillMaxSize().imePadding()) {
        // ── 回合指示条：谁在说话 / 这是第几回合
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space2),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            TableChip("第 ${st.round} 回合", NephTone.INFO)
            if (st.busy) {
                Text(
                    "桌边正在回应…",
                    style = Neph.type.label,
                    color = Neph.colors.primary,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.weight(1f))
            TextButton(enabled = !st.busy, onClick = { ruleDialog = true }) {
                Text("规则调整", style = Neph.type.label, color = Neph.colors.muted)
            }
        }

        if (shown.isEmpty()) {
            // ── 还没人开口：给一句怎么开场的提示，而不是空白
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                Column(
                    Modifier.padding(horizontal = Neph.spacing.space6),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Text(
                        "桌边都坐好了",
                        style = Neph.type.h2,
                        color = Neph.colors.text,
                    )
                    Text(
                        "你可以先说一句定个调；也可以点下面的「推进回合」，让裁判和 AI 座位先开口。",
                        style = Neph.type.caption,
                        color = Neph.colors.muted,
                    )
                }
            }
        } else {
            LazyColumn(
                Modifier.weight(1f).fillMaxWidth(),
                state = list,
                contentPadding = PaddingValues(
                    start = Neph.spacing.space3,
                    end = Neph.spacing.space3,
                    top = Neph.spacing.space2,
                    bottom = Neph.spacing.space3,
                ),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                items(shown, key = { it.seq }) { line -> TableLineBubble(config, line) }
            }
        }

        if (st.error.isNotBlank()) {
            Text(
                st.error,
                style = Neph.type.label,
                color = Neph.colors.warning,
                modifier = Modifier.padding(horizontal = Neph.spacing.space4),
            )
        }
        if (notice.isNotBlank()) {
            Text(
                notice,
                style = Neph.type.label,
                color = Neph.colors.warning,
                modifier = Modifier.padding(horizontal = Neph.spacing.space4),
            )
        }

        // ── 操作条：发到哪 + 推进
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space1),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            Box {
                val chipShape = MaterialTheme.shapes.extraSmall
                Row(
                    Modifier.clip(chipShape)
                        .background(
                            if (channel is SendTo.Public) Neph.colors.surfaceSunken
                            else Neph.colors.primary.copy(alpha = 0.14f),
                            chipShape,
                        )
                        .clickable { channelMenu = true }
                        .a11yButton("发送频道")
                        .padding(horizontal = Neph.spacing.space2, vertical = Neph.spacing.space1),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                ) {
                    Text(
                        when (val c = channel) {
                            is SendTo.Public -> "公开频道"
                            is SendTo.Faction -> "阵营频道 · ${c.faction}"
                            is SendTo.Seat -> "密语 → ${config.seatName(c.seat)}"
                        },
                        style = Neph.type.labelStrong,
                        color = if (channel is SendTo.Public) Neph.colors.muted else Neph.colors.primary,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
                DropdownMenu(expanded = channelMenu, onDismissRequest = { channelMenu = false }) {
                    DropdownMenuItem(text = { Text("公开频道（在座都看得到）") }, onClick = {
                        channelMenu = false; channel = SendTo.Public
                    })
                    if (myFaction.isNotEmpty()) {
                        DropdownMenuItem(text = { Text("阵营频道 · $myFaction（只有同阵营看得到）") }, onClick = {
                            channelMenu = false; channel = SendTo.Faction(myFaction)
                        })
                    }
                    config.seats.indices.filter { it != config.mySeat }.forEach { i ->
                        DropdownMenuItem(text = { Text("密语给 ${config.seatName(i)}") }, onClick = {
                            channelMenu = false; channel = SendTo.Seat(i)
                        })
                    }
                }
            }
            Spacer(Modifier.weight(1f))
            TextButton(enabled = !st.busy, onClick = { session.nextBeat() }) {
                Text("推进回合", style = Neph.type.body)
            }
        }

        // ── 发言区
        Row(
            Modifier.fillMaxWidth()
                .padding(horizontal = Neph.spacing.space4)
                .padding(bottom = Neph.spacing.space3),
            verticalAlignment = Alignment.Bottom,
            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            OutlinedTextField(
                value = text, onValueChange = { text = it },
                label = {
                    Text(
                        when (val c = channel) {
                            is SendTo.Public -> "在公开频道说点什么"
                            is SendTo.Faction -> "只在阵营·${c.faction} 里说"
                            is SendTo.Seat -> "只对 ${config.seatName(c.seat)} 说"
                        }
                    )
                },
                modifier = Modifier.weight(1f).heightIn(min = 56.dp, max = 140.dp), maxLines = 5,
            )
            Button(
                enabled = text.isNotBlank() && !st.busy,
                onClick = {
                    when (val c = channel) {
                        is SendTo.Public -> session.speak(text)
                        is SendTo.Faction -> session.faction(text)
                        is SendTo.Seat -> session.whisper(c.seat, text)
                    }
                    text = ""
                },
            ) { Text("发送发言") }
        }
    }

    if (ruleDialog) {
        AlertDialog(
            onDismissRequest = { ruleDialog = false },
            title = { Text("规则调整", style = Neph.type.h1) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    Text(
                        "裁判可以当场补一条规则；在座的每个人下一句都会看到它。",
                        style = Neph.type.caption,
                        color = Neph.colors.muted,
                    )
                    OutlinedTextField(
                        value = ruleText, onValueChange = { ruleText = it },
                        label = { Text("裁定说明，例：夜里出局的人天亮才公布；平票重投") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 88.dp), maxLines = 4,
                    )
                    Text(
                        "App 不判谁出局、谁赢 —— 裁定只是让桌上的说法对齐。",
                        style = Neph.type.footnote,
                        color = Neph.colors.faint,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = ruleText.isNotBlank(),
                    onClick = {
                        session.rule(ruleText)
                        ruleText = ""
                        ruleDialog = false
                    },
                ) { Text("添加裁定") }
            },
            dismissButton = { TextButton(onClick = { ruleDialog = false }) { Text("取消") } },
        )
    }
}

@Composable
private fun TableLineBubble(config: TableConfig, line: TableLine) {
    val mine = line.speaker == config.mySeat
    val centered = line.kind == LineKind.SYSTEM || line.kind == LineKind.HOST || line.kind == LineKind.RULE
    val label = when {
        line.kind == LineKind.HOST -> "裁判"
        line.kind == LineKind.RULE -> "裁定"
        line.kind == LineKind.SYSTEM -> "系统"
        line.speaker < 0 -> ""
        else -> config.seatName(line.speaker)
    }
    val whisperTag = if (line.kind == LineKind.WHISPER) "（密语）" else ""
    Box(
        Modifier.fillMaxWidth(),
        contentAlignment = when {
            centered -> Alignment.Center
            mine -> Alignment.CenterEnd
            else -> Alignment.CenterStart
        },
    ) {
        // ★★ 2026-12-05：气泡外形走统一的 `BubbleSurface`（与聊天页同一套圆角 / 配色 / 自适应宽度）
        //   系统 / 裁判 / 规则那种居中的通知条也顺带走它，只是底色换成一档下沉的 —— ✗ 不再自绘一套
        BubbleSurface(
            mine = mine,
            color = when {
                centered -> Neph.colors.surfaceSunken
                mine -> Neph.colors.primaryContainer
                else -> Neph.colors.surface
            },
        ) {
            Column(
                Modifier.padding(
                    horizontal = Neph.spacing.space3,
                    vertical = Neph.spacing.space2,
                ),
            ) {
                if (label.isNotEmpty()) {
                    Text(
                        label + whisperTag + if (line.kind == LineKind.FACTION) " · 阵营" else "",
                        style = Neph.type.label,
                        color = if (mine) Neph.colors.primary else Neph.colors.muted,
                    )
                }
                if (line.kind == LineKind.ACTION) {
                    Text(line.text, style = Neph.type.body, color = Neph.colors.muted, fontStyle = FontStyle.Italic)
                } else {
                    Text(line.text, style = if (centered) Neph.type.caption else Neph.type.body, color = Neph.colors.text)
                }
            }
        }
    }
}

// ═════════════════════════ 桌面设置 ═════════════════════════

/** 设置页里的一张分组卡：小标题 ＋ 卡片内容（圆角/间距全部走主题与 token） */
@Composable
private fun SeatSetupCard(title: String, content: @Composable () -> Unit) {
    GlassCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            Text(title, style = Neph.type.caption, color = Neph.colors.primary)
            content()
        }
    }
}

@Composable
private fun TableSetupEditor(
    initial: TableConfig?,
    onSave: (TableConfig) -> Unit,
    onBack: () -> Unit,
) {
    var title by remember(initial) { mutableStateOf(initial?.title.orEmpty()) }
    var premise by remember(initial) { mutableStateOf(initial?.premise.orEmpty()) }
    var rules by remember(initial) { mutableStateOf(initial?.rules.orEmpty()) }
    var mySeat by remember(initial) { mutableStateOf(initial?.mySeat ?: 0) }
    var hostMode by remember(initial) { mutableStateOf(initial?.hostMode ?: HostMode.AI) }
    var factionChat by remember(initial) { mutableStateOf(initial?.factionChat ?: false) }
    val seats = remember(initial) {
        mutableStateListOf<TableSeat>().apply {
            addAll(initial?.seats ?: List(6) { TableSeat() })
        }
    }
    if (mySeat !in seats.indices) mySeat = 0
    val draft = TableConfig(title, premise, rules, seats.toList(), mySeat, hostMode, factionChat)
    val problem = draft.valid()

    SubPageScaffold(title = "桌面设置", onBack = onBack) { pad ->
        Column(
            Modifier.fillMaxSize().imePadding().padding(pad)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            Text(
                "这张桌子只提供「座位、发言、密语、存档」。跑团、狼人杀还是纯聊天，都由设定和发言决定。",
                style = Neph.type.caption,
                color = Neph.colors.muted,
            )

            SeatSetupCard("房间与世界观") {
                OutlinedTextField(
                    value = title, onValueChange = { title = it },
                    label = { Text("桌名（自己认得出就行）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = premise, onValueChange = { premise = it },
                    label = { Text("我们在哪、要做什么（在座都看得到）") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp), maxLines = 6,
                )
            }

            SeatSetupCard("本桌规则") {
                OutlinedTextField(
                    value = rules, onValueChange = { rules = it },
                    label = { Text("开局规则（可以先空着，开局后再补）") },
                    modifier = Modifier.fillMaxWidth().heightIn(min = 80.dp), maxLines = 5,
                )
                Text(
                    "规则只是让裁判和所有座位知道同一套说法；中途要改，桌面上点「规则调整」。",
                    style = Neph.type.footnote,
                    color = Neph.colors.muted,
                )
            }

            SeatSetupCard("座位与推进") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("座位数", style = Neph.type.body, modifier = Modifier.weight(1f))
                    TextButton(enabled = seats.size > 2, onClick = {
                        if (seats.size > 2) {
                            seats.removeAt(seats.lastIndex)
                            if (mySeat >= seats.size) mySeat = seats.lastIndex
                        }
                    }) { Text("−", style = Neph.type.body) }
                    Text("${seats.size}", style = Neph.type.bodyStrong)
                    TextButton(enabled = seats.size < 8, onClick = {
                        if (seats.size < 8) seats.add(TableSeat())
                    }) { Text("＋", style = Neph.type.body) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("我坐哪", style = Neph.type.body, modifier = Modifier.weight(1f))
                    TextButton(enabled = mySeat > 0, onClick = { if (mySeat > 0) mySeat-- }) {
                        Text("◀", style = Neph.type.body)
                    }
                    Text(draft.seatName(mySeat), style = Neph.type.bodyStrong)
                    TextButton(enabled = mySeat < seats.lastIndex, onClick = {
                        if (mySeat < seats.lastIndex) mySeat++
                    }) { Text("▶", style = Neph.type.body) }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("AI 裁判", style = Neph.type.body, modifier = Modifier.weight(1f))
                    Switch(
                        checked = hostMode == HostMode.AI,
                        onCheckedChange = { hostMode = if (it) HostMode.AI else HostMode.NONE },
                    )
                }
                Text(
                    "开 ⇒ 每回合先由裁判说一两句旁白推进；关 ⇒ 你自己在输入框里推。",
                    style = Neph.type.footnote,
                    color = Neph.colors.muted,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text("阵营频道自动发言", style = Neph.type.body, modifier = Modifier.weight(1f))
                    Switch(checked = factionChat, onCheckedChange = { factionChat = it })
                }
                Text(
                    "开 ⇒ 每回合先让同阵营（≥2 人）的 AI 在自己的频道里各说一句；关 ⇒ 阵营频道照样可以手动发。" +
                        "阵营只是频道标签，不判谁能做什么。",
                    style = Neph.type.footnote,
                    color = Neph.colors.muted,
                )
            }

            NephSectionHeader("席位上是谁")
            seats.forEachIndexed { i, seat ->
                val cardShape = MaterialTheme.shapes.large
                Column(
                    Modifier.fillMaxWidth().clip(cardShape)
                        .background(Neph.colors.surface.copy(alpha = 0.42f), cardShape)
                        .border(1.dp, Neph.colors.outline.copy(alpha = 0.45f), cardShape)
                        .padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        TableChip(
                            "${i + 1} 号位" + if (i == mySeat) " · 你" else "",
                            if (i == mySeat) NephTone.INFO else NephTone.IDLE,
                        )
                        Spacer(Modifier.weight(1f))
                        if (i != mySeat) {
                            TableChip(
                                if (seat.ai) "AI 扮演" else "空位",
                                if (seat.ai) NephTone.OK else NephTone.IDLE,
                            )
                        }
                    }
                    OutlinedTextField(
                        value = seat.name, onValueChange = { seats[i] = seat.copy(name = it) },
                        label = { Text("名字") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = seat.brief, onValueChange = { seats[i] = seat.copy(brief = it) },
                        label = { Text("只有它自己知道的一句话设定（可以留空）") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 56.dp), maxLines = 3,
                    )
                    OutlinedTextField(
                        value = seat.faction, onValueChange = { seats[i] = seat.copy(faction = it) },
                        label = { Text("阵营频道（可留空；写同一段字就是同一个频道）") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            Spacer(Modifier.height(Neph.spacing.space1))
            Button(enabled = problem == null, onClick = { onSave(draft) }, modifier = Modifier.fillMaxWidth()) {
                Text("保存桌面")
            }
            Text(
                problem ?: "可以保存。",
                style = Neph.type.label,
                color = if (problem == null) Neph.colors.muted else Neph.colors.warning,
            )
            Spacer(Modifier.height(Neph.spacing.space2))
        }
    }
}
