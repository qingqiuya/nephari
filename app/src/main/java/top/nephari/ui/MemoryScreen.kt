package top.nephari.ui

import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import top.nephari.ui.NephAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.nephari.data.Persona
import top.nephari.data.PersonaStore
import top.nephari.memory.MemoryStore
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch

/**
 * ★★ 乙-12（r203 · `0.7.68-memui`）—— 记忆管理 **UI ＋ 接线**。
 *
 * 依据：内部设计文档
 *   §3  记忆 scope（单条级：私有 / 共享给[人格] / 全局）
 *   §3.1 出处标注（归属 · 来自 <人格> · 时间）
 *   §3.2 **三级菜单**：① 记忆 → ② 人格列表（＋「共享给我的」「我共享出去的」）→ ③ 该人格的记忆条目
 *
 * 模型层由 r202（乙-11）备好（`memory_write/update/share/unshare/edit_source` ＋ `memory_audit` 留痕），
 * 本棒**只做 UI ＋ 接线**，并让真机自检钩子（`PersonaTest`）走**同一份** `MemoryUi` 逻辑。
 *
 * ★ 数据层 `MemoryUi` 与 Compose 分离：按钮调的函数 ＝ 自检钩子调的函数（一处真源）。
 * ★ 行显示：`内容 ｜ 归属 ｜（共享来的）来自 <人格> ｜ 可见: 私有/共享给[…] /全局 ｜ 时间`
 * ★ 行操作：`编辑源 · 共享 · 取消共享（仅已共享时出现）· 删除`
 * ★ 共享弹窗：一个人格 / 多个人格（全选）/ 全局
 * ★ 别人格共享来的条目**默认只读**（入口只有「编辑源」）✓
 */
object MemoryUi {

    /** 一行（三级列表里的一行）——带出**操作视角** actor（own 行 = owner；incoming = viewer） */
    data class Row(
        val m: MemoryStore.Mem,
        val actor: Long,
        val ownerName: String,
        val incoming: Boolean,
        val canShare: Boolean,
        val showUnshare: Boolean,
    )

    fun personaName(pid: Long): String =
        runCatching { PersonaStore.byId(pid)?.name }.getOrNull() ?: "#$pid"

    fun personas(): List<Persona> = PersonaStore.list()

    private fun isPrivate(scope: String): Boolean = scope.trim().lowercase().let { it != "global" && !it.startsWith("share:") }

    private fun rowOf(m: MemoryStore.Mem, actor: Long, incoming: Boolean): Row = Row(
        m = m,
        actor = actor,
        ownerName = personaName(m.owner),
        incoming = incoming,
        // ★ 只有 owner 能共享；被共享来的 ⇒ 只读（只能「编辑源」）
        canShare = !incoming && m.owner == actor,
        // ★ 取消共享只在**已共享**（scope≠private）且是 owner 时出现
        showUnshare = !incoming && m.owner == actor && !isPrivate(m.scope),
    )

    /** ③ 三级：某人格**自己的**记忆（owner==pid） */
    fun rowsOwnedBy(pid: Long): List<Row> =
        MemoryStore.listAll(2000, includeArchived = false, viewer = null)
            .filter { it.owner == pid }
            .map { rowOf(it, pid, incoming = false) }

    /** ② 特殊入口①：共享给我的（我能看见、但 owner 不是我） */
    fun sharedWithMe(viewer: Long = MemoryStore.viewerId()): List<Row> =
        MemoryStore.listAll(2000, includeArchived = false, viewer = viewer)
            .filter { it.owner != viewer }
            .map { rowOf(it, viewer, incoming = true) }

    /** ② 特殊入口②：我共享出去的（owner==我 且 scope≠private） */
    fun sharedByMe(viewer: Long = MemoryStore.viewerId()): List<Row> =
        MemoryStore.listAll(2000, includeArchived = false, viewer = null)
            .filter { it.owner == viewer && !isPrivate(it.scope) }
            .map { rowOf(it, viewer, incoming = false) }

    /** ★★ r211（乙-20）：我「从我这里移除」掉的（只藏给自己）—— 「共享给我的」页的「已移除」区 */
    fun hiddenForMe(viewer: Long = MemoryStore.viewerId()): List<Row> =
        MemoryStore.hiddenFor(viewer).map { rowOf(it, viewer, incoming = true) }

    fun countHidden(viewer: Long = MemoryStore.viewerId()): Int = MemoryStore.hiddenIds(viewer).size

    fun countOwnedBy(pid: Long): Int =
        MemoryStore.listAll(2000, includeArchived = false, viewer = null).count { it.owner == pid }

    // ── 动作（按钮与自检钩子共用同一入口） ──
    fun share(id: Long, targets: List<Long>, global: Boolean, actor: Long): String =
        MemoryStore.share(id, targets, global, actor)

    fun unshare(id: Long, targets: List<Long>, actor: Long): String =
        MemoryStore.unshare(id, targets, actor)

    fun editSource(id: Long, content: String, actor: Long): String =
        MemoryStore.editSource(id, content, actor)

    // ★★ r211（乙-20）：「从我这里移除」/ 「恢复」——按钮与自检钩子共用同一入口
    fun hide(id: Long, actor: Long): String = MemoryStore.hide(id, actor)
    fun unhide(id: Long, actor: Long): String = MemoryStore.unhide(id, actor)
    fun isHidden(id: Long, viewer: Long): Boolean = MemoryStore.isHidden(id, viewer)

    fun delete(id: Long): Boolean = MemoryStore.delete(id)

    fun audit(limit: Int = 30): List<MemoryStore.AuditRow> = MemoryStore.auditList(limit)

    fun scopeText(m: MemoryStore.Mem): String = MemoryStore.scopeLabel(m)

    private val TF = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT)
    fun timeText(at: Long): String = runCatching { TF.format(java.util.Date(at)) }.getOrDefault("-")
}

private const val LV_HOME = "home"
private const val LV_PERSONAS = "personas"
private const val LV_ENTRIES = "entries"

/**
 * 记忆管理页。
 * @param startLevel 冷启动落点（home/personas/entries）—— UI 验收不必手点
 * @param startPersona 落点人格（entries 用）
 * @param startKind 落点类别（owned/incoming/outgoing）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun MemoryScreen(
    onBack: () -> Unit,
    startLevel: String = LV_HOME,
    startPersona: Long = 0L,
    startKind: String = "owned",
) {
    var tick by remember { mutableStateOf(0) }
    var level by remember { mutableStateOf(startLevel) }
    var kind by remember { mutableStateOf(startKind) }
    var personaId by remember { mutableStateOf(startPersona) }

    var personas by remember { mutableStateOf<List<Persona>>(emptyList()) }
    var rows by remember { mutableStateOf<List<MemoryUi.Row>>(emptyList()) }
    // ★★ r211（乙-20）：「已移除」区（只藏给自己；可恢复）
    var hiddenRows by remember { mutableStateOf<List<MemoryUi.Row>>(emptyList()) }
    var audits by remember { mutableStateOf<List<MemoryStore.AuditRow>>(emptyList()) }
    var stats by remember { mutableStateOf<MemoryStore.Stats?>(null) }
    var health by remember { mutableStateOf("…") }
    var msg by remember { mutableStateOf("") }

    // 弹窗
    var shareFor by remember { mutableStateOf<MemoryUi.Row?>(null) }
    var editFor by remember { mutableStateOf<MemoryUi.Row?>(null) }
    var editText by remember { mutableStateOf("") }

    val reload: () -> Unit = { tick++ }

    // ★ 刷新键 tick 当值参数传（r194 踩过：别只闭包捕获）
    LaunchedEffect(tick, level, kind, personaId) {
        personas = MemoryUi.personas()
        stats = MemoryStore.stats()
        audits = MemoryUi.audit(30)
        if (health == "…") health = MemoryStore.health()
        rows = if (level == LV_ENTRIES) {
            when (kind) {
                "incoming" -> MemoryUi.sharedWithMe()
                "outgoing" -> MemoryUi.sharedByMe()
                else -> MemoryUi.rowsOwnedBy(personaId)
            }
        } else emptyList()
        // ★★ r211：只有「共享给我的」页需要「已移除」区
        hiddenRows = if (level == LV_ENTRIES && kind == "incoming") MemoryUi.hiddenForMe() else emptyList()
    }

    // ★★ 乙-36（r226 · A15 预测性返回 ＋ 同类 bug 排查）：**三级菜单拦返回** —— 逐级退，✗ 不许一步跳回会话。
    //   ③ entries ⇒ ② personas；② personas ⇒ ① home；只有 ① home 才放行去 `onBack()`（退到会话页）。
    //   ★ 与设置页同一修法（PredictiveBackHandler ⇒ OnBackInvokedDispatcher 同一条路），
    //     且手势拖动中把【上一级】先画出来（底页）、当前级随进度右移 ⇒ 松手前就看到退到哪 ✓
    // ★★ r249（乙-60 · 返回统一 ＋ 降灵敏度）：与设置页/路由级**同一套**（跟手右移＋轻微缩放 4%）
    //   ＋ 门槛：起手死区 24dp（轻晃不动）＋ 完成门槛 0.28（轻扫不回退）—— 直击「太灵敏」
    val cfgM = androidx.compose.ui.platform.LocalConfiguration.current
    val widthDpM = cfgM.screenWidthDp.toFloat()
    // ★★ r278（P0-2）：页内级位移 → px
    val widthPxM = with(androidx.compose.ui.platform.LocalDensity.current) { widthDpM.dp.toPx() }
    val deadFracM = if (cfgM.screenWidthDp > 0) BackNav.DEAD_MIN_DP / widthDpM else 0f
    val reduceMM = rememberReduceMotion()
    val backDurM = if (reduceMM) 0 else BackNav.DUR
    val pbM = remember { Animatable(0f) }
    var pbLiveM by remember { mutableStateOf(false) }
    // ★★ r274（P3b/P3a）：App 内返回按钮 ⇒ 与手势**同一套**右滑出；＋把三层的滚动状态提到这里 ⇒ 返回保持原处
    val backScope = rememberCoroutineScope()
    fun slideBackTo(target: String) {
        backScope.launch {
            if (reduceMM) { level = target; pbM.snapTo(0f) }
            else { pbM.animateTo(1f, tween(backDurM, easing = BackNav.Easing)); level = target; pbM.snapTo(0f) }
        }
    }
    val scrollHome = rememberScrollState()
    val listPersonas = rememberLazyListState()
    val listEntries = rememberLazyListState()
    val parentLevel = when (level) { LV_ENTRIES -> LV_PERSONAS; LV_PERSONAS -> LV_HOME; else -> null }
    PredictiveBackHandler(enabled = level != LV_HOME) { progress ->
        pbLiveM = true
        var maxPM = 0f
        var prevPM = 0f
        var prevTM = 0L
        var maxVM = 0f                                 // 手势速度峰值（dp/s）
        var samplesM = 0                               // 预测性事件数（0 ⇒ 返回键/三键导航）
        try {
            progress.collect { ev ->
                val t = System.nanoTime()
                if (prevTM != 0L) {
                    val dt = (t - prevTM) / 1_000_000_000f
                    if (dt > 0.001f) maxVM = maxOf(maxVM, (ev.progress - prevPM) / dt * widthDpM)
                }
                prevPM = ev.progress; prevTM = t
                samplesM++
                maxPM = maxOf(maxPM, ev.progress)
                pbM.snapTo(BackNav.dragFraction(ev.progress, deadFracM))   // ★ 死区＋跟手（线性）
            }
            // ★ 降灵敏度：位移够 **或** 速度够（或根本没手势事件＝返回键）⇒ 才退；轻晃 / 小距离慢拖 ⇒ 弹回
            if (BackNav.shouldCommit(samplesM, maxPM, maxVM)) {
                pbM.animateTo(1f, tween(backDurM, easing = BackNav.Easing))
                level = if (level == LV_ENTRIES) LV_PERSONAS else LV_HOME   // ★ 只逐一级退（✗ 不跳会话）
            } else {
                pbM.animateTo(0f, tween(backDurM, easing = BackNav.Easing))   // ★ 轻扫 ⇒ 不回退
            }
        } catch (c: CancellationException) {
            pbM.animateTo(0f, tween(backDurM, easing = BackNav.Easing))
            throw c
        } finally {
            pbM.snapTo(0f); pbLiveM = false
        }
    }

    // 单个“级”的渲染（同一份代码可给【当前级 / 上一级】各画一份 ⇒ 手势中透出上一级）
    val levelScaffold: @Composable (String) -> Unit = { lv ->
        val t = when (lv) {
            LV_PERSONAS -> "记忆 · 人格"
            LV_ENTRIES -> when (kind) {
                "incoming" -> "记忆 · 共享给我的"
                "outgoing" -> "记忆 · 我共享出去的"
                else -> "记忆 · ${MemoryUi.personaName(personaId)}"
            }
            else -> "记忆"
        }
        Scaffold(
            topBar = {
                NephTopBar(
                    title = t,
                    onBack = {
                        when (lv) {
                            LV_ENTRIES -> slideBackTo(LV_PERSONAS)
                            LV_PERSONAS -> slideBackTo(LV_HOME)
                            else -> onBack()
                        }
                    },
                )
            }
        ) { pad ->
            Column(Modifier.padding(pad).fillMaxSize().padding(horizontal = Neph.spacing.space4)) {
                when (lv) {
                    LV_HOME -> HomeLevel(stats, health, audits, msg, reload, onOpenPersonas = { level = LV_PERSONAS }, scroll = scrollHome)
                    LV_PERSONAS -> PersonasLevel(personas, msg, listState = listPersonas) { k, pid -> kind = k; personaId = pid; level = LV_ENTRIES }
                    else -> EntriesLevel(rows, kind, msg, reload, hiddenRows, listState = listEntries,
                        onShare = { shareFor = it },
                        onEdit = { editFor = it; editText = it.m.content },
                        onUnshare = { r -> msg = MemoryUi.unshare(r.m.id, emptyList(), r.actor); reload() },
                        onDelete = { r -> MemoryUi.delete(r.m.id); msg = "已删除 id=${r.m.id}"; reload() },
                        onHide = { r -> msg = MemoryUi.hide(r.m.id, r.actor); reload() },
                        onRestore = { r -> msg = MemoryUi.unhide(r.m.id, r.actor); reload() },
                    )
                }

                if (msg.isNotEmpty()) {
                    Text(msg, style = Neph.type.label, color = Neph.colors.primary,
                        modifier = Modifier.padding(vertical = Neph.spacing.space2))
                }
            }
        }
    }

    // ★★ r249（乙-60）：三级菜单进入 = **右进**（从右侧整屏滑入）＋ 淡入 —— 与「返回 = 右出」配对
    val reduceMotion = rememberReduceMotion()
    val levelEnter = remember { Animatable(1f) }
    LaunchedEffect(level) {
        if (level != LV_HOME && !reduceMotion) {
            levelEnter.snapTo(0f)
            levelEnter.animateTo(1f, tween(BackNav.DUR, easing = BackNav.Easing))
        } else {
            levelEnter.snapTo(1f)          // ★ 减少动画 ⇒ 直接到位（✗ 无补间）
        }
    }
    Box(Modifier.fillMaxSize()) {
        // ② 当前级覆盖层（zIndex 抬到上一级之上）：手势中随进度右移＋轻微缩小 ⇒ 透出底层【上一级】
        if (level != LV_HOME) {
            Box(Modifier.fillMaxSize().zIndex(1f).graphicsLayer {
                val e = levelEnter.value
                // ★★ r275（P1）：返回/进入统一「右滑」—— ✗ 不再缩放
                translationX = size.width * (BackNav.enterOffsetFraction(e) + pbM.value)
                alpha = e
            }) {
                // ★★ r278（P0-2）：本页**自己的背景层**（窗口对齐 ＋ 反向平移）—— 修三层菜单半滑互透
                PageBackdrop(offsetX = { widthPxM * (BackNav.enterOffsetFraction(levelEnter.value) + pbM.value) })
                levelScaffold(level)
            }
        }
        // ① 上一级（或 home）：平时就是它；三级菜单手势预览时也画出来
        if (level == LV_HOME || pbLiveM) {
            levelScaffold(parentLevel ?: LV_HOME)
        }
    }

    // ── 共享弹窗（多选 / 全选 / 全局）──
    shareFor?.let { r ->
        ShareDialog(
            row = r,
            personas = personas,
            onDismiss = { shareFor = null },
            onConfirm = { targets, global ->
                msg = MemoryUi.share(r.m.id, targets, global, r.actor)
                shareFor = null; reload()
            },
        )
    }

    // ── 编辑源弹窗 ──
    editFor?.let { r ->
        AlertDialog(
            onDismissRequest = { editFor = null },
            title = { Text("编辑源 id=${r.m.id}（归属 ${r.ownerName}）") },
            text = {
                Column {
                    OutlinedTextField(
                        value = editText, onValueChange = { editText = it },
                        modifier = Modifier.fillMaxWidth(), minLines = 3,
                    )
                    Text(
                        if (r.incoming) "此条目为其他人格共享，修改将同步至原作者并留痕"
                        else "就地修改正文，修改将留存记录",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    msg = MemoryUi.editSource(r.m.id, editText, r.actor)
                    editFor = null; reload()
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { editFor = null }) { Text("取消") } },
        )
    }
}

// ───────────────────────── ① 记忆（概览 ＋ 留痕） ─────────────────────────

/**
 * 一级页：一句人话说明 ＋ 一眼看总量/健康 → 动作 → 最近留痕。
 * ★ 全部走 Neph.status 胶囊与玻璃卡，✗ 再出现「一堆 label 挤成一坨」。
 */
@Composable
private fun HomeLevel(
    stats: MemoryStore.Stats?,
    health: String,
    audits: List<MemoryStore.AuditRow>,
    msg: String,
    reload: () -> Unit,
    onOpenPersonas: () -> Unit,
    scroll: ScrollState = rememberScrollState(),
) {
    Column(
        Modifier.fillMaxSize().verticalScroll(scroll),
        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
    ) {
        Text(
            "核心条目每轮都带上，按需条目只有在被检索到时才带上。",
            style = Neph.type.body, color = Neph.colors.muted,
            modifier = Modifier.padding(top = Neph.spacing.space3),
        )

        val s = stats
        if (s != null) {
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                            Text("共 ${s.count} 条", style = Neph.type.h1, color = Neph.colors.text)
                            Text(
                                "常驻注入 ${s.mainCountInjected} 条 · ${s.mainTokens} 词元",
                                style = Neph.type.label, color = Neph.colors.muted,
                            )
                        }
                        val tone = when {
                            health.startsWith("OK") -> NephTone.OK
                            health == "…" -> NephTone.IDLE
                            else -> NephTone.BAD
                        }
                        NephStatusPill(
                            if (health == "…") "自检中" else if (tone == NephTone.OK) "自检通过" else "自检异常",
                            tone,
                        )
                    }
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                    ) {
                        NephStatusPill("核心 ${s.mainCount}", NephTone.INFO)
                        NephStatusPill("按需 ${s.externalCount}", NephTone.IDLE)
                        NephStatusPill("归档 ${s.archivedCount}", NephTone.IDLE)
                    }
                    Text(
                        "每轮最多注入 ${MemoryStore.MAIN_MAX_ITEMS} 条 / ${MemoryStore.MAIN_MAX_TOKENS} 词元，超出按重要度取舍。",
                        style = Neph.type.footnote, color = Neph.colors.muted,
                    )
                    if (!health.startsWith("OK") && health != "…") {
                        Text("自检没有通过：$health", style = Neph.type.label, color = Neph.colors.danger)
                    }
                }
            }
        }

        FlowRow(
            Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            OutlinedButton(onClick = { MemoryStore.cleanup(); MemoryStore.dedupeMerge(); reload() }) {
                Text("清理与归档", style = Neph.type.body)
            }
            Button(onClick = onOpenPersonas) { Text("按人格浏览 ›", style = Neph.type.body) }
        }

        if (msg.isNotEmpty()) {
            Text(msg, style = Neph.type.label, color = Neph.colors.primary)
        }

        NephSectionHeader("最近的动作（改动都留痕）")
        GlassCard(Modifier.fillMaxWidth()) {
            Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                if (audits.isEmpty()) {
                    Text("还没有改动记录 —— 共享、编辑、移除时这里会留一行。",
                        style = Neph.type.body, color = Neph.colors.muted)
                } else {
                    audits.forEachIndexed { i, a ->
                        val action = when (a.action) {
                            "share" -> "共享给其他"
                            "unshare" -> "取消共享"
                            "edit_source" -> "编辑了正文"
                            "hide" -> "从自己这里移除"
                            "unhide" -> "恢复可见"
                            else -> a.action
                        }
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                            Text(
                                "${MemoryUi.personaName(a.actor)} $action",
                                style = Neph.type.bodyStrong, color = Neph.colors.text,
                            )
                            Text(
                                "${MemoryUi.timeText(a.at)} · 条目 #${a.memId}" +
                                    if (a.targets.isNotBlank()) " · 对象 ${a.targets}" else "",
                                style = Neph.type.label, color = Neph.colors.muted,
                            )
                        }
                        if (i != audits.lastIndex) HorizontalDivider()
                    }
                }
            }
        }
        Spacer(Modifier.height(Neph.spacing.space4))
    }
}

// ───────────────────────── ② 人格列表 ＋ 两个特殊入口 ─────────────────────────

/**
 * 二级页：两个特殊入口（共享给我的 / 我共享出去的）＋ 每个人格一行。
 * ★ 入口与人格行同款玻璃行，活跃人格用状态胶囊标出来（✗ 不再靠 ★ 前缀猜）。
 */
@Composable
private fun PersonasLevel(
    personas: List<Persona>,
    msg: String,
    listState: LazyListState = rememberLazyListState(),
    onOpen: (String, Long) -> Unit,
) {
    LazyColumn(
        Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(vertical = Neph.spacing.space3),
        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
    ) {
        item {
            Text(
                "记忆按人格分开存放；共享出去的条目，别人格也能看见并能编辑。",
                style = Neph.type.body, color = Neph.colors.muted,
            )
        }
        item {
            EntryNavRow("共享给我的", "其他人生成、我能看见的条目", count = MemoryUi.sharedWithMe().size) { onOpen("incoming", 0L) }
        }
        item {
            EntryNavRow("我共享出去的", "我放开给别人格看的条目", count = MemoryUi.sharedByMe().size) { onOpen("outgoing", 0L) }
        }
        item { NephSectionHeader("我的其他人格") }
        if (personas.isEmpty()) {
            item {
                Text("还没有别的人格 —— 去「人格」页新建一个。",
                    style = Neph.type.body, color = Neph.colors.muted)
            }
        }
        items(personas, key = { it.id }) { p ->
            val active = p.id == PersonaStore.activeId()
            GlassRow(
                color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth().clickable { onOpen("owned", p.id) },
            ) {
                Row(
                    Modifier.padding(Neph.spacing.space3),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                            Text(p.name, style = Neph.type.bodyStrong, color = Neph.colors.text)
                            if (active) NephStatusPill("当前", NephTone.OK)
                        }
                        Text(
                            "${MemoryUi.countOwnedBy(p.id)} 条记忆 · 含它自己的私有与共享条目",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                    }
                    Icon(IcChevronRight, contentDescription = null, tint = Neph.colors.muted,
                        modifier = Modifier.size(20.dp).a11yDecorative())
                }
            }
        }
        if (msg.isNotEmpty()) {
            item { Text(msg, style = Neph.type.label, color = Neph.colors.primary) }
        }
    }
}

/** 人格页顶部两个特殊入口共用的一行（玻璃行 ＋ 右侧条数） */
@Composable
private fun EntryNavRow(title: String, subtitle: String, count: Int, onClick: () -> Unit) {
    GlassRow(
        color = MaterialTheme.colorScheme.secondaryContainer,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth().clickable { onClick() },
    ) {
        Row(
            Modifier.padding(Neph.spacing.space3),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                Text(title, style = Neph.type.bodyStrong, color = Neph.colors.text)
                Text(subtitle, style = Neph.type.label, color = Neph.colors.muted)
            }
            NephStatusPill("$count 条", if (count > 0) NephTone.INFO else NephTone.IDLE)
            Icon(IcChevronRight, contentDescription = null, tint = Neph.colors.muted,
                modifier = Modifier.size(20.dp).a11yDecorative())
        }
    }
}

// ───────────────────────── ③ 条目列表 ─────────────────────────

@Composable
private fun EntriesLevel(
    rows: List<MemoryUi.Row>,
    kind: String,
    msg: String,
    reload: () -> Unit,
    hiddenRows: List<MemoryUi.Row> = emptyList(),
    listState: LazyListState = rememberLazyListState(),
    onShare: (MemoryUi.Row) -> Unit,
    onEdit: (MemoryUi.Row) -> Unit,
    onUnshare: (MemoryUi.Row) -> Unit,
    onDelete: (MemoryUi.Row) -> Unit,
    onHide: (MemoryUi.Row) -> Unit = {},
    onRestore: (MemoryUi.Row) -> Unit = {},
) {
    LazyColumn(
        Modifier.fillMaxSize(),
        state = listState,
        contentPadding = PaddingValues(vertical = Neph.spacing.space3),
        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
    ) {
        if (msg.isNotEmpty()) {
            item { Text(msg, style = Neph.type.label, color = Neph.colors.primary) }
        }
        if (rows.isEmpty()) {
            item {
                EmptyState(
                    icon = IcBulb,
                    title = "这里还没有记忆",
                    description = when (kind) {
                        "incoming" -> "别人格还没共享东西给你 —— 有了会自动出现在这里。"
                        "outgoing" -> "你还没把条目共享给别人格 —— 在条目上点「共享」就能放开。"
                        else -> "跟它聊几轮，值得留下的事会被自动记下来。"
                    },
                )
            }
        }
        items(rows, key = { "row-${it.m.id}" }) { r ->
            EntryCard(
                r = r, hidden = false,
                onShare = onShare, onEdit = onEdit, onUnshare = onUnshare,
                onDelete = onDelete, onHide = onHide, onRestore = onRestore,
            )
        }
        // ★★ r211（乙-20）：「已移除」区（只藏给自己；可恢复）—— 只在「共享给我的」页出现
        if (kind == "incoming") {
            item(key = "hidden-header") {
                Column(
                    Modifier.fillMaxWidth().padding(top = Neph.spacing.space4),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                ) {
                    NephSectionHeader("已移除（${hiddenRows.size} 条）")
                    Text(
                        "只是从你这边藏起来：源数据和其他使用者都不受影响，点「恢复」就回来。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }
            if (hiddenRows.isEmpty()) {
                item(key = "hidden-empty") {
                    Text("（还没有移除过任何条目）", style = Neph.type.label, color = Neph.colors.muted)
                }
            }
            items(hiddenRows, key = { "hid-${it.m.id}" }) { r ->
                EntryCard(
                    r = r, hidden = true,
                    onShare = onShare, onEdit = onEdit, onUnshare = onUnshare,
                    onDelete = onDelete, onHide = onHide, onRestore = onRestore,
                )
            }
        }
        item { Spacer(Modifier.height(Neph.spacing.space4)) }
    }
}

/**
 * 一条记忆卡片（普通行 / 已移除行共用）。
 * ★ 结构：正文 → 出处胶囊（归属 / 可见性 / 核心·按需）→ 时间与条目号（弱化一档）→ 操作行。
 *   改前是「归属: X ｜ 来自 X ｜ 可见: … ｜ 时间」一整条，字号一挤就糊成一片。
 * @param hidden true＝「已移除」区那行
 */
@Composable
private fun EntryCard(
    r: MemoryUi.Row,
    hidden: Boolean,
    onShare: (MemoryUi.Row) -> Unit,
    onEdit: (MemoryUi.Row) -> Unit,
    onUnshare: (MemoryUi.Row) -> Unit,
    onDelete: (MemoryUi.Row) -> Unit,
    onHide: (MemoryUi.Row) -> Unit,
    onRestore: (MemoryUi.Row) -> Unit,
) {
    GlassRow(
        color = when {
            hidden -> Neph.colors.surfaceSunken
            r.incoming -> MaterialTheme.colorScheme.tertiaryContainer
            else -> MaterialTheme.colorScheme.surfaceVariant
        },
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth(),
    ) {
        Column(
            Modifier.padding(Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            Text(r.m.content, style = Neph.type.body, color = Neph.colors.text)
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
            ) {
                NephStatusPill(
                    if (r.incoming) "来自 ${r.ownerName}" else "归属 ${r.ownerName}",
                    if (r.incoming) NephTone.INFO else NephTone.IDLE,
                )
                NephStatusPill(MemoryUi.scopeText(r.m), NephTone.IDLE)
                NephStatusPill(if (r.m.isMain) "核心" else "按需", if (r.m.isMain) NephTone.OK else NephTone.IDLE)
                if (hidden) NephStatusPill("已移除", NephTone.WARN)
            }
            Text(
                "${MemoryUi.timeText(r.m.createdAt)} · #${r.m.id} · 命中 ${r.m.hits} 次",
                style = Neph.type.footnote, color = Neph.colors.muted,
            )
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (hidden) {
                    // 已移除：只给「恢复」
                    MemoryAction("恢复", Neph.colors.primary, "把这条重新显示出来") { onRestore(r) }
                } else {
                    MemoryAction("编辑源", Neph.colors.primary, "修改这条记忆的正文") { onEdit(r) }
                    if (r.canShare) MemoryAction("共享", Neph.colors.primary, "共享给其他人物") { onShare(r) }
                    if (r.showUnshare) MemoryAction("取消共享", Neph.colors.primary, "收回共享") { onUnshare(r) }
                    // ★★ r211（乙-20）：只对被共享来的条目（incoming）出现
                    if (r.incoming) {
                        MemoryAction("从我这里移除", Neph.colors.danger, "只对自己隐藏这条") { onHide(r) }
                    } else {
                        MemoryAction("删除", Neph.colors.danger, "彻底删除这条记忆") { onDelete(r) }
                    }
                }
            }
        }
    }
}

/** 卡片里的一个文字动作（统一字阶 + 触达区 + 无障碍标签；✗ 各页再手写 padding） */
@Composable
private fun MemoryAction(text: String, color: Color, a11y: String, onClick: () -> Unit) {
    Text(
        text,
        style = Neph.type.bodyStrong,
        color = color,
        modifier = Modifier
            .clip(MaterialTheme.shapes.extraSmall)
            .a11yButton(a11y)
            .clickable(onClick = onClick)
            .padding(vertical = Neph.spacing.space1, horizontal = Neph.spacing.space1),
    )
}

// ───────────────────────── 共享弹窗 ─────────────────────────

@Composable
private fun ShareDialog(
    row: MemoryUi.Row,
    personas: List<Persona>,
    onDismiss: () -> Unit,
    onConfirm: (List<Long>, Boolean) -> Unit,
) {
    val candidates = personas.filter { it.id != row.m.owner }
    var sel by remember { mutableStateOf(setOf<Long>()) }
    var global by remember { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("共享这条记忆", style = Neph.type.h1) },
        text = {
            Column(
                Modifier.verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                Text(
                    "「${row.m.content.take(20)}${if (row.m.content.length > 20) "…" else ""}」",
                    style = Neph.type.body, color = Neph.colors.muted,
                )
                Text("选一个人格，或直接放开给全部人格。", style = Neph.type.label, color = Neph.colors.muted)
                Row(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    TextButton(onClick = { sel = candidates.map { it.id }.toSet(); global = false }) {
                        Text("全选", style = Neph.type.body)
                    }
                    TextButton(onClick = { sel = emptySet(); global = false }) { Text("清空", style = Neph.type.body) }
                }
                candidates.forEach { p ->
                    SettingsCheckboxRow(p.name, !global && p.id in sel,
                        { c -> sel = if (c) sel + p.id else sel - p.id }, enabled = !global)
                }
                SettingsCheckboxRow("全局（所有人格可见）", global, { global = it })
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val t = if (global) emptyList() else sel.toList()
                if (global || t.isNotEmpty()) onConfirm(t, global)
            }) { Text("确定") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
