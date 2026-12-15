package top.nephari.ui

import androidx.activity.compose.BackHandler
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.LocalIndication
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.Send
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Build
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Edit
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephModalBottomSheet as ModalBottomSheet
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import top.nephari.Prefs

// Single integrated composer (2026-11-28): retain the original shared callbacks.
// Empty -> voice; draft -> send; generating -> fixed stop, plus a secondary queue for drafts.
/** Primary action never loses STOP while generating. */
fun sendStateOf(hasText: Boolean, generating: Boolean): SendState = when {
    generating -> SendState.STOP
    hasText -> SendState.SEND
    else -> SendState.VOICE
}

/** Additional queue action; never replaces the fixed stop target. */
fun queueStateOf(hasText: Boolean, generating: Boolean): SendState? =
    if (hasText && generating) SendState.QUEUE else null

/** Shared primary/secondary action states. */
enum class SendState {
    /** 甲：空输入 ⇒ 灰、不可点 */
    DISABLED,

    /** 有字 ⇒ ↑ 发送 */
    SEND,

    /** 生成中 ⇒ ✕ 停止（红） */
    STOP,

    /** Secondary draft action while generating; does not interrupt generation. */
    QUEUE,

    /** Empty input -> voice. */
    VOICE,
}

/** ★ 内核：点发送键 ⇒ **按状态分发**（两种外壳共用这一处，别各写一份 ✗） */
internal fun dispatchKey(state: SendState, cb: InputBarKernel) {
    when (state) {
        SendState.SEND -> cb.onSend()
        SendState.STOP -> cb.onStop()
        SendState.QUEUE -> cb.onQueue()
        SendState.VOICE -> cb.onVoice()
        SendState.DISABLED -> Unit
    }
}

/**
 * ★ 内核：长按发送 = **不等回答直接发**（甲/乙共用这一个语义）
 *   · 有草稿才发；空输入 / 不可点 ⇒ 不动 ✓
 */
internal fun dispatchLong(state: SendState, cb: InputBarKernel) {
    if (state == SendState.SEND || state == SendState.QUEUE) cb.onLongSend()
}

/** Keep the integrated editor's original placeholder. */
fun placeholderOf(): String = "说点什么…（例：看看当前目录有什么）"

/** Beyond five lines, scroll internally instead of growing. */
fun maxLinesOf(): Int = 5

/** Persisted enter-key behavior; layout is no longer selectable. */
object InputBarUiState {
    var enterToSend: Boolean by mutableStateOf(
        runCatching { Prefs.enterToSend }.getOrDefault(false)
    )
        private set

    /** 设置页写：**持久化 + 生效态两个一起写**（抄主题那套 ✓，切开立刻生效、不用重启 ✓）
     *  ⚠️ 函数名**不能叫 `setEnterToSend`** —— 会跟 `var enterToSend` 的 setter 撞 JVM 签名（19:46 编译实测 ✗） */
    fun useEnterToSend(v: Boolean) {
        Prefs.enterToSend = v
        enterToSend = v
    }
}

/**
 * ★ 内核：两种外壳的**同一份入参**（壳不同、参数表相同 ⇒ 以后加功能只加一处 ✓）
 */
class InputBarKernel(
    /** 输入框里的文字（状态**上提**在 ChatScreen，这里不自己存） */
    val input: String,
    val onInput: (String) -> Unit,
    /** 正在生成（= 发送键要变 ✕ / ＋ 的那个「生成中」） */
    val generating: Boolean,
    /** 能力门控：主模型不能看图 ⇒ ＋ 置灰（**现有行为不许回退** ✓） */
    val canAttach: Boolean,
    /** 已选附件（null = 没有）—— 甲贴在卡内顶部、乙贴在输入框上方 */
    val attachName: String?,
    val attachHint: String,
    val onRemoveAttach: () -> Unit,
    val onPickImage: () -> Unit,
    /** ★★ r273（乙-70）：待发**文件**附件（＋文件选来的）—— 在输入行上方用 r240 附件条渲染；空 = 无 */
    val pendingFiles: List<PendingFile>,
    /** ★★ r273：撤掉某个待发文件（按落盘名） */
    val onRemoveFile: (String) -> Unit,
    /** ★★ r273：点 ⋯ 面板「＋文件」⇒ 系统文件选择器（**任意类型、可多选**） */
    val onPickFiles: () -> Unit,
    /** ★★ r274（P4）：点 ⋯ 面板「📁 工作区」⇒ 开**当前工作区文件管理页** */
    val onWorkspace: () -> Unit,
    val onSend: () -> Unit,
    val onLongSend: () -> Unit,
    val onStop: () -> Unit,
    val onQueue: () -> Unit,
    /** 语音：调系统 / 内置 ASR（`onVoiceClick` ⇒ toggleAsr）；麦克风被关或没授权时由调用方如实提示 */
    val onVoice: () -> Unit,
    /** ★ r250：模型标签 —— 显示在【状态行】与【弹出面板·模型行】；点面板那行即开同一个弹窗 ✓ */
    val modelLabel: String,
    val onModel: () -> Unit,
    /** ★★ r234（乙-45 · A5）：技能 —— 点开选择器（把正文插进输入框） */
    val onSkills: () -> Unit,
    val searchOn: Boolean,
    /** ★★ r250：搜索「能不能用」（= 配了搜索源）—— 与 [searchOn]（还要求输入非空）分开；**只用于显示**，✗ 不改动作语义 */
    val searchAvailable: Boolean,
    val onSearch: () -> Unit,
    /** ★★ r262（乙-69）：推理档 —— 状态行 / 面板显示的当前档文案（如「中」）；点面板那行开档位选择 ✓ */
    val reasoningLabel: String,
    /** ★★ r262：面板「推理」行的补充（如「会话覆盖」/「该端点不发参数」）—— ✗ 不假装已接 */
    val reasoningHint: String,
    val onReasoning: () -> Unit,
    /** ★ 如实提示（能力不可用 / 降级说明等）—— **不许静默** ✗；功能本身都已接实现，✗ 不再拿它当占位 */
    val onNotice: (String) -> Unit,
    val enterToSend: Boolean,
    // ==================== ★★ r278（P1 ＋面板 / P2 输入栏）新增入参（都有默认值 ⇒ 旧调用点零改动）====================
    /** ★ 拍摄：系统相机 Intent ⇒ 落当前工作区 */
    val onCapture: () -> Unit = {},
    /** ★ 语音会话：调现有 VoiceMode（r201）—— 从顶栏挪进面板 */
    val onVoiceSession: () -> Unit = {},
    /** ★ 定位：取一次粗定位 ⇒ 位置卡片 ＋ 给模型的位置消息 */
    val onLocation: () -> Unit = {},
    /** ★ 压缩：调现有压缩（含确认弹窗）—— 从顶栏挪进面板 */
    val onCompress: () -> Unit = {},
    /** ★ 导出：调现有导出（md/txt/json/长图 · 存到… · 复制）—— 从顶栏挪进面板 */
    val onExport: () -> Unit = {},
    /** ★ 压缩历史页（新） */
    val onCompressHistory: () -> Unit = {},
    /** ★★ 2026-12-05：这条会话自己的 system 提示词（空 = 跟人格/内置） */
    val onSessionPrompt: () -> Unit = {},
    /** ★ 终端页（沙盒 shell，新） */
    val onTerminal: () -> Unit = {},
    /** ★ 扩展管理页（新）＋角标 */
    val onExtensions: () -> Unit = {},
    val extensionBadge: Int = 0,
    /** ★ 面板底部常显的当前工作区路径（如 `/work`） */
    val workspacePath: String = "/work",
    /** ★ 输入栏左侧 🔍：选搜索源 */
    val onSearchPick: () -> Unit = {},
)

/** Sole layout and inline tool-panel controller. */
@Composable
fun InputBar(
    cb: InputBarKernel,
    modifier: Modifier = Modifier,
    /** Bottom-border overlay clipped to each shell's input card. */
    contextSlot: @Composable (Modifier) -> Unit = {},
    /** Read-only notices join A's scrollable content, never its pinned actions. */
    statusSlot: @Composable () -> Unit = {},
) {
    var panel by remember { mutableStateOf(false) }
    // ★★ 2026-12-06：全屏沉浸输入（⋯ 面板 →「全屏沉浸输入」）—— 草稿只活在弹窗里，不碰上层 input
    var fullscreen by remember { mutableStateOf(false) }
    val focus = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val imeBottom = WindowInsets.ime.getBottom(LocalDensity.current)
    val onToggle = {
        panel = !panel
        if (panel) { focus.clearFocus(); keyboard?.hide() }
    }
    val onEditorFocus = { panel = false }
    BackHandler(enabled = panel) { panel = false }
    BoxWithConstraints(modifier.fillMaxWidth()) {
        // The panel takes layout space, never a window/overlay. Wait for IME to leave.
        val panelHeight = minOf(280.dp, maxHeight / 2)
        Column(Modifier.fillMaxWidth()) {
            val shell = Modifier.weight(1f, fill = false)
            InputBarA(cb, shell, contextSlot, statusSlot, panel, onToggle, onEditorFocus)
            if (panel && imeBottom == 0) {
                ToolsPanel(
                    cb,
                    onClose = { panel = false },
                    onFullscreen = { fullscreen = true },
                    modifier = Modifier.height(panelHeight),
                )
            }
        }
    }
    // ★★ 全屏沉浸输入：撑满窗口（✗ 不是又一个底部面板）
    if (fullscreen) {
        FullscreenEditorDialog(
            initial = cb.input,
            onDismiss = { fullscreen = false },
            onApply = { text -> cb.onInput(text); fullscreen = false },
            onSend = { text -> cb.onInput(text); fullscreen = false; cb.onSend() },
        )
    }
}

// =====================================================================================
// ★★ r250（乙-61）：**输入栏布局重构** —— 由「一行平铺小药丸」改成「主次分离」
//
//   问题（真机 10S 量出来的，见台账）：窄屏 392.7dp 宽，一行硬塞「模型/技能/搜索/推理/＋文件」
//   ⇒ 只看得见「模型 + 技能 + 半截搜索」，「推理 / ＋文件」被挤到屏幕外（要横滑才见 = 用户找不到）。
//
//   新骨架（甲/乙**同一套**，只有输入框外观与发送键大小不同）：
//     ① 输入行：只留**最常用两键** —— 输入框 ＋【附件 ＋】＋【发送/停止】⇒ 一眼看得见 ✓
//     ② 工具行（输入框下方）：【状态文字（模型·搜索·推理·技能 当前档位）】＋【⋯ 入口】
//        · 状态文字**始终可见** ⇒ 收起来也知道当前选的是什么 ✓（作者要点）
//        · ⋯ 点开 = **弹出面板**（ModalBottomSheet：图标＋名称＋当前值），
//          四类（模型 / 搜索 / 推理 / 技能）都在里面（＋文件 / 语音 / 全屏沉浸输入 一并收纳）
//     ③ 点击区域 ≥48dp（⋯ 48dp · 发送键 40/52dp · 面板每行 ≥56dp）✓
// =====================================================================================
@Composable
private fun InputBarA(
    cb: InputBarKernel,
    modifier: Modifier = Modifier,
    contextSlot: @Composable (Modifier) -> Unit = {},
    statusSlot: @Composable () -> Unit = {},
    panel: Boolean,
    onToggle: () -> Unit,
    onEditorFocus: () -> Unit,
) {
    val state = sendStateOf(cb.input.isNotBlank(), cb.generating)
    val queueState = queueStateOf(cb.input.isNotBlank(), cb.generating)
    // ★★ r225（乙-35 · A14）：输入框 = 玻璃作用范围之一（少数元素）—— 关 ⇒ 原样（A13 半透明/纯色）
    GlassSurface(
        t = ThemeStore.current,
        shape = MaterialTheme.shapes.medium,
        // ★ 卡片外边距统一：横向 space3、纵向 space2（不再手写零散 dp）
        modifier = modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space3, vertical = Neph.spacing.space2),
        plainColor = Neph.colors.surface,
        plainBorder = Neph.colors.outline,
    ) {
        Box(Modifier.clip(MaterialTheme.shapes.medium)) {
        // ★ 卡内内容（状态行 / 附件条 / 输入框 / 按键行）统一以 space3 为横向基准
        Column(Modifier.padding(horizontal = Neph.spacing.space3, vertical = Neph.spacing.space2)) {
            // Only content scrolls. Column measures the fixed actions first, even with IME open.
            Column(
                Modifier.weight(1f, fill = false).fillMaxWidth()
                    .verticalScroll(rememberScrollState(), reverseScrolling = true),
            ) {
            statusSlot()
            // ① 附件缩略片（带 ✕）
            if (cb.attachName != null) {
                AttachStrip(cb.attachName, cb.attachHint, cb.onRemoveAttach)
                Spacer(Modifier.height(Neph.spacing.space2))
            }
            // ①b ★★ r273（乙-70）：待发**文件**附件 —— 复用 r240 附件条（图标＋文件名省略＋大小＋✕）
            if (cb.pendingFiles.isNotEmpty()) {
                PendingAttachStrip(cb.pendingFiles, cb.onRemoveFile)
                Spacer(Modifier.height(Neph.spacing.space2))
            }
            // ③ 输入独占卡内整行；操作仍在同一张卡内，不与草稿争夺窄屏宽度。
            ChatInputField(
                value = cb.input, onValueChange = cb.onInput,
                placeholder = placeholderOf(),
                maxLines = maxLinesOf(),
                enterToSend = cb.enterToSend,
                onEnterSend = cb.onSend,
                borderless = true,
                // Material3 输入框自带 space4（16dp）内边距；回退 space1 让草稿文字左沿
                // 与状态行 / 附件条 / 按键行同在 space3 一条竖线上（消除 28/16/24 的错位感）。
                modifier = Modifier.fillMaxWidth()
                    .offset(x = Neph.spacing.space3 - Neph.spacing.space4)
                    .onFocusChanged { if (it.isFocused) onEditorFocus() },
            )
            }
            // Stable actions remain outside the scrolling editor.
            Row(
                Modifier.fillMaxWidth(),
                // ★ 多个 48dp 按键不再紧贴：统一 space1 间隙
                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconKey(Icons.Default.Search, "搜索源", true, cb.onSearchPick)
                IconKey(IcBulb, "思考深度", true, cb.onReasoning)
                IconKey(if (panel) Icons.Default.Close else Icons.Default.Add, if (panel) "收起工具" else "添加与工具", true, onToggle)
                Spacer(Modifier.weight(1f))
                if (queueState != null) {
                    SendKeyButton(
                        state = queueState, size = 48.dp,
                        onClick = { dispatchKey(queueState, cb) },
                        onLongClick = { dispatchLong(queueState, cb) },
                    )
                }
                SendKeyButton(
                    state = state, size = 48.dp,
                    onClick = { dispatchKey(state, cb) },
                    onLongClick = { dispatchLong(state, cb) },
                )
            }

        }
        contextSlot(Modifier.matchParentSize())
        }
    }
}

// =====================================================================================
// ★★ r278（P1 · 作者正式术语「＋面板」）：输入栏「＋」弹出来的**宫格面板**
//   · **两页**（每页 2 行 × 4 列 = 8 格）；底部**页码点**；**可左右滑**切页（✗ 不靠“更多”按钮）
//   · 每格：大图标 ＋ 名字（在图标下面）；点一下办对应的事；无障碍走 `ui/A11y.kt`
//   · ★ 底部**常显当前工作区路径**；✗ 不改输入栏本体布局（沿用 ModalBottomSheet）
//   · ★ 图标一律**矢量**（`ui/NephIcons.kt` ＋ core 集），✗ 不用 emoji
// =====================================================================================

/** ＋面板 的一格 */
private data class AddCell(
    val icon: ImageVector,
    val name: String,
    val enabled: Boolean = true,
    val badge: Int = 0,
    val hint: String = "",
    val onClick: () -> Unit,
)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun AddPanel(cb: InputBarKernel, onClose: () -> Unit) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val pager = rememberPagerState(pageCount = { 2 })
    // 点一格 ⇒ 先收起面板再办事（✗ 面板压着要看的页 / 弹出的对话框）
    fun fire(f: () -> Unit) { onClose(); f() }
    val page1 = listOf(
        AddCell(IcPhoto, "照片", enabled = cb.canAttach) { fire(cb.onPickImage) },
        AddCell(IcCamera, "拍摄", enabled = cb.canAttach) { fire(cb.onCapture) },
        AddCell(IcAttach, "文件") { fire(cb.onPickFiles) },
        AddCell(IcMic, "语音") { fire(cb.onVoice) },
        AddCell(IcCall, "语音会话") { fire(cb.onVoiceSession) },
        AddCell(IcPlace, "定位") { fire(cb.onLocation) },
        AddCell(IcCompress, "压缩") { fire(cb.onCompress) },
        AddCell(IcUpload, "导出") { fire(cb.onExport) },
    )
    val page2 = listOf(
        AddCell(IcHistory, "压缩历史") { fire(cb.onCompressHistory) },
        AddCell(Icons.Default.Edit, "会话提示词") { fire(cb.onSessionPrompt) },
        AddCell(IcFolder, "工作区") { fire(cb.onWorkspace) },
        AddCell(IcTerminal, "终端") { fire(cb.onTerminal) },
        AddCell(IcExtension, "扩展管理", badge = cb.extensionBadge) { fire(cb.onExtensions) },
        AddCell(Icons.Default.Build, "技能") { fire(cb.onSkills) },
    )
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = sheetState,
        // 半透明浮层：沿用原透明度，使用 elevated 角色。
        containerColor = Neph.colors.surfaceElevated.copy(alpha = 0.96f),
    ) {
        Column(Modifier.fillMaxWidth().padding(bottom = Neph.spacing.space6)) {
            Text(
                "＋ 面板",
                style = Neph.type.h2,
                color = Neph.colors.text,
                modifier = Modifier.padding(start = Neph.spacing.space5, bottom = Neph.spacing.space1),
            )
            HorizontalPager(state = pager, modifier = Modifier.fillMaxWidth()) { page ->
                val cells = if (page == 0) page1 else page2
                Column(Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space2)) {
                    cells.chunked(4).forEach { row ->
                        Row(Modifier.fillMaxWidth()) {
                            row.forEach { c -> AddCellView(c, Modifier.weight(1f)) }
                            repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                        }
                    }
                }
            }
            // ── 页码点（当前页高亮）──
            Row(
                Modifier.fillMaxWidth().padding(top = Neph.spacing.space2),
                horizontalArrangement = Arrangement.Center,
            ) {
                repeat(2) { i ->
                    Box(
                        Modifier.padding(horizontal = Neph.spacing.space1)
                            .size(if (pager.currentPage == i) 9.dp else 7.dp)
                            .clip(CircleShape)
                            .background(
                                if (pager.currentPage == i) MaterialTheme.colorScheme.primary
                                else MaterialTheme.colorScheme.outlineVariant,
                            )
                            .a11yDecorative(),
                    )
                }
            }
            // ── 底部常显当前工作区路径 ──
            Row(
                Modifier.fillMaxWidth().padding(start = Neph.spacing.space4, end = Neph.spacing.space4, top = Neph.spacing.space3),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(
                    IcFolder, contentDescription = null,
                    modifier = Modifier.size(14.dp).a11yDecorative(),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.width(Neph.spacing.space2))
                Text(
                    "工作区 ${cb.workspacePath}",
                    style = Neph.type.label, color = Neph.colors.muted,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

/** ＋面板 的一格：大图标 ＋ 名字（在下面）＋ 可选角标；触达高度 ≥76dp；名字走语义 */
@Composable
private fun AddCellView(c: AddCell, modifier: Modifier = Modifier) {
    val ia = remember { MutableInteractionSource() }
    val tint = if (c.enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.outline
    Column(
        modifier
            .heightIn(min = 76.dp)
            .clip(MaterialTheme.shapes.large)
            .a11yButton((if (c.enabled) c.name else "${c.name}（不可用）") +
                (if (c.badge > 0) "，${c.badge} 项" else "") +
                (if (c.hint.isNotBlank()) "，${c.hint}" else ""))
            .clickable(interactionSource = ia, indication = LocalIndication.current, enabled = c.enabled) { c.onClick() }
            .padding(vertical = Neph.spacing.space2),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(Modifier.size(30.dp), contentAlignment = Alignment.Center) {
            Icon(c.icon, contentDescription = null, modifier = Modifier.size(24.dp), tint = tint)
            if (c.badge > 0) {
                Badge(
                    text = if (c.badge > 999) "999+" else "${c.badge}",
                    kind = BadgeKind.UNREAD,
                    modifier = Modifier.align(Alignment.TopEnd).a11yDecorative(),
                )
            }
        }
        Spacer(Modifier.height(Neph.spacing.space2))
        Text(
            c.name, style = Neph.type.body,
            color = if (c.enabled) Neph.colors.text else Neph.colors.faint,
        )
        if (c.hint.isNotBlank()) {
            // ★ 辅助文本只占一行：超长省略，禁止折成 4-6 行撑爆宫格（每格高度保持整齐）
            Text(
                c.hint, style = Neph.type.label, color = Neph.colors.muted,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
                modifier = Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space1),
            )
        }
    }
}

// =====================================================================================
// ★ 内核组件（两版外壳**共用**，别在壳里再实现一遍 ✗）
// =====================================================================================

/** ★ 内核：附件缩略片（图标 + 名字 + **✕ 可撤**）—— 甲贴卡内顶部、乙贴输入框上方，同一组件 */
@Composable
private fun AttachStrip(
    name: String,
    hint: String,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.border(1.dp, MaterialTheme.colorScheme.outlineVariant, MaterialTheme.shapes.medium),
        ) {
            Row(
                Modifier.padding(start = Neph.spacing.space2, end = Neph.spacing.space1, top = Neph.spacing.space1, bottom = Neph.spacing.space1),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // 一小块主色方块当「图」的记号（不引扩展图标包 —— 20 号规范只补核心集 ✓）
                // ★★ r239：纯装饰 ⇒ 读屏跳过
                Box(Modifier.size(14.dp).clip(MaterialTheme.shapes.extraSmall).a11yDecorative().background(MaterialTheme.colorScheme.primary.copy(alpha = 0.75f)))
                Spacer(Modifier.width(Neph.spacing.space2))
                Text(name, style = Neph.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.widthIn(max = 120.dp))
                Box(
                    // ★★ r239：✕ 只有 22dp ⇒ 补到 ≥48dp 触达（透明区，视觉不变）＋ 读得出名字
                    Modifier.size(48.dp).clip(CircleShape).a11yButton("移除附件").clickable { onRemove() },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        Icons.Default.Close, contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
        Spacer(Modifier.width(Neph.spacing.space2))
        Text(
            hint, style = Neph.type.label, color = Neph.colors.muted,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
        )
    }
}

/** Shared action rendering; normal actions have no persistent circular backing. */
@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun SendKeyButton(
    state: SendState,
    size: Dp,
    onClick: () -> Unit,
    onLongClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val bg = when (state) {
        SendState.STOP -> Neph.colors.danger
        else -> Color.Transparent // No permanent circular backing around the normal action.
    }
    val fg = when (state) {
        SendState.SEND -> Neph.colors.primary
        SendState.STOP -> ThemeColor.ensureContrast(Neph.colors.text, bg, 4.5).first
        SendState.QUEUE -> Neph.colors.accent
        SendState.VOICE -> Neph.colors.primary
        SendState.DISABLED -> Neph.colors.faint
    }
    val ia = remember { MutableInteractionSource() }
    Box(
        modifier
            .size(size.coerceAtLeast(48.dp))
            .clip(CircleShape)
            // ★★ r231（乙-42）：按下反馈（缩 0.97，150ms / 减少动画 ⇒ 不缩）
            .pressScale(ia)
            .background(bg)
            // ★★ r239（乙-50 · A10）：发送键是「变形金刚」——**每个状态都要读得出名字**
            //   （✗ 不念「按钮」；🎤 这个纯符号尤其要靠语义补）
            .a11yButton(sendKeyDesc(state))
            .combinedClickable(
                interactionSource = ia,
                indication = LocalIndication.current,
                enabled = state != SendState.DISABLED,
                onClick = onClick,
                onLongClick = onLongClick,
            ),
        contentAlignment = Alignment.Center,
    ) {
        // 名字一律由上面的 a11yButton 给 ⇒ 子图标 contentDescription=null（✗ 不重复念两遍）
        when (state) {
            SendState.SEND, SendState.DISABLED ->
                Icon(Icons.AutoMirrored.Filled.Send, contentDescription = null, tint = fg, modifier = Modifier.size(size / 2))
            SendState.STOP ->
                Icon(Icons.Default.Clear, contentDescription = null, tint = fg, modifier = Modifier.size(size / 2))
            SendState.QUEUE -> Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(IcQueue, contentDescription = null, tint = fg, modifier = Modifier.size(20.dp))
                Text("排队", style = Neph.type.label, color = fg)
            }
            SendState.VOICE ->
                Icon(IcMic, contentDescription = null, tint = fg, modifier = Modifier.size(size / 2))
        }
    }
}

/** ★★ r239：发送键「读得出名字」（随状态）—— 长按语义也在名字里交代清楚 */
private fun sendKeyDesc(state: SendState): String = when (state) {
    SendState.SEND -> "发送"
    SendState.STOP -> "停止生成"
    SendState.QUEUE -> "排队（不打断当前生成）"
    SendState.VOICE -> "语音输入"
    SendState.DISABLED -> "发送（无内容，不可用）"
}

/** ★ 内核：小图标键（甲外壳的 附件 / 语音） */
@Composable
private fun IconKey(
    icon: ImageVector,
    desc: String,
    enabled: Boolean,
    onClick: () -> Unit,
    glyph: String? = null,
) {
    val ia = remember { MutableInteractionSource() }
    Box(
        // ★★ r239：36dp → 48dp（触达 ≥48dp 标准；透明区不会撑大观感）
        Modifier.size(48.dp).clip(CircleShape).pressScale(ia)
            // ★★ r239：名字统一给在 Box 上（glyph 那条路原本只画 🎤 ⇒ 读屏念不出名字）
            .a11yButton(desc)
            .clickable(interactionSource = ia, indication = LocalIndication.current, enabled = enabled) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        if (glyph != null) {
            Text(glyph, fontSize = 15.sp) // token-audit: decorative glyph
        } else {
            Icon(
                icon, contentDescription = null, modifier = Modifier.size(20.dp),
                tint = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.outline,
            )
        }
    }
}

/**
 * ★ 内核：输入行（**自适应高度** + 占位 + **回车设置**）
 *   · `maxLines` 由 `maxLinesOf(style)` 给 ⇒ 超过就内部滚动（输入框不再长高 ✓）
 *   · 回车设置：开「回车即发」⇒ IME 那颗键是【发送】；关（默认）⇒ 是【换行】✓
 */
@Composable
private fun ChatInputField(
    value: String,
    onValueChange: (String) -> Unit,
    placeholder: String,
    maxLines: Int,
    enterToSend: Boolean,
    onEnterSend: () -> Unit,
    borderless: Boolean,
    modifier: Modifier = Modifier,
) {
    // 甲：卡内不要第二层框 ⇒ 容器/描边全透明；乙：白底圆角描边（颜色都从主题来，别写死 ✗）
    val colors = if (borderless) {
        OutlinedTextFieldDefaults.colors(
            focusedContainerColor = Color.Transparent,
            unfocusedContainerColor = Color.Transparent,
            focusedBorderColor = Color.Transparent,
            unfocusedBorderColor = Color.Transparent,
        )
    } else {
        OutlinedTextFieldDefaults.colors()
    }
    OutlinedTextField(
        value = value,
        onValueChange = onValueChange,
        modifier = modifier,
        textStyle = Neph.type.body,
        placeholder = { Text(placeholder, style = Neph.type.body, color = Neph.colors.faint, maxLines = 1, overflow = TextOverflow.Ellipsis) },
        maxLines = maxLines,
        shape = MaterialTheme.shapes.medium,
        colors = colors,
        keyboardOptions = KeyboardOptions(imeAction = if (enterToSend) ImeAction.Send else ImeAction.Default),
        keyboardActions = KeyboardActions(onSend = { onEnterSend() }),
    )
}

/**
 * ★★ r250 建 · r270 改：**工具状态行（两壳共用）** —— 左边「当前档位」**可点（折叠/展开）**，右边「⋯ 入口」点开弹面板。
 *   · r270：**默认收起 = 极简一条**（只报模型）；点一下展开成**完整档位**（模型 · 搜索 · 推理 · 技能）—— 选择**记住** ✓
 *   · 状态文字可横滑（窄屏也不会被压没）—— 整块作一次遍历单元（读屏一口气念完「当前档位」）
 *   · ⋯ 触达 48dp（无障碍标准 ✓）
 *   ★ 状态行**只报真实档位** —— ✗ 不许再出现「未接」这类占位（推理已是真档位 `reasoningLabel`）
 */
@Composable
private fun ToolStatusRow(cb: InputBarKernel, onOpen: () -> Unit) {
    // ★ r270：展开态 = 「持久化 + 生效态」两个一起写（同主题 / 输入框样式那套：点开立刻生效、退出重进还在 ✓）
    var expanded by remember {
        mutableStateOf(runCatching { Prefs.toolStatusExpanded }.getOrDefault(false))
    }
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Row(
            Modifier
                .weight(1f)
                .heightIn(min = 48.dp)
                .clip(MaterialTheme.shapes.small)
                .a11yRoleButton(state = if (expanded) "已展开" else "已收起")
                .clickable { expanded = !expanded; Prefs.toolStatusExpanded = expanded }
                .padding(vertical = Neph.spacing.space2, horizontal = Neph.spacing.space1),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (expanded) toolStatusTextFull(cb) else toolStatusTextMini(cb),
                style = Neph.type.label,
                color = Neph.colors.muted,
                maxLines = 1,
                modifier = Modifier
                    .weight(1f, fill = false)
                    .horizontalScroll(rememberScrollState())
                    .a11yTraversalGroup(),
            )
            Spacer(Modifier.width(Neph.spacing.space1))
            Text(
                if (expanded) "▾" else "▸",
                style = Neph.type.label,
                color = Neph.colors.muted,
                modifier = Modifier.a11yDecorative(),
            )
        }
        Spacer(Modifier.width(Neph.spacing.space2))
        MoreEntry(onOpen)
    }
}

/** ★★ r270：**收起态 = 极简一条**（只报模型 —— 一眼够用；要完整档位点一下展开 ✓） */
private fun toolStatusTextMini(cb: InputBarKernel): String = "模型 ${cb.modelLabel}"

/** ★★ r250：**展开态 = 完整档位**（**唯一拼这句的地方** —— 别处不许再拼一遍 ✗；✗ 不含任何「未接」） */
private fun toolStatusTextFull(cb: InputBarKernel): String =
    "模型 ${cb.modelLabel} ｜ 搜索 ${if (cb.searchAvailable) "可用" else "无源"} ｜ 推理 ${cb.reasoningLabel} ｜ 技能 库"

/** ★★ r250：⋯ 入口（48dp 触达；点开弹出面板 · 名字里带清它管什么） */
@Composable
private fun MoreEntry(onClick: () -> Unit) {
    val ia = remember { MutableInteractionSource() }
    Box(
        Modifier.size(48.dp).clip(CircleShape).pressScale(ia)
            .a11yButton("更多工具（模型 / 搜索 / 推理 / 技能）")
            .clickable(interactionSource = ia, indication = LocalIndication.current) { onClick() },
        contentAlignment = Alignment.Center,
    ) {
        Text("⋯", fontSize = 22.sp, color = MaterialTheme.colorScheme.onSurfaceVariant) // token-audit: decorative glyph
    }
}

/**
 * ★★ r250：**弹出面板（工具与档位）** —— 图标 ＋ 名称 ＋ 当前值；点哪行办哪件事。
 *   输入栏下方的有界宫格：参与 Scaffold bottomBar 测量，不遮住聊天内容。
 *   ★ 收起的四类（模型 / 搜索 / 推理 / 技能）在这里**都能选到**；另把「＋文件 / 语音 / 全屏沉浸输入」
 *     三个原先各自摆位的入口一并收进来 ⇒ 输入栏那一行才干净 ✓
 */
@Composable
private fun ToolsPanel(
    cb: InputBarKernel,
    onClose: () -> Unit,
    onFullscreen: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(modifier.fillMaxWidth(), color = Neph.colors.surface) {
        // Finite inline viewport; all existing groups and callbacks remain scrollable.
        Column(Modifier.fillMaxWidth()) {
        // ★ 顶部微弱分隔线：与输入卡划开一道边界（不抢视觉）
        HorizontalDivider(color = Neph.colors.outline.copy(alpha = 0.5f))
        Column(
            Modifier.fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(
                    start = Neph.spacing.space4,
                    end = Neph.spacing.space4,
                    top = Neph.spacing.space3,
                    bottom = Neph.spacing.space4,
                ),
        ) {
            // ★ 标题去掉额外 start 缩进 ⇒ 左沿与下方宫格容器严格对齐
            Text(
                "工具与档位",
                style = Neph.type.h2,
                color = Neph.colors.text,
                modifier = Modifier.padding(bottom = Neph.spacing.space2),
            )
            // ★★ r270：**分组 ＋ 组内可折叠**（常用组默认展开；「更多 / 实验」默认收起）—— 选择**记住** ✓
            //   · 甲「模型与能力」：模型 · 搜索 · 推理 · 技能（默认展开）
            var capCollapsed by remember {
                mutableStateOf(runCatching { Prefs.toolPanelCapCollapsed }.getOrDefault(false))
            }
            PanelGroup(
                "模型与能力",
                collapsed = capCollapsed,
                onToggle = { capCollapsed = !capCollapsed; Prefs.toolPanelCapCollapsed = capCollapsed },
            ) {
                ToolPanelRow("🔍", "搜索", if (cb.searchAvailable) "联网搜一下" else "未配置搜索源") { onClose(); cb.onSearch() }
                ToolPanelRow("💭", "推理", reasoningRowValue(cb)) { onClose(); cb.onReasoning() }
                ToolPanelRow("✨", "技能", "从技能库选取插入") { onClose(); cb.onSkills() }
            }
            //   · 乙「输入」：语音（**真功能**，默认展开）
            var inputCollapsed by remember {
                mutableStateOf(runCatching { Prefs.toolPanelInputCollapsed }.getOrDefault(false))
            }
            PanelGroup(
                "输入",
                collapsed = inputCollapsed,
                onToggle = { inputCollapsed = !inputCollapsed; Prefs.toolPanelInputCollapsed = inputCollapsed },
            ) {
                ToolPanelRow("📷", "照片", if (cb.canAttach) "从相册选择" else "当前模型不支持图片或正在生成", enabled = cb.canAttach) {
                    if (cb.canAttach) { onClose(); cb.onPickImage() }
                }
                ToolPanelRow("📷", "拍摄", if (cb.canAttach) "打开相机" else "当前模型不支持图片或正在生成", enabled = cb.canAttach) {
                    if (cb.canAttach) { onClose(); cb.onCapture() }
                }
                ToolPanelRow("🎤", "语音", "语音输入") { onClose(); cb.onVoice() }
                ToolPanelRow("☎", "语音会话", "打开语音会话") { onClose(); cb.onVoiceSession() }
                ToolPanelRow("⌖", "定位", "选择位置") { onClose(); cb.onLocation() }
                ToolPanelRow("📎", "文件", "从系统选择文件") { onClose(); cb.onPickFiles() }
                ToolPanelRow("📁", "工作区", cb.workspacePath) { onClose(); cb.onWorkspace() }
            }
            //   · 丙「更多 / 实验」：不常点、但都已接实现的一组（默认收起）—— ✗ 不再平铺占地方 ✓
            var moreExpanded by remember {
                mutableStateOf(runCatching { Prefs.toolPanelMoreExpanded }.getOrDefault(false))
            }
            PanelGroup(
                "更多 / 实验",
                collapsed = !moreExpanded,
                onToggle = { moreExpanded = !moreExpanded; Prefs.toolPanelMoreExpanded = moreExpanded },
            ) {
                ToolPanelRow("⇣", "压缩", "压缩或取消压缩历史") { onClose(); cb.onCompress() }
                ToolPanelRow("↗", "导出", "导出当前对话") { onClose(); cb.onExport() }
                ToolPanelRow("◷", "压缩历史", "查看压缩记录") { onClose(); cb.onCompressHistory() }
                ToolPanelRow("✎", "会话提示词", "只影响这条会话（空 = 跟人格）") { onClose(); cb.onSessionPrompt() }
                ToolPanelRow("⌘", "终端", "工作区终端") { onClose(); cb.onTerminal() }
                ToolPanelRow("🧩", "扩展管理", "${cb.extensionBadge} 项提醒") { onClose(); cb.onExtensions() }
                ToolPanelRow("⛶", "全屏沉浸输入", "宽屏畅写大段文本") { onClose(); onFullscreen() }
            }
        }
        }
    }
}

/**
 * ★★ r270：**面板分组（组标题 ＋ 组内可折叠）**
 *   · 组标题一行：箭头 ＋ 组名 ＋ 「已收起 / 已展开」；**点标题行**折叠 / 展开 ✓
 *   · 收起 = 组内若干行**不渲染**（✗ 不留空占位）⇒ 面板更短更清爽
 *   · 名字走**可见文字**（`a11yRoleButton`，✗ 不重复念）；箭头与状态字是装饰（`a11yDecorative`）
 */
@Composable
private fun PanelGroup(
    title: String,
    collapsed: Boolean,
    onToggle: () -> Unit,
    content: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier
                .fillMaxWidth()
                .heightIn(min = 48.dp)
                .clip(MaterialTheme.shapes.medium)
                .a11yRoleButton(state = if (collapsed) "已收起" else "已展开")
                .clickable { onToggle() }
                .padding(horizontal = Neph.spacing.space2),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                if (collapsed) "▸" else "▾",
                style = Neph.type.label, color = Neph.colors.muted,
                modifier = Modifier.a11yDecorative(),
            )
            Spacer(Modifier.width(Neph.spacing.space2))
            Text(
                title, style = Neph.type.bodyStrong,
                color = MaterialTheme.colorScheme.primary,
                modifier = Modifier.weight(1f),
            )
            Text(
                if (collapsed) "已收起" else "已展开",
                style = Neph.type.label, color = Neph.colors.muted,
                modifier = Modifier.a11yDecorative(),
            )
        }
        if (!collapsed) {
            Spacer(Modifier.height(Neph.spacing.space1))
            FlowRow(Modifier.fillMaxWidth(), maxItemsInEachRow = 4) { content() }
        }
        Spacer(Modifier.height(Neph.spacing.space1))
    }
}

/** ★★ r262（乙-69）：面板「推理」行的当前值 —— 档位 ＋ （来源/端点提示，如实） */
private fun reasoningRowValue(cb: InputBarKernel): String {
    val hint = cb.reasoningHint.trim()
    return if (hint.isEmpty()) cb.reasoningLabel else "${cb.reasoningLabel} · $hint"
}

/** ★★ r250：面板里的一行（图标 ＋ 名称 ＋ 当前值）；触达 ≥56dp；语义 role=Button（名字＝可见文字，不重复念） */
@Composable
private fun ToolPanelRow(glyph: String, name: String, value: String, enabled: Boolean = true, onClick: () -> Unit) {
    val icon = when (name) {
        "搜索" -> Icons.Default.Search
        "推理" -> IcBulb
        "技能" -> Icons.Default.Build
        "照片" -> IcPhoto
        "拍摄" -> IcCamera
        "语音" -> IcMic
        "语音会话" -> IcCall
        "定位" -> IcPlace
        "文件" -> IcAttach
        "工作区" -> IcFolder
        "压缩" -> IcCompress
        "导出" -> IcUpload
        "压缩历史" -> IcHistory
        "终端" -> IcTerminal
        "扩展管理" -> IcExtension
        "全屏沉浸输入" -> IcFullscreen
        else -> Icons.Default.Build
    }
    // Reuse the existing grid cell; keep the old current-value/hint in semantics.
    AddCellView(
        AddCell(icon, name, enabled = enabled, hint = value, onClick = onClick),
        Modifier.fillMaxWidth(0.25f).padding(horizontal = Neph.spacing.space1),
    )
}
