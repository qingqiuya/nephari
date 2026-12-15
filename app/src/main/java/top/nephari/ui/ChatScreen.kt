package top.nephari.ui

import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.selectable
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.export.SessionExport
import top.nephari.export.LongImage
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.Add
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.shape.CircleShape
import kotlin.math.roundToInt
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.Color
import top.nephari.ui.ThemeStore
import top.nephari.ui.ThemedBackdrop
import androidx.compose.material3.Icon
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import top.nephari.ui.NephAlertDialog as AlertDialog
import top.nephari.ui.NephDropdownMenu as DropdownMenu
import top.nephari.ui.NephModalBottomSheet as ModalBottomSheet
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.window.Dialog
import android.content.Context
import java.io.File
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import org.json.JSONArray
import top.nephari.AgentFgService
import top.nephari.data.ConversationRepo
import top.nephari.data.ROLE_ERROR
import top.nephari.data.StoredMsg
import top.nephari.data.errorTraceText
import top.nephari.data.forModel
import top.nephari.data.isErrorLike
import top.nephari.engine.AgentEngine
import top.nephari.engine.AgentEvent
import top.nephari.engine.ChatMsg
import top.nephari.engine.HistoryCompressor
import top.nephari.engine.ReasoningLevel
import top.nephari.engine.ReasoningWire
import top.nephari.engine.TitleGen
import top.nephari.speech.AsrController
import top.nephari.speech.AsrRouter
import top.nephari.speech.AsrState
import top.nephari.speech.AsrStatus
import top.nephari.speech.TtsManager
import top.nephari.speech.TtsRouter
import top.nephari.tools.ExecTool

/**
 * ★★ 2026-12-04：这一条是**谁**放进对话里的。
 *   · [USER]   = 用户自己说的（气泡，可编辑/重发/收藏）
 *   · [SYSTEM] = 引擎自动注入的（后台子任务回报）—— **必须画成系统提示**，✗ 不能伪装成用户说的话
 */
enum class ItemSource { USER, SYSTEM }

/** 列表里的一条 */
sealed class Item {
    // ★★ r232（乙-43）：`mid` = 该条消息在库里的 id（0 = 尚未落库/无 id ⇒ 不能收藏）
    data class User(
        val text: String, val imgPath: String? = null, val mid: Long = 0L,
        /** ★★ r240（乙-51 · A12）：附件文件名列表(JSON)；空 = 无 */
        val attachments: String? = null,
        /** ★★ r279（A1）：位置卡片（非 null ⇒ 这条渲染成位置卡片，✗ 不是普通气泡） */
        val loc: top.nephari.tools.LocationOnce.Card? = null,
        /** ★★ 2026-12-04：来源（用户 / 系统注入）—— 系统注入渲染成灰字提示条 */
        val source: ItemSource = ItemSource.USER,
    ) : Item()
    /** streaming=true 表示正在逐字上屏（增量拼接到这一条上） */
    data class Assistant(
        val text: String, val streaming: Boolean = false, val mid: Long = 0L,
        // ★★ r233（乙-44 · A2）：分支归属 —— parent = 回答的那条 user 消息（0 = 无）；
        //   branch = 第几号分支；branchCount/Active = 该 parent 的分支总数 / 当前选中（>1 才画切换器）
        val parent: Long = 0L, val branch: Int = 0,
        val branchCount: Int = 0, val branchActive: Int = 0,
        /** ★★ r240（乙-51 · A12）：思考段（reasoning_content）；空 = 无（⇒ 不画折叠区 ✗） */
        val reasoning: String? = null,
        /** ★ 2026-12-06：思考耗时（毫秒；0 = 未知/无）—— 折叠标题「思考了 X.X 秒」 */
        val thinkMs: Long = 0,
        /** ★★ r240：附件文件名列表(JSON)；空 = 无 */
        val attachments: String? = null,
    ) : Item()
    data class Tool(
        val name: String, val cmd: String, val result: ExecTool.Result?,
        /** ★★ r193（乙-2）：这次工具调用的 id（内联 ASK 卡按它认人；答案按它回填） */
        val callId: String? = null,
        /** ★★ r193（乙-2）：这张卡（非 null ⇒ 这条工具**渲染成内联 ASK 卡**，✗ 不是弹窗） */
        val ask: top.nephari.tools.AskBus.Ask? = null,
        /** ★★ r216（乙-25）：这张卡是否**展开**（默认收起 —— 一行药丸；✗ 别把长输出铺满屏幕） */
        val expanded: Boolean = false,
        /** ★★ r216（乙-25）：落库/发生时间（结果卡「出处标注 · 时间」用；0 = 未知） */
        val at: Long = 0L,
        /** ★★ r232（乙-43）：库里的消息 id（收藏用；0 = 无） */
        val mid: Long = 0L,
    ) : Item()
    data class Error(
        val text: String,
        /** ★★ 2026-12-06：库里的消息 id（0 = 没落库 ⇒ 没东西可删、不给「重试」） */
        val mid: Long = 0L,
        /** ★★ 2026-12-06：它属于哪一条 user 消息（重试要重跑的就是那一轮；0 = 不知道） */
        val parent: Long = 0L,
    ) : Item()
    /** ★ P3：用量小字（缓存命中率） */
    data class Usage(val text: String) : Item()
    /**
     * ★★ 2026-12-06：**这一轮工具调用到达上限**（[AgentEvent.TurnLimit]）—— 一行提示 ＋ 「继续」按钮。
     *   · ✗ 不落库：它不是对话（不是模型说的话），只是引擎的状态提示
     *   · 点「继续」⇒ 接着跑一段（`AgentSession.continueTurns`）：不新增用户消息、不清上下文
     *   · [turns] = 这一段的轮数上限（展示用：「已达 N 次」）
     */
    data class Limit(val turns: Int) : Item()
    /**
     * ★★ r237（乙-48 · A6）：**注入清单**（世界书命中 ＋ 记忆 ＋ 合计 token）——
     *   可观测：聊天里能看出本次注入了哪几条 ＋ 每条多少字/token（✗ 不许偷偷注入）。
     *   与「用量」同属小字条（灰字），只在开启注入时出现。
     */
    data class Info(val text: String) : Item()
    /**
     * ★★ r174：QQ 式**语音条**（★ 口径 09-27 00:43：**被朗读的助手消息 ⇒ 主体就是语音条**，
     *   正文折叠成「转文字」可展开）—— 数据里**存 `text`**（读的那段）
     */
    data class Voice(val text: String, val expanded: Boolean = false, val mid: Long = 0L) : Item()
}

/**
 * ★★ 2026-12-04：**`AgentEvent.AssistantReset` 的纯逻辑落点** —— 把「当前那条流式气泡」
 *   的正文/思考清空（断流重连后从头追加）。
 *
 * 为什么要抽成纯函数：这件事必须**可测**（叠加重复文本是用户一眼能看见的错），
 *   而整个聊天页是 Compose（单测里跑不了 UI）—— 把它独立出来就能直接单测
 *   （见 `app/src/test/java/top/nephari/ui/StreamResetTest.kt`）。
 *
 * 纪律：
 *   · ✗ 不新建气泡（真要新建的话，清空后的 delta 会变成两条）
 *   · ✗ 不碰库/`mid`/`parent`/`branch`（这一轮还没落库，也**没有**什么要落）
 *   · 没有流式气泡（比如重连发生在第一个字之前）⇒ 原样返回，✗ 不凭空造一条
 */
internal fun List<Item>.afterAssistantReset(): List<Item> {
    val idx = indexOfLast { it is Item.Assistant && it.streaming }
    if (idx < 0) return this
    val cur = this[idx] as Item.Assistant
    if (cur.text.isEmpty() && cur.reasoning.isNullOrEmpty()) return this   // 已经是空的：不动
    return toMutableList().apply { this[idx] = cur.copy(text = "", reasoning = null) }
}

/**
 * 会话页（Step 2：**消息即时落库 + 重开回读**）
 *   · 每条 user / assistant / tool 消息都写进 nephari.db
 *   · 工具结果带 cmd + exit/ms/timeout（tool_call / tool_result 的位置现在就留好）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreen(
    convId: Long,
    onBackToList: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenVoiceMode: () -> Unit = {},
    // ★★ r232（乙-43）：从收藏页跳来 ⇒ 定位到这条消息（null/0 = 普通进入，落到底）
    focusMsgId: Long? = null,
    /** ★★ 2026-10-17（B7）：进来时预填到输入框（定时提醒点开用；空 = 不填） */
    prefill: String = "",
    /**
     * ★★ 2026-12-06：**系统分享**进来的附件（已在盘上的文件名，落点跟手动附图同一处）。
     *   进来就挂进「待发附件条」—— ✗ 不自动发送，让人先看一眼、补一句话（分享入口不是语音助手）。
     */
    initialAttachments: List<String> = emptyList(),
    // ★★ r234（乙-45 · A5）：去【技能库】管理页（输入栏「技能」选择器底部的「管理技能库」）
    onOpenSkills: () -> Unit = {},
    // ★★ r274（P4）：去【工作区文件管理页】（⋯ 面板「📁 工作区」）
    onOpenWorkspace: () -> Unit = {},
    // ★★ r278（P1）：新页面入口（＋面板：终端 / 扩展管理 / 压缩历史）
    onOpenTerminal: () -> Unit = {},
    onOpenExtManager: () -> Unit = {},
    onOpenCompressHistory: () -> Unit = {},
) {
    val session = remember(convId) { AgentEngine.newSession(convId = convId) }
    // ★★ 2026-12-05：人格级正则（DISPLAY）—— 只改屏幕上的显示；落库 / 发送 / 导出都是原文。
    //   取一次就够（规则变了要重进会话，跟人格参数同一口径）。
    // ★★ 2026-12-05：会话级 system 提示词（非空 ⇒ 覆盖人格与内置；清空即恢复）
    var sysDialog by remember { mutableStateOf(false) }
    var sysText by remember(convId) { mutableStateOf("") }
    val displayRegexes = remember(convId) {
        runCatching {
            val pid = top.nephari.data.PersonaStore.activeId()
            top.nephari.data.PersonaStore.list().firstOrNull { it.id == pid }
                ?.let { top.nephari.data.PersonaStore.regexesOf(it) }
                ?.filter { it.scope == top.nephari.data.PersonaRegex.Scope.DISPLAY && it.enabled }
                .orEmpty()
        }.getOrElse { emptyList() }
    }
    // ★★ r274（P2 · 标未读）：进会话 ⇒ 自动清未读（幂等；返回列表重读即已读）
    LaunchedEffect(convId) { runCatching { ConversationRepo.markRead(convId) } }
    val items = remember(convId) { mutableStateListOf<Item>() }
    var input by remember { mutableStateOf(prefill) }
    var busy by remember { mutableStateOf(false) }
    // ★★ r218（乙-27）：等待期「阶段」—— **全部来自引擎事件**（在想/在跑工具/在写/完成）
    var stage by remember(convId) { mutableStateOf(GenStage.IDLE) }
    var stageTool by remember(convId) { mutableStateOf("") }
    // ★★ r218（乙-27 · 第 4 件）：对话样式（带头像气泡 / 原样）—— 可观察态 ⇒ 切开立刻生效
    val chatStyle = ChatUiState.style
    val personaAvatar = rememberActivePersonaAvatar()   // 助手 ⇒ 当前人格头像
    val userAvatar = rememberUserAvatar()               // 用户 ⇒ 档案头像（r210）
    // ★ 虫 D 粘底开关（提前声明：submit() 里要置 true，所以不能留在列表那一块里）
    //   true  = 我们主动跟到底 ✓　false = 用户在自己看历史，流式也别拽他 ✓
    //   ★★ r232（乙-43）：从收藏页跳来（focusMsgId>0）⇒ 初值就是 false（不粘底 —— 否则会把定位好的位置又拽到底）
    var stickToBottom by remember { mutableStateOf(focusMsgId == null || focusMsgId <= 0L) }
    // ★ G3 附图：待发的图（★ 只存**本地路径 + 已处理的 base64**；不预填、图片不落库）
    var pendingPath by remember(convId) { mutableStateOf<String?>(null) }
    var pendingB64 by remember(convId) { mutableStateOf<String?>(null) }
    // ★★ r273（乙-70）：待发的**文件附件**（＋文件选来的；已复制进私有目录、将落 attachments 列）
    var pendingFiles by remember(convId) { mutableStateOf<List<PendingFile>>(emptyList()) }
    var title by remember { mutableStateOf(ConversationRepo.title(convId)) }
    // ★ G2：这条会话的模型（会话级覆盖 → 主配置）—— 顶栏芯片显示 + 弹窗里改
    var convModelName by remember(convId) { mutableStateOf(top.nephari.Prefs.modelForConv(convId)) }
    var modelDialog by remember { mutableStateOf(false) }
    // ★★ r279（B5）：对话系统提示 sheet
    var sysPromptSheet by remember(convId) { mutableStateOf(false) }
    var titleTried by remember(convId) { mutableStateOf(false) }   // ★ 一条会话只自动命名一次
    // ★ 手动压缩入口（2026-09-25）：镜像 HistoryCompressor 的手动压态（它内部是普通 Set，非可观察）
    var compressForced by remember(convId) { mutableStateOf(HistoryCompressor.isForced(convId)) }
    var compressDialog by remember { mutableStateOf(false) }
    // ★ 上下文进度条刷新触发器（第一步 · 2026-09-25）：lastPromptTokens 是普通 @Volatile 字段
    //   （**不是 Compose 状态**）⇒ 收到 AgentEvent.Usage 时 +1，贴输入框上方那条才会重读 ✓（别删）
    var ctxTick by remember(convId) { mutableStateOf(0) }
    // ★★ r232（乙-43 · A3）：收藏 —— 本会话已收藏的 msg_id 集合（可在气泡上显示星标/切收藏）
    var favTick by remember(convId) { mutableStateOf(0) }
    val favIds = remember(convId, favTick) { top.nephari.data.FavoritesRepo.ids(convId) }
    // ★★ r233（乙-44 · A2）：分支 —— 当前这一轮的落库归属（重发/编辑重跑 ⇒ 新分支号）
    var curParent by remember(convId) { mutableStateOf(0L) }
    var curBranch by remember(convId) { mutableStateOf(0) }
    // 编辑弹窗目标（消息 id to 原文）；null = 没在编辑
    var editTarget by remember(convId) { mutableStateOf<Pair<Long, String>?>(null) }
    // 分支切换触发器（切一条 ⇒ +1 ⇒ 重读 items）
    var branchTick by remember(convId) { mutableStateOf(0) }
    // ★★ 2026-12-06：失败痕迹的「重试」正在跑（点一下就把按钮变灰，✗ 不让连点按出两轮）
    var retryBusy by remember(convId) { mutableStateOf(false) }
    // ★★ r232：从收藏页跳过来 ⇒ 高亮那条（1.6s 后自收，✗ 不常驻）
    var highlightMid by remember(convId, focusMsgId) { mutableStateOf(focusMsgId ?: 0L) }
    LaunchedEffect(highlightMid) {
        if (highlightMid != 0L) { kotlinx.coroutines.delay(1600); highlightMid = 0L }
    }
    // ★★ 输入框（作者 2026-09-25 19:34 定）：样式 / 回车设置**都读可观察态**
    //   ⇒ 设置 → 个性化 里切完，回聊天页**立刻重组生效**，不用重启 ✓（同主题那套）
    val enterToSend = InputBarUiState.enterToSend
    // ★★ r262（乙-69）：本会话推理档（会话覆盖 → 全局默认）＋ 档位选择弹窗
    var reasoningId by remember(convId) { mutableStateOf(top.nephari.Prefs.reasoningForConv(convId)) }
    // ★★ r278（P2）：思考深度 ⇒ **滑杆 sheet**（作者 20:23/20:26/20:34）取代旧的列表单选框
    var reasoningSheet by remember(convId) { mutableStateOf(false) }
    // ★ 2026-12-06：本轮思考开始时间（第一条 ReasoningChunk 记下；首字/定稿时算耗时）
    var thinkStartAt by remember { mutableStateOf(0L) }
    // ★★ r278（P2）：搜索源选择 sheet（输入栏左侧 🔍）
    var searchSheet by remember(convId) { mutableStateOf(false) }
    // ★★ r278（P2）：当前会话模型所属**连接**的余额（拉不到 ⇒ null ⇒ **完全不显示**，✗ 不留空位/✗ 不显假数）
    var balance by remember(convId) { mutableStateOf<String?>(null) }
    // ★★ 「发送 - 停止 - 排队」那套状态机在 `ui/InputBar.kt`（**唯一一份**）；
    //   这里只存两件属于会话的东西：这一轮的 Job（好让它能被「停止」取消）+ 排队草稿
    var sendJob by remember(convId) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val sendQueue = remember(convId) { mutableStateListOf<String>() }
    // ★★ 2026-12-04：异步子任务（delegate）—— 已提示过的任务（不重复弹）+ “链路到顶”只告知一次
    val delegateHinted = remember(convId) { mutableSetOf<String>() }
    var wakeLimitNotified by remember(convId) { mutableStateOf(false) }
    val snackbarHostState = remember { SnackbarHostState() }

    val events = remember(convId) { Channel<AgentEvent>(Channel.UNLIMITED) }
    val scope = rememberCoroutineScope()
    val ctx = androidx.compose.ui.platform.LocalContext.current   // ★ 提前声明（下面 picker 要用）
    // ★★ 2026-12-06：分享进来的附件 ⇒ 挂进「待发附件条」（只挂一次：来回切页 / 重组不重复挂）
    //   · 文件已经在盘上（MainActivity 那边复制完才跳过来）⇒ 这里只按名找回来，✗ 不再拷贝
    //   · 找不到的（被清理了 / 名字对不上）⇒ 跳过，✗ 不崩、✗ 不占位
    val shareFilesTaken = remember(convId) { mutableStateOf(false) }
    LaunchedEffect(convId, initialAttachments) {
        if (shareFilesTaken.value || initialAttachments.isEmpty()) return@LaunchedEffect
        shareFilesTaken.value = true
        val built = withContext(Dispatchers.IO) {
            pendingFilesOfNames(ctx.applicationContext, initialAttachments)
        }
        if (built.isNotEmpty()) {
            // ★★ 2026-12-06：分享进来的图片**优先走视觉通道**（和相册选图同一条：
            //   `ImagePrep.prep` → `pendingB64`），否则模型只能看到一个 `/work/x.jpg` 路径、根本看不见图。
            //   只接第一张（通道本身就只装一张），剩下的当普通附件。
            val pick = if (pendingB64 == null) built.firstOrNull { it.kind == "image" } else null
            val b64 = pick?.let {
                withContext(Dispatchers.IO) { runCatching { top.nephari.engine.ImagePrep.prep(it.path) }.getOrNull() }
            }
            if (pick != null && !b64.isNullOrBlank()) {
                pendingPath = pick.path
                pendingB64 = b64
                pendingFiles = pendingFiles + built.filter { it !== pick }
            } else {
                pendingFiles = pendingFiles + built
            }
        }
    }
    // ★★ r318：进来看这条会话 ⇒ 把"答完了"的通知收掉（已经看到了就别留着）
    LaunchedEffect(convId) { runCatching { top.nephari.notif.ReplyNotify.cancel(ctx, convId) } }

    // ★★ r174：语音（ASR/TTS）
    //   · TTS 能力位：这台机器到底能不能出声（系统引擎有没有）—— **如实**，不许假装
    //   · ASR 控制器：照口述（开始/停止）；转写直接进输入框（**不弹浮层**）
    val ttsUi by TtsManager.ui.collectAsState()
    var ttsAvailable by remember(convId) { mutableStateOf<Boolean?>(null) }
    LaunchedEffect(convId) {
        ttsAvailable = runCatching { TtsRouter.available(ctx) }.getOrDefault(false)
    }
    var asrCtl by remember(convId) { mutableStateOf<AsrController?>(null) }
    var asrState by remember(convId) { mutableStateOf(AsrState()) }

    fun startAsr() {
        val c = asrCtl ?: AsrRouter.create(ctx).also { nc ->
            asrCtl = nc
            scope.launch { nc.state.collect { s -> asrState = s } }
        }
        c.start { t -> input = t }      // 转写直接进输入框
    }

    fun toggleAsr() {
        if (asrState.listening) asrCtl?.stop() else startAsr()
    }

    val micPerm = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) startAsr() else scope.launch {
            snackbarHostState.showSnackbar("没给麦克风权限 —— 语音输入要它；不给我也不会假装在听 ")
        }
    }

    // ★★ r229（乙-40 · A4）：导出会话 —— 顶栏「导出」→ 选格式 → **SAF 自选目录** / **复制到剪贴板**
    //   口径：★ 如实导出（工具调用/附件占位都在）；保存 ✗ 不写死路径；长图分块渲染 ✗ 不 OOM
    val clipboard = LocalClipboardManager.current
    var exportDialog by remember { mutableStateOf(false) }
    // ★★ r234（乙-45 · A5）：技能选择器（输入栏「技能」胶囊 ⇒ 弹出；选一条 ⇒ 正文插进输入框）
    var skillPicker by remember { mutableStateOf(false) }
    fun exportTextToUri(uri: android.net.Uri, fmt: SessionExport.Fmt) {
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val text = SessionExport.renderText(ctx, convId, fmt)
                    val b = text.toByteArray(Charsets.UTF_8)
                    ctx.contentResolver.openOutputStream(uri)?.use { SessionExport.writeTo(it, b) }
                        ?: return@runCatching "打不开目标文件"
                    "已导出 ${fmt.label} · ${b.size} B"
                }.getOrElse { "导出失败：${it.message}" }
            }
            snackbarHostState.showSnackbar(r)
        }
    }
    fun exportImageToTree(treeUri: android.net.Uri) {
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                runCatching {
                    val base = "${SessionExport.safeName(title)}-长图-${SessionExport.stamp()}"
                    var n = 0
                    val res = LongImage.render(ctx, convId) { idx, total, bmp ->
                        val nm = if (total == 1) "$base.png" else "$base-$idx.png"
                        val doc = android.provider.DocumentsContract.createDocument(
                            ctx.contentResolver, treeUri, "image/png", nm,
                        ) ?: throw IllegalStateException("建文档失败：$nm")
                        ctx.contentResolver.openOutputStream(doc)?.use {
                            bmp.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, it)
                        }
                        n++
                        0
                    }
                    if (res.ok) "已导出长图 ${res.width}×${res.height} · ${res.parts} 段 · $n 个文件" else "${res.line()}"
                }.getOrElse { "导出失败：${it.message}" }
            }
            snackbarHostState.showSnackbar(r)
        }
    }
    fun copyExport(fmt: SessionExport.Fmt) {
        scope.launch {
            val text = withContext(Dispatchers.IO) { runCatching { SessionExport.renderText(ctx, convId, fmt) }.getOrNull() }
            if (text == null) { snackbarHostState.showSnackbar("生成失败") ; return@launch }
            clipboard.setText(AnnotatedString(text))
            snackbarHostState.showSnackbar("已复制 ${fmt.label} 到剪贴板 · ${text.length} 字")
        }
    }
    val saveMd = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/markdown")) { uri -> if (uri != null) exportTextToUri(uri, SessionExport.Fmt.MD) }
    val saveTxt = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("text/plain")) { uri -> if (uri != null) exportTextToUri(uri, SessionExport.Fmt.TXT) }
    val saveJson = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/json")) { uri -> if (uri != null) exportTextToUri(uri, SessionExport.Fmt.JSON) }
    val saveImgTree = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocumentTree()) { treeUri -> if (treeUri != null) exportImageToTree(treeUri) }
    fun doSave(fmt: SessionExport.Fmt) {
        exportDialog = false
        when (fmt) {
            SessionExport.Fmt.MD -> saveMd.launch(SessionExport.suggestSingle(convId, fmt))
            SessionExport.Fmt.TXT -> saveTxt.launch(SessionExport.suggestSingle(convId, fmt))
            SessionExport.Fmt.JSON -> saveJson.launch(SessionExport.suggestSingle(convId, fmt))
        }
    }

    fun onVoiceClick() {
        // ★★ r256：权限声明页把「麦克风」的 App 侧开关关了 ⇒ 直接如实提示（✗ 不开录音、✗ 不假装在听）
        if (!top.nephari.tools.PermGate.recordingOn()) {
            scope.launch {
                snackbarHostState.showSnackbar("麦克风已在【设置 → 权限声明】里关闭（App 侧开关）—— 要语音输入先去打开 ")
            }
            return
        }
        val granted = ctx.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (granted) toggleAsr() else micPerm.launch(android.Manifest.permission.RECORD_AUDIO)
    }

    /**
     * ★★ r174（口径 09-27 00:43）：**要朗读一条消息** ⇒
     *   · 若能找到**与朗读文本一致**的助手消息 ⇒ **就地把它变成语音条**（主体=语音，正文折叠）
     *   · 否则 ⇒ 新挂一条语音条（也是语音消息形态）
     *   然后（按设置）自动播。**工具路径与「读一下」路径共用这一个**。
     */
    fun speakMessage(tRaw: String) {
        val t = tRaw.trim()
        if (t.isBlank()) return
        val idx = items.indexOfLast { it is Item.Assistant && it.text.trim() == t }
        // ★★ r232（乙-43）：变成语音条时**保留 mid**（否则星标/收藏就找不到这条了）
        if (idx >= 0) items[idx] = Item.Voice(t, mid = (items[idx] as Item.Assistant).mid) else items += Item.Voice(t)
        if (top.nephari.Prefs.ttsAutoPlay) TtsManager.play(ctx, "tts:" + t.hashCode(), t, autoPlay = true)
    }

    /**
     * ★★ r232（乙-43 · A3）：收藏 / 取消收藏一条消息 —— 直接落库（✗ 不放内存），完了刷一下 favIds。
     */
    fun toggleFav(mid: Long, role: String, text: String) {
        if (mid <= 0L) return
        val nowFav = top.nephari.data.FavoritesRepo.toggle(convId, mid, 0L, role, text)
        favTick++
        scope.launch { snackbarHostState.showSnackbar(if (nowFav) "已收藏 （会话列表右上「收藏」里看）" else "已取消收藏") }
    }

    // ★ r174：测试钩子（等价于「模型调了 text_to_speech」/「点了话筒」）—— 走的是同一条 UI 代码
    //   ⚡ 用 **持续订阅**（不是一次性消费）：聊天页先开、事件后到（广播驱动）也能收到
    LaunchedEffect(convId) {
        launch {
            top.nephari.speech.SpeechBus.speak.collect { t -> speakMessage(t) }
        }
        launch { top.nephari.speech.SpeechBus.asr.collect { onVoiceClick() } }
    }

    // ★★ r193（乙-2）：「ASK 卡」= **内联**在消息流里（跟工具调用**同一处、同一步**）——
    //   收到卡 ⇒ 挂到那次工具调用（按 callId）那一条上；✗ 不弹窗、✗ 不阻塞（用户可先继续聊）
    //   ★ 订阅期登记 HITL 就绪位 ⇒ 没它时 ask 不当普通工具执行（如实拒）
    LaunchedEffect(convId) {
        val release = top.nephari.tools.AskBus.retainUi()
        try {
            top.nephari.tools.AskBus.asks.collect { a ->
                if (a.convId != convId) return@collect
                val i = items.indexOfLast { it is Item.Tool && it.callId == a.callId }
                if (i >= 0) items[i] = (items[i] as Item.Tool).copy(ask = a)
                else items += Item.Tool(
                    if (a.kind == top.nephari.tools.AskBus.Kind.QUESTION) "local_ask" else a.action,
                    "", null, a.callId, a, at = System.currentTimeMillis(),
                )
            }
        } finally {
            release()
        }
    }

    DisposableEffect(convId) { onDispose { runCatching { asrCtl?.dispose() } } }

    // ★ ①（2026-09-25）：压缩模型 —— **本页只显示状态**（只读）
    //   （池子表先保底初始化，否则 refOf 读不到 ⇒ 状态会永远显示"未单独设"✗）
    top.nephari.data.ModelStore.ensureInit(ctx.applicationContext)
    val compressModelStatus = compressModelStatusText()
    val compressModelSet = top.nephari.data.ModelStore.refOf(top.nephari.data.SlotRole.COMPRESS) != null ||
        top.nephari.Prefs.modelOverride(top.nephari.ModelRole.COMPRESS).isNotBlank()

    // ★★ r278（P2）：顶栏副标题用 —— 人格 / 模型（供应商）＋ 余额所属连接
    val modelConn = remember(convId, convModelName) {
        runCatching {
            val id = top.nephari.Prefs.modelForConv(convId)
            top.nephari.data.ModelStore.connections().firstOrNull { c -> c.models.any { m -> m.modelId == id } }
        }.getOrNull()
    }
    val personaName = remember(convId) {
        runCatching { top.nephari.data.PersonaStore.active()?.name }.getOrNull()?.takeIf { it.isNotBlank() } ?: "（未定人格）"
    }
    val vendorName = remember(modelConn) {
        modelConn?.let { c ->
            when {
                c.vendor.isNotBlank() -> c.vendor
                c.vendorApi.isNotBlank() -> c.vendorApi
                c.name.isNotBlank() -> c.name
                else -> c.baseUrl
            }
        } ?: ""
    }
    // ★★ r279（B2）：副标题 = `人格 · 模型`（**供应商省掉** —— 浮层里看）。
    //   2026-12-05 布局规整：**不再拼成一整句** —— 拆成三段（人格 / 分隔符 / 模型），
    //   让「人格名先被压缩、模型名优先保住」（见顶栏），✗ 长人格名把模型名整条截掉。
    // ★★ 余额：只拉**当前会话用到的那个连接**；切换模型/连接 ⇒ 跟着变；没开或拉不到 ⇒ 消失
    LaunchedEffect(convId, convModelName) {
        balance = null
        val c = modelConn
        if (c != null && c.fetchBalance) {
            balance = withContext(Dispatchers.IO) {
                runCatching {
                    top.nephari.data.ModelStore.fetchBalance(c.baseUrl, c.apiKey, c.balancePath, c.balanceJsonPath).getOrNull()
                }.getOrNull()
            }?.takeIf { it.isNotBlank() }
        }
    }

    // ★★ r278（P1）：**拍摄** —— 系统相机 Intent（FileProvider 给可写 content URI）⇒ 落**当前工作区** ＋ 附件条
    var captureUri by remember { mutableStateOf<android.net.Uri?>(null) }
    val captureDir = remember { File(ctx.filesDir, "captures").apply { mkdirs() } }
    val captureLauncher = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        val u = captureUri
        if (!ok || u == null) {
            scope.launch { snackbarHostState.showSnackbar("已取消拍照") }
            return@rememberLauncherForActivityResult
        }
        scope.launch {
            val (added, notices) = withContext(Dispatchers.IO) {
                val work = runCatching { top.nephari.data.WorkspaceStore.rootOf(ExecTool.activeWorkspaceId()) }.getOrNull()
                if (work == null) emptyList<PendingFile>() to listOf("没有当前工作区 —— 拍的照片没落盘")
                else ingestPickedFiles(ctx.applicationContext, work, listOf(u), pendingFiles)
            }
            if (added.isNotEmpty()) pendingFiles = pendingFiles + added
            snackbarHostState.showSnackbar(notices.joinToString("\n").ifBlank { "已拍照并放进工作区" })
        }
    }
    fun launchCapture() {
        runCatching {
            val f = File(captureDir, "cap_${System.currentTimeMillis()}.jpg")
            f.createNewFile()
            val u = androidx.core.content.FileProvider.getUriForFile(ctx, "top.nephari.fileprovider", f)
            captureUri = u
            captureLauncher.launch(u)
        }.onFailure { e ->
            scope.launch { snackbarHostState.showSnackbar("拍照不可用：${e.message ?: e.javaClass.simpleName}（本机可能没相机 App）") }
        }
    }

    // ★ G3 附图入口（★ r275：改走**相册** Photo Picker）⇒ 落**附件目录** ⇒ 统一缩到最长边 1568·JPEG85
    val picker = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia(),
    ) { uri ->
        if (uri != null) {
            scope.launch(Dispatchers.IO) {
                val dst = java.io.File(
                    top.nephari.engine.ImagePrep.attachDir(ctx, convId),
                    "img_${System.currentTimeMillis()}.jpg",
                )
                val ok = runCatching {
                    ctx.contentResolver.openInputStream(uri)!!.use { ins ->
                        dst.outputStream().use { ins.copyTo(it) }
                    }
                    true
                }.getOrDefault(false)
                val b64 = if (ok) top.nephari.engine.ImagePrep.prep(dst.absolutePath) else null
                withContext(Dispatchers.Main) {
                    if (b64 == null) items += Item.Error("这张图读不了（不是图片？或没权限）")
                    else { pendingPath = dst.absolutePath; pendingB64 = b64 }
                }
            }
        }
    }

    // ★★ r273（乙-70）：＋文件入口 —— 系统文件选择器（**任意类型、可多选**）
    //   选中 ⇒ ★★ r274 放进【当前工作区】可写目录（✗ 不读进上下文）；新机回填沙盒路径
    //   ★★ r275（P7）：**大文件后台复制**（✗ 不卡 UI）＋ 进行中提示（可**取消**）＋ 成败如实报
    val fileCancel = remember(convId) { java.util.concurrent.atomic.AtomicBoolean(false) }
    val filePicker = rememberLauncherForActivityResult(
        ActivityResultContracts.OpenMultipleDocuments(),
    ) { uris ->
        if (uris.isNullOrEmpty()) return@rememberLauncherForActivityResult
        fileCancel.set(false)
        scope.launch {
            val existing = pendingFiles
            // 进行中提示（Indefinite）＋ 取消按钮 —— 完成/取消后收起
            val banner = launch {
                val r = snackbarHostState.showSnackbar(
                    "正在复制 ${uris.size} 个文件到工作区…（大文件后台进行，不卡界面）",
                    actionLabel = "取消",
                    duration = androidx.compose.material3.SnackbarDuration.Indefinite,
                )
                if (r == androidx.compose.material3.SnackbarResult.ActionPerformed) fileCancel.set(true)
            }
            val (added, notices) = withContext(Dispatchers.IO) {
                runCatching {
                    // ★★ r274：放进【当前工作区】的可写目录（host = 当前人格工作区 rootDir；沙盒内挂 /work）
                    val wsId = top.nephari.data.PersonaStore.active()?.workspaceId
                        ?: top.nephari.data.WorkspaceStore.ensureDefault(ctx)
                    val workRoot = top.nephari.data.WorkspaceStore.rootOf(wsId)
                        ?: top.nephari.data.WorkspaceStore.defaultWorkDir(ctx)
                    // ★★ r275（P7）：去掉 20MB 硬上限｜磁盘不够/一次太多 ⇒ 如实拒｜可取消
                    ingestPickedFiles(ctx, workRoot, uris, existing, isCancelled = { fileCancel.get() })
                }.getOrElse { emptyList<PendingFile>() to listOf("选择文件失败：" + (it.message ?: it.javaClass.simpleName)) }
            }
            banner.cancel()
            snackbarHostState.currentSnackbarData?.dismiss()
            if (added.isNotEmpty()) pendingFiles = pendingFiles + added
            if (notices.isNotEmpty()) snackbarHostState.showSnackbar(notices.joinToString("\n"))
        }
    }

    /**
     * 会话标题自动生成 （`ChatService.generateTitle`）
     *   · 只在标题还是默认值时跑一次（它：`title.isBlank()`）
     *   · 只喂最近 4 条、每条截 500 字（它：`takeLast(4)` + `summaryAsText(500)`）
     *   · 模型给出就用；**失败退回本地前 12 字**
     */
    suspend fun maybeAutoTitle() {
        if (titleTried) return
        if (ConversationRepo.title(convId) != top.nephari.data.Defaults.TITLE) return
        titleTried = true
        val t = withContext(Dispatchers.IO) {
            // ★★ 2026-12-06：**失败痕迹不进标题输入** —— 它只是“这一轮没跑成”，不是对话
            val history = forModel(ConversationRepo.messages(convId)).map { it.toChatMsg() }
            TitleGen.generate(history) ?: ConversationRepo.fallbackTitle(convId)
        }
        if (!t.isNullOrBlank()) {
            ConversationRepo.rename(convId, t)
            title = t
        }
    }

    // ---- 历史回读（关掉 App 再进来，内容还在）----
    // ★★ r233（乙-44 · A2）：**只读当前分支**（`messages()` 已按 branch_active 过滤）
    //   ＋ 带出分支情况（branchCount/Active）供气泡下的「◀ 1/2 ▶」用
    fun loadItems() {
        val states = runCatching { ConversationRepo.branchStates(convId) }.getOrDefault(emptyMap())
        items.clear()
        ConversationRepo.messages(convId).forEach { m ->
            // ★★ 2026-12-06：**失败痕迹 ⇒ 错误条**（新数据 role=error；老数据 assistant＋`⚠ ` 开头）
            //   ★ 显示前剥掉前缀（前缀只在渲染层加，✗ 不重复）· 带上 mid/parent ⇒ 「重试」才认得它
            if (isErrorLike(m.role, m.content)) {
                items += Item.Error(errorTraceText(m.content), mid = m.id, parent = m.parentId)
                return@forEach
            }
            when (m.role) {
                // ★★ r240（乙-51 · A12）：附件随消息回放（附件名列表在库里）
                // ★★ r279（A1）：位置卡片 ⇒ 从正文里的标记解出，重进 App 仍在（回放）
                "user" -> {
                    val loc = top.nephari.tools.LocationOnce.Card.decode(m.content)
                    // ★★ 2026-12-04：系统注入（后台子任务回报）⇒ 标成 SYSTEM，回读也**不画成用户气泡**
                    val sys = top.nephari.tools.DelegateWake.isSystemInjected(m.content)
                    items += Item.User(
                        if (loc != null) loc.modelText() else m.content,
                        mid = m.id, attachments = m.attachments, loc = loc,
                        source = if (sys) ItemSource.SYSTEM else ItemSource.USER,
                    )
                }
                // ★★ r240：带思考段而正文空（推理型模型）也照显 ⇒ 条件加 `|| reasoning`
                "assistant" -> if (m.content.isNotBlank() || !m.reasoning.isNullOrBlank()) {
                    val bi = states[m.parentId]
                    items += Item.Assistant(
                        m.content, mid = m.id, parent = m.parentId, branch = m.branch,
                        branchCount = bi?.count ?: 0, branchActive = bi?.active ?: 0,
                        reasoning = m.reasoning, attachments = m.attachments,
                    )
                }
                // ★ 2026-09-25：标题用**库里存的真名**（exec / usage / sandbox_status / compress_history …）
                //   老记录里 tool_name 就是当年硬编码的 "exec" ⇒ 原样显示 ✓（**不回填** ✓ 历史数据不动）
                "tool" -> items += Item.Tool(
                    m.toolName?.takeIf { it.isNotBlank() } ?: "exec",
                    m.cmd ?: "", restoreResult(m), m.toolCallId, at = m.at, mid = m.id,
                )
                else -> {}
            }
        }
    }
    LaunchedEffect(convId, branchTick) {
        // ★ 2026-12-05：角色卡的新会话先放开场白（只在「一条消息都没有」时；之后不再重复）。
        runCatching { top.nephari.data.RpGreeting.seed(convId) }
        loadItems()
    }

    /**
     * ★★ 2026-12-06：**接着跑**（工具轮次到上限后点「继续」）——
     *   · 把上一条 [Item.Limit] 先摘掉（再跑起来就不该还挂着「到上限」）
     *   · 调 `AgentSession.continueTurns`：✗ 不新增用户消息、✗ 不清上下文、✗ 不落库
     *   · 防连点：busy 时按钮已是灰的，这里再兜一道
     */
    fun continueRun() {
        if (busy) return
        items.removeAll { it is Item.Limit }
        busy = true
        stage = GenStage.THINKING; stageTool = ""
        AgentFgService.start(ctx)      // ★ 与 send 同一条：锁屏/切后台也不断
        sendJob = scope.launch(Dispatchers.IO) {
            runCatching { session.continueTurns { ev -> events.trySend(ev) } }
            withContext(Dispatchers.Main) {
                busy = false
                AgentFgService.stop(ctx)
                sendJob = null
                // ★ 等引擎事件队列排干（该落库的都落了）再重读：与重发那条同一口径
                kotlinx.coroutines.delay(250)
                loadItems()
                branchTick++
            }
        }
    }

    // 事件 → UI（主线程消费）+ 即时落库
    // ★★ r218（乙-27）：**同一个处理器**服务两个来源 —— ①真引擎 channel ②验收驱动总线（UiAnimBus）
    //   ⇒ 钩子驱动的事件走的**就是这条路**（同类型、同处理），✗ 不是旁路
    val handleEvent: suspend (AgentEvent) -> Unit = { e ->
        // ★ 阶段是「事实」：唯一映射处 stageOf（在想／在跑工具／在写／完成）
        stageOf(e)?.let { (s, tool) -> stage = s; stageTool = tool }
        when (e) {
            // ★★ r218（乙-27）：阶段已在上面由 stageOf 处理 ⇒ 这条不用再画什么
            is AgentEvent.Thinking -> {}
            // ★ 流式增量 → 拼到「正在上屏」那一条上（没有就新建一条）
            is AgentEvent.AssistantChunk -> {
                val last = items.lastOrNull()
                val firstOfThisTurn = !(last is Item.Assistant && last.streaming)
                if (!firstOfThisTurn) {
                    // ★★ r240（乙-51 · A12）：续上时**保留已收到的思考段**（✗ 别被覆盖丢掉）
                    items[items.size - 1] = (last as Item.Assistant).copy(text = last.text + e.delta, streaming = true)
                } else {
                    // ★ 2026-12-06：正文第一个字到达 = 思考结束 ⇒ 记下耗时（折叠标题用）
                    val tms = if (thinkStartAt > 0L) {
                        (System.currentTimeMillis() - thinkStartAt).also { thinkStartAt = 0L }
                    } else 0L
                    items += Item.Assistant(e.delta, true, thinkMs = tms)
                }
                // ★★ r218（乙-27）判据⑥：「首字上屏」时间（动画只是补间，✗ 不影响这一条）
                if (firstOfThisTurn && UiAnimBus.t0 > 0) {
                    android.util.Log.i("NephosAnim", "首字上屏 +${System.currentTimeMillis() - UiAnimBus.t0}ms")
                }
            }
            // ★★ r240（乙-51 · A12）：**思考段增量** → 拼到「正在上屏」那条的 reasoning（没有就新建一条）
            //   ⇒ 折叠区标题显「思考中…」、展开后内容**跟着出**（✗ 不是等本轮完才补）
            is AgentEvent.ReasoningChunk -> {
                if (thinkStartAt == 0L) thinkStartAt = System.currentTimeMillis()
                val last = items.lastOrNull()
                if (last is Item.Assistant && last.streaming) {
                    items[items.size - 1] = last.copy(reasoning = (last.reasoning ?: "") + e.delta)
                } else {
                    items += Item.Assistant("", true, reasoning = e.delta)
                }
            }
            // ★★ 2026-12-04：**断流重连** ⇒ 这一轮输出作废，把当前那条流式气泡清空、从头追加。
            //   ✗ 不新建气泡（否则会变成两条）· ✗ 不落库（还没完成，库根本还没这一条）
            is AgentEvent.AssistantReset -> {
                val reset = items.afterAssistantReset()
                if (reset !== items) {
                    items.clear()
                    items.addAll(reset)
                }
            }
            // ★ 本轮结束 → 定稿这一条（streaming=false）+ **只落库一次**
            is AgentEvent.AssistantDone -> {
                // ★★ r240：带思考段而正文空也算「有内容」⇒ ✗ 不丢
                if (e.fullText.isNotBlank() || e.reasoning.isNotBlank()) {
                    val idx = items.indexOfLast { it is Item.Assistant && it.streaming }
                    // ★★ r240：思考段一并保留（优先取本事件带的；流式累积的作回退）
                    val cur = items.getOrNull(idx) as? Item.Assistant
                    val rs = e.reasoning.ifBlank { cur?.reasoning ?: "" }
                    // ★ 2026-12-06：思考耗时 —— 正文一直没来的（全思考型）在定稿时补算
                    val tms = cur?.thinkMs?.takeIf { it > 0L } ?: if (thinkStartAt > 0L) {
                        (System.currentTimeMillis() - thinkStartAt).also { thinkStartAt = 0L }
                    } else 0L
                    if (idx >= 0) items[idx] = Item.Assistant(e.fullText, false, reasoning = rs.ifBlank { null }, thinkMs = tms)
                    else items += Item.Assistant(e.fullText, false, reasoning = rs.ifBlank { null }, thinkMs = tms)
                    // ★★ r232（乙-43）：落库拿回 id ⇒ 写回那条（才能长按收藏这一条）
                    // ★★ r233（乙-44 · A2）：带上 parent/branch（重发/编辑重跑 ⇒ 新分支）
                    // ★★ r240：思考段一并落库
                    val mid = ConversationRepo.append(
                        convId, ChatMsg(role = "assistant", content = e.fullText),
                        parentId = curParent, branch = curBranch,
                        reasoning = rs.ifBlank { null },
                        // ★★ r318：套餐线的原始 output items 一并落库（下一轮原样带回）
                        responseItemsJson = if (e.items.isEmpty()) null else org.json.JSONArray(e.items).toString(),
                    )
                    val at = items.indexOfLast { it is Item.Assistant && !it.streaming && it.mid == 0L && it.text == e.fullText }
                    if (at >= 0) items[at] = (items[at] as Item.Assistant).copy(mid = mid, parent = curParent, branch = curBranch)
                    // ★★ r218（乙-27）判据⑥：「完成」时间（同上一—— 动画不拖它）
                    if (UiAnimBus.t0 > 0) {
                        android.util.Log.i("NephosAnim", "完成（定稿+落库） +${System.currentTimeMillis() - UiAnimBus.t0}ms")
                    }
                    // ★★ r318：**切后台/锁屏时答完了要喊一声**（正在看就不打扰）
                    if (!top.nephari.notif.AppVisibility.inForeground) {
                        runCatching {
                            top.nephari.notif.ReplyNotify.done(
                                ctx,
                                convId,
                                top.nephari.data.ConversationRepo.title(convId),
                                e.fullText,
                            )
                        }
                    }
                    maybeAutoTitle()          // ★ 回复收尾时生成会话标题（✗ 不在发消息时抢跑）
                }
            }
            // ★★ 2026-12-06：**这一段工具轮跑满了** —— ✗ 不落库（不是对话），只贴一条 + 「继续」。
            //   ▸ 阶段要手动收成 IDLE：stageOf 不认这个事件 ⇒ 不收的话会永远挂着「在想…」
            is AgentEvent.TurnLimit -> {
                stage = GenStage.IDLE; stageTool = ""
                items.removeAll { it is Item.Limit }   // ★ 旧的先摘（连点两次不许叠两条）
                items += Item.Limit(e.turns)
            }
            is AgentEvent.ToolStarted -> items += Item.Tool(e.name, e.cmd, null, e.callId, at = System.currentTimeMillis())
            is AgentEvent.ToolFinished -> {
                val r = e.result
                // ★★ r193（乙-2）：按 **callId** 认那一条（内联卡那条也得能被续跑后的 ToolFinished 对上）
                val idx = items.indexOfLast {
                    it is Item.Tool && (if (e.callId != null) it.callId == e.callId else it.result == null && it.ask == null)
                }
                if (idx >= 0) {
                    val t = items[idx] as Item.Tool
                    items[idx] = t.copy(name = e.name, cmd = r.cmd, result = r)
                } else items += Item.Tool(e.name, r.cmd, r, e.callId, at = System.currentTimeMillis())
                // ★★ r232（乙-43）：工具结果也落库拿 id，写回那条（工具卡也能收藏）
                val tmid = ConversationRepo.appendTool(
                    convId, e.name, r.cmd, r.output,
                    status = JSONObject().put("exit", r.exitCode).put("ms", r.ms).put("timeout", r.timedOut).toString(),
                    callId = e.callId, parentId = curParent, branch = curBranch,
                )
                val tidx = items.indexOfLast { it is Item.Tool && it.mid == 0L && it.callId == e.callId && it.result != null }
                if (tidx >= 0) items[tidx] = (items[tidx] as Item.Tool).copy(mid = tmid)
            }
            // ★★ r193（乙-2）：内联卡「答了 / 跳过了」⇒ 该工具的输出已**回填** ⇒ 收卡→变成普通工具卡
            is AgentEvent.AskResolved -> {
                val idx = items.indexOfLast { it is Item.Tool && it.callId == e.callId }
                if (idx >= 0) {
                    val t = items[idx] as Item.Tool
                    items[idx] = t.copy(ask = null, result = ExecTool.Result(t.cmd, 0, e.output, false, 0))
                }
            }
            // ★ 上下文进度条（第一步）：usage 一到就 +1 ⇒ 贴输入框上方那条重读一次 ✓
            is AgentEvent.Usage -> { items += Item.Usage(e.summary); ctxTick++ }
            // ★★ r237（乙-48 · A6）：本轮注入清单（世界书命中 ＋ 记忆 ＋ 合计 token）—— ✗ 不偷偷注入
            is AgentEvent.Context -> items += Item.Info(e.text)
            // ★★ r262（乙-69）：引擎的如实提示（如「端点不吃推理参数」）—— 灰字小条，✗ 不静默
            is AgentEvent.Notice -> items += Item.Info("💭 ${e.text}")
            // ★★ r174：模型调了朗读 ⇒ 那条助手消息**变成语音条**（按需出现），开了自动播就播
            is AgentEvent.Speak -> speakMessage(e.text)
            // ★★ 2026-12-04：**按了停止**（引擎那边已把请求真断掉）——
            //   只**复位界面状态**：✗ 不落库、✗ 不追加 Item.Error、✗ 不改会话摘要、✗ 不弹错误；
            //   并把这一轮**未完成的流式气泡移除**（半截内容连“已取消”字样都不留）——
            //   与 [AgentEvent.Failed] 分支同位对齐，但语义完全不同（那个是真失败，要如实留痕）。
            is AgentEvent.Cancelled -> {
                // ★ 只有**没有新一轮在跑**时才动手：`stopGen()` 会立刻把排队的那条发出去（`sendJob` 已换成新的），
                //   这时老一轮的取消事件迟到 —— ✗ 不能把新一轮的 busy/气泡/前台通知也一起收掉。
                if (sendJob == null) {
                    // ★ 用 indexOfLast 而不是“只看最后一条”：取消往往落在流式中途，
                    //   气泡之后可能已经跟上别的条目（工具卡/提示条）
                    val idx = items.indexOfLast { it is Item.Assistant && it.streaming }
                    if (idx >= 0) items.removeAt(idx)
                    busy = false
                    // ★ 停止后不留「正在生成」的前台通知（stopGen 已调一次；这里兼容“从引擎事件才知道取消”的路）
                    AgentFgService.stop(ctx)
                    android.util.Log.i("NephosStream", "取消：已移除未完成气泡，不落库、不留错误条")
                } else {
                    android.util.Log.i("NephosStream", "取消：新一轮已在跑 ⇒ 界面/通知都归新一轮管，这里不动")
                }
            }
            is AgentEvent.Failed -> {
                // ★★ 2026-12-06：**失败痕迹用独立的 role 落库**（✗ 不再冒充 assistant 说过的话）
                //   · 正文不带 `⚠ ` 前缀（前缀只在界面渲染时加）
                //   · 它不是对话 ⇒ 所有「把库里消息喂模型」的链路都滤掉它（见 ConversationRepo.forModel）
                val emid = ConversationRepo.append(
                    convId, ChatMsg(role = ROLE_ERROR, content = e.message),
                    parentId = curParent, branch = curBranch,
                )
                items += Item.Error(e.message, mid = emid, parent = curParent)
            }
        }
    }
    // ★ 真引擎事件（会话 channel）
    LaunchedEffect(convId) { for (e in events) handleEvent(e) }
    // ★★ r218（乙-27）：验收驱动总线（钩子合成的、真渲染同一条路；无模型也能截图验等待期/流式）
    LaunchedEffect(convId) { UiAnimBus.events.collect { handleEvent(it) } }
    // ★ 阶段「完成」短暂显示后自收（✗ 不一直挂着）
    LaunchedEffect(stage) {
        if (stage == GenStage.DONE) { kotlinx.coroutines.delay(800); stage = GenStage.IDLE }
    }

    /**
     * ★ 搜索键（作者 21:23）：用**当前启用的那家**搜输入框里这句话，
     *   结果作为一条消息进对话（**带来源**，来源/形态由 WebSearch 标）。
     *   没启用任何一家时按钮置灰（配合"默认不启用"）。
     */
    fun runSearch() {
        val q = input.trim()
        if (q.isBlank() || busy) return
        busy = true
        val qmid = ConversationRepo.append(convId, ChatMsg(role = "user", content = "（搜索）$q"))
        curParent = qmid; curBranch = 0
        items += Item.User("（搜索）$q", mid = qmid)
        scope.launch {
            val res = withContext(Dispatchers.IO) { runCatching { top.nephari.tools.WebSearch.run(q) } }
            val out = res.getOrNull()
            val err = res.exceptionOrNull()
            if (out != null) {
                val amid = ConversationRepo.append(convId, ChatMsg(role = "assistant", content = out))
                items += Item.Assistant(out, false, amid)
            } else {
                // ★★ 2026-12-06：搜索失败也是**失败痕迹**（role=error、正文不带 `⚠ `）——
                //   ✗ 不再写成 `assistant: ⚠ 搜索异常…`（那会被当成助手说过的话发回给模型）
                val msg = "搜索异常：" + (err?.message ?: err?.javaClass?.simpleName ?: "未知")
                // ★ parentId = 0：搜索不是“模型那一轮”，重试重跑它没意义 ⇒ 只留痕（不给重试按钮）
                val emid = ConversationRepo.append(convId, ChatMsg(role = ROLE_ERROR, content = msg))
                items += Item.Error(msg, mid = emid)
            }
            busy = false
        }
    }

    // ★ Kotlin **局部函数不许前向引用**（19:44 编译实测坐实 ✗）——「发一条」要在收尾时调「出队」，
    //   而「出队」又要调「发一条」⇒ 是个环。用这个**槽位**破环：先声明，doSend 声明之后再填实现 ✓
    //   （出队逻辑**只有一份**，就在下面那次赋值里 —— 别在别处再写一遍 ✗）
    var drain: () -> Unit = {}

    /**
     * ★★ 内核（UI 侧）：**真正把一条发出去** —— submit / 排队出队 / 长按 都走它，逻辑只有这一份 ✓
     *   （发送键的「发送-停止-排队」状态机在 `ui/InputBar.kt`；这里只管"发"这个动作）
     */
    fun doSend(text: String, img: String?, imgPath: String?, files: List<PendingFile> = emptyList()) {
        // ★ 虫 D（2026-09-25 12:45 作者定）：**自己发消息 = 主动动作** ⇒ 必定跟到底 ✓
        //   这跟「用户在上翻历史时被流式拽回来」是两回事：那是**被动**、必须不拽 ✗
        //   ⇒ 两条同时成立靠的就是这一个开关，**别把这行当 bug 删掉** ✗
        stickToBottom = true
        // ★★ 2026-12-04：用户说话了 ⇒ 自动唤醒链路计数归零（“自上次用户输入以来”的唯一重置点）
        top.nephari.tools.DelegateStore.resetChain(convId)
        wakeLimitNotified = false
        // ★★ r218（乙-27）：进入等待 ⇒ 阶段置「在想…」（引擎的 Thinking 事件随后会校正）
        stage = GenStage.THINKING; stageTool = ""
        // ★★ r273（乙-70）：附件名清单 = 图（若有）＋ 文件（若有）—— 落库 attachments 列（现有格式，✗ 不改 schema）
        val names = mutableListOf<String>()
        imgPath?.let { names += File(it).name }
        files.forEach { names += it.name }
        val attachJson = if (names.isEmpty()) null else org.json.JSONArray(names).toString()
        val shown = when {
            img != null -> text.ifBlank { "（看这张图）" } + "\u3000[图]"
            files.isNotEmpty() -> text.ifBlank { "（见附件）" } + "\u3000[附件]"
            else -> text
        }
        // ★★ r232（乙-43）：先落库拿 id，再用带 id 的 Item 上屏（长按就能收藏这一条）
        // ★★ r240（乙-51 · A12）：附图 ⇒ 附件名一并落库（文件在 files/att/conv<id>/）⇒ 回放还看得到
        val mid = ConversationRepo.append(
            convId,
            ChatMsg(role = "user", content = if (img != null) text + "\u3000[图片]" else text),
            attachmentsJson = attachJson,
        )
        // ★★ r233（乙-44 · A2）：新一条 user ⇒ 它的回答落到 0 号（原始）分支
        curParent = mid; curBranch = 0
        items += Item.User(shown, imgPath, mid, attachments = attachJson)
        // ★ 不再本地立即改名：等回复收尾由模型生成（失败才退回本地截断）
        busy = true
        AgentFgService.start(ctx)      // ★ 前台服务：锁屏/切后台也不断
        // ★★ r274：把附件【沙盒内路径】回填给模型 —— 让它自己用 exec / 沙盒工具去读（✗ 不再把内容读进上下文）
        AttachExtra.reset()
        val engineText = buildWorkspaceAttachText(text, files) +
            // ★★ 2026-12-04：自动唤醒**关着**时，后台子任务的结果在**这一轮静默注入**
            //   （不打断、不单独烧钱；开关开着时走唤醒那条路，这里什么也不加）
            run {
                if (top.nephari.Prefs.autoWakeOnDelegate) ""
                else {
                    val pending = top.nephari.tools.DelegateStore.drainFinished(convId)
                    if (pending.isEmpty()) ""
                    else "\n\n" + top.nephari.tools.DelegateWake.noticeFor(
                        pending.map { top.nephari.tools.DelegateWake.lineOf(it) },
                    )
                }
            }
        // ★ 2026-10-17：扫描版 PDF 顺手渲染出来的页（与用户自己选的图并列送给看图模型）
        val attachImgs = (img?.let { listOf(it) } ?: emptyList()) + AttachExtra.take()
        sendJob = scope.launch(Dispatchers.IO) {
            // ★ 带图 ⇒ 走 G3 回落链（引擎内部裁决：主模型 / 看图槽位 / 拦下）
            runCatching {
                session.send(
                    engineText.ifBlank { if (attachImgs.isNotEmpty()) "这些图里有什么？" else "（见附件）" },
                    attachImgs,
                ) { events.trySend(it) }
            }
            // ★ 回主线程收尾；**被「停止」取消时这里不跑**（busy 由 stopGen 复位 ✓）
            withContext(Dispatchers.Main) {
                busy = false
                AgentFgService.stop(ctx)
                sendJob = null
                drain()               // ★ 排队的那条：这轮说完就发（不打断、也不丢 ✓）
            }
        }
    }

    // ★★ r278（P1 · §2.5）：**定位** —— **取一次粗定位 ＋ 逆地理编码** ⇒ **位置卡片**反馈到会话（可回放/复制/删除）
    //   ★ 隐私口径（硬要求）：默认关 · 用一次取一次 · ✗ 后台持续定位 · ✗ 前台服务 · ✗ 自动上报 · 坐标/地名 ✗ 进日志
    //   ★★ r293（P2）：新增**兜底**（手动填地址 / 地图点选）—— ✗ 不依赖定位权限也能出卡片
    var showOverview by remember { mutableStateOf(false) }
    var locBusy by remember { mutableStateOf(false) }
    var locChooser by remember { mutableStateOf(false) }
    var locManual by remember { mutableStateOf(false) }
    var locMap by remember { mutableStateOf(false) }
    /** 把一张卡片发出去（三条路——自动定位/手填/地图点选——共用） */
    fun emitCard(card: top.nephari.tools.LocationOnce.Card) {
        // ★★ r279（A1）：**落库的正文带标记**（回放用）⇒ 上屏渲染成卡片；给模型的文本不带标记
        val mid = ConversationRepo.append(convId, ChatMsg(role = "user", content = card.encode()))
        curParent = mid; curBranch = 0
        items += Item.User(card.modelText(), mid = mid, loc = card)
        busy = true
        AgentFgService.start(ctx)
        sendJob = scope.launch(Dispatchers.IO) {
            runCatching { session.send(card.modelText()) { ev -> events.trySend(ev) } }
            withContext(Dispatchers.Main) {
                busy = false
                AgentFgService.stop(ctx)
                sendJob = null
                drain()
            }
        }
    }
    // ★★ 2026-11-27：对话概览（消息地图 + 压缩点）
    if (showOverview) {
        androidx.compose.ui.window.Dialog(
            onDismissRequest = { showOverview = false },
            properties = androidx.compose.ui.window.DialogProperties(usePlatformDefaultWidth = false),
        ) {
            OverviewScreen(
                convId = convId,
                title = items.filterIsInstance<Item.User>().firstOrNull()?.text,
                onBack = { showOverview = false },
            )
        }
    }

    // ★★ 2026-11-27：图表渲染失败 ⇒ 自动回灌一次（"最多再生成一次图"）
    //   · 不进库、不插一条用户气泡：直接把指令发给本会话（模型只看到这一轮，界面只多一条修正后的回答）
    //   · 一次失败的图只自动重画一次（ChartFailBus 里记着），再不行就等用户点卡片上的「重画」
    //   · 正在生成时不插队（busy 就丢回总线，等这轮结束？—— 简单起见直接忽略，避免打断正在写的回复）
    LaunchedEffect(convId) {
        ChartFailBus.reset()
        ChartFailBus.events.collect { req ->
            if (busy) return@collect
            val head = if (req.manual) "（用户点了重画）" else "（自动重画）"
            val instruction = buildString {
                append("你上一条里的图表（```").append(req.kind).append("）渲染失败了：")
                append(req.err).append("\n\n")
                append("请**只输出修正后的 ```").append(req.kind).append(" 围栏**，不要重复解释、不要重复之前的正文。") // 指令
                append("\n\n原代码：\n```").append(req.kind).append('\n')
                append(req.code.take(4000)).append("\n```")
            }
            android.util.Log.i("NephariChart", "$head 回灌图表修复请求：${req.err.take(80)}")
            busy = true
            AgentFgService.start(ctx)
            sendJob = scope.launch(Dispatchers.IO) {
                runCatching { session.send(instruction) { ev -> events.trySend(ev) } }
                withContext(Dispatchers.Main) {
                    busy = false
                    AgentFgService.stop(ctx)
                    sendJob = null
                    drain()
                }
            }
        }
    }

    fun doLocation() {
        if (locBusy) return
        locBusy = true
        scope.launch {
            val (card, err) = withContext(Dispatchers.IO) { top.nephari.tools.LocationOnce.takeCard(ctx.applicationContext) }
            locBusy = false
            if (card == null) {
                snackbarHostState.showSnackbar("定位失败：${err.ifBlank { "未知原因" }}（也可用「手动填地址 / 地图点选」兜底）")
                locChooser = true
                return@launch
            }
            emitCard(card)
        }
    }
    fun doManual(addr: String) {
        if (locBusy) return
        locBusy = true
        scope.launch {
            val (card, err) = withContext(Dispatchers.IO) { top.nephari.tools.LocationOnce.manualByAddress(ctx.applicationContext, addr) }
            locBusy = false
            if (card == null) { snackbarHostState.showSnackbar("手动地址失败：${err.ifBlank { "未知原因" }}"); return@launch }
            emitCard(card)
        }
    }
    fun doMap(lat: Double, lon: Double) {
        if (locBusy) return
        locBusy = true
        scope.launch {
            val (card, err) = withContext(Dispatchers.IO) { top.nephari.tools.LocationOnce.fromLatLon(ctx.applicationContext, lat, lon) }
            locBusy = false
            if (card == null) { snackbarHostState.showSnackbar("地图点选失败：${err.ifBlank { "未知原因" }}"); return@launch }
            emitCard(card)
        }
    }
    val locPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { _ -> doLocation() }
    fun locationClick() { locChooser = true }
    fun locationAuto() {
        val need = listOf(android.Manifest.permission.ACCESS_COARSE_LOCATION)
            .filter { ctx.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED }
        if (need.isEmpty()) doLocation() else locPermLauncher.launch(need.toTypedArray())
    }

    /** 点 ✕（STOP 态）：取消这一轮 —— UI 立刻停；**已排队的照发** ✓ */
    fun stopGen() {
        // ★★ 2026-12-04：**先断请求，再停 UI** ——
        //   `session.cancel()` 让引擎的取消闸置真 ⇒ 客户端每读一行就停、resp.close() 真的断 socket
        //   （否则只能等这一轮流完，钱照花）；随后 cancel 协程只负责“UI 不再上屏”。
        //   ★ 两句都要：只 cancel 协程 ⇒ 请求挂在后台继续跑（旧行为）；只 session.cancel() ⇒ 界面还挂着“在想…”。
        session.cancel()
        sendJob?.cancel()
        sendJob = null
        busy = false
        // ★★ 2026-12-04：**半截气泡当场清掉**（不等引擎那条 Cancelled 事件 —— 它可能迟到，
        //   而这时排队的那条马上就会开新气泡；等事件到再清就分不清是谁的气泡了）
        val stopIdx = items.indexOfLast { it is Item.Assistant && it.streaming }
        if (stopIdx >= 0) items.removeAt(stopIdx)
        // ★★ r218（乙-27）：停止 ⇒ 阶段收掉（✗ 不留个「在想…」挂着）
        stage = GenStage.IDLE; stageTool = ""
        AgentFgService.stop(ctx)
        scope.launch { snackbarHostState.showSnackbar("已停止生成 ") }
        drain()
    }

    // ★ 出队（**唯一一份**）：doSend / stopGen 都已声明 ⇒ 这里才填实现 ✓
    drain = {
        val next = sendQueue.removeFirstOrNull()
        if (next != null) doSend(next, null, null)
    }

    // ==================== ★★ 2026-12-04：异步子任务 ⇒ 跑完唤醒主模型 ====================

    /**
     * **唤醒入口**（链式循环的唯一开关）：子任务跑完且主会话空闲 ⇒ 自动跑一轮处理结果。
     *
     * 判据全在纯函数 [top.nephari.tools.DelegateWake.shouldWake] 里（单测直接打）：
     *   开着 `autoWakeOnDelegate` ＋ 本会话**不忙** ＋ 有未消费的结果 ＋ 该链路未到 20 轮上限。
     * 不唤醒的时候也**不静默**：每个任务弹一条灰字提示 + snackbar（✗ 不能让用户以为没跑）。
     *
     * ★ 幂等：结果被 [DelegateStore.drainFinished] 取走就标 consumed ⇒ 重复调用不会重复唤醒。
     */
    fun wakeOnDelegate() {
        if (convId <= 0) return
        val finished = top.nephari.tools.DelegateStore.peekFinished(convId)
        if (finished.isEmpty()) return
        val wakeCount = top.nephari.tools.DelegateStore.wakeCount(convId)
        val willWake = top.nephari.tools.DelegateWake.shouldWake(
            enabled = top.nephari.Prefs.autoWakeOnDelegate,
            busy = busy,
            wakeCount = wakeCount,
            finishedCount = finished.size,
        )
        if (!willWake) {
            // ① 没唤醒也**要看得见**（每个任务只提示一次）
            //   ★ 如果只是“会话正忙”，先不弹（本轮一结束 → LaunchedEffect(busy) 会接着处理）；
            //     不然“提示条 + 下一轮的注入条”会重复两次。
            val fresh = if (busy) emptyList() else finished.filter { it.taskId !in delegateHinted }
            if (fresh.isNotEmpty()) {
                fresh.forEach { delegateHinted += it.taskId }
                items += Item.Info(
                    top.nephari.tools.DelegateWake.hintFor(fresh.map { top.nephari.tools.DelegateWake.lineOf(it) })
                        .removePrefix(top.nephari.tools.DelegateWake.MARK + " · 子任务回报】").trim(),
                )
                val names = fresh.joinToString("、") { it.taskId }
                scope.launch { snackbarHostState.showSnackbar("子任务已结束：$names") }
                // ② 链路到顶：如实告知（只一次）—— 不猜、不偷偷继续
                if (!wakeLimitNotified && top.nephari.tools.DelegateWake.chainLimitReached(wakeCount)) {
                    wakeLimitNotified = true
                    items += Item.Info(top.nephari.tools.DelegateWake.chainLimitText())
                }
            }
            return
        }
        val taken = top.nephari.tools.DelegateStore.drainFinished(convId)
        if (taken.isEmpty()) return
        taken.forEach { delegateHinted += it.taskId }
        top.nephari.tools.DelegateStore.bumpWake(convId)
        val lines = taken.map { top.nephari.tools.DelegateWake.lineOf(it) }
        // ★ 展示用短文本（落库 ⇒ 回读也是系统提示条，不是用户气泡）；给模型的完整正文不截断
        val shown = top.nephari.tools.DelegateWake.hintFor(lines)
        val notice = top.nephari.tools.DelegateWake.noticeFor(lines)
        android.util.Log.i("NephosSubagent", "唤醒第 ${top.nephari.tools.DelegateStore.wakeCount(convId)} 轮：${lines.joinToString("、") { it.taskId }}")
        val mid = runCatching { ConversationRepo.append(convId, ChatMsg(role = "user", content = shown)) }.getOrDefault(0L)
        items += Item.User(shown, mid = mid, source = ItemSource.SYSTEM)
        curParent = mid; curBranch = 0
        // ★ 真正跑一轮（引擎侧 `sendInjected` 不把它当用户输入 ⇒ 不污染话题跟踪，也不重置链路计数）
        stickToBottom = true
        stage = GenStage.THINKING; stageTool = ""
        busy = true
        AgentFgService.start(ctx)
        sendJob = scope.launch(Dispatchers.IO) {
            runCatching { session.sendInjected(notice) { ev -> events.trySend(ev) } }
            withContext(Dispatchers.Main) {
                busy = false
                AgentFgService.stop(ctx)
                sendJob = null
                drain()
            }
        }
    }

    // ★ 观察者：① Store 任何状态变化（子任务跑完/被取消）② 每轮跑完 busy 变回 false
    //   ⇒ 两个入口都调同一个幂等判定（子任务在“忙”时没跑，就在本轮结束时补上唤醒）
    LaunchedEffect(convId) {
        top.nephari.tools.DelegateStore.tick.collect { wakeOnDelegate() }
    }
    LaunchedEffect(convId, busy) {
        if (!busy) wakeOnDelegate()
    }
    // ★ 会话切换 / 离开会话页：这个会话的未完成子任务一起取消（✗ 不让它在后台继续烧钱）
    DisposableEffect(convId) {
        onDispose {
            runCatching { top.nephari.tools.DelegateStore.cancelAllFor(convId) }
            // ★★ 2026-12-05：离开会话 ⇒ 该整理的会话记忆现在就整理（人走了不会马上有新消息）
            runCatching { top.nephari.memory.ConsolidateScheduler.onConversationLeft(ctx, convId) }
        }
    }

    /** 点 ＋（QUEUE 态）：草稿进**队尾**，**不打断当前生成** ✓ */
    fun queueDraft() {
        val t = input.trim()
        if (t.isBlank()) return
        sendQueue.add(t)
        input = ""
        scope.launch { snackbarHostState.showSnackbar("已排队（第 ${sendQueue.size} 条）：这轮说完就发 ") }
    }

    /**
     * ★ 长按发送 = **不等回答直接发**（甲 / 乙**共用这一个语义** —— 长度按在发送键上）
     *   实现：**插到队首** ⇒ 当前这轮一结束就第一个发，不用再点一次、也不用等它回答完 ✓
     *   （不并发调引擎：引擎一轮一轮来 ⇒ 用"队首"保证「不等」，而不是"同时" ✓）
     */
    fun longSend() {
        val t = input.trim()
        if (t.isBlank()) return
        input = ""
        if (!busy) { doSend(t, null, null); return }
        sendQueue.add(0, t)
        scope.launch { snackbarHostState.showSnackbar("不等回答：已插到队首，这轮一结束就发 ") }
    }

    /** 点发送键（SEND 态）：正常发；**生成中 ⇒ 不打断**，排队 ✓ */
    fun submit() {
        val text = input.trim()
        val img = pendingB64
        val files = pendingFiles
        if (text.isEmpty() && img == null && files.isEmpty()) return
        if (busy) { queueDraft(); return }     // 生成中 ⇒ 排队（乙的 ＋ 也走这里 ✓）
        input = ""
        val path = pendingPath
        pendingPath = null; pendingB64 = null; pendingFiles = emptyList()
        doSend(text, img, path, files)
    }

    // ==================== ★★ r233（乙-44 · A2）：编辑 / 重发 / 分支 ====================

    /** 最后一条 user 消息的 mid（0 = 没有）—— 编辑/重发都作用在它上面
     *   ★★ 2026-12-04：**跳过系统注入**（后台子任务回报不是用户说的话 ⇒ 不能拿它当“最后一条用户消息”） */
    fun lastUserId(): Long =
        (items.lastOrNull { it is Item.User && it.source == ItemSource.USER } as? Item.User)?.mid ?: 0L

    /** 摘掉列表里 index 之后的条目（就地换分支时 UI 立即变；★ 库里旧回答不动 ⇒ 旧分支还在） */
    fun trimAfter(index: Int) {
        while (items.size > index + 1) items.removeAt(items.size - 1)
    }

    /** 重发/编辑重跑共用的收尾：busy/前台服务/跑完从库里重读（刷分支计数与选中态） */
    fun runTurn(block: suspend () -> Unit) {
        busy = true
        stage = GenStage.THINKING; stageTool = ""
        AgentFgService.start(ctx)
        sendJob = scope.launch(Dispatchers.IO) {
            runCatching { block() }
            withContext(Dispatchers.Main) {
                busy = false
                AgentFgService.stop(ctx)
                sendJob = null
                // ★ 等引擎事件队列排干（该落库的都落了）再重读，否则会漏掉刚出的一条
                kotlinx.coroutines.delay(250)
                loadItems()
                branchTick++
            }
        }
    }

    /**
     * ★★ r233（乙-44 · A2）：**重发**（重新生成最后一条回答）。
     *   · 旧回答 ✗ 不删 —— 它落在 0 号分支（库里原样保留）；新回答落新分支并切过去 ✓
     *   · 完成后气泡下出现「◀ n/N ▶」可左右切换（像 ChatGPT / Claude）
     */
    fun regenerateLast() {
        if (busy) { scope.launch { snackbarHostState.showSnackbar("正在生成中…等这轮完再重发") }; return }
        val uid = lastUserId()
        if (uid <= 0L) { scope.launch { snackbarHostState.showSnackbar("没有可重发的消息") }; return }
        val nb = ConversationRepo.nextBranch(convId, uid)
        curParent = uid; curBranch = nb
        runCatching { top.nephari.data.BranchRepo.setActive(convId, uid, nb) }
        val ui = items.indexOfFirst { it is Item.User && it.mid == uid }
        if (ui >= 0) trimAfter(ui)
        runTurn { session.regenerate { ev -> events.trySend(ev) } }
        scope.launch { snackbarHostState.showSnackbar("重发中…旧回答已保留为分支（跑完可 ◀ ▶ 切换）") }
    }

    /** 打开编辑弹窗（只给最后一条 user 消息） */
    fun startEdit(mid: Long, text: String) { editTarget = mid to text }

    /**
     * ★★ 2026-12-06：**重试这一轮**（点错误条上的「重试」走这里）。
     *
     * 三步：
     *   ① 把这条**失败痕迹**从库里删掉 —— 它不是对话，成功了就不该留在历史里；
     *   ② 从界面摘掉它；
     *   ③ 重跑**那一轮**，✗ 不新增 user 消息（那条早就在库里、也在引擎上下文里了）。
     *
     * ★ 第③ 步复用 [regenerateLast]：旧回答不删（落 0 号分支）、新回答落新分支并切过去。
     * ★ “那一轮还在不在上下文里”要如实判：引擎上下文是**进程内**的（App 重开就没了），
     *   而这条错误可能是重启前留下的 ⇒ 这时只删痕迹、明说重跑不了，✗ 不偷偷去重跑最新的一轮。
     */
    fun retryError(e: Item.Error) {
        val mid = e.mid
        if (mid <= 0L) return
        // ★ 防连点：按钮同步变灰（下面 canRetry 里看 retryBusy），这里再兜一道
        if (busy || retryBusy) {
            scope.launch { snackbarHostState.showSnackbar("这一轮正在跑，等它完") }
            return
        }
        retryBusy = true
        scope.launch {
            val gone = withContext(Dispatchers.IO) {
                runCatching { ConversationRepo.deleteMessage(convId, mid) }.getOrDefault(false)
            }
            val idx = items.indexOfFirst { it is Item.Error && it.mid == mid }
            if (idx >= 0) items.removeAt(idx)
            retryBusy = false
            if (!gone) {
                // ★ 库里已经没这条了（另一次点击 / 刚被别处删掉）⇒ 不假装重跑成功
                snackbarHostState.showSnackbar("这条错误记录已经不在库里了")
                return@launch
            }
            // ★ 引擎上下文里还要有那一轮的 user 才能重跑（`curParent` = 本轮那条 user 的 id）
            val inContext = session.messages.lastOrNull { it.role == "user" }
            val parent = e.parent
            if (inContext == null || parent <= 0L || parent != curParent) {
                snackbarHostState.showSnackbar("已删掉这条错误记录；这一轮的上下文不在了（App 重开过或已是早前的一轮），重新发一条即可")
                return@launch
            }
            regenerateLast()
        }
    }

    /**
     * ★★ r233（乙-44 · A2）：**编辑 user 消息 ⇒ 重新生成**。
     *   · 语义（写清）：就地把这条 user 消息文本改成新的 ⇒ **重新生成回答**；
     *     旧回答 ✗ 不删，**保留为分支**（可 ◀ ▶ 切回看）
     *   · 消息 id 不变 ⇒ 它的**收藏不悬空**（只把展示快照同步成新文本）
     */
    fun confirmEdit(newText: String) {
        val tgt = editTarget ?: return
        editTarget = null
        val (mid, _) = tgt
        val text = newText.trim()
        if (mid <= 0L || text.isBlank()) return
        if (busy) { scope.launch { snackbarHostState.showSnackbar("正在生成中…先等这轮完") }; return }
        ConversationRepo.editMessage(mid, text)
        runCatching { top.nephari.data.FavoritesRepo.updateExcerpt(convId, mid, text) }
        favTick++
        val nb = ConversationRepo.nextBranch(convId, mid)
        curParent = mid; curBranch = nb
        runCatching { top.nephari.data.BranchRepo.setActive(convId, mid, nb) }
        val ui = items.indexOfFirst { it is Item.User && it.mid == mid }
        if (ui >= 0) {
            items[ui] = (items[ui] as Item.User).copy(text = text)
            trimAfter(ui)
        }
        runTurn { session.editLastUserAndRerun(text) { ev -> events.trySend(ev) } }
        scope.launch { snackbarHostState.showSnackbar("已按新内容重新生成（旧回答保留为分支）") }
    }

    /** ★ 切分支（◀ ▶）：落库 + 重读 items（✗ 不重跑模型） */
    fun switchBranch(userMid: Long, branch: Int) {
        if (busy) return
        runCatching { top.nephari.data.BranchRepo.setActive(convId, userMid, branch) }
        loadItems()
        branchTick++
    }

    // Measure the remaining IME viewport before laying out either Scaffold slot.
    // At large font sizes the input area may be taller than the space below the toolbar.
    var chatTopBarHeight by remember { mutableIntStateOf(0) }
    BoxWithConstraints(Modifier.fillMaxSize().navigationBarsPadding().imePadding()) {
        val inputViewportHeight = (maxHeight - with(androidx.compose.ui.platform.LocalDensity.current) {
            chatTopBarHeight.toDp()
        }).coerceAtLeast(0.dp)
        // ★★ r224（乙-34 · A13）：仅聊天页背景模式（globalBg=false）⇒ 在聊天页内铺背景层，
        //   Scaffold 底色改透明让它透出来；全局模式时根节点已经铺过（这里不再画）
        val _th = ThemeStore.current
        val _chatOnly = _th.hasBg && !_th.globalBg
        if (_chatOnly) ThemedBackdrop(_th, Modifier.fillMaxSize())
        Scaffold(
            containerColor = if (_chatOnly) Color.Transparent else MaterialTheme.colorScheme.background,
            // IME padding is applied to the parent viewport so bottomBar can respect the toolbar.
            modifier = Modifier.fillMaxSize(),
        snackbarHost = { SnackbarHost(snackbarHostState) },   // ★ 手动压缩的轻反馈走这里（一句提示 ✓）
        topBar = {
            // ★★ r225（乙-35 · A14）：顶栏 = 玻璃作用范围之一（少数元素）
            GlassSurface(
                t = _th,
                shape = RectangleShape,
                modifier = Modifier.fillMaxWidth().onSizeChanged { chatTopBarHeight = it.height },
                plainColor = MaterialTheme.colorScheme.surface,
            ) {
            // ★★ r278（P2 · 作者 20:15/20:16 定稿）：[←]  会话标题（左对齐·✗ 不居中）  ¥余额  ⚙
            //                       小字副标题：人格 / 模型（供应商）
            Row(
                // ★★ 2026-10-17（作者）：**顶栏不能钻进状态栏** —— 这是自绘顶栏（不是 TopAppBar），
                //   Scaffold 的 contentWindowInsets 只管内容区、不管 topBar 槽 ⇒ 必须自己加 statusBarsPadding，
                //   否则会话标题会和手机的时间/信号图标叠在一起（真机截图里就是叠的）。
                Modifier.fillMaxWidth().statusBarsPadding()
                    // ★★ 2026-12-05 布局 Token 化：顶栏内距全走 Neph.spacing（✗ 不再手写 4.dp / 8.dp）
                    .padding(
                        start = Neph.spacing.space1,
                        end = Neph.spacing.space2,
                        top = Neph.spacing.space1,
                        bottom = Neph.spacing.space1,
                    ),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                IconButton(onClick = onBackToList) { Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "返回") }
                Column(
                    Modifier
                        .weight(1f)
                        .clip(MaterialTheme.shapes.small)
                        .a11yRoleButton()
                        .clickable { modelDialog = true }
                        .padding(vertical = Neph.spacing.space1),
                ) {
                    Text(
                        title.ifBlank { "会话" },
                        style = Neph.type.h2, maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        // ★★ 2026-12-05 抗挤压：人格名 = 唯一可压缩项（weight，吃剩余宽度后自行省略）
                        Text(
                            personaName,
                            style = Neph.type.label, color = Neph.colors.muted,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Text(
                            "·", style = Neph.type.label, color = Neph.colors.muted,
                            maxLines = 1, softWrap = false,
                            modifier = Modifier.padding(horizontal = Neph.spacing.space1),
                        )
                        // ★★ 模型名 = **不参与收缩**（无 weight ⇒ 先按自身宽度量完），
                        //   人格名再长也只把它挤到右边、不会把它截短（真截短也只截在自身超长时）
                        Text(
                            convModelName,
                            style = Neph.type.label, color = Neph.colors.muted,
                            maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                // ★★ 余额 = 当前会话在用的模型所属**连接**的余额；没开 / 拉不到 ⇒ **完全不显示**（✗ 不留空位）
                balance?.let {
                    Text(
                        "¥$it",
                        style = Neph.type.caption, color = Neph.colors.primary, maxLines = 1,
                        modifier = Modifier.padding(horizontal = Neph.spacing.space2).a11yDecorative(),
                    )
                }
                // ★★ 2026-12-05 触达整顿：「对话系统提示 ⓘ」从副标题行挪进动作行 ——
                //   原来是 4.dp 内距的文字（热区 ≈ 20×22，摸不着），现在固定 **48×48** 触达（a11yTouchTarget）
                //   · 图形仍是小 ⓘ，只是**外框撑到规范尺寸**（✗ 不改可读性、不改点击行为）
                Box(
                    Modifier
                        .a11yTouchTarget()
                        .clip(CircleShape)
                        .clickable { sysPromptSheet = true }
                        .a11yButton("对话系统提示"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text("ⓘ", style = Neph.type.body, color = Neph.colors.primary)
                }
                // ★★ 同上：「概览」也从「文字＋内距」换成 48×48 标准触达
                Box(
                    Modifier
                        .a11yTouchTarget()
                        .clip(MaterialTheme.shapes.small)
                        .clickable { showOverview = true }
                        .a11yButton("打开对话概览"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        "概览", style = Neph.type.body, color = Neph.colors.primary,
                        maxLines = 1, softWrap = false,
                    )
                }
                IconButton(onClick = onOpenSettings) { Icon(Icons.Default.Settings, contentDescription = "设置") }
            }
            }
        },
        bottomBar = {
            // ★ G3 能力门控：**能看才给入口**；不能看 ⇒ 按钮置灰 + 明说为什么（不许静默）
            val mainM = top.nephari.Prefs.modelForConv(convId)
            val capImg = top.nephari.data.CapabilityStore.get(
                top.nephari.data.CapabilityStore.providerKey(top.nephari.Prefs.baseUrl),
                top.nephari.Prefs.baseUrl, mainM, top.nephari.data.Capability.IMAGE_IN,
            )
            val canSee = capImg?.value == true ||
                top.nephari.Prefs.modelOverride(top.nephari.ModelRole.VISION).isNotBlank()
            val inputDetails: @Composable () -> Unit = {
                if (!canSee) {
                    Text(
                        "看不了图：主模型不吃图，也没配看图模型（去设置页配一下）",
                        style = Neph.type.label, color = Neph.colors.muted,
                        modifier = Modifier.padding(start = 12.dp, top = 8.dp),
                    )
                }
                // ★ 附件预览不在这里了 —— 改由输入框的「附件条」管（甲乙同一条：缩略片 + ✕ 可撤 ✓）
                //   （InputBar 内部画：甲贴卡内顶部、乙贴输入框上方 —— 两版都带 ✕，**功能没回退** ✓）
                // ★★ ①（2026-09-25）：压缩模型 —— **只读状态**（重点在这句：
                //   没设 ⇒ 「未单独设置，将采用主模型」；设了 ⇒ `连接名 / model_id`。
                //   ★ **不给任何选择入口**（要改就去 设置 → 岗位表 → 压缩）
                Text(
                    "长文压缩模型：" + compressModelStatus + "（前往「设置 → 模型分工」修改）",
                    style = Neph.type.label,
                    color = Neph.colors.muted,
                    modifier = Modifier.padding(start = 12.dp, top = 4.dp),
                )
            }
            val inputStatus: @Composable () -> Unit = {
                // ★★ r218（乙-27）：等待期阶段条（在想… / 在跑工具 · <名> / 在写… / 完成）
                //   文案**直接来自引擎事件**（事实，✗ 不随机翻），贴在输入框上方（不抢顶部 ✗）
                StageBanner(stage, stageTool)
                // Usage details live behind each input card's bottom-border overlay.
                // ★★ 输入框：**两版外壳 + 一份内核**（作者 2026-09-25 19:34 定：两种都要）
                //   甲 = 一体式胶囊（卡内：附件片 → 输入行 → 一行工具）
                //   乙 = 分离式（输入框独立 + 两颗大圆，发送键按状态变形）
                //   样式在 设置 → 个性化 里切；输出哪些键、什么状态，全由 ui/InputBar.kt 的内核决定 ✓
                // ★★ r174 ASR：录音时的反馈（音量条 + 状态）—— ★ 就地画，**不是浮层**
                if (asrState.status != AsrStatus.IDLE) {
                    AsrBanner(asrState, onStop = { asrCtl?.stop() },
                        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 4.dp))
                }
            }
            Column(
                Modifier.fillMaxWidth()
                    .heightIn(max = inputViewportHeight)
                    // InputBar bounds the shared inline panel; each shell owns its editor scroll.
                    ,
            ) {
                if (sysDialog) {
                    LaunchedEffect(sysDialog) {
                        if (sysText.isEmpty()) {
                            sysText = runCatching { ConversationRepo.systemPromptOf(convId) }.getOrDefault("")
                        }
                    }
                    AlertDialog(
                        onDismissRequest = { sysDialog = false },
                        title = { Text("会话提示词", style = Neph.type.h1) },
                        text = {
                            Column(verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                                Text(
                                    "只影响**这条会话**：填了就整段替换人格与内置的 system；留空保存 = 恢复成跟人格走。" +
                                        "新的一轮生效（当前正在生成的那轮不变）。",
                                    style = Neph.type.label, color = Neph.colors.muted,
                                )
                                OutlinedTextField(
                                    value = sysText, onValueChange = { sysText = it },
                                    label = { Text("system 提示词（留空 = 不覆盖）") },
                                    minLines = 4, maxLines = 12,
                                    modifier = Modifier.fillMaxWidth(),
                                )
                            }
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                val ok = runCatching { ConversationRepo.setSystemPrompt(convId, sysText) }
                                    .getOrDefault(false)
                                sysDialog = false
                                scope.launch {
                                    snackbarHostState.showSnackbar(
                                        if (ok) "已保存；**退出这个会话再进来**才生效（system 是在会话开始时组装的）"
                                        else "保存失败（数据库没接受）",
                                    )
                                }
                            }) { Text("保存") }
                        },
                        dismissButton = {
                            TextButton(onClick = { sysDialog = false }) { Text("取消") }
                        },
                    )
                }
                InputBar(
                    InputBarKernel(
                        input = input,
                        onInput = { input = it },
                        generating = busy,
                        canAttach = canSee && !busy,          // ★ 能力门控照旧（不能看图 ⇒ ＋ 置灰）
                        attachName = if (pendingPath != null) "已选图片" else null,
                        attachHint = "发出前已缩到最长边 1568 · 点 ✕ 撤掉",
                        onRemoveAttach = { pendingPath = null; pendingB64 = null },
                        onPickImage = { picker.launch(androidx.activity.result.PickVisualMediaRequest(androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia.ImageOnly)) },
                        // ★★ r273（乙-70）：＋文件（待发附件条 ＋ 系统文件选择器）
                        pendingFiles = pendingFiles,
                        onRemoveFile = { name -> pendingFiles = pendingFiles.filterNot { it.name == name } },
                        onPickFiles = { filePicker.launch(arrayOf("*/*")) },
                        // ★★ r274（P4）：⋯ 面板「📁 工作区」⇒ 工作区文件管理页
                        onWorkspace = { onOpenWorkspace() },
                        // ★★ r278（P1 ＋面板 / P2 输入栏）：新入口
                        onCapture = { launchCapture() },
                        onVoiceSession = { onOpenVoiceMode() },
                        onLocation = { locationClick() },
                        onCompress = {
                            if (compressForced) {
                                HistoryCompressor.unforce(convId); compressForced = false
                                scope.launch { snackbarHostState.showSnackbar("已取消压缩：历史重新全量随轮发送 ") }
                            } else compressDialog = true
                        },
                        onExport = { exportDialog = true },
                        onCompressHistory = { onOpenCompressHistory() },
                        onSessionPrompt = { sysDialog = true },
                        onTerminal = { onOpenTerminal() },
                        onExtensions = { onOpenExtManager() },
                        extensionBadge = top.nephari.ui.extensionBadgeCount(),
                        workspacePath = SANDBOX_WORK_DIR,
                        onSearchPick = { searchSheet = true },
                        onSend = { submit() },
                        onQueue = { queueDraft() },
                        onLongSend = { longSend() },
                        onStop = { stopGen() },
                        onVoice = { onVoiceClick() },
                        modelLabel = convModelName,
                        onModel = { modelDialog = true },
                        // ★★ r234（乙-45 · A5）：技能入口 —— 打开选择器
                        onSkills = { skillPicker = true },
                        searchOn = input.isNotBlank() && !busy && top.nephari.data.SearchStore.usable().isNotEmpty(),
                        // ★★ r250：显示用「搜索源是否就绪」（与 searchOn 的门控分开，✗ 不改动作）
                        searchAvailable = top.nephari.data.SearchStore.usable().isNotEmpty(),
                        onSearch = { runSearch() },
                        // ★★ r262（乙-69）：推理档（状态行 / 面板显示当前档；点面板行 ⇒ 开档选择）
                        reasoningLabel = ReasoningLevel.of(reasoningId).label,
                        reasoningHint = run {
                            val w = ReasoningWire.of(top.nephari.Prefs.baseUrl)
                            top.nephari.Prefs.reasoningSourceForConv(convId) +
                                if (w == ReasoningWire.NONE) " · 该端点不发参数" else ""
                        },
                        onReasoning = { reasoningSheet = true },
                        onNotice = { msg -> scope.launch { snackbarHostState.showSnackbar(msg) } },
                        enterToSend = enterToSend,
                    ),
                    modifier = Modifier.weight(1f, fill = false),
                    statusSlot = inputStatus,
                    // The integrated composer owns the bottom-border usage overlay.
                    contextSlot = { borderModifier ->
                        ContextBar(
                            model = mainM,
                            modifier = borderModifier,
                            targetAlignment = Alignment.BottomCenter,
                            tick = ctxTick,
                            hasHistory = items.any { it is Item.User },
                            details = inputDetails,
                        )
                    },
                )
            }
        },
    ) { pad ->
        // ★★ 虫 D 复修（2026-09-25 12:40 · 作者真机复报：发完消息还是不滚到底）
        //
        //   【上一版为什么没修好】r138 的判据是：last.index >= items.size - 2
        //     · 左边 last.index 来自 listState.layoutInfo（**上一帧的布局**），右边 items.size
        //       是**刚变完的新条数** ⇒ 两个不同时刻的东西在比，`-2` 的余量毫无意义 ✗
        //     · 更要命：这里「发一条消息」= 【一次 recomposition 追加 2 条】
        //       （submit() 先 items += User，紧接着流式第一帧 items += Assistant 占位）
        //       旧尺寸 M、可见末条 index = M-1；新尺寸 M+2 ⇒ 阈值 = M+2-2 = M
        //       ⇒ M-1 >= M 恒为 false ⇒ 一次都不滚 ✗
        //     · 而且没滚 ⇒ 列表锚在原位 ⇒ 之后每次流式刷新的布局都还是
        //       「可见末条 index = total-2」⇒ 判据永远 false ⇒ 永久停在原位 ✗
        //       （正好对上作者看到的现象）
        //
        //   【这一版三条纪律】
        //     ① 判「在不在底部」只用 layoutInfo 自己的数（totalItemsCount / viewportEndOffset），
        //        ★ 绝不让 items.size 参与 ✗（它跟 layoutInfo 不是同一时刻的快照 ✗）
        //     ② 新消息 / 流式增长 ⇒ scrollToItem（瞬时 ✓）。不用 animateScrollToItem：
        //        它在流式里会被下一个 key 变化**取消**、反复重开，来回打架 ⇒ 看着就是没动 ✗
        //     ③ ★ 只有「用户本来就在底部」才滚：粘底开关**只在用户自己滚动时**翻转，
        //        内容增长不算 ⇒ 用户往上翻历史时绝不会被拽回来 ✓（这是设计，别改）
        val listState = androidx.compose.foundation.lazy.rememberLazyListState()
        // ★★ r233（乙-44 · A2）：最后一条 user 消息的 mid（编辑只给它；重发生效在它上面）
        val lastUserMid = (items.lastOrNull { it is Item.User && it.source == ItemSource.USER } as? Item.User)?.mid ?: 0L

        // ★★ r232（乙-43 · A3）：从收藏页跳来 ⇒ 定位到那条消息（按 msg id 找它在列表里的下标；✗ 找不到就如实说）
        androidx.compose.runtime.LaunchedEffect(focusMsgId, items.size, branchTick) {
            val target = focusMsgId ?: 0L
            if (target > 0L) {
                // ★★ r233（乙-44 · A2）：目标若在**另一分支**（被切走的旧回答）⇒ 先切过去再定位（✗ 不误报“不在了”）
                val raw = runCatching {
                    ConversationRepo.messagesRaw(convId).firstOrNull { it.id == target }
                }.getOrNull()
                if (raw != null && raw.role != "user" && raw.parentId > 0L) {
                    val cur = runCatching { top.nephari.data.BranchRepo.activeOf(convId, raw.parentId) }.getOrDefault(0)
                    if (raw.branch != cur) {
                        runCatching { top.nephari.data.BranchRepo.setActive(convId, raw.parentId, raw.branch) }
                        branchTick++
                        return@LaunchedEffect
                    }
                }
            }
            if (target > 0L && items.isNotEmpty()) {
                val idx = items.indexOfFirst {
                    when (it) {
                        is Item.User -> it.mid == target
                        is Item.Assistant -> it.mid == target
                        is Item.Tool -> it.mid == target
                        is Item.Voice -> it.mid == target
                        else -> false
                    }
                }
                if (idx >= 0) {
                    stickToBottom = false
                    listState.scrollToItem(idx)
                    highlightMid = target
                } else {
                    snackbarHostState.showSnackbar("原消息不在了（可能已删/已压缩）—— 已回到会话")
                }
            }
        }

        // 「此刻贴没贴底」的稳定判据：最后一项 + 它底边离视口底的距离（+ 8dp 抗布局取整）
        // ★★ 2026-12-05 单位 Bug 修复：这里以前写的是裸数 `8`（= PX）——
        //   在 xxhdpi（3x）上只等于 2.7dp，布局取整/一行小字就能超过它 ⇒ 明明在底部也被判成「已离开底部」
        //   ⇒ stickToBottom 被误翻成 false ⇒ **流式不再粘底**。
        //   现在显式 `8.dp.toPx()`：与密度无关，高分屏与低分屏一致。
        val stickSlopPx = with(androidx.compose.ui.platform.LocalDensity.current) { 8.dp.toPx() }
        fun isAtBottom(info: androidx.compose.foundation.lazy.LazyListLayoutInfo): Boolean {
            val last = info.visibleItemsInfo.lastOrNull()
            return last == null ||
                (last.index == info.totalItemsCount - 1 &&
                    last.offset + last.size <= info.viewportEndOffset + stickSlopPx)
        }

        // ★ 粘底开关 stickToBottom 声明在函数顶部（submit() 里要写它）——
        //   初值 true ⇒ 首次进入会话（历史加载完）也要到底 ✓
        androidx.compose.runtime.LaunchedEffect(listState) {
            androidx.compose.runtime.snapshotFlow {
                listState.isScrollInProgress to listState.layoutInfo
            }.collect { (scrolling, info) ->
                val atBottom = isAtBottom(info)
                // 用户自己滚（拖/滑）⇒ 他去哪儿算哪儿；
                // 别的布局变化（内容增长、我们自己 scrollToItem）**不改**开关
                if (scrolling) stickToBottom = atBottom
                else if (atBottom) stickToBottom = true
            }
        }

        // ★★ r218（乙-27）：等待期（在想…）= 列表尾部挂着骨架占位那条
        val waiting = stage == GenStage.THINKING
        // 骨架**真正显形**的次数（它的高度是渐入出来的 ⇒ 这一刻才量得准 ⇒ 用它补一次粘底）
        var waitShown by remember(convId) { mutableStateOf(0) }
        // 「上一条同类回复的形状」= 最近一条**已定稿**的助手消息（骨架行数按它取）
        val lastAssistantText = (items.lastOrNull { it is Item.Assistant && !it.streaming } as? Item.Assistant)?.text.orEmpty()

        androidx.compose.runtime.LaunchedEffect(items.size, items.lastOrNull()?.hashCode(), waiting, waitShown) {
            if (items.isNotEmpty() && stickToBottom) {
                // ★ 瞬时；带骨架那条时多滚一格（✗ 不用 animateScrollToItem —— 流式里会自己打架）
                listState.scrollToItem(items.lastIndex + if (waiting) 1 else 0)
            }
        }

        // ★★ ✗2 修（2026-09-25）：**键盘弹出 ⇒ 也要滚到最新** ✓
        //
        //   【病根】上面那条 LaunchedEffect 的 key 只有 items.size / 末条 hash ——
        //     键盘弹起既不改条数也不改内容 ⇒ 它**一次都不跑** ✗
        //     而 Scaffold 上的 imePadding 把视口**压矮**了 ⇒ LazyColumn 锚在原位、
        //     最新一条被挤出可视区 ⇒ 肉眼看就是「键盘遮住最新消息、内容不往上顶」✗
        //     （softInputMode 已是 adjustResize ✓、insets 也吃到了 ✓ —— 只差这**一下重滚**）
        //
        //   【纪律】
        //     ① 只在 **IME 高度真的变了** 时动（`imeBottomPx` 是 key ✓）；
        //        收起键盘 ⇒ 变回 0 ⇒ 条件不成立 ⇒ **不会滚** ⇒ 位置不乱跳 ✓
        //     ② 复用现成的粘底开关 stickToBottom（用户正在翻历史 ⇒ 绝不拽他回来 ✓）
        //        —— 不新造机制 ✓
        val imeBottomPx = androidx.compose.foundation.layout.WindowInsets.ime.getBottom(
            androidx.compose.ui.platform.LocalDensity.current,
        )
        androidx.compose.runtime.LaunchedEffect(imeBottomPx) {
            if (imeBottomPx > 0 && items.isNotEmpty() && stickToBottom) {
                listState.scrollToItem(items.lastIndex)
            }
        }
        LazyColumn(
            state = listState,
            // ★★ 2026-12-05 布局 Token 化：横向留白 / 行间距 / 上下留白统一走 Neph.spacing
            //   （12.dp = space3、8.dp = space2 —— 视觉不变，只是不再手写数字）
            modifier = Modifier.fillMaxSize().padding(pad).padding(horizontal = Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            contentPadding = PaddingValues(vertical = Neph.spacing.space3),
        ) {
            // ★★ 2026-12-05 key 审计结论：**不加 key**（不是漏了）
            //   · Item 里唯一算“稳定 id”的是 mid（库里的消息 id），但它在**落库前是 0**：
            //     流式占位 Assistant、ASK 卡 Tool、系统注入 UserSystem、用量/注入小字条 Error/Usage/Info 全为 0
            //     ⇒ 拿 mid 当 key 会直接 **重复 key 崩渲**（LazyList 硬报错）
            //   · 拿“下标 + 类型”凑 key ⇒ 插/删一条就全变 ⇒ 比没 key 更不稳（会重建可见项、重播动效）
            //   · ⇒ 保持现状（无 key），等数据层给出真正稳定且唯一的 item id 再加
            itemsIndexed(items) { i, item ->
                // ★★ r231（乙-42 · 动效统一）：**只有刚出现的那条**做「淡入 ＋ 轻微上浮」
                //   （✗ 滚动回来不重播 —— 旧消息 appear=false ⇒ 直接到位）
                val isNewest = i == items.lastIndex
                when (item) {
                    is Item.User -> if (item.loc != null) LocationCard(
                        card = item.loc!!,
                        appear = isNewest,
                        onDelete = {
                            val mid = item.mid
                            scope.launch(Dispatchers.IO) {
                                runCatching { ConversationRepo.deleteMessage(mid) }
                                withContext(Dispatchers.Main) {
                                    val idx = items.indexOfFirst { it is Item.User && it.mid == mid }
                                    if (idx >= 0) items.removeAt(idx)
                                }
                            }
                        },
                    ) else if (item.source == ItemSource.SYSTEM) {
                        // ★★ 2026-12-04：系统注入（后台子任务回报）—— 灰字提示条，**不是用户气泡**
                        Text(item.text, style = Neph.type.label, color = Neph.colors.muted)
                    } else Bubble(
                        // ★★ 2026-12-05：显示层正则（只改显示；落库与发送仍是原文）
                        shownText(item.text, displayRegexes, item.mid), true,
                        showAvatar = chatStyle == top.nephari.ChatStyle.AVATAR_BUBBLE,
                        avatarPath = userAvatar.first,
                        avatarFallback = userAvatar.second,
                        appear = isNewest,
                        // ★★ r240（乙-51 · A12）：附件条
                        attachments = item.attachments,
                        // ★★ r232（乙-43）：收藏
                        mid = item.mid,
                        isFav = item.mid > 0L && item.mid in favIds,
                        onToggleFav = { toggleFav(item.mid, "user", item.text) },
                        highlight = item.mid > 0L && item.mid == highlightMid,
                        // ★★ r233（乙-44 · A2）：编辑（只给最后一条 user 消息）
                        onEdit = if (item.mid > 0L && item.mid == lastUserMid) {
                            { startEdit(item.mid, item.text) }
                        } else null,
                    )
                    is Item.Assistant -> {
                        // 同一 parent 的最后一条回答 ⇒ 挂分支切换器 / 重发（✗ 不给中间过程条挂，免得重复）
                        val isLastOfParent = items.drop(i + 1).none { it is Item.Assistant && it.parent == item.parent }
                        Bubble(
                            shownText(item.text, displayRegexes, item.mid), false,
                            appear = isNewest,
                            // ★★ r240（乙-51 · A12）：思考段折叠区 ＋ 附件
                            reasoning = item.reasoning,
                            thinkMs = item.thinkMs,
                            attachments = item.attachments,
                            // ★★ r218（乙-27）：在写时光标（定稿后自收）
                            streaming = item.streaming,
                            // ★★ r218（乙-27 · 第 4 件）：助手侧头像 = **当前人格**头像
                            showAvatar = chatStyle == top.nephari.ChatStyle.AVATAR_BUBBLE,
                            avatarPath = personaAvatar.first,
                            avatarFallback = personaAvatar.second,
                            // ★★ r232（乙-43）：收藏
                            mid = item.mid,
                            isFav = item.mid > 0L && item.mid in favIds,
                            onToggleFav = { toggleFav(item.mid, "assistant", item.text) },
                            // ★★ r233（乙-44 · A2）：分支切换器 + 重发
                            branchCount = if (isLastOfParent) item.branchCount else 0,
                            branchActive = item.branchActive,
                            onSwitchBranch = if (isLastOfParent && item.parent > 0L) {
                                { b -> switchBranch(item.parent, b) }
                            } else null,
                            onRegenerate = if (isLastOfParent && !item.streaming && !busy && item.parent > 0L && item.parent == lastUserMid) {
                                { regenerateLast() }
                            } else null,
                            // ★★ r174：「读一下」—— 点了就**把这条消息变成语音条**（主体=语音）+ 合成 + 播
                            onSpeak = {
                                if (ttsAvailable == false) {
                                    scope.launch {
                                        snackbarHostState.showSnackbar("设备未检测到可用的系统 TTS 引擎，亦未配置云端语音服务")
                                    }
                                } else {
                                    speakMessage(item.text)
                                }
                            },
                        )
                    }
                    // ★★ r193（乙-2）：有卡 ⇒ **内联 ASK 卡**（跟工具调用同一处、同一步；✗ 不是弹窗）
                    is Item.Tool -> if (item.ask != null) {
                        AskCard(item.ask) { choice ->
                            scope.launch(Dispatchers.IO) {
                                runCatching { session.resolveAsk(item.ask.callId, choice) { ev -> events.trySend(ev) } }
                            }
                        }
                    } else ToolEntry(
                        name = item.name, cmd = item.cmd, result = item.result,
                        expanded = item.expanded, at = item.at,
                        onToggle = { items[i] = item.copy(expanded = !item.expanded) },
                    )
                    // ★★ 2026-12-06：失败痕迹 —— 红字一条，带「重试」（落过库的才给；没落库的只能看）
                    //   · 能重试的判据：这条痕迹属于**当前这一轮**（`curParent`）；否则重跑会跑错轮
                    //     （App 重开过 curParent=0 ⇒ 只能删痕迹，✗ 不悄悄去跑别的一轮）
                    //   · busy / retryBusy 时按钮变灰 ⇒ 连点也只会跑一轮
                    is Item.Error -> ErrorRow(
                        text = item.text,
                        showRetry = item.mid > 0L && item.parent > 0L,
                        canRetry = item.mid > 0L && !busy && !retryBusy &&
                            item.parent > 0L && item.parent == curParent,
                        onRetry = { retryError(item) },
                    )
                    is Item.Usage -> Text(item.text, style = Neph.type.label, color = Neph.colors.muted)
                    // ★★ 2026-12-06：工具轮次到上限 ⇒ 灰字一行 + 右侧「继续」（跑着时按钮变灰，防连点）
                    is Item.Limit -> LimitRow(
                        turns = item.turns,
                        canContinue = !busy,
                        onContinue = { continueRun() },
                    )
                    // ★★ r237（乙-48 · A6）：注入清单（世界书 ＋ 记忆 ＋ 合计 token）—— 小字灰字，可长按复制
                    is Item.Info -> Text("📖 ${item.text}", style = Neph.type.label, color = Neph.colors.muted)
                    // ★ 口径 09-27 00:43：语音条**主体**，正文折叠成「转文字」可展开
                    is Item.Voice -> VoiceMessage(
                        text = item.text,
                        expanded = item.expanded,
                        onToggleExpand = { items[i] = item.copy(expanded = !item.expanded) },
                    )
                }
            }
            // ★★ r218（乙-27）：等待期**低承诺骨架占位**（形状跟「上一条同类回复」）
            //   WaitingGate：<150ms 就有真内容 ⇒ 骨架**不闪**；减少动画 ⇒ 直接显示（✗ 无补间）
            item(key = "waiting-block") {
                WaitingGate(
                    waiting = waiting,
                    onShown = {
                        waitShown++          // ★ 骨架真显形 ⇒ 补一次粘底（✗ 不把尾巴切在屏外）
                        android.util.Log.i(
                            "NephosAnim",
                            "骨架占位显示（阶段=${stage.label} 行数=${estReplyLines(lastAssistantText)}）",
                        )
                    },
                ) { _ ->
                    WaitingBlock(estReplyLines(lastAssistantText))
                }
            }
        }
    }

    // ★ G2：会话级模型切换 —— 「切完当前会话真的换模型」的入口（判据：贴着的模型名会变）
    //   ★★ r277（第 13 条）：浮层重做（搜索 / 供应商分组 + 组头余额 / 能力胶囊 / ♡ 收藏 /
    //      底部供应商筛选胶囊 / 当前选中高亮）。★ **复用既有会话级覆盖语义**（Prefs.convModel/setConvModel），
    //      ✗ 未新造第二套机制；✗ 未改「只覆盖模型名、base/key 仍用主配置」的语义。
    if (modelDialog) {
        ModelPickerDialog(
            currentModel = top.nephari.Prefs.convModel(convId),
            onDismiss = { modelDialog = false },
            // ★★ r279（A6）：搜索无结果 ⇒ 跳去提供商页添加
            onOpenProviders = { modelDialog = false; onOpenSettings() },
            onPick = { mid ->
                top.nephari.Prefs.setConvModel(convId, mid)
                convModelName = top.nephari.Prefs.modelForConv(convId)
                modelDialog = false
            },
        )
    }

    // ★★ 手动压缩确认框（2026-09-25）—— 它改变的是「模型看到的东西」，所以必须先说清三句 ✓
    if (compressDialog) {
        val keep = top.nephari.Prefs.compressKeepTurns   // ★ 保留数用 Prefs（不写死 ✓）
        AlertDialog(
            onDismissRequest = { compressDialog = false },
            title = { Text("压缩这段历史？") },
            text = {
                Column {
                    Text("· 早前历史会折成摘要（保留最近 $keep 轮原文）", style = Neph.type.body)
                    Spacer(Modifier.height(8.dp))
                    Text("原文将保留，可在界面中查看", style = Neph.type.body)
                    Spacer(Modifier.height(8.dp))
                    Text("· 可以随时取消", style = Neph.type.body)
                    Spacer(Modifier.height(8.dp))
                    // ★ ①：压缩模型状态（**只读** —— 要改去 设置 → 岗位表 → 压缩）
                    Text(
                        "· 压缩模型：$compressModelStatus（只读）",
                        style = Neph.type.caption, color = Neph.colors.muted,
                    )
                    Spacer(Modifier.height(12.dp))
                    Text(
                        "（只影响模型之后看到的上下文；下一次发言起生效）",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val msg = HistoryCompressor.force(convId)
                    compressForced = HistoryCompressor.isForced(convId)
                    compressDialog = false
                    scope.launch { snackbarHostState.showSnackbar(msg) }
                }) { Text("压缩") }
            },
            dismissButton = {
                TextButton(onClick = { compressDialog = false }) { Text("取消") }
            },
        )
        }
    }

    // ★★ r233（乙-44 · A2）：编辑 user 消息弹窗（明示「会重新生成回答」＋旧回答保留为分支）
    editTarget?.let { tgt ->
        val mid = tgt.first
        val oldText = tgt.second
        var draft by remember(mid) { mutableStateOf(oldText) }
        // ★★ r233：弹窗一开就聚焦输入框（用户可直接打字；✗ 不用先点一下）
        val editFocus = remember(mid) { androidx.compose.ui.focus.FocusRequester() }
        LaunchedEffect(mid) { runCatching { editFocus.requestFocus() } }
        AlertDialog(
            onDismissRequest = { editTarget = null },
            title = { Text("编辑这条消息") },
            text = {
                Column {
                    OutlinedTextField(
                        value = draft, onValueChange = { draft = it },
                        modifier = Modifier.fillMaxWidth().focusRequester(editFocus),
                        minLines = 2,
                    )
                    Spacer(Modifier.height(8.dp))
                    Text("保存后将重新生成此条回答", style = Neph.type.body)
                    Spacer(Modifier.height(4.dp))
                    Text(
                        "· 原回答将保留为分支，可通过气泡下方「◀ ▶」切换查看",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            },
            confirmButton = {
                TextButton(
                    enabled = draft.isNotBlank() && draft.trim() != oldText.trim(),
                    onClick = { confirmEdit(draft) },
                ) { Text("保存并重新生成") }
            },
            dismissButton = { TextButton(onClick = { editTarget = null }) { Text("取消") } },
        )
    }

    // ★★ r278（P2）：思考深度滑杆 sheet（取代旧的列表单选框）—— ⋯ 面板「推理」行 / 输入栏 💡 **双入口**
    if (reasoningSheet) {
        ThinkingDepthSheet(
            convId = convId,
            currentId = reasoningId,
            onPick = { id ->
                reasoningId = id
                top.nephari.Prefs.setConvReasoningLevel(convId, id)
            },
            onClose = { reasoningSheet = false },
        )
    }
    // ★★ r278（P2）/ r279（B8）：搜索源选择 sheet（输入栏左侧 🔍）—— 单选 ＋「不用」＋「＋自定义」
    if (searchSheet) {
        SearchSourceSheet(onClose = { searchSheet = false }, onOpenSettings = onOpenSettings)
    }
    // ★★ r279（B5）：对话系统提示（看这条会话发的 system ＋ 改人格提示词 —— 复用现有机制，✗ 不新造）
    if (sysPromptSheet) {
        SystemPromptSheet(
            systemText = runCatching { session.systemText() }.getOrDefault(""),
            onClose = { sysPromptSheet = false },
        )
    }

    // ★★ r234（乙-45 · A5）：技能选择器 —— 选一条 ⇒ **正文插进输入框**（✗ 不改引擎；用户可改可撤）
    if (skillPicker) {
        SkillPickerDialog(
            onDismiss = { skillPicker = false },
            onApply = { s ->
                val t = top.nephari.data.SkillRepo.applyText(s)
                input = if (input.isBlank()) t else input.trimEnd() + "\n\n" + t
                skillPicker = false
                scope.launch { snackbarHostState.showSnackbar("已套用技能：${s.name}（正文已插入输入框）") }
            },
            onManage = { skillPicker = false; onOpenSkills() },
        )
    }

    // ★★ r293（P2）：位置卡片**兜底**（手动填地址 / 地图点选）—— ✗ 不依赖定位权限也能出卡片
    if (locChooser) {
        AlertDialog(
            onDismissRequest = { locChooser = false },
            title = { Text("发一张位置卡片") },
            text = {
                Column {
                    Text(
                        "· 自动定位需位置权限；室内或无信号时可能失败，可使用下方手动方式兜底",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    Spacer(Modifier.height(12.dp))
                    Button(onClick = { locChooser = false; locationAuto() }, modifier = Modifier.fillMaxWidth()) {
                        Text("📍 自动定位（取一次）")
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { locChooser = false; locManual = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("✏ 手动填地址")
                    }
                    Spacer(Modifier.height(8.dp))
                    OutlinedButton(onClick = { locChooser = false; locMap = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("🗺 地图点选")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { locChooser = false }) { Text("取消") } },
        )
    }
    if (locManual) {
        var addr by remember { mutableStateOf("") }
        AlertDialog(
            onDismissRequest = { locManual = false },
            title = { Text("手动填地址") },
            text = {
                Column {
                    Text("填一个地名/地址（向 Nominatim 免 key 查一次坐标；查不到就只给地名的卡片）", style = Neph.type.label, color = Neph.colors.muted)
                    Spacer(Modifier.height(8.dp))
                    OutlinedTextField(
                        value = addr, onValueChange = { addr = it },
                        label = { Text("地址 / 地名，例：北京市朝阳区") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = { TextButton(enabled = addr.isNotBlank(), onClick = { val a = addr; locManual = false; doManual(a) }) { Text("出卡片") } },
            dismissButton = { TextButton(onClick = { locManual = false }) { Text("取消") } },
        )
    }
    if (locMap) {
        LocationMapPicker(
            onDismiss = { locMap = false },
            onPick = { lat, lon -> locMap = false; doMap(lat, lon) },
        )
    }

    // ★★ r229（乙-40 · A4）：导出弹窗（格式 + 保存到… / 复制到剪贴板）
    if (exportDialog) {
        ExportDialog(
            onDismiss = { exportDialog = false },
            onSave = { fmt -> doSave(fmt) },
            onSaveImage = { exportDialog = false; saveImgTree.launch(null) },
            onCopy = { fmt -> exportDialog = false; copyExport(fmt) },
        )
    }

    // ★★ r193（乙-2）：问答卡**不再是弹窗** ✗ —— 已改成**内联卡**（见 `AskCard`，渲染在消息流里）
}

/**
 * ★★ r193（乙-2）＋ r200 · **内联 ASK 卡**（渲染在消息流里，跟工具调用同一处、同一步）
 *
 *   ① `Kind.QUESTION`（模型问用户）：**一卡多问**（r181 的加分项保留）
 *        · text：自由文本；single：选项（选中即填入，也可自己改）；multi：多选＋可再加自定义文本
 *        · ★★ r200：整卡**只有一个「提交」**（✗ 去掉旧的「答」/「跳过」两个钮）
 *            —— **填了的=答、没填的=跳过** ⇒ 未填进 `unanswered`；
 *              提交后回填 `{"answers":{…},"unanswered":[…]}`（下一轮模型看到）
 *            —— **全没填 ⇒ 等同全跳过** ⇒ 引擎如实回「没拿到答案」（✗ 不编、✗ 不默认第一项）
 *   ② `Kind.PERMISSION`（许可「每次问」确认）：仍是「允许 / 跳过」；**允许** ⇒ 执行＋记入记忆 （✗ 本棒不动）
 *   ★ 不阻塞：提交前可以不管这张卡、接着聊（卡留着）。
 */
@Composable
private fun AskCard(ask: top.nephari.tools.AskBus.Ask, onResolve: (String) -> Unit) {
    // 已提交 ⇒ 卡收成一行提示（不重复点）
    var sent by remember(ask.callId) { mutableStateOf<String?>(null) }
    val textAns = remember(ask.callId) { mutableStateMapOf<String, String>() }
    val multiSel = remember(ask.callId) { mutableStateMapOf<String, Set<String>>() }

    /** ★★ r200：一题「填了什么」—— 空 ⇒ 未填（＝跳过，进 `unanswered`） */
    fun valueOf(q: top.nephari.tools.AskBus.Question): String {
        val v = if (q.selectionType == top.nephari.tools.AskBus.SelectionType.MULTI) {
            val sel = multiSel[q.id].orEmpty()
            (sel.toList() + listOfNotNull(textAns[q.id]?.takeIf { it.isNotBlank() }))
                .joinToString(", ")
        } else textAns[q.id].orEmpty()
        return v.trim()
    }

    /**
     * ★★ r200：整卡唯一「提交」的载荷 —— **填了的=答、没填的=跳过**。
     *   形如 `{"answers":{"q1":"…"},"unanswered":["q3"]}`（下一轮模型看到）。
     */
    fun submitJson(): String {
        val answers = JSONObject()
        val unanswered = JSONArray()
        ask.questions.forEach { q ->
            val v = valueOf(q)
            if (v.isEmpty()) unanswered.put(q.id) else answers.put(q.id, v)
        }
        return JSONObject().put("answers", answers).put("unanswered", unanswered).toString()
    }

    /** ★ 全没填 ⇒ 等同全跳过（引擎按 [AskBus.SKIP_CHOICE] 如实回「没拿到答案」，✗ 不编、✗ 不默认第一项） */
    fun noneFilled(): Boolean = ask.questions.all { valueOf(it).isEmpty() }

    fun fire(choice: String, label: String) { sent = label; onResolve(choice) }

    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(12.dp)) {
            Text(
                when {
                    ask.kind == top.nephari.tools.AskBus.Kind.QUESTION ->
                        if (ask.questions.size <= 1) "助手想问你" else "助手想问你（${ask.questions.size} 个问题）"
                    else -> "需要你确认（许可·每次问）"
                },
                style = Neph.type.h2,
            )
            Spacer(Modifier.height(4.dp))
            Text(
                "内联交互：填选完毕后统一提交，可先继续聊天，卡片将保留。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
            Spacer(Modifier.height(8.dp))

            if (ask.kind == top.nephari.tools.AskBus.Kind.PERMISSION) {
                Text("动作：${ask.action}", style = Neph.type.body, fontFamily = FontFamily.Monospace)
                if (ask.target.isNotBlank()) Text("目标：${ask.target}", style = Neph.type.body)
                if (ask.hash.isNotBlank()) Text("记住的哈希：${ask.hash}（答「允许」即记住，可逐条收回）", style = Neph.type.label, color = Neph.colors.muted)
            } else {
                ask.questions.forEach { q ->
                    Text(q.question, style = Neph.type.body)
                    if (q.options.isNotEmpty()) {
                        Spacer(Modifier.height(8.dp))
                        androidx.compose.foundation.layout.FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            q.options.forEach { o ->
                                val multi = q.selectionType == top.nephari.tools.AskBus.SelectionType.MULTI
                                val selected = if (multi) multiSel[q.id]?.contains(o) == true else textAns[q.id] == o
                                FilterChip(
                                    selected = selected,
                                    onClick = {
                                        if (multi) {
                                            val s = multiSel[q.id].orEmpty()
                                            multiSel[q.id] = if (o in s) s - o else s + o
                                        } else textAns[q.id] = o
                                    },
                                    label = { Text(o, style = Neph.type.body) },
                                )
                            }
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    OutlinedTextField(
                        value = textAns[q.id].orEmpty(),
                        onValueChange = { textAns[q.id] = it },
                        label = { Text(if (q.options.isNotEmpty()) "或自己输入" else "回答") },
                        singleLine = false, minLines = 1, maxLines = 3,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Spacer(Modifier.height(12.dp))
                }
            }

            if (sent != null) {
                Text("✔ 已提交：$sent（等模型下一轮看到回填）", style = Neph.type.label, color = Neph.colors.primary)
            } else Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                if (ask.kind == top.nephari.tools.AskBus.Kind.PERMISSION) {
                    // ★ 许可「每次问」确认卡仍是「允许 / 跳过」（✗ 本棒不动它；「提交」语义只属**模型提问卡**）
                    TextButton(onClick = { fire("allow", "允许") }) { Text("允许") }
                    TextButton(onClick = { fire(top.nephari.tools.AskBus.SKIP_CHOICE, "跳过") }) { Text("跳过") }
                } else {
                    // ★★ r200：整卡**只有一个「提交」** —— 填了的=答、没填的=跳过；全没填 ⇒ 如实回「没拿到答案」
                    TextButton(onClick = {
                        if (noneFilled()) fire(top.nephari.tools.AskBus.SKIP_CHOICE, "提交（没填＝全跳过）")
                        else fire(submitJson(), "提交")
                    }) { Text("提交") }
                }
            }
        }
    }
}

/**
 * ★★ 2026-12-06：**失败痕迹条**（这一轮没跑成）。
 *
 * 它✗ 不是助手气泡：红字一行 ＋（落过库、且知道属于哪一轮的）「重试」。
 * 重试 = 删掉这条痕迹 ＋ 重跑那一轮（实现见 `ChatScreen.retryError`）。
 * `⚠ ` 前缀**只在这里加** —— 库里存的正文不带它（✗ 不重复）。
 */
@Composable
private fun ErrorRow(
    text: String,
    showRetry: Boolean,
    canRetry: Boolean,
    onRetry: () -> Unit,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "⚠ $text",
            color = Neph.colors.danger,
            style = Neph.type.body,
            modifier = Modifier.weight(1f),
        )
        // 没落库的（比如「这张图读不了」）没东西可删；不知道属于哪一轮的（搜索失败）没那一轮可重跑
        // ⇒ 两种都不给按钮
        if (showRetry) TextButton(onClick = onRetry, enabled = canRetry) { Text("重试") }
    }
}

/**
 * ★★ 2026-12-06：**工具轮次到上限**那一条（灰字提示 ＋ 「继续」）——
 *   ✗ 不落库、✗ 不伪装成 assistant 说的话；只给一个「接着跑」的入口。
 *   busy ⇒ 按钮变灰（引擎那边 busy 闸也会拒；两道闸）
 */
@Composable
private fun LimitRow(turns: Int, canContinue: Boolean, onContinue: () -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            "这一轮工具调用已达 $turns 次上限",
            style = Neph.type.label,
            color = Neph.colors.muted,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = onContinue, enabled = canContinue) { Text("继续") }
    }
}

/** 从库里还原工具结果（status 存的是 {"exit":0,"ms":123,"timeout":false}） */
private fun restoreResult(m: StoredMsg): ExecTool.Result {
    val o = runCatching { JSONObject(m.status ?: "{}") }.getOrNull()
    return ExecTool.Result(
        cmd = m.cmd ?: "",
        exitCode = o?.optInt("exit", -1) ?: -1,
        output = m.content,
        timedOut = o?.optBoolean("timeout", false) ?: false,
        ms = o?.optLong("ms", 0L) ?: 0L,
    )
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun Bubble(
    text: String,
    mine: Boolean,
    // ★★ r218（乙-27）：流式（在写）⇒ 末尾挂光标；✗ 定稿后光标收掉
    streaming: Boolean = false,
    onSpeak: (() -> Unit)? = null,
    // ★★ r218（乙-27 · 第 4 件）：带头像气泡（一等样式）—— 头像在气泡**旁**；✗ 没头像用首字母占位
    showAvatar: Boolean = false,
    avatarPath: String? = null,
    avatarFallback: String? = null,
    // ★★ r231（乙-42）：新消息出现 ⇒ 淡入 ＋ 8dp 上浮（只给「刚出现的那条」）
    appear: Boolean = false,
    // ★★ r232（乙-43 · A3）：收藏 —— mid = 库里的消息 id（0 = 无 id ⇒ 不给收藏项）；isFav = 已收藏
    mid: Long = 0L,
    isFav: Boolean = false,
    onToggleFav: (() -> Unit)? = null,
    // ★★ r232（乙-43）：从收藏页跳来 ⇒ 短暂高亮这一条
    highlight: Boolean = false,
    // ★★ r233（乙-44 · A2）：分支 —— 同一 user 消息下的多条回答（>1 才画「◀ n/N ▶」）
    branchCount: Int = 0,
    branchActive: Int = 0,
    onSwitchBranch: ((Int) -> Unit)? = null,
    // ★★ r233：长按菜单里的「编辑」（仅最后一条 user 消息给）/「重新生成」（仅末尾回答给）
    onEdit: (() -> Unit)? = null,
    onRegenerate: (() -> Unit)? = null,
    // ★★ r240（乙-51 · A12）：思考段（正文上方折叠区）＋ 附件条（正文下方）
    reasoning: String? = null,
    /** ★ 2026-12-06：思考耗时（折叠标题「思考了 X.X 秒」；0=未知） */
    thinkMs: Long = 0L,
    attachments: String? = null,
) {
    // ★ 动效参数唯一来源 Motion.kt；系统「减少动画」开 ⇒ 直切（✗ 无补间）
    val appearP = rememberAppear(appear)
    val appearDy = with(androidx.compose.ui.platform.LocalDensity.current) { 8.dp.toPx() }
    // ★ 2026-09-24 作者报的 bug：气泡是裸 Text ⇒ 选不了、复制不了
    //   修法：① SelectionContainer 让内容可选可复制 ② 长按直接整条复制到剪贴板（最省事）
    // ★ r174：助手消息多一个「读一下」入口（点了出语音条并播）—— 正文照旧在，不替代
    val clipboard = LocalClipboardManager.current
    Row(
        Modifier
            .fillMaxWidth()
            // ★ 只动 alpha / translation（绘制层，✗ 不触发布局）⇒ 60fps
            .graphicsLayer {
                alpha = appearP
                translationY = (1f - appearP) * appearDy
            },
        horizontalArrangement = if (mine) Arrangement.End else Arrangement.Start,
        verticalAlignment = Alignment.Top,
    ) {
        // 助手侧：头像在气泡**左边**（跟对方发言同一侧）
        if (showAvatar && !mine) {
            AvatarImage(avatarPath, avatarFallback, AVATAR_SIZE)
            Spacer(Modifier.width(8.dp))
        }
        Column(horizontalAlignment = if (mine) Alignment.End else Alignment.Start) {
            var menu by remember { mutableStateOf(false) }
            // ★★ r249 补：长按消息 ⇒ 菜单锚定到**手指落点**（✗ 不再固定贴气泡左下）
            var touchAt by remember { mutableStateOf(Offset.Zero) }
            var hostH by remember { mutableIntStateOf(0) }
            Box(Modifier.onSizeChanged { hostH = it.height }) {
                // ★★ 2026-12-05：纯视觉那层抽到 `BubbleSurface`（酒馆页共用同一套），
                //   这里只传交互（高亮 / 流式公告 / 按压追踪 / 长按菜单）
                BubbleSurface(
                    mine = mine,
                    modifier = Modifier
                        .then(
                            if (highlight) Modifier.border(2.dp, Neph.colors.primary, MaterialTheme.shapes.large)
                            else Modifier
                        )
                        // ★★ r239（乙-50 · A10）：流式消息 ⇒ **礼貌**公告（✗ 不每帧打断）
                        .then(if (streaming) Modifier.a11yLivePolite() else Modifier)
                        .trackPress { touchAt = it }
                        .combinedClickable(
                            onClick = { },
                            // ★★ r232：长按 ⇒ 弹菜单（复制 / 收藏）；✗ 不再"长按就直接复制"（改从菜单点）
                            onLongClick = {
                                if (mid > 0 && onToggleFav != null) menu = true
                                else clipboard.setText(AnnotatedString(text))
                            },
                        ),
                ) {
                    Column(Modifier.padding(Neph.spacing.space3)) {
                        // ★★ r240（乙-51 · A12）：思考段折叠区（默认收起、弱化一档）—— 放在正文**上方**
                        // ★★ 2026-12-06：展示侧总开关 —— 关掉就不画（模型该思考照思考，只是不展示）
                        if (top.nephari.Prefs.showReasoning && !reasoning.isNullOrBlank()) {
                            ReasoningFold(
                                text = reasoning,
                                streaming = streaming,
                                thinkMs = thinkMs,
                                modifier = Modifier.padding(bottom = 8.dp),
                            )
                        }
                        // ★★ 2026-11-27 气泡重做：富文本（加粗/斜体/行内代码/链接/列表/引用/表格/代码块）
                        //    以前这里是**一整块 Text** ⇒ `**加粗**` 原样出星号、代码块没等宽、链接点不动。
                        //    图表（mermaid/echarts）走 RichBody 里的分流，本文件不关心渲染细节。
                        RichBody(text = text, streaming = streaming, mine = mine, fontSize = Neph.type.body.fontSize)
                        // ★★ r240（乙-51 · A12）：附件条（文件名 + 大小 + 类型图标）—— 放在正文**下方**
                        if (!attachments.isNullOrBlank()) {
                            AttachmentStrip(json = attachments, modifier = Modifier.padding(top = 8.dp))
                        }
                    }
                }
                DropdownMenu(expanded = menu, onDismissRequest = { menu = false }, offset = menuOffsetAt(touchAt, hostH)) {
                    DropdownMenuItem(
                        text = { Text("复制", style = Neph.type.body) },
                        onClick = { clipboard.setText(AnnotatedString(text)); menu = false },
                    )
                    if (mid > 0 && onToggleFav != null) {
                        DropdownMenuItem(
                            text = { Text(if (isFav) "取消收藏" else "收藏", style = Neph.type.body) },
                            onClick = { onToggleFav(); menu = false },
                        )
                    }
                    // ★★ r233（乙-44 · A2）：编辑（user）/ 重新生成（assistant）
                    if (onEdit != null) {
                        DropdownMenuItem(text = { Text("编辑", style = Neph.type.body) }, onClick = { onEdit(); menu = false })
                    }
                    if (onRegenerate != null) {
                        DropdownMenuItem(text = { Text("重新生成", style = Neph.type.body) }, onClick = { onRegenerate(); menu = false })
                    }
                }
            }
            // ★★ r232：已收藏 ⇒ 气泡下挂一行小字（一眼看得出；也方便验收截图）
            if (isFav && mid > 0) {
                Text(
                    "已收藏", style = Neph.type.label, color = Neph.colors.primary,
                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
            if (!mine && onSpeak != null) {
                Text(
                    "🔊 读一下", style = Neph.type.body, color = Neph.colors.primary,
                    modifier = Modifier
                        // ★★ r239：读得出名字（✗ 不念 emoji/「按钮」）
                        .a11yButton("朗读这条消息")
                        .clickable { onSpeak() }
                        .padding(horizontal = 8.dp, vertical = 4.dp),
                )
            }
            // ★★ r233（乙-44 · A2）：分支切换器（同一 user 消息 ⇒ 多条回答，左右切）
            if (branchCount > 1 && onSwitchBranch != null) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 4.dp),
                ) {
                    Text(
                        "◀", style = Neph.type.caption,
                        color = if (branchActive > 0) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                        modifier = Modifier
                            // ★★ r239：分支切换 —— 读得出做什么 ＋ 含状态（「第 2 个回答，共 3 个」）
                            .a11yButton("上一个回答", "第 ${branchActive + 1} 个回答，共 $branchCount 个")
                            .clickable(enabled = branchActive > 0) { onSwitchBranch(branchActive - 1) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                    Text(
                        "${branchActive + 1} / $branchCount",
                        style = Neph.type.caption, color = Neph.colors.muted,
                        modifier = Modifier.semantics {
                            stateDescription = "第 ${branchActive + 1} 个回答，共 $branchCount 个"
                        },
                    )
                    Text(
                        "▶", style = Neph.type.caption,
                        color = if (branchActive < branchCount - 1) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outline,
                        modifier = Modifier
                            .a11yButton("下一个回答", "第 ${branchActive + 1} 个回答，共 $branchCount 个")
                            .clickable(enabled = branchActive < branchCount - 1) { onSwitchBranch(branchActive + 1) }
                            .padding(horizontal = 8.dp, vertical = 4.dp),
                    )
                }
            }
        }
        // 用户侧：头像在气泡**右边**（自己发言）
        if (showAvatar && mine) {
            Spacer(Modifier.width(8.dp))
            AvatarImage(avatarPath, avatarFallback, AVATAR_SIZE)
        }
    }
}

/**
 * ★★ r240（乙-51 · A12）：**思考段折叠区** —— 默认收起（思考常常很长，✗ 不铺开）；
 *   点标题行展开 / 再点收起；流式时标题显「思考中…」且内容**跟着出**（✗ 不是等本轮完才补）。
 *   ★ 弱化一档：`onSurfaceVariant` ＋ 小字号（比正文淡 ✓，✗ 不抢眼）；配色全走 `colorScheme`（✗ 不写死）。
 *   ★ 无障碍：标题行 = 按钮，名字含**展开状态**（[a11yButton]，✗ 不自己造）。
 *   ★ 模型没返回思考段 ⇒ 调用方**不画**本区（✗ 不显示空折叠块）。
 */
@Composable
private fun ReasoningFold(text: String, streaming: Boolean, thinkMs: Long = 0L, modifier: Modifier = Modifier) {
    // ★★ r262（乙-69）：默认展开可记（默认收起）—— 只影响初始态，用户点过之后以手动为准 ✓
    var open by remember { mutableStateOf(top.nephari.Prefs.reasoningExpanded) }
    val cs = MaterialTheme.colorScheme
    Column(modifier.fillMaxWidth().motionSize()) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier
                .fillMaxWidth()
                .a11yButton("思考过程", if (open) "已展开" else "已收起")
                .clickable { open = !open }
                .padding(vertical = 4.dp),
        ) {
            Text("💭", fontSize = 12.sp, modifier = Modifier.a11yDecorative()) // token-audit: decorative glyph
            Spacer(Modifier.width(8.dp))
            Text(
                when {
                    streaming -> "思考中…"
                    thinkMs > 0L -> "思考了 " + String.format(java.util.Locale.US, "%.1f", thinkMs / 1000.0) + " 秒"
                    else -> "思考过程"
                },
                style = Neph.type.caption, color = Neph.colors.muted,
            )
            Spacer(Modifier.width(8.dp))
            Text(if (open) "收起 ▾" else "展开 ▸", style = Neph.type.label, color = Neph.colors.muted)
            Spacer(Modifier.weight(1f))
            // ★ 2026-12-06：给个字数，超长思考一眼知道（不展开也能判断值不值得点）
            if (text.isNotBlank()) Text("${text.length} 字", style = Neph.type.caption, color = Neph.colors.muted)
        }
        if (open) {
            HorizontalDivider(Modifier.padding(vertical = 4.dp), color = cs.outlineVariant)
            SelectionContainer {
                Text(
                    text.ifBlank { "（思考中…）" },
                    Modifier.heightIn(max = 260.dp).verticalScroll(rememberScrollState()),
                    style = Neph.type.body, color = Neph.colors.muted,
                )
            }
        }
    }
}

/**
 * ★★ r174：QQ 式**语音消息**（口径 09-27 00:43）—— 被朗读的那条助手消息，**主体就是语音条**：
 *   `▶ ▁▃▅▂▇▃ 3″` ＋ 下面一个「**转文字**」可展开（点开看全文）
 *   · 左：播放/暂停圆钮；中：波形（播放时**按进度染色**）；右：时长
 *   · 点一下播、再点暂停；**只允许一条在播**（点新的停旧的，TtsManager 收口）
 *   · 合成结果缓存：同一条消息二次点播不重新合成
 *   · ★ 没被朗读的消息**不受影响**，照旧纯文字
 */
@Composable
private fun VoiceMessage(
    text: String,
    expanded: Boolean,
    onToggleExpand: () -> Unit,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val ui by TtsManager.ui.collectAsState()
    val key = "tts:" + text.hashCode()
    val active = ui.key == key
    val playing = active && ui.playing
    val preparing = active && ui.preparing
    val durationMs = if (active && ui.durationMs > 0) ui.durationMs else TtsManager.durationOf(key)
    val positionMs = if (active) ui.positionMs else 0L
    val bars = TtsManager.barsOf(key, text)
    val realBars = TtsManager.barsIsReal(key)
    val progress = if (durationMs > 0) (positionMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f
    // ★★ r223（乙-33）：拖动 seek —— 拖动中的**预览位置**（null = 没在拖）
    var scrubMs by remember(key) { mutableStateOf<Long?>(null) }
    val previewMs = scrubMs
    val shownMs = previewMs ?: positionMs
    val shownProgress = if (durationMs > 0) (shownMs.toFloat() / durationMs).coerceIn(0f, 1f) else progress
    val err = if (active) ui.error else ""

    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Start) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceVariant,
            shape = MaterialTheme.shapes.large,
            modifier = Modifier.widthIn(max = 320.dp),
        ) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    // ★★ r239：播放键 —— 读得出「播放/暂停」（含状态）；触达 48dp（内圈视觉仍 34dp）
                    Box(
                        Modifier
                            .size(48.dp)
                            .a11yButton(if (playing) "暂停" else "播放")
                            .clickable { TtsManager.toggle(ctx, key, text) },
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier
                                .size(34.dp)
                                .clip(androidx.compose.foundation.shape.CircleShape)
                                .background(MaterialTheme.colorScheme.primary)
                                .a11yDecorative(),
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(if (playing) "⏸" else "▶", color = MaterialTheme.colorScheme.onPrimary, fontSize = 14.sp) // token-audit: decorative glyph
                        }
                    }
                    Spacer(Modifier.width(8.dp))
                    // ★★ r223：波形可拖拽定位（仅时长已知＝已合成时可拖）；拖动显预览时间、松手续播
                    Wave(
                        bars = bars,
                        progress = shownProgress,
                        thumb = previewMs?.let { if (durationMs > 0) (it.toFloat() / durationMs).coerceIn(0f, 1f) else 0f },
                        interactive = durationMs > 0,
                        modifier = Modifier.width(140.dp),
                        onScrubStart = { TtsManager.scrubBegin() },
                        onScrub = { frac ->
                            if (durationMs > 0) {
                                val ms = (frac * durationMs).toLong().coerceIn(0L, durationMs)
                                scrubMs = ms
                                TtsManager.scrubTo(ctx, key, ms)
                            }
                        },
                        onScrubEnd = {
                            val ms = scrubMs ?: positionMs
                            scrubMs = null
                            TtsManager.endScrub(ctx, key, ms)
                        },
                    )
                    Spacer(Modifier.width(8.dp))
                    Column(horizontalAlignment = Alignment.End) {
                        Text(
                            when {
                                previewMs != null -> "${fmtFine(previewMs)} / ${fmtDuration(durationMs)}"
                                preparing -> "合成中…"
                                durationMs > 0 -> fmtDuration(durationMs)
                                else -> "--″"
                            },
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                        // ★★ r223：没合成 ⇒ 波形是**静态示意**（如实标，✗ 不假装是真波形）
                        if (!realBars) {
                            Text("示意", style = Neph.type.micro, color = Neph.colors.muted)
                        }
                    }
                }
                // ★ 正文折叠成「转文字」可展开（同 QQ）
                Text(
                    if (expanded) "收起" else "转文字",
                    style = Neph.type.body, color = Neph.colors.muted,
                    // ★★ r239：读得出「转文字/收起」
                    modifier = Modifier.a11yRoleButton()
                        .clickable { onToggleExpand() }.padding(top = 8.dp, start = 4.dp),
                )
                if (expanded) {
                    HorizontalDivider(Modifier.padding(vertical = 8.dp))
                    SelectionContainer { Text(text, style = Neph.type.body) }
                }
                if (err.isNotBlank()) {
                    Text("⚠ $err", style = Neph.type.caption, color = Neph.colors.danger, modifier = Modifier.padding(top = Neph.spacing.space1))
                }
            }
        }
    }
}

/** 波形：未播的用浅色，播过的按进度染成主色（同 QQ）
 *  ★★ r223（乙-33）：更密（$BAR_N 柱）＋更圆润；★ **可拖拽 seek**；★ 拖动时画**落点指示** */
@Composable
internal fun Wave(
    bars: List<Float>,
    progress: Float,
    modifier: Modifier = Modifier,
    height: androidx.compose.ui.unit.Dp = 22.dp,
    thumb: Float? = null,
    interactive: Boolean = false,
    onScrubStart: () -> Unit = {},
    onScrub: (Float) -> Unit = {},
    onScrubEnd: () -> Unit = {},
) {
    val on = MaterialTheme.colorScheme.primary
    // ★ r223：未播色改为**看得见的**浅灰（原 outlineVariant 与气泡底色几乎同色 ⇒ 波形看不见）
    val off = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    val dragMod = if (interactive) {
        Modifier.pointerInput(bars.size) {
            detectHorizontalDragGestures(
                onDragStart = { off0 ->
                    onScrubStart()
                    onScrub((off0.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f))
                },
                onDragEnd = { onScrubEnd() },
                onDragCancel = { onScrubEnd() },
                onHorizontalDrag = { change, _ ->
                    onScrub((change.position.x / size.width.coerceAtLeast(1)).coerceIn(0f, 1f))
                    change.consume()
                },
            )
        }
    } else Modifier
    // ★★ r239（乙-50 · A10）：波形是**装饰**（静态示意时读屏跳过）；可拖定位时才给一句说明
    val a11y = if (interactive) Modifier.semantics { contentDescription = "语音波形，可拖动定位" }
    else Modifier.a11yDecorative()
    Canvas(modifier.then(dragMod).then(a11y).height(height)) {
        val n = bars.size.coerceAtLeast(1)
        val gap = size.width / (n * 5f)
        val bw = ((size.width - gap * (n - 1)) / n).coerceAtLeast(1f)
        bars.forEachIndexed { i, v ->
            val h = v.coerceIn(0.1f, 1f) * size.height
            val x = i * (bw + gap)
            val top = (size.height - h) / 2f
            val frac = (i + 0.5f) / n
            drawRoundRect(
                color = if (frac <= progress) on else off,
                topLeft = Offset(x, top), size = Size(bw, h),
                cornerRadius = CornerRadius(bw / 2f, bw / 2f),
            )
        }
        // ★ 拖动落点指示：一条通高的圆角竖标
        if (thumb != null) {
            val tw = 3f
            val cx = (thumb.coerceIn(0f, 1f) * size.width - tw / 2f).coerceIn(0f, (size.width - tw).coerceAtLeast(0f))
            drawRoundRect(
                color = on,
                topLeft = Offset(cx, 0f), size = Size(tw, size.height),
                cornerRadius = CornerRadius(tw / 2f, tw / 2f),
            )
        }
    }
}

private fun fmtDuration(ms: Long): String {
    val total = (ms / 1000).coerceAtLeast(0)
    return if (total < 60) "${total}″" else "${total / 60}′${(total % 60).toString().padStart(2, '0')}″"
}

/** ★ r223：拖动预览时间用（带一位小数，跟手） */
private fun fmtFine(ms: Long): String =
    String.format(java.util.Locale.US, "%.1f″", ms / 1000.0)

/**
 * ★ r174：ASR 录音反馈条（**就地画，不是浮层**）—— 状态 + 音量条 + 停止
 *   · 音量 = 客户端 RMS→0~1（口径 §3.6）；转写实时进输入框
 *   · 出错/没引擎 ⇒ **如实说**（能力位如实）
 */
@Composable
private fun AsrBanner(s: AsrState, onStop: () -> Unit, modifier: Modifier = Modifier) {
    val label = when (s.status) {
        AsrStatus.CONNECTING -> "🎤 正在准备…"
        AsrStatus.LISTENING -> "🎤 在听…（说完点■）"
        AsrStatus.STOPPING -> "🎤 收尾…"
        AsrStatus.ERROR -> "⚠ ${s.errorMessage.ifBlank { "识别失败" }}"
        AsrStatus.IDLE -> ""
    }
    Row(modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(
            label, style = Neph.type.label,
            color = if (s.status == AsrStatus.ERROR) Neph.colors.danger else Neph.colors.primary,
        )
        if (s.status == AsrStatus.LISTENING || s.status == AsrStatus.CONNECTING) {
            Spacer(Modifier.width(8.dp))
            // 音量条（最近 12 个）
            val amps = s.amplitudes.takeLast(12)
            Row(verticalAlignment = Alignment.CenterVertically) {
                amps.forEach { a ->
                    Box(
                        Modifier
                            .padding(horizontal = 4.dp)
                            .size(width = 3.dp, height = (6 + (a * 18)).dp.coerceAtMost(20.dp))
                            .clip(MaterialTheme.shapes.extraSmall)
                            .background(MaterialTheme.colorScheme.primary),
                    )
                }
            }
            Spacer(Modifier.width(8.dp))
            TextButton(onClick = onStop) { Text("停止", style = Neph.type.body) }
        }
    }
}

/** ★★ r216（乙-25）：旧的「一大块工具卡」已退役 —— 工具/结果改为【分四类渲染】，
 *   实现全部搬到 `ui/ToolCards.kt`（药丸 / 记忆卡 / 表格卡 / 许可卡）。
 *   · 过程（工具调用）⇒ 一行药丸（可展开）
 *   · 结果（记忆 / 表格 / 结构化）⇒ 独立小卡
 *   · 许可/审批类 ⇒ **仍然显眼**（✗ 不许被收成小药丸）
 */

/**
 * ★★ r229（乙-40 · A4）：**导出会话**弹窗
 *   · 三种文本格式：Markdown / 纯文本 / JSON
 *   · 保存到… ⇒ SAF `ACTION_CREATE_DOCUMENT`（**用户自选目录/文件名**，✗ 不写死路径）
 *   · 复制到剪贴板（文本格式；长图不支持复制）
 *   · 长图 ⇒ 渲染一次会话为长图（分享用；分块渲染 ✗ 不 OOM）
 */
@Composable
private fun ExportDialog(
    onDismiss: () -> Unit,
    onSave: (SessionExport.Fmt) -> Unit,
    onSaveImage: () -> Unit,
    onCopy: (SessionExport.Fmt) -> Unit,
) {
    var fmt by remember { mutableStateOf(SessionExport.Fmt.MD) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("导出这个会话") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState()).selectableGroup()) {
                Text("导出格式（保留工具调用与附件占位）", style = Neph.type.caption, color = Neph.colors.muted)
                Spacer(Modifier.height(8.dp))
                SessionExport.Fmt.entries.forEach { f ->
                    SettingsRadioRow(f.label, fmt == f, { fmt = f }, description = when (f) {
                        SessionExport.Fmt.MD -> "可读 · 带角色/时间/工具调用/附件"
                        SessionExport.Fmt.TXT -> "最省 · 纯文本"
                        SessionExport.Fmt.JSON -> "归档 · 角色/时间/工具调用/附件元数据"
                    })
                }
                Spacer(Modifier.height(8.dp))
                HorizontalDivider()
                Spacer(Modifier.height(8.dp))
                Text("长图（分享用）", style = Neph.type.bodyStrong)
                Text("把整段会话渲染成一张 PNG · 分块渲染不 OOM", style = Neph.type.label, color = Neph.colors.muted)
            }
        },
        confirmButton = {
            TextButton(onClick = { onSave(fmt) }) { Text("保存到…") }
        },
        dismissButton = {
            Row {
                TextButton(onClick = { onCopy(fmt) }) { Text("复制到剪贴板") }
                TextButton(onClick = onSaveImage) { Text("导出长图") }
            }
        },
    )
}

// =====================================================================================
// ★★ r278（P2 · 作者 20:23/20:26/20:34）：**思考深度滑杆 sheet**
//   · 5 档（关/自动/低/中/高）—— 带**刻度点** · 拖动**吸附** · 上方显**中文档名** · 切完**立刻作用当前会话**
//   · ✗ 砍掉「最低/minimal」「极高/xhigh」「最高/max」：后两者在 OpenAI 线上**本就不区分**（都发 high）
//   · ★ 端点上不区分的档 ⇒ **就近降级发送 ＋ 如实标注**（✗ 不假装生效）
//   · ★ 老数据兼容：原来设过极高/最高/最低的会话 ⇒ **就近归到 高/低**（✗ 不丢设置，只收敛），界面如实说明
// =====================================================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ThinkingDepthSheet(
    convId: Long,
    currentId: String,
    onPick: (String) -> Unit,
    onClose: () -> Unit,
) {
    val levels = listOf(
        ReasoningLevel.OFF, ReasoningLevel.AUTO, ReasoningLevel.LOW,
        ReasoningLevel.MEDIUM, ReasoningLevel.HIGH,
    )
    val curEnum = ReasoningLevel.of(currentId)
    val initIdx = when (curEnum) {
        ReasoningLevel.OFF -> 0
        ReasoningLevel.AUTO -> 1
        ReasoningLevel.LOW -> 2
        ReasoningLevel.MEDIUM -> 3
        ReasoningLevel.HIGH, ReasoningLevel.XHIGH, ReasoningLevel.MAX -> 4
    }
    var idx by remember(currentId) { mutableStateOf(initIdx.toFloat()) }
    val wire = ReasoningWire.of(top.nephari.Prefs.baseUrl)
    var expanded by remember { mutableStateOf(top.nephari.Prefs.reasoningExpanded) }
    fun hintOf(lv: ReasoningLevel): String = when (wire) {
        ReasoningWire.GEMINI_BUDGET -> "thinkingBudget ${lv.budget}"
        ReasoningWire.OPENAI_EFFORT -> lv.effort?.let { "reasoning_effort $it" } ?: "不发"
        ReasoningWire.NONE -> "不支持"
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val curIdx = idx.roundToInt().coerceIn(0, levels.size - 1)
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = sheetState,
        // ★★ r279（B6）：半透明底
        containerColor = Neph.colors.surfaceElevated.copy(alpha = 0.96f),
    ) {
        // ★★ 2026-12-05：顶部补 space3 留白 —— 标题不再紧贴拖拽把手（视觉压迫感）
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = Neph.spacing.space3, bottom = 16.dp)) {
            Text("调整模型思考深度", style = Neph.type.h2)
            Text(
                "并非所有模型都支持深度调整。请参考模型和提供商文档。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
            Spacer(Modifier.height(12.dp))
            Row(verticalAlignment = Alignment.CenterVertically) {
                Icon(IcBulb, contentDescription = null, modifier = Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                Spacer(Modifier.width(8.dp))
                Text(levels[curIdx].label, style = Neph.type.h2)
                Spacer(Modifier.weight(1f))
                Text(hintOf(levels[curIdx]), style = Neph.type.label, color = Neph.colors.muted)
            }
            Spacer(Modifier.height(4.dp))
            ModernSlider(
                value = idx,
                valueRange = 0f..(levels.size - 1).toFloat(),
                onValueChange = { idx = it.roundToInt().toFloat() },       // ★ 拖动吸附到最近刻度
                onValueChangeFinished = { onPick(levels[curIdx].id) },
                valueFormatter = { levels[it.roundToInt().coerceIn(0, levels.size - 1)].label },
            )
            // 刻度点（当前高亮 · 可点选）
            androidx.compose.foundation.layout.FlowRow(
                Modifier.fillMaxWidth().selectableGroup(),
                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
            ) {
                levels.forEachIndexed { i, lv ->
                    Column(
                        Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).clip(MaterialTheme.shapes.small)
                            .selectable(selected = i == curIdx, role = androidx.compose.ui.semantics.Role.RadioButton,
                                onClick = { idx = i.toFloat(); onPick(lv.id) })
                            .padding(vertical = 4.dp, horizontal = 8.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Box(
                            Modifier.size(if (i == curIdx) 10.dp else 6.dp).clip(CircleShape)
                                .background(if (i == curIdx) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant),
                        )
                        Spacer(Modifier.height(4.dp))
                        Text(lv.label, style = Neph.type.label, color = Neph.colors.muted)
                    }
                }
            }
            Spacer(Modifier.height(12.dp))
            Text(
                "端点线：${wire.label}" +
                    (if (wire == ReasoningWire.NONE) "，当前端点不发送推理参数" else "") +
                    " · 来源=${top.nephari.Prefs.reasoningSourceForConv(convId)}",
                style = Neph.type.label, color = Neph.colors.muted,
            )
            if (curEnum == ReasoningLevel.XHIGH || curEnum == ReasoningLevel.MAX) {
                Text(
                    "原设置「${curEnum.label}」已就近匹配为「高」",
                    style = Neph.type.label, color = Neph.colors.accent,
                )
            }
            Spacer(Modifier.height(12.dp))
            HorizontalDivider()
            // ★ 2026-12-06：展示侧总开关 —— 「思维链可选」：关掉后气泡上不画折叠区（模型该思考照思考）
            var showReason by remember { mutableStateOf(top.nephari.Prefs.showReasoning) }
            SettingsToggleRow("显示思考过程", showReason,
                { showReason = it; top.nephari.Prefs.showReasoning = it }, Modifier.padding(top = 8.dp),
                description = if (showReason) "开 —— 回复上方显示可折叠的思考过程" else "关 —— 不显示思考过程（不影响模型是否思考）",
            )
            SettingsToggleRow("思考段默认展开", expanded,
                { expanded = it; top.nephari.Prefs.reasoningExpanded = it }, Modifier.padding(top = 8.dp))
            TextButton(onClick = { onPick(""); onClose() }, modifier = Modifier.a11yButton("跟全局默认")) { Text("跟全局默认") }
        }
    }
}

// =====================================================================================
// ★★ r278（P2）：**搜索源**选择 sheet（输入栏左侧 🔍）
//   · 列出现有搜索源；点一家 ⇒ 选中（`SearchStore` 是**单选**：启用谁就关别人）
//   · 没配任何源 ⇒ 如实说「去 设置 → 搜索 里加一家」
// =====================================================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SearchSourceSheet(onClose: () -> Unit, onOpenSettings: () -> Unit = {}) {
    var vtick by remember { mutableStateOf(0) }
    var showCustom by remember { mutableStateOf(false) }
    val all = remember(vtick) { runCatching { top.nephari.data.SearchStore.all() }.getOrDefault(emptyList()) }
    val selId = all.firstOrNull { it.enabled }?.id
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = sheetState,
        // ★★ r279（B6）：半透明底
        containerColor = Neph.colors.surfaceElevated.copy(alpha = 0.96f),
    ) {
        // ★★ 2026-12-05：顶部补 space3 留白 —— 标题行不再贴着手柄
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(start = 16.dp, end = 16.dp, top = Neph.spacing.space3, bottom = 16.dp)) {
            // 标题 ＋ 右上齿轮（⇒ 设置里的搜索页）
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("搜索源", style = Neph.type.h2, modifier = Modifier.weight(1f))
                IconButton(
                    onClick = { onClose(); onOpenSettings() },
                    modifier = Modifier.a11yButton("去设置里的搜索页"),
                ) { Icon(Icons.Default.Settings, contentDescription = null, modifier = Modifier.a11yDecorative()) }
            }
            Text(
                "选一家启用（单选：启用谁就关掉别人）；也可选「不用」",
                style = Neph.type.label, color = Neph.colors.muted,
            )
            Spacer(Modifier.height(8.dp))
            // ★ 「不用」
            Column(Modifier.selectableGroup()) {
                SettingsRadioRow("不使用搜索", selId == null,
                    { runCatching { top.nephari.data.SearchStore.selectNone() }; vtick++ })
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                if (all.isEmpty()) {
                    Text("暂未配置搜索源，可前往「设置 → 搜索」中添加。", style = Neph.type.body, color = Neph.colors.muted)
                } else {
                    all.forEach { p ->
                        SettingsRadioRow(p.label, p.id == selId, {
                            runCatching { top.nephari.data.SearchStore.patch(p.id, null, null, true) }
                            vtick++
                        }, description = top.nephari.data.SearchStore.kindLabel(p))
                    }
                }
            }
            HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
            // ★ ＋自定义
            TextButton(onClick = { showCustom = true }) {
                Text("＋ 自定义", style = Neph.type.body)
            }
        }
    }
    if (showCustom) {
        CustomSearchDialog(
            onDismiss = { showCustom = false },
            onSaved = { vtick++ },
        )
    }
}

/** ★★ r279（B8）：自定义搜索源（名称 / URL / Key / 结果数）—— 存进现有 SearchStore（加法式，✗ 不另造存储） */
@Composable
private fun CustomSearchDialog(onDismiss: () -> Unit, onSaved: () -> Unit) {
    var name by remember { mutableStateOf("") }
    var url by remember { mutableStateOf("") }
    var key by remember { mutableStateOf("") }
    var count by remember { mutableStateOf(top.nephari.data.SearchStore.resultCount.toString()) }
    var err by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("添加自定义搜索源") },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text("名称") }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = url, onValueChange = { url = it }, singleLine = true, label = { Text("接口地址 URL（SearXNG 形状：GET {URL}/search?q=…）") }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = key, onValueChange = { key = it }, singleLine = true, label = { Text("API Key（可选；免认证留空）") }, modifier = Modifier.fillMaxWidth())
                Spacer(Modifier.height(8.dp))
                OutlinedTextField(value = count, onValueChange = { count = it.filter { ch -> ch.isDigit() } }, singleLine = true, label = { Text("结果数（参数，1–50）") }, modifier = Modifier.fillMaxWidth())
                err?.let { Text(it, style = Neph.type.caption, color = Neph.colors.danger, modifier = Modifier.padding(top = Neph.spacing.space2)) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val n = name.trim(); val u = url.trim()
                if (n.isBlank() || u.isBlank()) { err = "名称 / URL 不能空"; return@TextButton }
                runCatching {
                    top.nephari.data.SearchStore.resultCount = count.toIntOrNull() ?: 10
                    top.nephari.data.SearchStore.upsert(
                        top.nephari.data.SearchStore.Provider(
                            id = "custom-" + System.currentTimeMillis(),
                            label = n,
                            base = u,
                            key = key.trim(),
                            enabled = true,
                            kind = top.nephari.data.SearchStore.KIND_SEARXNG,
                            shape = top.nephari.data.SearchStore.SHAPE_RETRIEVAL,
                        )
                    )
                }.onFailure { err = "保存失败：${it.message}" }
                if (err == null) { onSaved(); onDismiss() }
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

// =====================================================================================
// ★★ r279（A1）：**位置卡片** —— 作者原话「做一个卡片反馈到会话里」
//   · 主信息＝**城市＋地名**（经纬度小字次要）＋「在地图中打开」
//   · ★ 能回放（重进 App 还在 —— 正文里带标记，`loadItems` 解出来）· 能复制（城市＋地名）· 能删除
//   · 样式走既有卡片体系（`GlassRow` ＋ `cardColor`，跟工具卡同一套）
// =====================================================================================
@Composable
private fun LocationCard(
    card: top.nephari.tools.LocationOnce.Card,
    appear: Boolean = false,
    onDelete: () -> Unit,
) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val clipboard = LocalClipboardManager.current
    val appearP = rememberAppear(appear)
    val appearDy = with(androidx.compose.ui.platform.LocalDensity.current) { 8.dp.toPx() }
    Column(
        Modifier.fillMaxWidth().graphicsLayer {
            alpha = appearP; translationY = (1f - appearP) * appearDy
        },
        horizontalAlignment = Alignment.End,
    ) {
        GlassRow(
            modifier = Modifier.fillMaxWidth(),
            shape = MaterialTheme.shapes.large,
            color = Neph.colors.surface,
        ) {
            Column(Modifier.padding(12.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Icon(
                        IcPlace, contentDescription = null,
                        modifier = Modifier.size(18.dp).a11yDecorative(),
                        tint = MaterialTheme.colorScheme.primary,
                    )
                    Spacer(Modifier.width(8.dp))
                    Text(
                        card.title, style = Neph.type.bodyStrong,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
                Spacer(Modifier.height(4.dp))
                // ★ 经纬度 = 次要小字（无坐标 ⇒ 如实说）
                Text(
                    card.subtitle,
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                Spacer(Modifier.height(8.dp))
                androidx.compose.foundation.layout.FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                ) {
                    TextButton(onClick = {
                        runCatching {
                            ctx.startActivity(
                                android.content.Intent(
                                    android.content.Intent.ACTION_VIEW,
                                    android.net.Uri.parse(card.mapUri()),
                                ).addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
                            )
                        }
                    }, modifier = Modifier.a11yButton("在地图中打开")) { Text("在地图中打开") }
                    TextButton(onClick = { clipboard.setText(AnnotatedString(card.title)) },
                        modifier = Modifier.a11yButton("复制位置（城市＋地名）")) { Text("复制") }
                    TextButton(onClick = onDelete, modifier = Modifier.a11yButton("删除这条位置卡片")) {
                        Text("删除", color = Neph.colors.danger)
                    }
                }
            }
        }
    }
}

// =====================================================================================
// ★★ r279（B5）：**对话系统提示** —— 看这条会话实际发的 system（只读）＋ 改**人格提示词**（现有机制）
//   · ★ 复用现有提示词机制（`PersonaStore` 的人格提示词），✗ 不新造 conv 级存储
//   · “看” = `session.systemText()`（本会话真的发给模型的 system 原文）
//   · “改” = 写当前人格提示词（空 ⇒ 回内置默认）
// =====================================================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SystemPromptSheet(
    systemText: String,
    onClose: () -> Unit,
) {
    val pid = remember { runCatching { top.nephari.data.PersonaStore.activeId() }.getOrDefault(0L) }
    var text by remember {
        mutableStateOf(runCatching { top.nephari.data.PersonaStore.activePrompt() }.getOrDefault(""))
    }
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    ModalBottomSheet(
        onDismissRequest = onClose,
        sheetState = sheetState,
        // ★★ r279（B6）：半透明底（背景花时也能看清；✗ 不写死颜色）
        containerColor = Neph.colors.surfaceElevated.copy(alpha = 0.96f),
    ) {
        // ★★ 2026-12-05：顶部补 space3 留白（底部已吃 imePadding，不加这一项标题会贴上手柄）
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).imePadding().padding(start = 16.dp, end = 16.dp, top = Neph.spacing.space3, bottom = 16.dp)) {
            Text("对话系统提示", style = Neph.type.h2)
            Text(
                "这条会话发给模型的 system = 当前人格的提示词（空，用内置默认）；改这里 = 改人格提示词。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
            Spacer(Modifier.height(12.dp))
            Text("当前生效（只读）", style = Neph.type.label, color = Neph.colors.primary)
            Text(
                systemText.ifBlank { "（空 —— 将用内置默认）" },
                style = Neph.type.body, fontFamily = FontFamily.Monospace,
                modifier = Modifier.fillMaxWidth().heightIn(max = 130.dp).verticalScroll(rememberScrollState()).padding(top = 4.dp),
            )
            Spacer(Modifier.height(12.dp))
            OutlinedTextField(
                value = text, onValueChange = { text = it },
                label = { Text("人格提示词（可改）") },
                modifier = Modifier.fillMaxWidth().heightIn(min = 96.dp),
                maxLines = 8,
            )
            Spacer(Modifier.height(8.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(
                    onClick = {
                        runCatching { top.nephari.data.PersonaStore.setPrompt(pid, text) }
                        onClose()
                    },
                    enabled = pid > 0L,
                    modifier = Modifier.a11yButton("保存为人格提示词"),
                ) { Text("保存为人格提示词") }
                TextButton(onClick = onClose, modifier = Modifier.a11yButton("关闭")) { Text("关闭") }
            }
        }
    }
}


/**
 * ★★ 2026-12-05：显示层正则的应用点（带缓存）。
 *
 * 为什么不在渲染里直接 apply：一条消息可能几万字，每帧重跑正则会把滚动拖垮。
 * 用 `key`（消息 id + 原文 + 规则引用）记住结果，规则没变就只算一次。
 */
@androidx.compose.runtime.Composable
private fun shownText(
    text: String,
    rules: List<top.nephari.data.PersonaRegex>,
    key: Long,
): String {
    if (rules.isEmpty()) return text
    return androidx.compose.runtime.remember(text, rules, key) {
        runCatching {
            top.nephari.data.RegexRules.apply(text, rules, top.nephari.data.PersonaRegex.Scope.DISPLAY)
        }.getOrDefault(text)
    }
}
