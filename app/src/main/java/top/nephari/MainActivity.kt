package top.nephari

import top.nephari.ui.NephariTheme
import top.nephari.data.CapabilityStore
import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.runtime.Composable
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.navigation3.runtime.NavKey
import androidx.navigation3.runtime.entryProvider
import androidx.navigation3.runtime.rememberNavBackStack
import androidx.navigation3.ui.NavDisplay
import kotlinx.serialization.Serializable
import top.nephari.bootstrap.EnvInstaller      // ★ r4：首次启动自铺 dex / 展开 Debian
import top.nephari.data.ConversationRepo       // ★ Step 2：会话/消息落库
import top.nephari.priv.PrivilegeManager
import top.nephari.ui.BackNav
import top.nephari.ui.ChatScreen
import top.nephari.ui.ConversationListScreen
import top.nephari.ui.rememberReduceMotion
import top.nephari.ui.MemoryScreen
import top.nephari.ui.SettingsScreen
import top.nephari.ui.SkillsScreen
import top.nephari.ui.VoiceModeScreen
import top.nephari.ui.ThemeStore
import top.nephari.ui.ThemedBackdrop
// ★★ 2026-12-06：系统分享（ACTION_SEND / SEND_MULTIPLE）
import android.content.Intent
import android.net.Uri
import top.nephari.ui.AttachRules
import top.nephari.ui.copyCapped
import top.nephari.ui.queryName
import top.nephari.ui.uniqueName
import androidx.compose.runtime.mutableStateOf
import java.io.File
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.background
import androidx.compose.ui.Modifier

/**
 * 导航做法：AndroidX Navigation 3
 *   —— 路由 = @Serializable 的 NavKey 类；宿主 = rememberNavBackStack + NavDisplay
 *
 * Step 2（2026-09-23）：入口改成**会话列表**，列表 → 会话（带 convId）→ 设置。
 */
@Serializable
data object ListRoute : NavKey

@Serializable
data object TavernRoute : NavKey

/** ★★ r232（乙-43）：收藏列表页（消息级收藏） */
@Serializable
data object FavoritesRoute : NavKey

/** ★★ r234（乙-45 · A5）：技能库管理页（新建/编辑/删除/复制/排序） */
@Serializable
data object SkillsRoute : NavKey

/** ★★ r236（乙-47）：MCP 服务器管理页（接外部 HTTP/SSE 型 MCP） */
@Serializable
data object McpRoute : NavKey

// ★★ r237（乙-48 · A6）：世界书（World Info）
@Serializable
data object WorldInfoRoute : NavKey

// ★★ r248（乙-59）：使用文档（内置，断网可看）
@Serializable
data object DocsRoute : NavKey

// ★★ r274（P4）：工作区文件管理页（聊天栏 ⋯ →「📁 工作区」）
@Serializable
data object WorkspaceRoute : NavKey

// ★★ r278（P1）：＋面板新页 —— 终端 / 扩展管理 / 压缩历史
@Serializable
data object TerminalRoute : NavKey

@Serializable
data object ExtManagerRoute : NavKey

@Serializable
data object CompressHistoryRoute : NavKey

@Serializable
data class ChatRoute(
    val convId: Long,
    val focusMsgId: Long = 0L,
    /** ★★ 2026-10-17（B7）：进来时**预填**到输入框的文字（定时提醒点开用；空 = 不填） */
    val prefill: String = "",
    /** ★★ 2026-12-06：分享进来时**已经落进盘上**（当前工作区目录）的文件名 ——
     *  与用户手动附图同一处落点，见 [top.nephari.ui.resolveAttachFile]；空 = 没有附件 */
    val attachments: List<String> = emptyList(),
) : NavKey

/**
 * ★★ 2026-12-06：**系统分享**解析出来的东西（纯数据）。
 *   · [text] = `EXTRA_TEXT` 原文（只有一个 url 也照收，不解析、不判断）
 *   · [uris] = `EXTRA_STREAM` 里的 uri 字符串（已去重、保持原顺序）
 *
 * 为什么做成纯数据：Intent 是 Android 框架对象，单测里造不出来；
 *   把「从 Intent 取字段」和「由字段得结论」拆开，后者（[sharePayloadOf] / [dedupeUris]）才测得动。
 */
internal data class SharePayload(
    val text: String = "",
    val uris: List<String> = emptyList(),
) {
    /** ★ 空载荷（无关的 action / 压根没内容）⇒ 当没分享过，✗ 不开新会话 */
    val isEmpty: Boolean get() = text.isBlank() && uris.isEmpty()
}

/** ★★ 2026-12-06：同一个 uri 重复出现只留一条（保持首次出现的顺序） */
internal fun dedupeUris(uris: List<String>): List<String> {
    val seen = LinkedHashSet<String>()
    val out = ArrayList<String>(uris.size)
    for (u in uris) {
        val s = u.trim()
        if (s.isEmpty()) continue
        if (seen.add(s)) out += s
    }
    return out
}

/**
 * ★★ 2026-12-06：`action` ＋ 已取出的文本/流 ⇒ 分享载荷（**纯逻辑**，Intent 剥离在 [parseShareIntent]）。
 *   · 只认 `ACTION_SEND` / `ACTION_SEND_MULTIPLE`；别的 action ⇒ 空载荷
 *   · 文本原样保留（只有一个 url 也照收 —— 模型自己会看）
 */
internal fun sharePayloadOf(action: String?, text: String?, uris: List<String>): SharePayload {
    if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return SharePayload()
    val t = text.orEmpty()
    return SharePayload(text = if (t.isBlank()) "" else t, uris = dedupeUris(uris))
}

/** ★ 取单个 `EXTRA_STREAM`（API 33 起换了签名；老写法带 @Suppress 兼容回去） */
@Suppress("DEPRECATION")
private fun shareStreamOf(intent: Intent): Uri? = runCatching {
    if (Build.VERSION.SDK_INT >= 33) intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java)
    else intent.getParcelableExtra<Uri>(Intent.EXTRA_STREAM)
}.getOrNull()

/** ★ 取多个 `EXTRA_STREAM`（`ACTION_SEND_MULTIPLE` 用；同样两套签名） */
@Suppress("DEPRECATION")
private fun shareStreamsOf(intent: Intent): List<Uri> = runCatching {
    val raw: ArrayList<Uri>? = if (Build.VERSION.SDK_INT >= 33)
        intent.getParcelableArrayListExtra(Intent.EXTRA_STREAM, Uri::class.java)
    else intent.getParcelableArrayListExtra<Uri>(Intent.EXTRA_STREAM)
    raw.orEmpty().filterNotNull()
}.getOrDefault(emptyList())

/**
 * ★★ 2026-12-06：把「分享到 Nephari」的 Intent 拆成 [SharePayload]。
 *   · 空 intent / 无关 action ⇒ 空载荷（✗ 不抛）
 *   · 只取字段，不做 IO（uri 要等后台线程才去读，✗ 别在主线程开流）
 */
internal fun parseShareIntent(intent: Intent?): SharePayload {
    if (intent == null) return SharePayload()
    val action = intent.action ?: return SharePayload()
    if (action != Intent.ACTION_SEND && action != Intent.ACTION_SEND_MULTIPLE) return SharePayload()
    val text = runCatching { intent.getCharSequenceExtra(Intent.EXTRA_TEXT)?.toString() }.getOrNull()
    val uris = when (action) {
        Intent.ACTION_SEND -> listOfNotNull(shareStreamOf(intent)).map { it.toString() }
        else -> shareStreamsOf(intent).map { it.toString() }
    }
    return sharePayloadOf(action, text, uris)
}

@Serializable
data class SettingsRoute(val page: String = "menu") : NavKey

@Serializable
data class MemoryRoute(val level: String = "home", val persona: Long = 0L, val kind: String = "owned") : NavKey

/** ★★ 乙-10（r201）：语音会话（通话式界面）—— `--es go voice --el conv <id>` */
@Serializable
data class VoiceRoute(val convId: Long) : NavKey

/**
 * ★★ r278（P0-2）：**路由级页面层** —— 先铺**本页自己的背景**（窗口对齐副本・随页面反向平移，见 [PageBackdrop]），
 *   再放页面内容。⇒ 预测性返回半滑／路由切换时，页面半透明透出的是**本页背景**，✗ 不是下一页的内容。
 */
@Composable
private fun RoutePage(content: @Composable () -> Unit) {
    Box(Modifier.fillMaxSize()) {
        top.nephari.ui.PageBackdrop()
        content()
    }
}

class MainActivity : ComponentActivity() {
    /**
     * ★★ 2026-12-06：**分享进来**的那一轮 —— 文件在后台落好盘再跳聊天页。
     *   用 Compose 的可观察态（不是普通字段）：界面那边盯它一跳就进会话；
     *   `onNewIntent`（App 已在后台、又被分享拉起）也只改这个值 ⇒ 不靠"只 setIntent 不刷界面"那种假生效。
     */
    private val shareTarget = mutableStateOf<ChatRoute?>(null)

    /**
     * ★★ 2026-12-06：App 已在后台时被分享过来 —— 真正生效靠 [shareTarget]（界面盯着它）。
     *   `setIntent` 留着是为了后续还会读 `intent` 的路径（与冷启钩子同一口径）。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handleShareIntent(intent)
    }

    /**
     * ★★ 2026-12-06：系统分享（`ACTION_SEND` / `ACTION_SEND_MULTIPLE`）的处理入口：
     *   ① 解析在**主线程**（只读 extras，毫秒级）
     *   ② **复制文件在后台线程**（`ContentResolver` 开流/写盘可能很慢，✗ 不能压在主线程）
     *   ③ 收尾回主线程：建会话 ⇒ 置 [shareTarget] ⇒ 界面那条 `LaunchedEffect` 跳过去
     *   ★ 绝不自动发送：文字只预填、附件只挂待发条，让人先看一眼。
     */
    private fun handleShareIntent(intent: Intent?) {
        val payload = parseShareIntent(intent)
        if (payload.isEmpty) return
        Thread {
            val (names, notices) = landSharedFiles(payload.uris)
            runOnUiThread {
                val convId = runCatching { ConversationRepo.newConversation() }.getOrDefault(0L)
                // ★ 没收进来的附件如实说明 —— 接在预填文字末尾（输入框里看得见，✗ 不静默丢）
                val text = buildString {
                    append(payload.text)
                    if (notices.isNotEmpty()) {
                        if (isNotEmpty()) append("\n\n")
                        append("（分享进来的东西没全收下：").append(notices.joinToString("；")).append("）")
                    }
                }
                shareTarget.value = ChatRoute(
                    convId = convId,
                    focusMsgId = 0L,
                    prefill = text,
                    attachments = names,
                )
            }
        }.apply { isDaemon = true }.start()
    }

    /**
     * ★★ 2026-12-06：把分享来的 `content://` uri **复制进盘上**（当前工作区的可写目录 —— 与用户
     *   ［＋文件］手动附图同一处落点，✗ 不新造目录）。
     *
     *   为什么必须复制：别的 App 给的 uri 授权只管当下（进程/时机一变就过期）⇒ ✗ 不能把 uri
     *   存进待发列表；[copyCapped] 边读边卡上限（只允许写到「留够磁盘余量」），
     *   防未知大小的流把内存/磁盘榨爆。
     *
     * 返回 `(落盘文件名, 给用户看的如实说明)`；单个文件失败只跳过（✗ 不崩、✗ 不静默）。
     * ★ 只在后台线程调（开流 ＋ 写盘）。
     */
    private fun landSharedFiles(uris: List<String>): Pair<List<String>, List<String>> {
        if (uris.isEmpty()) return emptyList<String>() to emptyList()
        val app = applicationContext
        val workDir = runCatching {
            val wsId = top.nephari.data.PersonaStore.active()?.workspaceId
                ?: top.nephari.data.WorkspaceStore.ensureDefault(app)
            top.nephari.data.WorkspaceStore.rootOf(wsId)
                ?: top.nephari.data.WorkspaceStore.defaultWorkDir(app)
        }.getOrNull() ?: return emptyList<String>() to listOf("没有可用的工作区目录")
        workDir.mkdirs()
        val names = mutableListOf<String>()
        val notices = mutableListOf<String>()
        for (raw in uris) {
            if (names.size >= AttachRules.MAX_FILES_PER_MSG) {
                notices += "一次最多收 ${AttachRules.MAX_FILES_PER_MSG} 个附件，其余没进来"
                break
            }
            val u = runCatching { Uri.parse(raw) }.getOrNull() ?: continue
            val display = queryName(app, u) ?: "share_" + System.currentTimeMillis()
            val free = workDir.usableSpace
            if (free < AttachRules.DISK_RESERVE_BYTES) {
                notices += "磁盘空间不足，没进来：$display"
                continue
            }
            val safe = uniqueName(workDir, display)   // ★ 重名不覆盖（自动加序号）
            val dst = File(workDir, safe)
            val copied = runCatching {
                app.contentResolver.openInputStream(u)?.use { ins ->
                    copyCapped(ins, dst, free - AttachRules.DISK_RESERVE_BYTES)
                }
            }.getOrNull()
            if (copied == null) {
                notices += "读不了这个文件（已跳过）：$display"
                continue
            }
            names += safe
        }
        return names to notices
    }

    /**
     * ★★ 2026-12-05：切到后台 ⇒ 把待整理的会话记忆排上（之后空闲定时不一定走得完）。
     * 前台服务会跑完，不占界面。
     */
    override fun onStop() {
        super.onStop()
        runCatching { top.nephari.memory.ConsolidateScheduler.flushPending(this) }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Prefs.init(this)
        top.nephari.ui.UiState.darkMode = Prefs.darkMode   // ★ 兼容壳（主题配置已迁到 ThemeStore）
        // ★★ r224（乙-34 · A13）：主题（颜色/背景/不透明度/多套）—— 从持久化灌进 Compose 生效态
        top.nephari.ui.ThemeStore.init(this)
        CapabilityStore.init(this)
        top.nephari.data.ModelStore.init(this)   // ★ G1/G2：模型池（岗位表 / 会话级切换器都要读它）——「唯一正位」在此，UI 侧的 ensureInit 只作兜底
        top.nephari.data.SearchStore.init(this)   // ★ G4：搜索槽位表
        top.nephari.tools.ExecTool.init(this)   // ★ 执行体按档路由（root→helper chroot；裸装→proot）
        top.nephari.tools.LocalTools.init(this)   // ★★ r179：本地工具（local 域）—— 需要上下文的三个（剪贴板/屏幕时间/日历）
        top.nephari.engine.AgentEngine.init(this)  // ★ 工具注册按 caps 过滤   // ★ 能力表存储（漏了这句 → put 静默失败，探测结论写不进去）
        PrivilegeManager.init(this)
        // ★ 2026-12-06：ADB 看护的 ctx —— 「系统高权通道」页直接调 AdbHelperWatch.ensure()，
        //   不 init 会返回 noctx（「AdbHelperWatch.init(ctx) 没调」）
        top.nephari.priv.adb.AdbHelperWatch.init(this)
        // ★★ 乙-21（r212）：网络就绪 —— 注册网络监听（网络变化 ⇒ 重写沙盒 resolv.conf）；
        //   与下方「每次沙盒启动前重写」配套，保证换网 / 重启后沙盒里 `curl` 都能解析。
        top.nephari.bootstrap.SandboxNet.register(this)
        // ★★ 四档权限（2026-09-26）：路由日志落点 + 宿主面语义动作入口
        top.nephari.exec.TierRouter.init(this)
        top.nephari.tools.HostShell.init(this)
        // ★★ r175：无障碍（ui 域眼睛和手）—— 启动时跑一次「装包后被吊销 ⇒ 自动重开」检查
        Thread { runCatching { top.nephari.a11y.A11yExecutor.onAppLaunch(this) } }.start()
        ConversationRepo.init(this)          // ★ Step 2：开库（会话 + 消息 + tool_call/result）
        // ★★ r278（P1）：压缩历史只读台账（独立的 SharedPreferences，✗ 不碰既有 schema）
        top.nephari.data.CompressLedger.init(this)
        // ★★ r232（乙-43 · A3）：收藏 / 文件夹两个仓——★ 必须同步 init（否则列表页冷启读收藏/文件夹会 NPE）
        top.nephari.data.FavoritesRepo.init(this)
        top.nephari.data.ConvFolderRepo.init(this)
        // ★★ r233（乙-44 · A2）：分支选中态仓 —— ★ 必须同步 init（否则聊天页读分支会 NPE）
        top.nephari.data.BranchRepo.init(this)
        // ★★ r234（乙-45 · A5）：技能库仓 —— ★ 必须同步 init（否则技能页/选择器读库会 NPE）
        top.nephari.data.SkillRepo.init(this)
        // ★★ r236（乙-47）：MCP 服务器仓 —— ★ 必须同步 init（否则设置页读库会 NPE），并 init 保险柜
        top.nephari.data.McpRepo.init(this)
        // ★★ r237（乙-48 · A6）：世界书仓 —— ★ 必须同步 init（否则设置页/聊天页读库会 NPE）
        top.nephari.data.WorldInfoRepo.init(this)
        // ★★ 乙-16（r207）修复：MemoryStore/UsageStore **必须同步 init**。
        //   它俩原来只在下方的异步块里 init ⇒ 冷启直接进「记忆」页时，
        //   `MemoryStore.d()` 抛 `未 init` ⇒ **记忆页冷启必崩**（实测 `go memory` 路径）。
        //   init 幂等（db!=null 就返回）⇒ 与下方异步那两行不冲突。
        top.nephari.memory.MemoryStore.init(this)
        top.nephari.data.UsageStore.init(this)

        // ★ Step 2：前台服务的通知权限（Android 13+ 不申请就看不到常驻通知）
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }

        // ★★ 2026-10-18：环境事件记账（插电/亮灭屏/网络切换）—— 给 local_env 用，不触发任何动作
        runCatching { top.nephari.tools.EnvEvents.install(this) }

        // ★★ 2026-10-17：每天 03:00 整理记忆（充电才做）—— 启动时补登记（重启/杀进程后不丢）
        runCatching { top.nephari.notif.DreamAlarms.schedule(this) }
        // ★★ 2026-12-05：**会话记忆**的整理不看闹钟 —— 按"还有没有新内容"补跑（进程被杀前没跑完的）
        Thread {
            runCatching { top.nephari.data.ConversationRepo.init(this) }
            runCatching { top.nephari.memory.ConsolidateScheduler.flushPending(this) }
        }.apply { isDaemon = true }.start()
        // ★ 同时把「待续跑」的那些重新登记（手机重启后闹钟会丢）
        runCatching {
            top.nephari.notif.DeferredStore.pending().forEach { top.nephari.notif.DeferredAlarms.schedule(this, it) }
        }

        // ★★ beta 0.3.x（2026-11-27）：**自动备份真正跑起来** —— 以前只有开关和 `backupDue()`，
        //   真正调起备份的那段代码只在自检钩子里 ⇒ 「开了自动备份但 App 从不备份」。
        //   这里启动时判一次（幂等、后台线程）；配了 WebDAV 且开着自动上传 ⇒ 顺手传一份副本。
        Thread {
            runCatching {
                val r = top.nephari.backup.BackupAuto.runIfDue(this)
                if (r.ran) android.util.Log.i("NephosBackup", "启动自动备份：${r.describe()}")
            }.onFailure { android.util.Log.w("NephosBackup", "启动自动备份失败：$it") }
        }.start()

        // ★★ 2026-10-17（B8）：唤醒开关是「记忆里开着、服务没起」时**打开 App 自愈补上** ——
        //   重启手机后服务不会自己回来（BOOT_COMPLETED 里起 microphone 型 FGS 在 Android 14+ 会被拒），
        //   所以这里兜一层：只要开关是开的、服务没在跑，就在前台时把它拉起来。
        runCatching {
            if (Prefs.wakeOn && !top.nephari.speech.WakeWordService.running) {
                top.nephari.speech.WakeWordService.start(this)
            }
        }

        // ★ r4：首次启动把内置素材铺好（rootfs 缺了才展开）——后台跑，进度在设置页
        // ★★ 2026-11-27：不再铺 helper dex（特权通道改为进程内直接 su）
        Thread {
            // ★ 2026-09-26：导出 App 自持 adb 公钥（→ filesDir/adb.pubkey）—— root 侧助手读它写 adb_keys
            //   （无线 connect 口按 adb_keys 认人；App 进程 exec su 被拒 error=13 ⇒ 交给 root 助手代劳）
            runCatching { top.nephari.net.AdbKey.writePubkeyForRoot(this) }
                .onFailure { android.util.Log.w("NephariAdb", "adb 公钥导出失败：$it") }
            if (!EnvInstaller.rootfsReady(this)) EnvInstaller.installRootfs(this)
            // ★ 2026-09-24：已铺好的也要跑一次配置（resolv.conf/hosts/hostname 幂等补齐）——
            //   否则换过资产/旧机的沙盒会一直缺网络配置（apt 解析失败）
            if (EnvInstaller.rootfsReady(this)) EnvInstaller.configureRootfs(this)
            // ★★ 乙-21（r212）：启动时按当前网络写一次 resolv.conf（自检原文看 logcat NephariDns）
            runCatching { top.nephari.bootstrap.SandboxNet.refresh(this) }
                .onSuccess { android.util.Log.i("NephariDns", "启动网络就绪：$it") }
            // ★★ 2026-11-27：helper 自动对齐随 helper 一起删了 —— su 后端没有常驻进程要对齐
            //   （align 现在一律 ok("no-helper")）；这里只把老残渣清一次（SuBackend.init 里已幂等做过）。
            // ★ 记忆层（未完成总览 B 组）：初始化 + **健康自检**
            //   （最阴的失败模式是“不报错、只是记不住” ⇒ 启动就自测一条已知记忆能不能召回）
            top.nephari.memory.MemoryStore.init(this)
            top.nephari.data.UsageStore.init(this)   // ★ B1/B2：usage 记账落库
            android.util.Log.i("NephariMem", "健康检查：" + top.nephari.memory.MemoryStore.health())
            // ★ 向量：分词器（纯 Kotlin WordPiece）从 assets 载词表
            try {
                val vt = assets.open("nephari-vocab.txt").bufferedReader().use { it.readText() }
                top.nephari.memory.NephariWordPiece.load(vt)
                android.util.Log.i("NephariTok", "词表加载 ✓ 条数=" + top.nephari.memory.NephariWordPiece.pieces("测试").size)
            } catch (e: Exception) {
                android.util.Log.e("NephariTok", "词表加载失败", e)
            }
            // ★ 向量：三级回落（45 号）「云端(测通) → 内置 → 关键词」的**唯一入口**
            //   （降级写死：判据⑦ —— “embedding 不可用 ⇒ 不是没有记忆”）
            try {
                val desc = top.nephari.memory.EmbeddingSource.apply(this)
                android.util.Log.i("NephariEmb", "向量就绪 ✓ " + desc +
                    " ｜当前身份向量 " + top.nephari.memory.MemoryStore.vectorCount() + " 条" +
                    " ｜旧身份(不参与) " + top.nephari.memory.MemoryStore.staleVectorCount() + " 条")
            } catch (t: Throwable) {
                android.util.Log.e("NephariEmb", "向量初始化异常（走关键词）", t)
            }
            val st = top.nephari.memory.MemoryStore.stats()
            android.util.Log.i("NephariMem", "记忆：共 ${st.count} 条 · 常驻 ${st.mainCount} 条 / ${st.mainTokens} token（预算 ${top.nephari.memory.MemoryStore.MAIN_MAX_ITEMS} 条 / ${top.nephari.memory.MemoryStore.MAIN_MAX_TOKENS} token）")
        }.start()

        // ★★ 2026-12-06：被「分享到 Nephari」冷启（App 没在跑）⇒ 冷启也要把分享接住
        handleShareIntent(intent)

        setContent {
            NephariTheme {
                // ★★ r224（乙-34 · A13）：全局背景层（三层）——
                //   ① 底层：**主题底色**（不透明）—— 保证不透明度 = 0 时仍有底，字照样读得清
                //   ② 自定义背景层（纯色/渐变/图，alpha = 不透明度）—— 叠在底色上
                //   ③ 内容（NavDisplay）—— “面”在它上面（不透明度 < 100% 时透出①+②）
                Box(Modifier.fillMaxSize().background(top.nephari.ui.LocalThemeScrimBase.current)) {
                    val th = ThemeStore.current
                    if (th.hasBg && th.globalBg) ThemedBackdrop(th, Modifier.fillMaxSize())
                    Surface(color = MaterialTheme.colorScheme.background) {
                    // ★ 测试导航钩子（2026-09-24）：`am start -n top.nephari/.MainActivity --es go settings`
                    //   用途：MIUI 不给 `adb shell input` 的 INJECT_EVENTS 权限 ⇒ 靠点击进不去设置页，
                    //   让 App 自己跳 ⇒ UI 验收（截图）不必去绕安全设置。
                    val startRoute: NavKey = when (intent.getStringExtra("go")) {
                        "settings" -> SettingsRoute()
                        "tavern" -> TavernRoute
                        // ★★ 2026-10-17（A3）：直接开【用量】页（截图 / 验收不用手点）
                        "usage" -> SettingsRoute("usage")
                        // ★★ 2026-10-17（A4）：直接开【崩溃日志】页
                        "crashlogs" -> SettingsRoute("crashlogs")
                        // ★★ 2026-10-17（A5）：直接开【模型参数】页
                        "mparams" -> SettingsRoute("mparams")
                        // ★★ 2026-10-17（B7）：直接开【定时提醒】页
                        "schedules" -> SettingsRoute("schedules")
                        // ★★ 2026-10-17（B8）：直接开【语音唤醒】页
                        "wake" -> SettingsRoute("wake")
                        // ★★ r179：直接开【本地工具】页（截图 / UI 验收不用手点）
                        "localtools" -> SettingsRoute("localtools")
                        // ★★ r186：直接开【权限声明】页
                        "permdecl" -> SettingsRoute("permdecl")
                        // ★★ r198（乙-7）：直接开【语音合成（多家 TTS）】页
                        "tts" -> SettingsRoute("tts")
                        // ★★ r204（乙-13）：直接开【备份与还原】页
                        "backup" -> SettingsRoute("backup")
                        // ★★ r210（乙-19）：直接开【用户档案】页
                        "profile" -> SettingsRoute("profile")
                        // ★★ r241（乙-52 · A11）：沙盒（工作区 · 可写目录）
                        "sbd" -> SettingsRoute("sbd")
                        // ★★ r246（乙-57 · 第 4 件）：直接开【关于】页（截图 / UI 验收不用手点）
                        "about" -> SettingsRoute("about")
                        // ★★ r218（乙-27 · 第 4 件）：直接开【人格】页（含头像自定义）
                        "personas" -> SettingsRoute("personas")
                        // ★★ r224（乙-34 · A13）：直接开【个性化主题】页
                        "theme" -> SettingsRoute("theme")
                        // ★★ r268（设置归类）：直接开【权限（四档 · 含许可表）】页
                        //   （原基线**缺**该直达钩子；纯增量补上，不影响任何既有钩子）
                        "tiers" -> SettingsRoute("tiers")
                        // ★★ 乙-12（r203）：记忆管理三级菜单 —— `--es go memory [--es mlevel home|personas|entries] [--el persona N] [--es mkind owned|incoming|outgoing]`
                        "memory" -> MemoryRoute(
                            level = intent.getStringExtra("mlevel") ?: "home",
                            persona = intent.getLongExtra("persona", 0L),
                            kind = intent.getStringExtra("mkind") ?: "owned",
                        )
                        // ★★ 乙-10（r201）：直接开【语音会话】（通话式界面；冷启动带会话 id）
                        "voice" -> VoiceRoute(intent.getLongExtra("conv", 0L))
                        // ★★ r232（乙-43 · A3）：直接开【收藏】页（截图 / UI 验收不用手点）
                        "favorites" -> FavoritesRoute
                        // ★★ r234（乙-45 · A5）：直接开【技能库】页（截图 / UI 验收不用手点）
                        "skills" -> SkillsRoute
                        // ★★ r236（乙-47）：直接开【MCP 服务器】页（截图 / UI 验收不用手点）
                        "mcp" -> McpRoute
                        // ★★ r237（乙-48 · A6）：直接开【世界书】页（截图 / UI 验收不用手点）
                        "worldinfo" -> WorldInfoRoute
                        // ★★ r238（乙-49 · A9）：直接开【会话列表】并**展开统一导航抽屉**
                        //   （MIUI 不给 `input tap` 的 INJECT_EVENTS 权限 ⇒ 靠它截图验收抽屉）
                        "nav" -> ListRoute
                        // ★★ r248（乙-59）：直接开【使用文档】页（截图 / UI 验收不用手点）
                        "docs" -> DocsRoute
                        // ★★ r274（P4）：直接开【工作区文件管理】页（截图 / UI 验收不用手点）
                        "workspace" -> WorkspaceRoute
                        // ★★ r248（乙-59）：直接开【权限（四档）】/【岗位表】页（截图用）
                        "tiers" -> SettingsRoute("tiers")
                        "slots" -> SettingsRoute("slots")
                        // ★★ 2026-10-17（B11）：**新建会话**（桌面小组件 / 长按快捷方式用）
                        "new" -> ChatRoute(
                            runCatching { top.nephari.data.ConversationRepo.newConversation() }.getOrDefault(0L),
                            0L,
                            prefill = intent.getStringExtra("prefill") ?: "",
                        )
                        // ★ G3 UI 验收用：直接开会话页（`--es go chat --el conv <id>`）
                        "chat" -> ChatRoute(intent.getLongExtra("conv", 0L), intent.getLongExtra("focus", 0L))
                        else -> ListRoute
                    }
                    // ★★ r238（乙-49 · A9）：`--es go nav`（或 `--es drawer 1`）⇒ 冷启就把统一导航抽屉展开
                    val startDrawer = intent.getStringExtra("go") == "nav" || intent.getBooleanExtra("drawer", false)
                    val backStack = rememberNavBackStack(startRoute)
                    // ★★ 2026-12-06：分享进来的那一轮 ⇒ 落盘完成就 push 进聊天页（✗ 不自动发送）
                    //   盯的是 Activity 上的可观察态 ⇒ `onNewIntent`（已在后台被分享拉起）那一支同样生效；
                    //   推完立刻清空（同一个载荷只消费一次）。
                    val sharedRoute = shareTarget.value
                    androidx.compose.runtime.LaunchedEffect(sharedRoute) {
                        if (sharedRoute != null) {
                            top.nephari.ui.NavDrawer.fromDrawer = false
                            backStack.add(sharedRoute)
                            shareTarget.value = null
                        }
                    }
                    // ★★ r249（乙-60 · 返回统一）：显式给 Nav3 传**三个**过渡（全部取自 `ui/BackNav`，唯一出处）
                    //   替换 Nav3 默认：push/pop = 700ms 淡入淡出；手势返回 = `scaleOut(0.7)`（作者报的「缩小」）
                    //   ⇒ 现在路由级与页内级（设置二级 / 记忆三级）**同一套**：跟手右移 ＋ 轻微缩放（缩 4%）
                    val reduceBack = rememberReduceMotion()
                    val backDur = if (reduceBack) 0 else BackNav.DUR
                    NavDisplay(
                        backStack = backStack,
                        onBack = { backStack.removeLastOrNull() },
                        transitionSpec = { BackNav.push(backDur) },
                        popTransitionSpec = { BackNav.pop(backDur) },
                        predictivePopTransitionSpec = { _ -> BackNav.predictivePop(backDur) },
                        entryProvider = entryProvider<NavKey> {
                            // ★★ 2026-12-06（UI/UX 重构）：列表页也套**路由级页面层**（PageBackdrop）
                            //   —— 与本文件其余 entry 一致。原先只有它没套 ⇒ 预测性返回半滑 / 切页那一下，
                            //   透出来的是「下一页的内容」而不是本页自己的背景（沉浸式衔接的一处断层）。
                            entry<ListRoute> { RoutePage {
                                ConversationListScreen(
                                    onOpenConversation = { id -> top.nephari.ui.NavDrawer.fromDrawer = false; backStack.add(ChatRoute(id)) },
                                    // ★★ 2026-10-17：搜索命中 ⇒ 带上消息 id，进去直接定位到那一条
                                    onOpenAt = { id, mid ->
                                        top.nephari.ui.NavDrawer.fromDrawer = false
                                        backStack.add(ChatRoute(id, mid))
                                    },
                                    onOpenSettings = { top.nephari.ui.NavDrawer.fromDrawer = false; backStack.add(SettingsRoute()) },
                                    // ★★ r232（乙-43）：收藏列表入口
                                    onOpenFavorites = { top.nephari.ui.NavDrawer.fromDrawer = false; backStack.add(FavoritesRoute) },
                                    // ★★ r238（乙-49 · A9）：`--es go nav` ⇒ 冷启就把抽屉展开（截图用）
                                    startDrawerOpen = startDrawer,
                                    // ★★ r238（乙-49 · A9）：统一导航抽屉 —— 唯一分流口（✗ 不散落在 UI）
                                    onNav = { id ->
                                        top.nephari.ui.NavDrawer.markLast(id)
                                        // ★★ r249 补（作者 09:45）：记住来源 —— 从抽屉进的页回归时抽屉展开
                                        top.nephari.ui.NavDrawer.fromDrawer = true
                                        when (id) {
                                            top.nephari.ui.NavDest.CHAT_LIST -> {}   // 已在会话列表
                                            top.nephari.ui.NavDest.TAVERN -> backStack.add(TavernRoute)
                                            top.nephari.ui.NavDest.FAVORITES -> backStack.add(FavoritesRoute)
                                            top.nephari.ui.NavDest.SKILLS -> backStack.add(SkillsRoute)
                                            top.nephari.ui.NavDest.MCP -> backStack.add(McpRoute)
                                            top.nephari.ui.NavDest.WORLDINFO -> backStack.add(WorldInfoRoute)
                                            top.nephari.ui.NavDest.MEMORY -> backStack.add(MemoryRoute())
                                            top.nephari.ui.NavDest.DOCS -> backStack.add(DocsRoute)
                                            // ★★ r274（P5）：抽屉顶部档案卡 ⇒ 用户档案页
                                            top.nephari.ui.NavDest.PROFILE -> backStack.add(SettingsRoute("profile"))
                                            // ★★ r275（P2）：人格页
                                            top.nephari.ui.NavDest.PERSONAS -> backStack.add(SettingsRoute("personas"))
                                            top.nephari.ui.NavDest.THEME -> backStack.add(SettingsRoute("theme"))
                                            top.nephari.ui.NavDest.SETTINGS -> backStack.add(SettingsRoute())
                                        }
                                    },
                                )
                            } }
                            // ★★ r232（乙-43）：收藏列表 —— 点一条 ⇒ 跳回原会话并定位到那条
                            entry<TavernRoute> { RoutePage {
                                top.nephari.ui.TavernScreen(onBack = { backStack.removeLastOrNull() })
                            } }
                            entry<FavoritesRoute> { RoutePage {
                                top.nephari.ui.FavoritesScreen(
                                    onBack = { backStack.removeLastOrNull() },
                                    onOpenFavorite = { cid, mid -> top.nephari.ui.NavDrawer.fromDrawer = false; backStack.add(ChatRoute(cid, mid)) },
                                )
                            } }
                            entry<ChatRoute> { route -> RoutePage {
                                ChatScreen(
                                    convId = route.convId,
                                    onBackToList = { backStack.removeLastOrNull() },
                                    onOpenSettings = { top.nephari.ui.NavDrawer.fromDrawer = false; backStack.add(SettingsRoute()) },
                                    onOpenVoiceMode = { top.nephari.ui.NavDrawer.fromDrawer = false; backStack.add(VoiceRoute(route.convId)) },
                                    focusMsgId = route.focusMsgId.takeIf { it > 0L },
                                    prefill = route.prefill,
                                    // ★★ 2026-12-06：分享进来的附件（已在盘上）⇒ 挂进待发附件条
                                    initialAttachments = route.attachments,
                                    // ★★ r234（乙-45 · A5）：输入栏「技能」选择器底部「管理技能库」⇒ 去技能库页
                                    onOpenSkills = { top.nephari.ui.NavDrawer.fromDrawer = false; backStack.add(SkillsRoute) },
                                    // ★★ r274（P4）：⋯ 面板「📁 工作区」⇒ 工作区文件管理页
                                    onOpenWorkspace = { top.nephari.ui.NavDrawer.fromDrawer = false; backStack.add(WorkspaceRoute) },
                                    // ★★ r278（P1）：＋面板新页入口
                                    onOpenTerminal = { top.nephari.ui.NavDrawer.fromDrawer = false; backStack.add(TerminalRoute) },
                                    onOpenExtManager = { top.nephari.ui.NavDrawer.fromDrawer = false; backStack.add(ExtManagerRoute) },
                                    onOpenCompressHistory = { top.nephari.ui.NavDrawer.fromDrawer = false; backStack.add(CompressHistoryRoute) },
                                )
                            } }
                            // ★★ r234（乙-45 · A5）：技能库管理页（CRUD）
                            entry<SkillsRoute> { RoutePage {
                                SkillsScreen(onBack = { backStack.removeLastOrNull() })
                            } }
                            // ★★ r236（乙-47）：MCP 服务器管理页（新增/编辑/删除/启用/测试连接/查看工具）
                            entry<McpRoute> { RoutePage {
                                top.nephari.ui.McpScreen(onBack = { backStack.removeLastOrNull() })
                            } }
                            // ★★ r237（乙-48 · A6）：世界书管理页（多本/条目/挂载/导入导出）
                            entry<WorldInfoRoute> { RoutePage {
                                top.nephari.ui.WorldInfoScreen(onBack = { backStack.removeLastOrNull() })
                            } }
                            // ★★ r248（乙-59）：使用文档页
                            entry<DocsRoute> { RoutePage {
                                top.nephari.ui.DocsScreen(onBack = { backStack.removeLastOrNull() })
                            } }
                            // ★★ r274（P4）：工作区文件管理页
                            entry<WorkspaceRoute> { RoutePage {
                                top.nephari.ui.WorkspaceScreen(onBack = { backStack.removeLastOrNull() })
                            } }
                            // ★★ r278（P1）：终端（沙盒 shell）
                            entry<TerminalRoute> { RoutePage {
                                top.nephari.ui.TerminalScreen(onBack = { backStack.removeLastOrNull() })
                            } }
                            // ★★ r278（P1）：扩展管理
                            entry<ExtManagerRoute> { RoutePage {
                                top.nephari.ui.ExtManagerScreen(onBack = { backStack.removeLastOrNull() })
                            } }
                            // ★★ r278（P1）：压缩历史
                            entry<CompressHistoryRoute> { RoutePage {
                                top.nephari.ui.CompressHistoryScreen(onBack = { backStack.removeLastOrNull() })
                            } }
                            entry<VoiceRoute> { route -> RoutePage {
                                VoiceModeScreen(
                                    convIdIn = route.convId,
                                    onExit = { backStack.removeLastOrNull() },
                                )
                            } }
                            entry<SettingsRoute> { route -> RoutePage {
                                SettingsScreen(
                                    onBack = { backStack.removeLastOrNull() },
                                    onOpenMemory = { top.nephari.ui.NavDrawer.fromDrawer = false; backStack.add(MemoryRoute()) },
                                    startPage = route.page,
                                    // ★★ r234（乙-45 · A5）：设置 → 技能库
                                    onOpenSkills = { top.nephari.ui.NavDrawer.fromDrawer = false; backStack.add(SkillsRoute) },
                                )
                            } }
                            entry<MemoryRoute> { route -> RoutePage {
                                MemoryScreen(
                                    onBack = { backStack.removeLastOrNull() },
                                    startLevel = route.level,
                                    startPersona = route.persona,
                                    startKind = route.kind,
                                )
                            } }
                        },
                    )
                    }
                }
            }
        }
    }
}
