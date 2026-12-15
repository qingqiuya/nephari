package top.nephari.ui

import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.data.Capability
import top.nephari.data.CapabilityStore
import top.nephari.data.Connection
import top.nephari.data.ModelEntry
import top.nephari.data.ModelStore
import top.nephari.data.SearchStore
import top.nephari.data.SlotRef
import top.nephari.data.SlotRole
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.nephari.ModelRole
import top.nephari.engine.VisionProbe
import androidx.activity.compose.PredictiveBackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material3.Icon
import androidx.compose.foundation.clickable
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.*
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import top.nephari.ui.NephAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.zIndex
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalContext
import android.content.Intent
import android.net.Uri
import top.nephari.BuildConfig
import top.nephari.EmbedSource
import top.nephari.ChatStyle
import top.nephari.Prefs
import top.nephari.memory.EmbeddingSource

/**
 * 设置页（第一版能省就省 —— 不逐条沿用那二十个分组）
 * 分组手法仍是它那套：Card 包一组条目
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SettingsScreen(onBack: () -> Unit, onOpenMemory: () -> Unit = {}, startPage: String = "menu", onOpenSkills: () -> Unit = {}) {
    // ★ 池子表兜底初始化（幂等）—— 「岗位表 / 搜索」都要读连接 / 模型清单。
    //   （`ModelStore.init` 原先**全仓没人调** ⇒ 池子一直是空的、写入还会 lateinit 崩）
    ModelStore.ensureInit(LocalContext.current.applicationContext)

    // ★★ 旧数据平滑（2026-09-25）：主配置有值但「主模型」岗位还没绑 ⇒ 自动补进池子。
    //   幂等、纯本机存储写入（**无网络**）；补成了刷一帧。
    var tick by remember { mutableStateOf(0) }
    LaunchedEffect(Unit) { if (adoptLegacyMainIfNeeded()) tick++ }
    // ★★ r274（P3a）：把【主页】滚动位置提到导航层持久 —— 进二级页再返回时**保持原处**（✗ 不再弹回顶部）
    val menuScroll = rememberScrollState()

    // ---------------- ★ ② 2026-09-25：设置页 = **入口清单**，各功能各自一个二级页 ----------------
    //   内部导航（不动 MainActivity）：进二级页时整棵 Scaffold 子树退出组合 ⇒ 回来一定是新的。
    //   结构：设置 → { 模型（池） · 搜索 · 岗位表 · 记忆 · 其他设置 }
    // ★★ 2026-10-17（A4）：崩溃日志份数（入口行副标题用；只数文件名，不读内容）
    val crashAppCtx = LocalContext.current.applicationContext
    val crashCount = remember(startPage) {
        runCatching {
            (crashAppCtx.filesDir.listFiles { f -> f.name.startsWith("crash-") && f.name.endsWith(".txt") }
                ?: emptyArray()).size
        }.getOrDefault(0)
    }
    var page by remember { mutableStateOf(if (startPage == "media") SettingsPage.MEDIA else if (startPage == "gen") SettingsPage.GEN else if (startPage == "localtools") SettingsPage.LOCALTOOLS else if (startPage == "permdecl") SettingsPage.PERMDECL else if (startPage == "tts") SettingsPage.TTS else if (startPage == "backup") SettingsPage.BACKUP else if (startPage == "profile") SettingsPage.PROFILE else if (startPage == "personas") SettingsPage.PERSONAS else if (startPage == "theme") SettingsPage.THEME else if (startPage == "mcp") SettingsPage.MCP else if (startPage == "worldinfo") SettingsPage.WORLDINFO else if (startPage == "sbd") SettingsPage.SANDBOXDIRS else if (startPage == "tiers") SettingsPage.TIERS else if (startPage == "slots") SettingsPage.SLOTS else if (startPage == "usage") SettingsPage.USAGE else if (startPage == "crashlogs") SettingsPage.CRASHLOGS else if (startPage == "mparams") SettingsPage.MPARAMS else if (startPage == "schedules") SettingsPage.SCHEDULES else if (startPage == "wake") SettingsPage.WAKE else if (startPage == "about") SettingsPage.ABOUT else SettingsPage.MENU) }
    // ★★ r275（P2）：★ 从【抽屉】直接进到某个**二级页**（startPage != menu）⇒ 返回要回【抽屉那一层】
    //   （✗ 不再落在设置一级页）。从聊天页/顶栏进设置的那条路（startPage==menu）**保持原样**。
    val fromDrawerEntry = top.nephari.ui.NavDrawer.fromDrawer && startPage != "menu"
    // ★★ 乙-36（r226 · A15 预测性返回 ＋ 修作者报的 bug）
    //   症状（作者 09-28 12:10 报）：在设置二级页按系统返回 ⇒ 被外层 NavHost 吃掉 ⇒ **整页弹回会话**。
    //   根因：二级页导航是本页内部的 `var page`（✗ 不在 NavHost 返回栈里）⇒ 系统返回无人拦。
    //   修法：二级页时先回 SettingsPage.MENU；**只有 MENU 时**才放行去 `onBack()`（＝退到会话页）✓
    //   ★ 走 `PredictiveBackHandler` ＝ OnBackInvokedDispatcher / BackEventCompat 同一条路（与 A15 预测性返回一致），
    //     且**手势拖动中先把「要退到的那页」画出来**：底页铺【设置主页】、二级页随进度右移 ⇒ 松手前就看得到目标页 ✓
    // ★★ r249（乙-60 · 返回统一 ＋ 降灵敏度）：与路由级（`ui/BackNav` / NavDisplay）**同一套**返回表现
    //   —— 跟手右移 ＋ 轻微缩放（缩 4%），✗ 不再是「只有右滑、无缩放」的老写法
    //   并加**门槛**：起手死区 `BackNav.DEAD_MIN_DP=24dp`（轻晃页面不动）＋ 完成门槛 `BackNav.MIN_COMMIT=0.28`
    //   （轻扫未达门槛 ⇒ **不回退**，弹回原位；只有明确拖动才退）—— 直击作者点名「太灵敏」
    val cfg = androidx.compose.ui.platform.LocalConfiguration.current
    val widthDp = cfg.screenWidthDp.toFloat()
    // ★★ r278（P0-2）：本页位移用得到 px 宽（页内级位移是 graphicsLayer.translationX）
    val widthPx = with(androidx.compose.ui.platform.LocalDensity.current) { widthDp.dp.toPx() }
    val deadFrac = if (cfg.screenWidthDp > 0) BackNav.DEAD_MIN_DP / widthDp else 0f
    val reduceM = rememberReduceMotion()
    val backDur = if (reduceM) 0 else BackNav.DUR
    val pbX = remember { Animatable(0f) }              // 手势进度 → 二级页位移（0=原位，1=移出）
    var pbLive by remember { mutableStateOf(false) }   // 手势进行中（决定底页是否组合出来）
    // ★★ r275（P2）：抽屉直接进来的二级页 ⇒ 系统返回也应一次性回抽屉层（✗ 不先落设置一级页）
    PredictiveBackHandler(enabled = page != SettingsPage.MENU) { progress ->
        pbLive = true
        var maxP = 0f
        var prevP = 0f
        var prevT = 0L
        var maxV = 0f                                  // 手势速度峰值（dp/s）
        var samples = 0                                // 预测性事件数（0 ⇒ 返回键/三键导航）
        try {
            progress.collect { ev ->
                val t = System.nanoTime()
                if (prevT != 0L) {
                    val dt = (t - prevT) / 1_000_000_000f
                    if (dt > 0.001f) maxV = maxOf(maxV, (ev.progress - prevP) / dt * widthDp)
                }
                prevP = ev.progress; prevT = t
                samples++
                maxP = maxOf(maxP, ev.progress)
                pbX.snapTo(BackNav.dragFraction(ev.progress, deadFrac))   // ★ 死区＋跟手（线性）
            }
            // ★ 降灵敏度：位移够 **或** 速度够（或根本没手势事件＝返回键）⇒ 才退；轻晃 / 小距离慢拖 ⇒ 弹回
            if (BackNav.shouldCommit(samples, maxP, maxV)) {
                pbX.animateTo(1f, tween(backDur, easing = BackNav.Easing))   // 明确拖动 ⇒ 退到设置主页
                // ★★ r275（P2）：抽屉直接进来的那一页 ⇒ 系统返回也一次性回抽屉层
                if (fromDrawerEntry) onBack() else page = SettingsPage.MENU
            } else {
                pbX.animateTo(0f, tween(backDur, easing = BackNav.Easing))   // ★ 轻扫 ⇒ 不回退（弹回）
            }
        } catch (c: CancellationException) {
            pbX.animateTo(0f, tween(backDur, easing = BackNav.Easing))       // 手势取消：弹回原位
            throw c
        } finally {
            pbX.snapTo(0f); pbLive = false
        }
    }
    // ★★ r249：二级页进入 = **右进**（从右侧整屏滑入）＋ 淡入 —— 与「返回 = 右出」**配对**
    //   （旧写法是「8dp 上移 ＋ 淡入」，与右出不成对 ⇒ 作者报的「进/出不配对」）
    val reduceMotion = rememberReduceMotion()
    val pageEnter = remember { Animatable(1f) }
    LaunchedEffect(page) {
        if (page != SettingsPage.MENU && !reduceMotion) {
            pageEnter.snapTo(0f)
            pageEnter.animateTo(1f, tween(BackNav.DUR, easing = BackNav.Easing))
        } else {
            pageEnter.snapTo(1f)          // ★ 减少动画 ⇒ 直接到位（✗ 无补间）
        }
    }
    // ★★ r274（P3b）：App 内返回按钮 ⇒ 与「系统手势 / 返回键」**同一套**表现（右滑出），✗ 不许瞬切
    val backScope = rememberCoroutineScope()
    val backToMenu: () -> Unit = {
        if (fromDrawerEntry) {
            // 抽屉进来的那一页 ⇒ 直接弹出整条 SettingsRoute ⇒ 回会话列表（抽屉自动展开）
            onBack()
        } else backScope.launch {
            if (reduceM) { page = SettingsPage.MENU; pbX.snapTo(0f) }
            else {
                pbX.animateTo(1f, tween(backDur, easing = BackNav.Easing))
                page = SettingsPage.MENU
                pbX.snapTo(0f)
            }
        }
    }

    Box(Modifier.fillMaxSize()) {
        // ② 二级页覆盖层（zIndex 抬到主页之上）：手势中随进度右移＋轻微缩小 ⇒ 透出底层【设置主页】
        if (page != SettingsPage.MENU) {
            Box(Modifier.fillMaxSize().zIndex(1f).graphicsLayer {
                val e = pageEnter.value
                // ★★ r275（P1）：返回/进入统一「右滑」—— ✗ 不再缩放
                translationX = size.width * (BackNav.enterOffsetFraction(e) + pbX.value)
                alpha = e
            }) {
                // ★★ r278（P0-2）：本页**自己的背景层**（窗口对齐 ＋ 反向平移）—— 页面半透明时透出的是
                //   **本页背景**，不再是下一页的内容 ⇒ 修「预测性返回半滑两页互透」
                PageBackdrop(offsetX = { widthPx * (BackNav.enterOffsetFraction(pageEnter.value) + pbX.value) })
                when (page) {
                    SettingsPage.POOL -> ModelPoolScreen(onBack = backToMenu)
                    // ★★ 2026-12-05：媒体 provider（图 / 视频）—— 岗位 + 能力标记 + 配额
                    SettingsPage.MEDIA -> MediaProviderScreen(onBack = backToMenu)
                    // ★★ 2026-12-06：【生图与多模态】—— 模型绑定 / 今日配额 / 默认画幅 / 存储与计费
                    SettingsPage.GEN -> GenMediaPageScreen(onBack = backToMenu, onGoMedia = { page = SettingsPage.MEDIA })
                    SettingsPage.SEARCH -> SearchPageScreen(onBack = backToMenu)
                    SettingsPage.SLOTS -> SlotsPageScreen(onBack = backToMenu, onGoPool = { page = SettingsPage.POOL }, onGoTts = { page = SettingsPage.TTS }, onGoGen = { page = SettingsPage.GEN })
                    // ★★ r198（乙-7）：语音合成（多家 TTS）二级页
                    SettingsPage.TTS -> TtsPageScreen(onBack = backToMenu)
                    SettingsPage.MISC -> MiscPageScreen(onBack = backToMenu)
                    SettingsPage.USAGE -> UsagePageScreen(onBack = backToMenu)
                    SettingsPage.CRASHLOGS -> CrashLogsPageScreen(onBack = backToMenu)
                    SettingsPage.MPARAMS -> ModelParamsPageScreen(onBack = backToMenu)
                    SettingsPage.SCHEDULES -> SchedulePageScreen(onBack = backToMenu)
                    SettingsPage.WAKE -> WakePageScreen(onBack = backToMenu)
                    // ★★ r218（乙-27 · 第 4 件）：人格（含头像自定义）
                    SettingsPage.PERSONAS -> PersonaListPageScreen(onBack = backToMenu)
                    // ★★ r210（乙-19）：用户档案（★ 全局一份 · 可改 · 模型可读 · 头像自定义）
                    SettingsPage.PROFILE -> UserProfilePageScreen(onBack = backToMenu)
                    // ★★ r194（乙-3）：权限页新增许可表/已记住授权；能力清单与许可表互有入口
                    SettingsPage.TIERS -> TierPageScreen(onBack = backToMenu, onGoMount = { page = SettingsPage.FILES }, onGoCaps = { page = SettingsPage.LOCALTOOLS })
                    SettingsPage.FILES -> MountPageScreen(onBack = backToMenu)
                    // ★★ r241（乙-52 · A11）：沙盒（工作区 · 可写目录）—— 多套沙盒各自绑不同可写目录
                    SettingsPage.SANDBOXDIRS -> SandboxDirsScreen(onBack = backToMenu)
                    // ★★ r179：本地工具（单开关页）
                    SettingsPage.LOCALTOOLS -> LocalToolsPageScreen(onBack = backToMenu, onOpenPermDecl = { page = SettingsPage.PERMDECL }, onOpenPerms = { page = SettingsPage.TIERS })
                    // ★★ r186：权限声明页
                    SettingsPage.PERMDECL -> PermissionDeclScreen(onBack = backToMenu)
                    // ★★ r204（乙-13）：备份与还原二级页
                    SettingsPage.BACKUP -> BackupPageScreen(onBack = backToMenu)
                    // ★★ r224（乙-34 · A13）：个性化主题（颜色/背景/不透明度/多套）二级页
                    SettingsPage.THEME -> ThemePageScreen(onBack = backToMenu)
                    // ★★ r236（乙-47）：MCP 服务器（HTTP/SSE 型远程 MCP）二级页
                    SettingsPage.MCP -> McpScreen(onBack = backToMenu)
                    // ★★ r237（乙-48 · A6）：世界书（World Info）二级页
                    SettingsPage.WORLDINFO -> WorldInfoScreen(onBack = backToMenu)
                    // ★★ r246（乙-57 · 第 4 件）：关于（版本信息，从 BuildConfig 读）
                    SettingsPage.ABOUT -> AboutPageScreen(
                        onBack = backToMenu,
                        // ★ 开源许可单独一页（正文几十 KB，塞进「关于」翻不动）
                        onOpenLicenses = { page = SettingsPage.LICENSES },
                    )
                    SettingsPage.LICENSES -> LicensesScreen(onBack = { page = SettingsPage.ABOUT })
                    SettingsPage.MENU -> Unit
                }
            }
        }
        // ① 设置主页（底页）：平时就是它；二级页手势预览时也画出来（让用户先看到「退到这」）
        if (page == SettingsPage.MENU || pbLive) {
    Scaffold(
        // ★ 键盘弹起时把内容顶上去（同 ChatScreen）
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = { NephTopBar("设置", onBack) }
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(16.dp)
                .verticalScroll(menuScroll),   // ★★ r274（P3a）：滚动位置提到导航层 ⇒ 返回时保持原处
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ═══════════════ r268（乙-70）：设置页【归类】—— 分组标题 ＋ 每个入口落进一组 ═══════════════
            //   ★ 只挪位置：入口一个不丢、取值语义不变、内部 id 不变、数据格式不动。
            //   ★ 「个性化」（输入框样式）已并入【个性化主题】页（不再单列入口）。
            //   ★ 分组标题沿用现有样式（Text 13.sp + colorScheme.primary），✗ 不新造控件。
            //   ★ 分组：模型与能力 / 人格与记忆 / 外观 / 权限与沙盒 / 语音 / 数据 / 其它。

            // ═══════════════ 设置主页：分组卡片（一组一张玻璃卡，组内细分隔线，组间留白） ═══════════════
            //   ★ 只动「摆法」与「文案」：入口一个不丢、取值语义不变、内部 id 不变、数据格式不动。

            // ---------------- 【模型与能力】 ----------------
            NephSectionHeader("模型与能力")
            SettingsGroup {
                SettingsEntry(
                    title = "模型服务",
                    subtitle = run {
                        val pc = remember(tick) { ModelStore.connections() }
                        val pm = pc.sumOf { it.models.size }
                        val pv = remember(tick) { ModelStore.groupsByVendor().size }
                        if (pc.isEmpty()) "还没有接入服务，点这里添加服务商与模型"
                        else "$pv 家服务商 · ${pc.size} 条连接 · $pm 个可用模型"
                    },
                    onClick = { page = SettingsPage.POOL },
                )

                SettingsEntry(
                    title = "图片与视频模型",
                    subtitle = run {
                        val i = ModelStore.refOf(SlotRole.IMAGE)?.let { ModelStore.display(it) }
                        val v = ModelStore.refOf(SlotRole.VIDEO)?.let { ModelStore.display(it) }
                        when {
                            i == null && v == null -> "图片与视频模型都还没选"
                            else -> "图片：${i ?: "未选"} · 视频：${v ?: "未选"}"
                        }
                    },
                    onClick = { page = SettingsPage.MEDIA },
                )

                SettingsEntry(
                    title = "生图偏好与额度",
                    subtitle = run {
                        val img = ModelStore.refOf(SlotRole.IMAGE)?.let { ModelStore.display(it) }
                        val q = Prefs.genQuota()
                        val asp = Prefs.genAspect.ifBlank { "自动" }
                        "默认画幅 $asp · 今日已用 ${q.used}/${q.limit} 张" +
                            (if (img == null) " · 还没选生图模型" else " · " + img)
                    },
                    onClick = { page = SettingsPage.GEN },
                )

                SettingsEntry(
                    title = "模型分工与调度",
                    subtitle = "主模型：${mainModelSummary()} ｜ 上下文压缩：${compressModelStatusText()}",
                    onClick = { page = SettingsPage.SLOTS },
                )

                SettingsEntry(
                    title = "联网搜索",
                    subtitle = run {
                        val sel = SearchStore.selected()
                        if (sel == null) "还没有启用搜索服务"
                        else "已启用：${sel.label}"
                    },
                    onClick = { page = SettingsPage.SEARCH },
                )

                SettingsEntry(
                    title = "提示词与技能库",
                    subtitle = run {
                        val n = runCatching { top.nephari.data.SkillRepo.count() }.getOrDefault(0)
                        "$n 项技能 · 可在聊天输入栏一键套用"
                    },
                    onClick = { onOpenSkills() },
                )

                SettingsEntry(
                    title = "模型推理参数",
                    subtitle = if (Prefs.customParamCount() == 0) "全部沿用服务商默认值，可按模型单独微调"
                    else "${Prefs.customParamCount()} 个模型已单独调过参数",
                    onClick = { page = SettingsPage.MPARAMS },
                )

                SettingsEntry(
                    title = "Token 用量统计",
                    subtitle = "查看调用次数与各模型的 Token 消耗",
                    onClick = { page = SettingsPage.USAGE },
                    last = true,
                )
            }

            // ---------------- 【人格与记忆】 ----------------
            NephSectionHeader("人格与记忆")
            SettingsGroup {
                SettingsEntry(
                    title = "助手人格",
                    subtitle = run {
                        val n = top.nephari.data.PersonaStore.list().size
                        val a = top.nephari.data.PersonaStore.active()?.name ?: "默认"
                        "$n 个人格设定 · 当前生效：$a"
                    },
                    onClick = { page = SettingsPage.PERSONAS },
                )

                SettingsEntry(
                    title = "长期记忆",
                    subtitle = run {
                        val st = top.nephari.memory.MemoryStore.stats()
                        "共 ${st.count} 条记忆 · 核心事实 ${st.mainCount} 条"
                    },
                    onClick = { onOpenMemory() },
                )

                SettingsEntry(
                    title = "世界设定集",
                    subtitle = runCatching { top.nephari.data.WorldInfoRepo.line() }.getOrDefault("还没创建"),
                    onClick = { page = SettingsPage.WORLDINFO },
                )

                SettingsEntry(
                    title = "MCP 服务协议",
                    subtitle = runCatching { top.nephari.data.McpRepo.line() }.getOrDefault("还没接入外部协议服务"),
                    onClick = { page = SettingsPage.MCP },
                )

                SettingsEntry(
                    title = "用户偏好档案",
                    subtitle = top.nephari.data.UserProfileStore.dumpLine(),
                    onClick = { page = SettingsPage.PROFILE },
                    last = true,
                )
            }

            // ---------------- 【系统权限与沙盒】 ----------------
            NephSectionHeader("系统权限与沙盒")
            SettingsGroup {
                SettingsEntry(
                    title = "系统高权通道",
                    subtitle = run {
                        val ctx2 = LocalContext.current.applicationContext
                        val on = top.nephari.exec.PrivTier.entries.filter {
                            top.nephari.Prefs.tierEnabled(it) && top.nephari.exec.TierRouter.availability(ctx2, it).first
                        }
                        "可用：" + (on.joinToString("/") { it.short }.ifBlank { "无" }) +
                            " · 自动提权 " + (if (top.nephari.Prefs.tierAuto) "已开" else "已关") +
                            " · 授权：" + top.nephari.exec.Perms.stateLine()
                    },
                    onClick = { page = SettingsPage.TIERS },
                )

                SettingsEntry(
                    title = "系统权限申请",
                    subtitle = "查看各系统权限的申请与实时授权状态",
                    onClick = { page = SettingsPage.PERMDECL },
                )

                SettingsEntry(
                    title = "本地系统工具",
                    subtitle = run {
                        val caps = top.nephari.tools.LocalTool.entries.map { top.nephari.tools.LocalTools.capability(it) }
                        val ok = caps.count { it.state == top.nephari.tools.LocalTools.Cap.OK }
                        val need = caps.count { it.state == top.nephari.tools.LocalTools.Cap.NEED_PERM }
                        val bad = caps.count { it.state == top.nephari.tools.LocalTools.Cap.UNAVAILABLE }
                        (if (top.nephari.Prefs.localDomainOn) "本地工具权限：已开" else "本地工具权限：已关") +
                            " · 可用 $ok 项 / 待授权 $need 项" +
                            (if (bad > 0) " / 不可用 $bad 项" else "")
                    },
                    onClick = { page = SettingsPage.LOCALTOOLS },
                )

                SettingsEntry(
                    title = "目录挂载",
                    subtitle = run {
                        val vis = top.nephari.Prefs.sandboxVisibleLine()
                        val nReq = top.nephari.Prefs.mountRequests().size
                        vis + (if (nReq > 0) " · 待批准 $nReq 项" else "")
                    },
                    onClick = { page = SettingsPage.FILES },
                )

                SettingsEntry(
                    title = "工作区沙盒",
                    subtitle = run {
                        val ws = runCatching { top.nephari.data.WorkspaceStore.ensureDefault() }.getOrDefault(0L)
                        val me = top.nephari.data.PersonaStore.active()
                        val aw = runCatching { top.nephari.data.WorkspaceStore.byId(me?.workspaceId ?: 0L) }.getOrNull()
                            ?: runCatching { top.nephari.data.WorkspaceStore.byId(ws) }.getOrNull()
                        val n = runCatching { top.nephari.data.WorkspaceStore.list().size }.getOrDefault(0)
                        "$n 套工作区 ｜ 当前：#" + (aw?.id ?: 0) + " " + (aw?.name ?: "默认") +
                            " · " + (if (aw != null) top.nephari.data.WorkspaceStore.writeListLine(aw.id) else "—")
                    },
                    onClick = { page = SettingsPage.SANDBOXDIRS },
                    last = true,
                )
            }

            // ---------------- 【语音、外观与维护】 ----------------
            NephSectionHeader("语音、外观与维护")
            SettingsGroup {
                SettingsEntry(
                    title = "语音合成播报",
                    subtitle = Prefs.ttsSummary(),
                    onClick = { page = SettingsPage.TTS },
                )

                SettingsEntry(
                    title = "本地语音唤醒",
                    subtitle = if (Prefs.wakeOn) "正在本地监听唤醒词（全程离线）" else "离线关键词唤醒，默认关闭",
                    onClick = { page = SettingsPage.WAKE },
                )

                SettingsEntry(
                    title = "日程与提醒",
                    subtitle = runCatching {
                        val n = top.nephari.notif.ScheduleStore.list().count { it.enabled }
                        if (n == 0) "设置定时提醒与对话预填" else "$n 条提醒正在生效"
                    }.getOrDefault("设置定时提醒与对话预填"),
                    onClick = { page = SettingsPage.SCHEDULES },
                )

                SettingsEntry(
                    title = "主题与外观",
                    subtitle = top.nephari.ui.ThemeStore.line(),
                    onClick = { page = SettingsPage.THEME },
                )

                SettingsEntry(
                    title = "备份与还原",
                    subtitle = top.nephari.Prefs.backupLine(),
                    onClick = { page = SettingsPage.BACKUP },
                )

                SettingsEntry(
                    title = "诊断与崩溃日志",
                    subtitle = if (crashCount == 0) "一切正常，还没有崩溃记录" else "$crashCount 份诊断报告，可查看与分享",
                    onClick = { page = SettingsPage.CRASHLOGS },
                )

                SettingsEntry(
                    title = "高级设置",
                    subtitle = "记忆检索来源、上下文修剪与底层开关",
                    onClick = { page = SettingsPage.MISC },
                )

                SettingsEntry(
                    title = "关于 Nephari",
                    subtitle = "版本 ${BuildConfig.VERSION_NAME}（${BuildConfig.VERSION_CODE}）",
                    onClick = { page = SettingsPage.ABOUT },
                    last = true,
                )
            }
        }
    }
        }
    }
}

/** ★ 脱敏显示（作者 2026-09-24）：**头尾各留几个字符、中间星号** —— 一眼认得出是哪把，又露不出全貌 */
internal fun maskKey(s: String): String {
    val t = s.trim()
    return when {
        t.isEmpty() -> "未设置"
        t.length <= 8 -> "••••••••"                              // 太短 ⇒ 全遮（不然等于露一半）
        t.length <= 16 -> t.take(3) + "••••" + t.takeLast(2)
        else -> t.take(6) + "••••••••" + t.takeLast(4)
    }
}

/** ★ G1 第四态用：「多久之前」的人话（别让用户自己算时间戳） */
private fun ago(ts: Long): String {
    val d = System.currentTimeMillis() - ts
    return when {
        d < 60_000L -> "刚刚"
        d < 3_600_000L -> "${d / 60_000} 分钟前"
        d < 86_400_000L -> "${d / 3_600_000} 小时前"
        else -> "${d / 86_400_000} 天前"
    }
}

/**
 * 岗位表（UI 用 `ModelRole`）↔ 池子（`SlotRole`）映射 —— **一处定义**。
 * 两者不是同一个枚举：`ModelRole` 是引擎侧（Prefs 的 key），`SlotRole` 是池子侧。
 * `FAST` 在池子里**没有这一格**（它只往 Prefs 写）；`EMBEDDING`（留位）也没接。
 */
private fun slotOf(role: ModelRole): SlotRole? = when (role) {
    ModelRole.CHAT -> SlotRole.MAIN
    ModelRole.VISION -> SlotRole.VISION
    ModelRole.COMPRESS -> SlotRole.COMPRESS
    // ★★ r198（乙-7）：TTS **不再走模型池岗位** —— 改成「语音合成（多家 TTS）」专页
    //   （家 · baseUrl · model · voice ＋ 音色控件 · 试听）⇒ 这里返回 null，岗位表也跳过它
    ModelRole.ASR -> SlotRole.ASR
    // ★★ 2026-12-04（生图）：岗位表↔池子一一对应；否则设置页选了也绑不上（引擎拿不到）
    ModelRole.IMAGE -> SlotRole.IMAGE
    else -> null
}

/**
 * ★★ 三级②（追加 2026-09-25 19:11）：**先选供应商 ⇒ 再选模型**的可展开选择器
 *   （= 作者倾向的「两级一起的可展开列表」：供应商当分组标题、展开见其下模型，一个弹层搞定）
 *   `▾ DeepSeek（5 个模型）`
 *     `○ DS 官方 / deepseek-chat`      ← ★ 主文案一律 `连接名 / model_id`
 *     `○ 中转站 / deepseek-chat`       ← ★ 同家多条连接时**带出连接名**（不歧义）
 *   · **只存引用**（`Connection.id` + `model_id`），**不复制参数** ✓
 *   · 次行帮认「官方 / 中转」：供应商 · 连接 host
 *   · 分组保留池子**首次出现的顺序**（`groupBy` = LinkedHashMap），不排序打乱直觉
 */
@Composable
private fun VendorGroupedPicker(
    cands: List<Pair<Connection, ModelEntry>>,
    picked: Pair<String, String>?,
    showVisionCap: Boolean,
    onPick: (Connection, ModelEntry) -> Unit,
) {
    // ★ 分组键 = 供应商（用户改过优先，否则按 URL 推）—— 一处推导，别在 UI 各写一份
    val groups = cands.groupBy { it.first.vendorDisplay }
    groups.forEach { (vendor, items) ->
        var open by rememberSaveable(vendor) { mutableStateOf(true) }
        Row(
            Modifier.fillMaxWidth().heightIn(min = 48.dp).clickable { open = !open }
                .padding(top = Neph.spacing.space2, bottom = Neph.spacing.space1),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(if (open) "▾" else "▸", style = Neph.type.body)
            Spacer(Modifier.width(Neph.spacing.space1))
            Text(vendor, style = Neph.type.bodyStrong)
            // ★ 计数 = **该家模型数**（不是连接数）—— 例 `DeepSeek（5 个模型）`
            Text("（${items.size} 个模型）", style = Neph.type.label, color = Neph.colors.muted)
        }
        if (open) {
            items.forEach { (c, m) ->
                val sel = picked == (c.id to m.modelId)
                TextButton(onClick = { onPick(c, m) }) {
                    Column {
                        // ★ 铁律：最终选中的一律写 `连接名 / model_id`（防同名歧义）
                        Text((if (sel) "◉ " else "○ ") + "${c.name} / ${m.modelId}", style = Neph.type.body)
                        if (showVisionCap) {
                            Text(
                                capLabel(CapabilityStore.get(c.provider, c.baseUrl, m.modelId, Capability.IMAGE_IN)),
                                style = Neph.type.label, color = Neph.colors.muted,
                            )
                        } else {
                            // ★ 同家多条连接（官方一个 / 中转一个）时，靠 host 一眼分得出
                            Text(c.vendorDisplay + " · " + connHost(c.baseUrl), style = Neph.type.label, color = Neph.colors.muted)
                        }
                    }
                }
            }
        }
    }
}

/**
 * ★★ 2026-12-04（生图）：每日张数上限（最小实现 —— 一个数字，不动布局）。
 *   配额 = 每日上限，**自然日重置**（见 `Prefs.genQuota()`）；`0` = 一张也不让画。
 */
@Composable
private fun GenLimitDialog(initial: Int, onDismiss: () -> Unit, onSave: (Int) -> Unit) {
    var text by remember { mutableStateOf(initial.toString()) }
    var bad by remember { mutableStateOf<String?>(null) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("生图每日上限", style = Neph.type.h1) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                Text(
                    "每天最多生成几张图（自然日重置）。默认 " + top.nephari.Prefs.DEFAULT_GEN_LIMIT +
                        "；0 = 不生成。",
                    style = Neph.type.body, color = Neph.colors.muted,
                )
                OutlinedTextField(
                    value = text, onValueChange = { text = it; bad = null },
                    label = { Text("张数") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                )
                Text(
                    "今日已用：" + Prefs.genQuota().used + " 张",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                bad?.let { Text(it, style = Neph.type.body, color = Neph.colors.danger) }
            }
        },
        confirmButton = {
            TextButton(onClick = {
                val v = text.trim().toIntOrNull()
                if (v == null || v < 0 || v > 500) bad = "填 0–500 之间的整数" else onSave(v)
            }) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

// ─────────────────────────────────────────────────────────────
// ★★ 2026-12-06：【生图与多模态】二级页
//   原来这里只有一个「生图每日上限」数字；现在收成一块看得清状态的地方：
//   ① 绑的是哪个生图模型（没绑就指去绑） ② 今日配额进度（可改上限）
//   ③ 默认画幅 ④ 落盘位置与计费口径（如实说清：成功才计 1 张、子代理共用同一上限）
//   ✗ 不堆双层玻璃（GlassCard 里只放普通 Row/Text）
// ─────────────────────────────────────────────────────────────

/** 画幅选项（值 → 人读标签）；值存进 `Prefs.genAspect`，空串 = 自动（不传 `aspect_ratio`） */
private val GEN_ASPECT_OPTIONS = listOf(
    "" to "自动",
    "1:1" to "1:1 正方形",
    "16:9" to "16:9 横屏",
    "9:16" to "9:16 竖屏",
    "4:3" to "4:3 横向",
    "3:4" to "3:4 竖向",
)

/** 画幅胶囊（选中 = 主色浅底；未选 = 中性底）；触达尺寸 44dp，间距全走 token */
@Composable
private fun AspectChip(label: String, selected: Boolean, onClick: () -> Unit) {
    Surface(
        color = if (selected) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
        shape = RoundedCornerShape(50),
        modifier = Modifier
            .heightIn(min = 44.dp)
            .a11yRoleButton(if (selected) "已选中" else null)
            .clickable { onClick() },
    ) {
        Box(
            Modifier.padding(horizontal = Neph.spacing.space3, vertical = Neph.spacing.space2),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                label,
                style = if (selected) Neph.type.labelStrong else Neph.type.label,
                color = if (selected) MaterialTheme.colorScheme.onPrimaryContainer else Neph.colors.muted,
                maxLines = 1,
            )
        }
    }
}

/** 卡片内的一条「小标题 ＋ 说明」（✗ 不再嵌 GlassRow，避免双玻璃） */
@Composable
private fun GenNoteLine(title: String, body: String) {
    Column(verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
        Text(title, style = Neph.type.labelStrong, color = Neph.colors.text)
        Text(body, style = Neph.type.footnote, color = Neph.colors.muted)
    }
}

@Composable
private fun GenMediaPageScreen(onBack: () -> Unit, onGoMedia: () -> Unit) {
    SettingsSubPage("生图偏好与额度", onBack) { pad ->
        var tick by remember { mutableStateOf(0) }
        var editingLimit by remember { mutableStateOf(false) }
        val quota = remember(tick) { Prefs.genQuota() }
        val boundRef = remember(tick) { ModelStore.refOf(SlotRole.IMAGE) }
        val aspect = remember(tick) { Prefs.genAspect }
        // 进度条颜色：没额度/已用完 = 危险，接近上限 = 警告，其余主色（颜色只给状态）
        val tone = when {
            quota.limit <= 0 -> Neph.colors.muted
            quota.used >= quota.limit -> Neph.colors.danger
            quota.used * 4 >= quota.limit * 3 -> Neph.colors.warning
            else -> MaterialTheme.colorScheme.primary
        }
        val frac = if (quota.limit <= 0) 0f else (quota.used.toFloat() / quota.limit).coerceIn(0f, 1f)

        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            Text(
                "生图用的模型、每日额度与画幅都在这一页设置，三者互不影响。",
                style = Neph.type.body, color = Neph.colors.muted,
            )

            // ① 生图模型：绑了谁 / 没绑就指去绑
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Column(
                            Modifier.weight(1f),
                            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                        ) {
                            Text("生图模型", style = Neph.type.bodyStrong)
                            if (boundRef == null) {
                                Text(
                                    "未绑定 —— 现在调用生图会被如实拒绕（不会偷偷改用主模型）",
                                    style = Neph.type.label, color = Neph.colors.warning,
                                    maxLines = 3, overflow = TextOverflow.Ellipsis,
                                )
                            } else {
                                Text(
                                    ModelStore.display(boundRef),
                                    style = Neph.type.body, maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        TextButton(onClick = onGoMedia) {
                            Text(if (boundRef == null) "去绑定" else "更换", style = Neph.type.body)
                        }
                    }
                    Text(
                        "视频模型、供应商连接与「能不能出图」的能力标记，都在「多媒体生成」页。",
                        style = Neph.type.footnote, color = Neph.colors.muted,
                    )
                }
            }

            // ② 今日配额：进度条 ＋ 剩几张 ＋ 改上限
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("今日用量", style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
                        TextButton(onClick = { editingLimit = true }) {
                            Text("改上限", style = Neph.type.body)
                        }
                    }
                    Text(
                        "已用 ${quota.used} / 上限 ${quota.limit} 张 · 还剩 ${quota.remaining} 张",
                        style = Neph.type.body, color = if (quota.allowed) Neph.colors.text else tone,
                    )
                    LinearProgressIndicator(
                        progress = { frac },
                        modifier = Modifier.fillMaxWidth().height(6.dp).clip(MaterialTheme.shapes.extraSmall),
                        color = tone,
                        trackColor = MaterialTheme.colorScheme.surfaceVariant,
                    )
                    Text(
                        "自然日 0 点按设备本地时区重置；生成失败不计入。上限填 0 = 一张也不画。",
                        style = Neph.type.footnote, color = Neph.colors.muted,
                    )
                }
            }

            // ③ 默认画幅
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Text("默认画幅", style = Neph.type.bodyStrong)
                    Text(
                        "生图时没说画幅就按这里的来；明确指定了就听指定的。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        GEN_ASPECT_OPTIONS.forEach { (v, label) ->
                            AspectChip(label = label, selected = v == aspect) {
                                Prefs.genAspect = v
                                tick++
                            }
                        }
                    }
                    Text(
                        "只对认 aspect_ratio 的模型生效（如 xAI / Grok）；不认的供应商会自动去掉这个字段，按它自己的默认尺寸出图 —— 不报错，也不档下。",
                        style = Neph.type.footnote, color = Neph.colors.muted,
                    )
                }
            }

            // ④ 落盘与计费（口径写清，✗ 不模糊）
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
                ) {
                    Text("存储与计费", style = Neph.type.bodyStrong)
                    GenNoteLine(
                        "图片存在哪",
                        "应用私有目录 files/gen/（App 沙盒内，聊天里能直接预览）。卸载或清除数据会一起删掉，重要图请自己导出。",
                    )
                    GenNoteLine(
                        "什么时候算一张",
                        "只有真拿到图片并存下来才计 1 张；请求失败、超时、被拦都不计。",
                    )
                    GenNoteLine(
                        "钱花在哪",
                        "生图会消耗所选模型在云端的额度或按量计费；本机只限制「张数」，不管花多少钱。",
                    )
                    GenNoteLine(
                        "子任务也占额度",
                        "子代理（delegate）在主会话里跑的图，和主会话共用同一个每日上限。",
                    )
                }
            }

            TextButton(onClick = onGoMedia) {
                Text("打开「多媒体生成」（视频 / 供应商）", style = Neph.type.body, color = Neph.colors.primary)
            }
        }

        if (editingLimit) {
            GenLimitDialog(
                initial = quota.limit,
                onDismiss = { editingLimit = false },
                onSave = { v -> Prefs.genDailyLimit = v; editingLimit = false; tick++ },
            )
        }
    }
}

/** 连接 host（只用于「官方 / 中转」辨识，不暴露 key） */
private fun connHost(u: String): String = runCatching {
    java.net.URI(u.trim()).host ?: ""
}.getOrDefault("").ifBlank { u.trim() }

/**
 * 岗位选型对话框 —— **从池子里选**（显示 `连接名 / model_id`），不再手打 model_id。
 *   · 候选按能力过滤：走 `ModelStore.candidatesFor`（看图位只列能吃图的；无结论的保留）
 *   · 非主模型岗位多一个「回落主模型（留空）」选项
 *   · 池子空 ⇒ 明确引导去加连接（不白屏）
 */
@Composable
private fun SlotPickerDialog(
    role: ModelRole,
    onDismiss: () -> Unit,
    onGoPool: () -> Unit,
    onSave: (Pair<Connection, String>?) -> Unit,
) {
    val slot = slotOf(role)
    var picked by remember(role) {
        mutableStateOf(
            slot?.let { ModelStore.refOf(it) }?.let { it.connectionId to it.modelId }
        )
    }
    val cands: List<Pair<Connection, ModelEntry>> = remember(role) {
        if (slot != null) ModelStore.candidatesFor(slot).map { (c, m, _) -> c to m }
        else ModelStore.connections().filter { it.enabled }.flatMap { c -> c.models.filter { it.enabled }.map { c to it } }
    }
    // ★ 看图模型不能与主模型相同（同一模型看不了图就没退路）
    val mainModel = ModelStore.refOf(SlotRole.MAIN)?.modelId ?: Prefs.model
    val badVision = role == ModelRole.VISION && picked?.second == mainModel

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(role.label + if (!uiWired(role)) "（未接入）" else "", style = Neph.type.h1) },
        text = {
            Column(Modifier.heightIn(max = dialogContentMaxHeight()).verticalScroll(rememberScrollState())) {
                Text(role.hint, style = Neph.type.body, color = Neph.colors.muted)
                Spacer(Modifier.height(Neph.spacing.space2))
                if (cands.isEmpty()) {
                    Text(
                        "还没有可用的模型 —— 请先在「模型服务」中添加一条连接。",
                        style = Neph.type.body, color = Neph.colors.danger,
                    )
                    TextButton(onClick = onGoPool) { Text("去添加连接", style = Neph.type.body) }
                } else {
                    Text(
                        "按服务商分组选模型：",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    if (role != ModelRole.CHAT && role != ModelRole.IMAGE) {
                        TextButton(onClick = { picked = null }) {
                            Text((if (picked == null) "◉ " else "○ ") + "沿用主模型（留空）", style = Neph.type.body)
                        }
                    }
                    // ★★ 三级②：按【供应商】分组选（同池页一套口径）
                    VendorGroupedPicker(
                        cands = cands,
                        picked = picked,
                        showVisionCap = role == ModelRole.VISION,
                        onPick = { c, m -> picked = c.id to m.modelId },
                    )
                }
                if (badVision) {
                    Text(
                        "该场景不能选择与主模型相同的模型",
                        style = Neph.type.caption, color = Neph.colors.danger,
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = cands.isNotEmpty() && !badVision,
                onClick = { onSave(picked?.let { p -> ModelStore.connection(p.first)?.let { it to p.second } }) },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/** 主模型选型（= 主配置）—— 从池子里选；没「回落」这一档（它是必填的根） */
@Composable
private fun MainPickerDialog(
    onDismiss: () -> Unit,
    onGoPool: () -> Unit,
    onPick: (Connection, String) -> Unit,
) {
    val cur = ModelStore.refOf(SlotRole.MAIN)
    var picked by remember { mutableStateOf(cur?.let { it.connectionId to it.modelId }) }
    val cands: List<Pair<Connection, ModelEntry>> = remember {
        // ★ r277：只列启用的连接 / 启用的模型（停用的不进模型清单）
        ModelStore.connections().filter { it.enabled }.flatMap { c -> c.models.filter { it.enabled }.map { c to it } }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("主模型（聊天 + 工具调用）", style = Neph.type.h1) },
        text = {
            Column(Modifier.heightIn(max = dialogContentMaxHeight()).verticalScroll(rememberScrollState())) {
                Text(
                    "按服务商分组选主模型；选中后会同步写入主配置（接口地址与密钥）。",
                    style = Neph.type.body, color = Neph.colors.muted,
                )
                Spacer(Modifier.height(Neph.spacing.space2))
                if (cands.isEmpty()) {
                    Text("还没有可用的模型 —— 请先在「模型服务」中添加一条连接。", style = Neph.type.body, color = Neph.colors.danger)
                    TextButton(onClick = onGoPool) { Text("去添加连接", style = Neph.type.body) }
                } else {
                    // ★★ 三级②：按【供应商】分组选
                    VendorGroupedPicker(
                        cands = cands,
                        picked = picked,
                        showVisionCap = false,
                        onPick = { c, m -> picked = c.id to m.modelId },
                    )
                }
            }
        },
        confirmButton = {
            TextButton(
                enabled = picked != null,
                onClick = {
                    val p = picked
                    val c = p?.let { ModelStore.connection(it.first) }
                    if (p != null && c != null) onPick(c, p.second) else onDismiss()
                },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}


/** ★ ②（2026-09-25）：设置页二级页的**路由**（设置页本身 = 入口清单） */
private enum class SettingsPage { MENU, POOL, MEDIA, GEN, SEARCH, SLOTS, MISC, PERSONAS, PROFILE, TIERS, FILES, SANDBOXDIRS, LOCALTOOLS, PERMDECL, TTS, BACKUP, THEME, MCP, WORLDINFO, USAGE, CRASHLOGS, MPARAMS, SCHEDULES, WAKE, ABOUT, LICENSES }

/** ★ 二级页外壳：跟「模型（池）」同一观感（TopAppBar + 返回 + 可滚内容） */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun SettingsSubPage(
    title: String,
    onBack: () -> Unit,
    content: @Composable (PaddingValues) -> Unit,
) {
    SubPageScaffold(title, onBack, content = content)
}

/** ★ 分组卡：一组入口装进同一张玻璃卡，组内用细分隔线，组间靠节标题与留白分开 */
@Composable
private fun SettingsGroup(content: @Composable ColumnScope.() -> Unit) {
    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.padding(vertical = Neph.spacing.space1), content = content)
    }
}

/** ★ 一级入口行（卡片内的一行：标题 + 一句话 + ›；last=true 时不画结尾分隔线） */
@Composable
private fun SettingsEntry(title: String, subtitle: String, onClick: () -> Unit, last: Boolean = false) {
    Column(Modifier.fillMaxWidth()) {
        Row(
            Modifier.fillMaxWidth().clickable { onClick() }
                .padding(horizontal = Neph.spacing.space3, vertical = Neph.spacing.space3)
                .heightIn(min = 48.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(
                Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
            ) {
                Text(title, style = Neph.type.bodyStrong, color = Neph.colors.text)
                if (subtitle.isNotBlank()) {
                    Text(
                        subtitle,
                        style = Neph.type.label,
                        color = Neph.colors.muted,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Icon(
                IcChevronRight,
                contentDescription = null,
                modifier = Modifier.size(20.dp).a11yDecorative(),
                tint = Neph.colors.muted,
            )
        }
        if (!last) {
            HorizontalDivider(
                Modifier.padding(horizontal = Neph.spacing.space3),
                thickness = 1.dp,
                color = Neph.colors.text.copy(alpha = 0.06f),
            )
        }
    }
}

/**
 * ★★ r246（乙-57 · 第 4 件）：二级页【关于】—— 版本信息
 *   ★ **版本号必须从 `BuildConfig` 读**（✗ 不手写常量 —— 否则以后忘改就骗人了）
 *   内容：版本名 ＋ 版本号 ｜ 包名 ｜ 构建类型（debug/release）；＋一句简介 ＋下载站入口
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AboutPageScreen(onBack: () -> Unit, onOpenLicenses: () -> Unit = {}) {
    val ctx = LocalContext.current
    val site = "http://192.0.2.10/app/"
    SettingsSubPage("关于", onBack) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // 头图：App 名 + 一行版本（★ 就是 BuildConfig 那两个值）
            GlassRow(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Column(Modifier.padding(Neph.spacing.space4), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                    Text("Nephari", style = Neph.type.h1, color = Neph.colors.text)
                    Text(
                        "版本 ${BuildConfig.VERSION_NAME}（versionCode ${BuildConfig.VERSION_CODE}）",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }

            NephSectionHeader("构建信息")

            // ★ 逐条信息（值一律取构建期常量，✗ 不写死）
            AboutRow("版本名", BuildConfig.VERSION_NAME)
            AboutRow("版本号", BuildConfig.VERSION_CODE.toString())
            AboutRow("包名", BuildConfig.APPLICATION_ID)
            AboutRow("构建类型", BuildConfig.BUILD_TYPE)

            NephSectionHeader("关于 Nephari")
            GlassRow(
                color = MaterialTheme.colorScheme.surfaceVariant,
                shape = MaterialTheme.shapes.small,
                modifier = Modifier.fillMaxWidth(),
            ) {
                Text(
                    "Nephari 个人智能助手客户端。支持多模型服务、个性化角色记忆、本地系统工具与安全沙盒隔离，所有数据均存储于本地设备。",
                    Modifier.padding(Neph.spacing.space3), style = Neph.type.body,
                    color = Neph.colors.muted,
                )
            }

            // ★ 可选：下载站入口（内网地址）
            NavRow(
                title = "下载站",
                subtitle = site,
                onClick = {
                    runCatching { ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(site))) }
                },
                modifier = Modifier.a11yButton("打开下载站"),
            )

            // ★ 开源许可：清单与许可证全文随包分发，这里让用户真能读到（GPL/Apache-2.0 的随分发义务）
            LicensesEntry(onOpen = onOpenLicenses)
            Text(
                copyrightLine(),
                style = Neph.type.footnote,
                color = Neph.colors.muted,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}

/** 【关于】信息行：左标题 ｜ 右值（值可选等宽显示） */
@Composable
private fun AboutRow(label: String, value: String) {
    GlassRow(
        color = MaterialTheme.colorScheme.surfaceVariant,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth().a11yTraversalGroup(),
    ) {
        Row(Modifier.padding(Neph.spacing.space3), verticalAlignment = Alignment.CenterVertically) {
            Text(label, style = Neph.type.body, color = Neph.colors.muted)
            Spacer(Modifier.width(Neph.spacing.space3))
            Text(value, Modifier.weight(1f), style = Neph.type.labelStrong, color = Neph.colors.text)
        }
    }
}

/** Theme-page personalization: enter-key behavior and conversation appearance. */
@Composable
internal fun PersonalizationSection() {
    Column(
        Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
            NephSectionHeader("输入框")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsToggleRow(
                        title = "回车即发",
                        description = if (InputBarUiState.enterToSend) "开：回车直接发出去（换行用输入法自己的换行键）"
                            else "关（默认）：回车只是换行，不会误发",
                        checked = InputBarUiState.enterToSend,
                        onCheckedChange = { InputBarUiState.useEnterToSend(it) },
                    )
                    Text(
                        "空输入可语音，有文字可发送；生成中始终可停止，有草稿时旁边可排队。长按发送或排队可不等回答直接发。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }

            // ★★ r218（乙-27 · 第 4 件）：对话样式（头像 ＋ 气泡）
            NephSectionHeader("对话")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Column(Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth()) {
                            Text("对话样式", style = Neph.type.bodyStrong)
                            Text(
                                "当前：${ChatUiState.style.label}",
                                style = Neph.type.label, color = Neph.colors.muted,
                            )
                        }
                        // ★ 两个样式都做完 ⇒ 点哪边都**立刻生效**（同输入框样式那套）
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                            ChatStyle.entries.forEach { s ->
                                TextButton(onClick = { ChatUiState.set(s) }) {
                                    Text(s.short, style = if (ChatUiState.style == s) Neph.type.bodyStrong else Neph.type.body)
                                }
                            }
                        }
                    }
                    ChatStyle.entries.forEach { s ->
                        Text(
                            "· ${s.label}\n   ${s.desc}",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                    }
                    HorizontalDivider()
                    Text(
                        "头像不拖慢列表：异步解码 ＋ 内存缓存（滚动不卡）。\n" +
                            "人格头像在 设置 → 人格 里改（本地选图，不上传）；用户头像在 设置 → 用户档案。\n" +
                            "卡片（内联卡 / 工具药丸）仍然通栏 —— 只有对话气泡带头像。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }
        }
}

/** ★ ①：主模型一览（一律 `连接名 / model_id`；旧数据 = 主配置本身） */
internal fun mainModelSummary(): String {
    val ref = ModelStore.refOf(SlotRole.MAIN)
    return when {
        ref != null -> ModelStore.display(ref)
        Prefs.model.isNotBlank() -> Prefs.model
        else -> "未配置 ⚠️"
    }
}

/**
 * ★★ ①（2026-09-25）：**压缩模型状态**（**只读**口径 —— 聊天页只显示它，不给选择入口）
 *   · 设了 ⇒ `连接名 / model_id`（池引用）/ 旧式手配的 model_id
 *   · 没设 ⇒ 「未单独设置，将采用主模型」
 *   ★ 设的地方**只有一处**：设置 → 岗位表 → 压缩（`SlotPickerDialog`）
 */
internal fun compressModelStatusText(): String {
    val ref = ModelStore.refOf(SlotRole.COMPRESS)
    if (ref != null) return ModelStore.display(ref)
    val ov = Prefs.modelOverride(ModelRole.COMPRESS).trim()
    return if (ov.isNotBlank()) ov else "未单独设置，将采用主模型"
}

/**
 * ★ ①：压缩岗位**已接实现**（引擎侧 `HistoryCompressor` 真在用它）；
 * ★★ r174：ASR / TTS 两岗也**接上了**（`Prefs.ModelRole.wired=true`）⇒ 本函数不再靠特例放行。
 *   （保留 `|| role == COMPRESS` 以兼容旧标位；行为不变。）
 */
private fun uiWired(role: ModelRole): Boolean = role.wired || role == ModelRole.COMPRESS

/** 二级页【搜索】—— ★ ③：列表 + **单选**（选中一家；没选中 ⇒ 搜索不启用） */
@Composable
private fun SearchPageScreen(onBack: () -> Unit) {
    SettingsSubPage("联网搜索", onBack) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            Text(
                "选择并配置联网搜索提供商。启用后，助手可在对话中通过互联网检索实时资讯。",
                style = Neph.type.body, color = Neph.colors.muted,
            )
            NephSectionHeader("搜索")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    var sTick by remember { mutableStateOf(0) }
                    val sVer = sTick   // 读一下触发重组
                    var editing by remember { mutableStateOf<SearchStore.Provider?>(null) }
                    var adding by remember { mutableStateOf(false) }

                    val scope = rememberCoroutineScope()
                    var showUnused by remember { mutableStateOf(false) }
                    var testing by remember { mutableStateOf("") }   // 正在测哪一条
                    var testOut by remember { mutableStateOf<Map<String, top.nephari.tools.WebSearch.TestOutcome>>(emptyMap()) }
                    val allProviders = SearchStore.all()
                    // ★ 评审 57 §二.3：**预设别默认全列**（摆着就是干扰）
                    //   默认只显示「开着的 + 配过地址的 + 自定义的」，其余折叠
                    val presetIds = SearchStore.PRESETS.map { it.id }
                    // ★ 判据：**开着的 / 填过凭据的 / 自定义的** ⇒ 显示；其余预设折叠
                    //   ⚠️ 预设自带地址不算"配过"（否则永远折叠不了）
                    val shown = allProviders.filter { p ->
                        showUnused || p.enabled || p.id !in presetIds ||
                            p.key.isNotBlank() || p.user.isNotBlank() || p.shareKeyConn.isNotBlank()
                    }
                    val hiddenCount = allProviders.size - shown.size

                    shown.forEach { p ->
                        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                            Column(Modifier.fillMaxWidth()) {
                                Text(p.label, style = Neph.type.bodyStrong)
                                Text(
                                    buildString {
                                        append(SearchStore.kindLabel(p))
                                        append(if (p.enabled) " · 已启用" else " · 未启用")
                                        // ★ 评审 19:24 维度①：返回形态（给料 / 给成品）
                                        append(if (p.shape == SearchStore.SHAPE_ANSWER) " · 答案派（成品）" else " · 检索派（可溯源）")
                                        append(if (p.base.isBlank()) " · 未配地址" else " · ${p.base}")
                                        // ★ 认证自动判定（作者 20:18）：无密码⇒免认证；有密码⇒Basic；只有 token⇒Bearer
                                        append(" · ").append(SearchStore.authLabel(p))
                                        val ek = SearchStore.effectiveKey(p)
                                        if (ek.isNotBlank()) append(" ").append(maskKey(ek))
                                        // ★ 维度②：能不能共用模型连接的 key
                                        if (p.shareKeyConn.isNotBlank()) {
                                            val n = top.nephari.data.ModelStore.connections()
                                                .firstOrNull { it.id == p.shareKeyConn }?.name ?: "?"
                                            append(" · 共用模型key「$n」")
                                        }
                                    },
                                    style = Neph.type.label, color = Neph.colors.muted,
                                )
                                // ★★ 回执 57 优先项：【测试】—— 配一条 → 点一下 → **当场看见 3 条 + 来源**
                                testOut[p.id]?.let { o ->
                                    Text(
                                        o.line(), style = Neph.type.label,
                                        color = if (o.ok) Neph.colors.primary else Neph.colors.danger,
                                    )
                                }
                            }
                            // 仍由 SearchStore 保证互斥；允许再次关闭当前搜索源。
                            SettingsToggleRow("启用 ${p.label}", p.enabled,
                                { SearchStore.patch(p.id, null, null, !p.enabled); sTick++ })
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                                TextButton(
                                    enabled = p.base.isNotBlank() && testing != p.id,
                                    onClick = {
                                        testing = p.id
                                        scope.launch {
                                            val r = withContext(Dispatchers.IO) {
                                                top.nephari.tools.WebSearch.testOne(p, "今天天气", 3)
                                            }
                                            testOut = testOut + (p.id to r)
                                            testing = ""
                                        }
                                    },
                                ) { Text(if (testing == p.id) "…" else "测试", style = Neph.type.body) }
                                TextButton(onClick = { editing = p }) { Text("配置", style = Neph.type.body) }
                            }
                        }
                    }
                    if (hiddenCount > 0 || showUnused) {
                        TextButton(onClick = { showUnused = !showUnused }) {
                            Text(
                                if (showUnused) "收起未启用的（$hiddenCount）"
                                else "显示全部（还有 $hiddenCount 个未启用）",
                                style = Neph.type.body,
                            )
                        }
                    }

                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text("结果数量", style = Neph.type.body, modifier = Modifier.weight(1f))
                        TextButton(onClick = { SearchStore.resultCount = SearchStore.resultCount - 1; sTick++ }) { Text("−") }
                        Text("${SearchStore.resultCount}", style = Neph.type.body)
                        TextButton(onClick = { SearchStore.resultCount = SearchStore.resultCount + 1; sTick++ }) { Text("＋") }
                    }
                    TextButton(onClick = { adding = true }) { Text("＋ 添加自定义搜索", style = Neph.type.body) }
                    Text(
                        "同时只能启用一家（默认一家都不开）；没启用时搜索会提醒你去设置里挑一家。失败会标出原因，不静默。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )

                    val target = editing
                        ?: if (adding) SearchStore.Provider("", "我的搜索", "", "", false, SearchStore.KIND_SEARXNG) else null
                    target?.let { cur ->
                        var dLabel by remember(cur.id) { mutableStateOf(cur.label) }
                        var dBase by remember(cur.id) { mutableStateOf(cur.base) }
                        var dKey by remember(cur.id) { mutableStateOf("") }   // ★ 脱敏：不回显
                        var dKind by remember(cur.id) { mutableStateOf(cur.kind) }
                        var clearKey by remember(cur.id) { mutableStateOf(false) }
                        var dShape by remember(cur.id) { mutableStateOf(cur.shape) }
                        var dShare by remember(cur.id) { mutableStateOf(cur.shareKeyConn) }
                        var dUser by remember(cur.id) { mutableStateOf(cur.user) }
                        AlertDialog(
                            onDismissRequest = { editing = null; adding = false },
                            title = { Text(if (adding) "添加自定义搜索" else cur.label, style = Neph.type.h1) },
                            text = {
                                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState())) {
                                    // ★★ 2026-11-29（作者：「搜索端点也配置几个」）：点一下把地址/形状填好
                                    if (adding) {
                                        Text("预置：点一下填地址", style = Neph.type.label, color = Neph.colors.muted)
                                        FlowRow(
                                            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                                            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                                        ) {
                                            SearchStore.SEARCH_PRESETS.forEach { sp ->
                                                TextButton(onClick = {
                                                    dLabel = sp.label
                                                    dBase = sp.base
                                                    dKind = sp.kind
                                                    dShape = sp.shape
                                                }) {
                                                    Text(
                                                        sp.label, style = Neph.type.body,
                                                        color = if (SearchStore.searchPresetOf(dBase)?.key == sp.key)
                                                            Neph.colors.primary else Neph.colors.text,
                                                    )
                                                }
                                            }
                                        }
                                        SearchStore.searchPresetOf(dBase)?.let { sp ->
                                            Text(
                                                sp.label + "：" + sp.note + (if (sp.needKey) " · 需要 key" else " · 免认证"),
                                                style = Neph.type.label, color = Neph.colors.muted,
                                            )
                                        }
                                        Text(
                                            "已支持十种请求形状：SearXNG / 博查 / 智谱 / 秘塔 / Tavily / Brave / Serper / Exa / Jina / Perplexity；" +
                                                "点上面那排预置会自动把地址和形状一起选对。",
                                            style = Neph.type.label, color = Neph.colors.muted,
                                        )
                                        Spacer(Modifier.height(Neph.spacing.space2))
                                    }
                                    OutlinedTextField(
                                        value = dLabel, onValueChange = { dLabel = it },
                                        label = { Text("显示名") },
                                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                                    )
                                    Spacer(Modifier.height(Neph.spacing.space2))
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                                        Text("形状：", style = Neph.type.body)
                                        // ★★ 2026-11-29：形状从「两家」扩到全部已实现的那几家（点预置会自动选对）
                                        listOf(
                                            SearchStore.KIND_SEARXNG to "SearXNG",
                                            SearchStore.KIND_BOCHA to "博查",
                                            SearchStore.KIND_ZHIPU to "智谱",
                                            SearchStore.KIND_METASO to "秘塔",
                                            SearchStore.KIND_TAVILY to "Tavily",
                                            SearchStore.KIND_BRAVE to "Brave",
                                            SearchStore.KIND_SERPER to "Serper",
                                            SearchStore.KIND_EXA to "Exa",
                                            SearchStore.KIND_JINA to "Jina",
                                            SearchStore.KIND_PPLX to "Perplexity",
                                        ).forEach { (kindKey, short) ->
                                            TextButton(onClick = { dKind = kindKey }) {
                                                Text(
                                                    (if (dKind == kindKey) "◉ " else "○ ") + short,
                                                    style = Neph.type.body,
                                                )
                                            }
                                        }
                                    }
                                    Spacer(Modifier.height(Neph.spacing.space2))
                                    // ★ 评审 19:24 维度①：返回形态
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                                        Text("返回形态：", style = Neph.type.body)
                                        TextButton(onClick = { dShape = SearchStore.SHAPE_RETRIEVAL }) {
                                            Text(if (dShape == SearchStore.SHAPE_RETRIEVAL) "◉ 检索派" else "○ 检索派", style = Neph.type.body)
                                        }
                                        TextButton(onClick = { dShape = SearchStore.SHAPE_ANSWER }) {
                                            Text(if (dShape == SearchStore.SHAPE_ANSWER) "◉ 答案派" else "○ 答案派", style = Neph.type.body)
                                        }
                                    }
                                    Text(
                                        "检索派：返回网页参考片段供模型分析，来源可追溯；答案派：直接获取整合回答，节省 Token。",
                                        style = Neph.type.label, color = Neph.colors.muted,
                                    )
                                    // ★ 维度②：能不能共用模型连接的 key
                                    Text("共用模型 key：", style = Neph.type.body)
                                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                                        TextButton(onClick = { dShare = "" }) {
                                            Text(if (dShare.isBlank()) "◉ 用自己的" else "○ 用自己的", style = Neph.type.body)
                                        }
                                        top.nephari.data.ModelStore.connections().forEach { c ->
                                            TextButton(onClick = { dShare = c.id }) {
                                                Text((if (dShare == c.id) "◉ " else "○ ") + c.name, style = Neph.type.body)
                                            }
                                        }
                                    }
                                    OutlinedTextField(
                                        value = dBase, onValueChange = { dBase = it },
                                        label = {
                                            Text(if (dKind == SearchStore.KIND_SEARXNG) "地址（如 https://searx.example.com）" else "完整端点")
                                        },
                                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                                    )
                                    Spacer(Modifier.height(Neph.spacing.space2))
                                    Text(
                                        "Key：" + maskKey(cur.key),
                                        style = Neph.type.label, color = Neph.colors.muted,
                                    )
                                    // ★ 认证：**自动判定**（作者 20:18：不配密码就是没有密码，配了就按密码）
                                    Text(
                                        "认证方式（自动判定）：同时填写用户名与密码使用 Basic 认证；仅填写 Key 则使用 Bearer 认证；均留空为无需认证",
                                        style = Neph.type.label, color = Neph.colors.muted,
                                    )
                                    OutlinedTextField(
                                        value = dUser, onValueChange = { dUser = it },
                                        label = { Text("用户名（留空 = 不带认证）") },
                                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                                    )
                                    Spacer(Modifier.height(Neph.spacing.space2))
                                    OutlinedTextField(
                                        value = dKey, onValueChange = { dKey = it; clearKey = false },
                                        label = { Text("密码 / Token（留空 = 不变）") },
                                        singleLine = true, visualTransformation = PasswordVisualTransformation(),
                                        modifier = Modifier.fillMaxWidth(),
                                    )
                                    TextButton(onClick = { clearKey = true; dKey = "" }) { Text("清除 Key", style = Neph.type.body) }
                                }
                            },
                            confirmButton = {
                                TextButton(onClick = {
                                    val id = if (adding) "c" + System.currentTimeMillis() else cur.id
                                    val k = if (clearKey) "" else dKey.ifBlank { cur.key }
                                    SearchStore.upsert(
                                        SearchStore.Provider(
                                            id = id,
                                            label = dLabel.ifBlank { cur.label },
                                            base = dBase.trim(),
                                            key = k,
                                            enabled = true,
                                            kind = dKind,
                                            shape = dShape,
                                            shareKeyConn = dShare,
                                            user = dUser.ifBlank { cur.user },
                                        )
                                    )
                                    editing = null; adding = false; sTick++
                                }) { Text("保存") }
                            },
                            dismissButton = {
                                Row {
                                    if (!adding) {
                                        TextButton(onClick = {
                                            SearchStore.remove(cur.id); editing = null; sTick++
                                        }) { Text("删除", color = Neph.colors.danger) }
                                    }
                                    TextButton(onClick = { editing = null; adding = false }) { Text("取消") }
                                }
                            },
                        )
                    }
                }
            }
            Text(
                "搜索源支持添加、编辑与删除。Key 保存在本机系统保险柜中，界面显示自动掩码；测试连接仅在点击时发起单次请求，不记录日志。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }
}

/** 二级页【岗位表】—— ★ ①②：压缩模型**只在这里**设；聊天页只有只读状态 */
@Composable
private fun SlotsPageScreen(onBack: () -> Unit, onGoPool: () -> Unit, onGoTts: () -> Unit = {}, onGoGen: () -> Unit = {}) {
    SettingsSubPage("模型分工与调度", onBack) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            Text(
                "为不同交互场景分配专门的 AI 模型。未单独指定的场景将自动回退至主模型。",
                style = Neph.type.body, color = Neph.colors.muted,
            )
            // ★★ r174：语音两岗现状（**如实** —— 系统兜底到底行不行，一眼看清）
            val sctx = androidx.compose.ui.platform.LocalContext.current
            var vline by remember { mutableStateOf("检测中…") }
            LaunchedEffect(Unit) { vline = runCatching { Prefs.voiceLine(sctx) }.getOrDefault("检测失败") }
            Text(
                vline,
                style = Neph.type.label, color = Neph.colors.muted,
            )
            NephSectionHeader("模型分工")
            // ★★ r198（乙-7）：TTS 移到专页（多家 + 音色控件），这里给一个入口
            SettingsEntry(
                title = "TTS 语音合成 · 多家",
                subtitle = Prefs.ttsSummary(),
                onClick = onGoTts,
            )
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    var editing by remember { mutableStateOf<ModelRole?>(null) }
                    var editingMain by remember { mutableStateOf(false) }

                    // ① 主模型行（唯一必填）—— ★ 点一下【从池子里选】（不再手打 model / base / key）
                    val mainRef = ModelStore.refOf(SlotRole.MAIN)
                    // ★★ r248：左列**保底宽度**（weight 1.4f）＋ 右列也吃 weight ⇒ 右列再长也挤不扁左列
                    //   （r246 顶栏那条同一类毛病：文本无宽度约束 ⇒ 被挤成竖排）；各文本一律 maxLines + 省略
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable { editingMain = true }.padding(vertical = Neph.spacing.space2),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1.4f)) {
                            Text("主模型 · 必填", style = Neph.type.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "聊天 · 工具 · 看图 · 语音 都走它",
                                style = Neph.type.label, color = Neph.colors.muted,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                            // ★ 第四态：主模型"上次实际用了谁"（真的聊过没）—— 精简成一行弱化小字
                            val luChat = Prefs.lastUsed(ModelRole.CHAT)
                            Text(
                                if (luChat == null) "上次：未用过"
                                else "上次：${luChat.first} · ${ago(luChat.second)}",
                                style = Neph.type.label, color = Neph.colors.muted,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        val mainConn = mainRef?.let { ModelStore.connection(it.connectionId) }
                        val mainDisp = when {
                            // ★★ r318：ChatGPT 登录的连接**本来就没有 Key** —— 别显示「Key 未设置」骗人
                            mainRef != null && mainConn?.authKind == top.nephari.auth.ChatGptAuth.KIND ->
                                ModelStore.display(mainRef) + " · ChatGPT 登录" +
                                    (if (runCatching {
                                            top.nephari.auth.ChatGptAuth.available(
                                                mainConn.authAccount.ifBlank { "default" },
                                            )
                                        }.getOrDefault(false)
                                    ) "（已授权）" else "（未登录 ⚠️）")
                            mainRef != null -> {
                                // ★ G1 补全：池连接没存 key 时回落到主配置里的 key —— 与引擎口径一致（r318 起引擎也回落）
                                val k = mainConn?.apiKey?.takeIf { it.isNotBlank() } ?: Prefs.apiKey
                                // ★★ r318：**解不开 ≠ 没设过**（卸载重装 / 换签名会让保险柜失效）
                                val broken = k.isBlank() && (
                                    (mainConn != null && ModelStore.keyState(mainConn.id) == ModelStore.KeyState.BROKEN) ||
                                        ModelStore.mainKeyState() == ModelStore.KeyState.BROKEN
                                    )
                                ModelStore.display(mainRef) + " · Key " + (
                                    when {
                                        k.isNotBlank() -> maskKey(k)
                                        broken -> "解不开 ⚠️（重装 / 换签名会让密钥保险柜失效）—— 重填一次"
                                        else -> "未设置"
                                    }
                                    )
                            }
                            Prefs.apiKey.isBlank() && ModelStore.mainKeyState() == ModelStore.KeyState.BROKEN ->
                                "Key 解不开 ⚠️（重装 / 换签名会让密钥保险柜失效）—— 重填一次"
                            Prefs.apiKey.isBlank() -> "未配置 ⚠️"
                            else -> Prefs.model + " · Key " + maskKey(Prefs.apiKey)   // 旧数据（还没走池子）
                        }
                        Text(
                            mainDisp, style = Neph.type.body,
                            modifier = Modifier.weight(1f),
                            textAlign = TextAlign.End,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                            color = if (mainDisp.contains("⚠️")) Neph.colors.danger else Neph.colors.text,
                        )
                    }
                    HorizontalDivider()

                    // ② 各岗位：三态分清（已配[池引用] / 已配[旧手配] / 在回落 / 未接实现）
                    ModelRole.entries.filter { it != ModelRole.CHAT && it != ModelRole.TTS }.forEach { role ->
                        val ref = slotOf(role)?.let { ModelStore.refOf(it) }
                        val ov = Prefs.modelOverride(role)
                        val status: String
                        val tone: androidx.compose.ui.graphics.Color
                        when {
                            !uiWired(role) -> { status = "功能筹备中"; tone = Neph.colors.muted }
                            ref != null -> { status = "当前配置：" + ModelStore.display(ref); tone = MaterialTheme.colorScheme.onSurface }
                            ov.isNotBlank() -> { status = "已配：$ov"; tone = MaterialTheme.colorScheme.onSurface }
                            else -> { status = "回退至主模型：${Prefs.model.ifBlank { "主模型未配" }}"; tone = MaterialTheme.colorScheme.onSurface }
                        }
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(enabled = uiWired(role)) { editing = role }.padding(vertical = Neph.spacing.space2),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1.4f)) {
                                Text(role.label, style = Neph.type.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    role.hint + if (role.nextFallback != "—") "\u3000·\u3000${role.nextFallback}" else "",
                                    style = Neph.type.label, color = Neph.colors.muted,
                                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                                )
                                // ★★ 第四态（评审 54 §2.1）：「配了」和「用上了」是两件事
                                //    典型：用户配了看图模型，但主模型自己能吃图 ⇒ 它永远不被调用
                                val lu = Prefs.lastUsed(role)
                                val mismatched = ov.isNotBlank() && lu != null && lu.first != ov.trim()
                                Text(
                                    when {
                                        lu == null -> "上次：未用过"
                                        mismatched -> "⚠️ 配了但没用上 —— 上次：${lu.first}"
                                        else -> "上次：${lu.first} · ${ago(lu.second)}"
                                    },
                                    style = Neph.type.label,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                    color = if (mismatched) Neph.colors.danger else Neph.colors.muted,
                                )
                            }
                            Text(
                                status, style = Neph.type.body,
                                modifier = Modifier.weight(1f),
                                textAlign = TextAlign.End,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                                color = tone,
                            )
                        }
                    }

                    HorizontalDivider()
                    // ★★ 2026-12-06：生图相关（上限 / 画幅 / 模型绑定）整体搬到【生图与多模态】页 —— 这里只留入口
                    val genQ = Prefs.genQuota()
                    // ★ 2026-12-05：不再嵌一层玻璃行（GlassCard 里套 GlassRow 会双重模糊）—— 普通行
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 56.dp)
                            .clickable { onGoGen() }
                            .padding(vertical = Neph.spacing.space2),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1f)) {
                            Text("生图偏好与额度", style = Neph.type.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "今日 " + genQ.used + "/" + genQ.limit + " 张 · 上限 / 默认画幅 / 模型绑定都在那一页",
                                style = Neph.type.label, color = Neph.colors.muted,
                                maxLines = 1, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Icon(
                            IcChevronRight, contentDescription = null,
                            modifier = Modifier.size(20.dp).a11yDecorative(), tint = Neph.colors.muted,
                        )
                    }

                    // ③（10 号表的后两格）★★ 2026-12-06：**拆开如实报** —— 向量化（Embedding）早就实现了，
                    //   只有重排（Rerank）没接；以前把两件事捆成一行标「暂未接入」= 把能用的说成没有 ✗
                    val embLine = remember { runCatching { EmbeddingSource.effectiveLabel() }.getOrDefault("未知") }
                    Row(Modifier.fillMaxWidth().padding(top = Neph.spacing.space1), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1.4f)) {
                            Text("Embedding（向量检索）", style = Neph.type.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "内置 ONNX / 云端 HTTP 嵌入任一可用即生效；来源与开关在下方「Embedding 来源」",
                                style = Neph.type.label, color = Neph.colors.muted,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            embLine, style = Neph.type.body,
                            modifier = Modifier.weight(1f),
                            textAlign = TextAlign.End,
                            maxLines = 2, overflow = TextOverflow.Ellipsis,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                    }
                    Row(Modifier.fillMaxWidth().padding(top = Neph.spacing.space2), verticalAlignment = Alignment.CenterVertically) {
                        Column(Modifier.weight(1.4f)) {
                            Text("重排 Rerank", style = Neph.type.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "暂未接入（语义检索当前走向量相似度直接排序）",
                                style = Neph.type.label, color = Neph.colors.muted,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Text(
                            "未接入", style = Neph.type.label, color = Neph.colors.muted,
                            modifier = Modifier.weight(1f), textAlign = TextAlign.End,
                        )
                    }
                    // ★ 能力位：跑一次主动探测（极小已知图 + 双判据），结论写进能力表
                    var probing by remember { mutableStateOf(false) }
                    var verdict by remember { mutableStateOf<String?>(null) }
                    val scope = rememberCoroutineScope()
                    Row(
                        Modifier.fillMaxWidth().padding(top = Neph.spacing.space2),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(Modifier.weight(1.4f)) {
                            Text("看图能力（实测）", style = Neph.type.bodyStrong, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                "发送极小图片进行识别，识别正确即支持看图。",
                                style = Neph.type.label, color = Neph.colors.muted,
                                maxLines = 2, overflow = TextOverflow.Ellipsis,
                            )
                        }
                        Button(
                            enabled = !probing,
                            onClick = {
                                probing = true; verdict = null
                                scope.launch {
                                    val ep = Prefs.endpointFor(ModelRole.VISION) ?: Prefs.endpointFor(ModelRole.CHAT)
                                    val v = if (ep == null) "没有可用接入点（主模型没配？）" else
                                        withContext(Dispatchers.IO) {
                                            val r = VisionProbe.probeAndStore(CapabilityStore.providerKey(ep.baseUrl), ep.baseUrl, ep.apiKey, ep.model)
                                            "[${ep.model}] " + r.detail
                                        }
                                    verdict = v; probing = false
                                }
                            },
                        ) { Text(if (probing) "测试中…" else "测试") }
                    }
                    verdict?.let {
                        Text(it, style = Neph.type.label, color = Neph.colors.muted)
                    }

                    // ★★ r248：长解释不再默认铺一屏 —— 收进「?」展开（默认收起）
                    var showRules by remember { mutableStateOf(false) }
                    TextButton(onClick = { showRules = !showRules }, contentPadding = PaddingValues(0.dp)) {
                        Text(if (showRules) "备用模型规则（收起）" else "备用模型规则", style = Neph.type.body)
                    }
                    if (showRules) {
                        Text(
                            "留空表示自动接替：快模型接替主模型；看图优先接替主模型（若支持），其次接替看图模型，都没有就隐藏该能力。语音合成与识别最终接替系统自带引擎。接替顺序由模型能力决定，手动设置优先。",
                            style = Neph.type.body, color = Neph.colors.muted,
                        )
                    }

                    // ★ 岗位选型（2026-09-25）：**从池子里选**，显示一律 `连接名 / model_id`
                    editing?.let { role ->
                        SlotPickerDialog(
                            role = role,
                            onDismiss = { editing = null },
                            onGoPool = { editing = null; onGoPool() },
                            onSave = { sel ->
                                if (sel == null) {                     // 回落主模型
                                    Prefs.setRole(role, "", "", "")
                                    slotOf(role)?.let { ModelStore.bind(it, null) }
                                } else {
                                    val (c, mid) = sel
                                    // ★ 桥接：引擎只读 Prefs（endpointFor）⇒ 把该连接的 base/key 一并写进去
                                    Prefs.setRole(role, mid, c.baseUrl, c.apiKey)
                                    slotOf(role)?.let { ModelStore.bind(it, SlotRef(c.id, mid)) }
                                }
                                editing = null
                            },
                        )
                    }
                    if (editingMain) {
                        MainPickerDialog(
                            onDismiss = { editingMain = false },
                            onGoPool = { editingMain = false; onGoPool() },
                            onPick = { c, mid ->
                                // ★ 主模型 = 主配置本身：model / base / key 一起写进 Prefs（引擎直接读它）
                                // ★ G1 防呆：池连接没存 key 时**别用空串把主配置的 key 冲掉** ✗（同「显示别撒谎」一条口径）
                                if (c.apiKey.isNotBlank()) Prefs.apiKey = c.apiKey
                                Prefs.baseUrl = c.baseUrl
                                Prefs.model = mid
                                ModelStore.bind(SlotRole.MAIN, SlotRef(c.id, mid))
                                editingMain = false
                            },
                        )
                    }
                }
            }
        }
    }
}

/** 二级页【其他设置】—— 主模型能力 / Embedding 来源 / 主题 / 记忆检索条数 / 特权通道 */
@Composable
private fun MiscPageScreen(onBack: () -> Unit) {
    SettingsSubPage("高级综合配置", onBack) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---------------- ★★ 2026-10-17（A2）：回复完成通知的细化 ----------------
            NephSectionHeader("回复完成通知")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    var dndTick by remember { mutableStateOf(0) }
                    val dnd = dndTick
                    SettingsToggleRow(
                        title = "免打扰时段",
                        description = "该时段内免除回复完成通知，不影响会话。单体会话长按可单独静音。",
                        checked = Prefs.notifyDndOn,
                        onCheckedChange = { Prefs.notifyDndOn = it; dndTick++ },
                    )
                    // 时段预设（不做时间选择器：三个常用档够用，少点几下）
                    val presets = listOf(22 * 60 to 8 * 60, 23 * 60 to 7 * 60, 0 to 9 * 60)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                        presets.forEach { (st, en) ->
                            val on = Prefs.notifyDndStart == st && Prefs.notifyDndEnd == en
                            FilterChip(
                                selected = on,
                                onClick = { Prefs.notifyDndStart = st; Prefs.notifyDndEnd = en; Prefs.notifyDndOn = true; dndTick++ },
                                label = { Text("%02d:00–%02d:00".format(st / 60, en / 60), style = Neph.type.body) },
                                enabled = Prefs.notifyDndOn,
                            )
                        }
                    }
                    Text(
                        if (Prefs.notifyDndOn)
                            if (Prefs.inDndNow()) "当前处于免打扰时段（静默通知）" else "当前处于免打扰时段外"
                        else "免打扰已关闭（回复完成后即时提醒）",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }

            // ---------------- ★★ 2026-12-04：**子代理（后台任务）** ----------------
            //   async delegate 的行为开关：开 = 子任务跑完自动唤醒主模型接着做（链式）；
            //   关 = 只在你下次说话时**静默**把结果带上（不打断、不单独烧钱）
            NephSectionHeader("子代理（后台任务）")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    var awTick by remember { mutableStateOf(0) }
                    val aw = awTick
                    SettingsToggleRow(
                        title = "子任务完成后自动唤醒",
                        description = if (Prefs.autoWakeOnDelegate)
                            "开：子任务跑完且会话空闲时自动继续一轮处理结果（链式最多 20 轮，到顶会告知）"
                        else "关：结果不自动跑，只在你下次说话时静默带上",
                        checked = Prefs.autoWakeOnDelegate,
                        onCheckedChange = { Prefs.autoWakeOnDelegate = it; awTick++ },
                    )
                    Text(
                        "后台子任务（delegate）最多同时跑 2 个，其余排队；切走会话/按停止会把本会话的未完成子任务一起取消。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }

            // ---------------- ★ 能力位：主模型模态可手动配置----------------
            //   依据 10 号三件套之①：**声明 —— 且永远允许用户手改**（同名模型不同渠道能力不一样）
            //   手动改过 = MANUAL，自动（探测/运行时）不许覆盖；选「自动」= 清掉人工覆盖
            NephSectionHeader("主模型能力")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val host = CapabilityStore.providerKey(Prefs.baseUrl)   // ★ 与探测共用同一推导
                    var capTick by remember { mutableStateOf(0) }
                    val capSync = capTick  // 读一下，触发重组

                    Capability.entries.filter { it == Capability.IMAGE_IN || it == Capability.TOOLS || it == Capability.STREAM }
                        .forEach { cap ->
                            val cur = CapabilityStore.get(host, Prefs.baseUrl, Prefs.model, cap)
                            Column(Modifier.fillMaxWidth()) {
                                Column(Modifier.fillMaxWidth()) {
                                    Text(cap.label, style = Neph.type.bodyStrong)
                                    Text(
                                        if (cur == null) "自动（未测）"
                                        else "自动：${if (cur.value) "支持" else "不支持"} · 来源 ${cur.sourceLabel}" +
                                            (if (cur.locked) " 已锁定" else ""),
                                        style = Neph.type.label, color = Neph.colors.muted,
                                    )
                                }
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                                    TextButton(onClick = {
                                        CapabilityStore.setManual(host, Prefs.baseUrl, Prefs.model, cap, true); capTick++
                                    }) { Text("支持", style = Neph.type.body) }
                                    TextButton(onClick = {
                                        CapabilityStore.setManual(host, Prefs.baseUrl, Prefs.model, cap, false); capTick++
                                    }) { Text("不支持", style = Neph.type.body) }
                                    TextButton(onClick = {
                                        CapabilityStore.clear(host, Prefs.baseUrl, Prefs.model, cap); capTick++
                                    }) { Text("自动", style = Neph.type.body) }
                                }
                            }
                        }
                    Text(
                        "手动切换后会固定你选的状态；选「自动」则重新按模型能力检测。手动设置优先。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }

            PrivilegeCard()          // ★ r261：助手（总开关 / 状态 / 一键启用 / 沙盒状态）
            // ---------------- ★ embedding 来源（45 号：一个开关 + 三级回落）----------------
            NephSectionHeader("Embedding 来源（记忆检索）")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    val appCtx = LocalContext.current.applicationContext
                    val embScope = rememberCoroutineScope()
                    var src by remember { mutableStateOf(Prefs.embedSource) }
                    var tick by remember { mutableStateOf(0) }
                    val eff = run { tick; EmbeddingSource.effectiveLabel() }

                    // ★★ 2026-10-17（作者）：**就一个开关**（默认关 = 纯文本档）
                    SettingsToggleRow(
                        title = "本地向量模型",
                        description = if (src == EmbedSource.LOCAL) "开（默认）：字面 + 语义两路一起（RRF 合）"
                            else "关：纯文本（关键词 + 中文 bigram）—— 专名/型号照样能搜到",
                        checked = src == EmbedSource.LOCAL,
                        onCheckedChange = { on ->
                            Prefs.localVectorOn = on
                            src = Prefs.embedSource
                            embScope.launch {
                                withContext(Dispatchers.IO) { EmbeddingSource.apply(appCtx) }
                                tick++
                            }
                        },
                    )
                    Text(
                        "使用内置 22MB 模型；关闭后改用纯文本关键词检索，下次会话生效。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )

                    // ★★ 2026-10-17（作者回执四②）：**记忆别名表** —— 指标↔缩写、口语↔正式说法、外号↔人名
                    //   只喂关键词那一路；一行一组：`主词=别名1,别名2`
                    var aliasText by remember { mutableStateOf(Prefs.aliasRaw) }
                    var aliasSaved by remember { mutableStateOf<String?>(null) }
                    Text("记忆别名表", style = Neph.type.bodyStrong)
                    Text(
                        "一行一组：主词=别名1,别名2。查询含任一词，整组加入检索。例：指标=Hcy,ALT,CA724",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    OutlinedTextField(
                        value = aliasText,
                        onValueChange = { aliasText = it; aliasSaved = null },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 88.dp),
                        maxLines = 6,
                        textStyle = Neph.type.body,
                    )
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                        TextButton(onClick = {
                            Prefs.aliasRaw = aliasText
                            aliasSaved = "已保存（共 ${Prefs.aliasMap().size} 组）"
                        }) { Text("保存别名表", style = Neph.type.body) }
                        TextButton(onClick = {
                            aliasText = ""; Prefs.aliasRaw = ""; aliasSaved = "已清空"
                        }) { Text("清空", style = Neph.type.body, color = Neph.colors.danger) }
                        aliasSaved?.let { Text(it, style = Neph.type.label, color = Neph.colors.primary) }
                    }
                    // ★★ 2026-10-17（作者）：云端向量已停用 ⇒ 这里不再有云端配置块；
                    //   要回到"远程算向量"那天，先把这段从 git 历史里捞回来（ca4c3e9 之前）。
                    if (src == EmbedSource.TEXT) {
                        Text(
                            "纯文本模式：不装向量模型，按关键词/中文 bigram 检索（快、省电；语义近似问法会弱一些）",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                    }
                    Text(
                        "按「云端 → 内置 → 关键词」依次接替；换模型后会自动重算已有记忆的向量。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }
            // ---------------- 主题（★ r224：完整主题在【个性化主题】页；这里只留一个明暗快切）----------------
            NephSectionHeader("主题")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    var mode by remember { mutableStateOf(top.nephari.ui.ThemeStore.current.mode) }
                    Column(Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth()) {
                            Text("深色模式", style = Neph.type.bodyStrong)
                            Text(
                                "当前：" + when (mode) { 0 -> "跟随系统"; 1 -> "常暗"; else -> "常亮" } +
                                    "　（颜色/背景/不透明度 在【个性化主题】页）",
                                style = Neph.type.label, color = Neph.colors.muted,
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                            listOf(0 to "跟随系统", 1 to "常暗", 2 to "常亮").forEach { (v, label) ->
                                TextButton(onClick = {
                                    top.nephari.ui.ThemeStore.patch { it.copy(mode = v) }
                                    mode = v
                                }) {
                                    Text(label, style = if (mode == v) Neph.type.bodyStrong else Neph.type.body)
                                }
                            }
                        }
                    }
                }
            }
            // ---------------- ★ 记忆检索条数（r88：能配的别写死）----------------
            NephSectionHeader("记忆")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    var lim by remember { mutableStateOf(Prefs.searchLimit) }
                    Column(Modifier.fillMaxWidth()) {
                        Column(Modifier.fillMaxWidth()) {
                            Text("按需检索条数", style = Neph.type.bodyStrong)
                            Text(
                                "当前：$lim 条（默认 5；每条至多 ${top.nephari.memory.MemoryStore.PER_MEMORY_TOKENS} 词元）\n" +
                                    "单次检索返回条数越少，上下文消耗越低（推荐 5 条以内）。",
                                style = Neph.type.label, color = Neph.colors.muted,
                            )
                        }
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                            listOf(3, 5, 8, 10).forEach { v ->
                                TextButton(onClick = { Prefs.searchLimit = v; lim = v }) {
                                    Text("$v", style = if (lim == v) Neph.type.bodyStrong else Neph.type.body)
                                }
                            }
                        }
                    }
                }
            }
            Text(
                "助手沙盒优先执行（隔离环境 + 超时限制），若未启动则退回本地执行。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }
}

/**
 * ★★ r198（乙-7）二级页【语音合成（TTS · 多家）】
 *
 *   骨架：`TTSProviderSetting` / Operit `VoiceServiceFactory`，
 *   但按我们的硬口径收口：
 *     ① **统一字段**：家(下拉) · baseUrl · apiKey · model · voice(＋speed)（✗ 不必每家一个 data class）
 *     ② **音色控件**：能拉就拉（通用拉取器 / 系统 getVoices）· 拉不到给内置 · **永远能手填** · 带 🔄刷新
 *     ★ 留空 / 失败 ⇒ 回落系统兜底；key 走**保险柜**（✗ 拒绝写明文）＋「从剪贴板导入」
 */
@Composable
private fun TtsPageScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()

    var tick by remember { mutableStateOf(0) }            // ★ 值参数：刷新键必须当值传
    val refresh = tick
    var vendorId by remember { mutableStateOf(Prefs.ttsVendorId) }
    val vendor = top.nephari.speech.TtsCatalog.of(vendorId)

    // 每家自己的几格（切换家 ⇒ 读该家存的值）
    var base by remember(vendorId, refresh) { mutableStateOf(Prefs.ttsBase(vendorId)) }
    var model by remember(vendorId, refresh) { mutableStateOf(Prefs.ttsModel(vendorId)) }
    var voice by remember(vendorId, refresh) { mutableStateOf(Prefs.ttsVoice(vendorId)) }
    var speed by remember(vendorId, refresh) { mutableStateOf(Prefs.ttsSpeed(vendorId)) }
    var keyIn by remember(vendorId) { mutableStateOf("") }   // ★ 脱敏：不回显 key

    // 系统兜底那家的几格
    var sysEngine by remember(refresh) { mutableStateOf(Prefs.ttsSystemEngine) }
    var sysVoice by remember(refresh) { mutableStateOf(Prefs.ttsSystemVoice) }
    var sysRate by remember(refresh) { mutableStateOf(Prefs.ttsSystemRate) }
    var sysPitch by remember(refresh) { mutableStateOf(Prefs.ttsSystemPitch) }

    var voices by remember(vendorId) { mutableStateOf<List<String>>(emptyList()) }
    var voiceNote by remember(vendorId) { mutableStateOf("") }
    var loading by remember(vendorId) { mutableStateOf(false) }
    var engines by remember(refresh) { mutableStateOf<List<String>>(emptyList()) }
    var verdict by remember { mutableStateOf("") }

    fun loadVoices() {
        loading = true
        scope.launch {
            val r = withContext(Dispatchers.IO) {
                top.nephari.speech.VoiceCatalog.list(
                    ctx, vendor,
                    if (vendor == top.nephari.speech.TtsVendor.SYSTEM) "" else base,
                    if (vendor == top.nephari.speech.TtsVendor.SYSTEM) "" else Prefs.ttsKey(vendorId),
                )
            }
            voices = r.list; voiceNote = r.note; loading = false
        }
    }

    // 进页/换家 ⇒ 自动拉一次（拉不到就显示内置）
    LaunchedEffect(vendorId, refresh) {
        loadVoices()
        if (vendor == top.nephari.speech.TtsVendor.SYSTEM) {
            engines = withContext(Dispatchers.IO) {
                runCatching { top.nephari.speech.SystemTtsProvider.of(ctx).engineNames() }.getOrDefault(emptyList())
            }
        }
    }

    SettingsSubPage("语音合成（TTS · 多家）", onBack) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "接入云端语音合成，可自动拉取或手动输入音色。配置不全或调用失败时，会自动改用系统自带引擎。",
                style = Neph.type.body, color = Neph.colors.text,
            )

            // ---------------- 当前生效（如实）----------------
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp)) {
                    Text("当前生效", style = Neph.type.bodyStrong)
                    Text(Prefs.ttsSummary(), style = Neph.type.label, color = Neph.colors.muted)
                    verdict.takeIf { it.isNotBlank() }?.let {
                        Text(it, style = Neph.type.label, color = Neph.colors.primary)
                    }
                }
            }

            // ---------------- ① 家（下拉）----------------
            NephSectionHeader("家（下拉）")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    FlowRow(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                    ) {
                        top.nephari.speech.TtsVendor.entries.forEach { v ->
                            TextButton(onClick = { Prefs.ttsVendorId = v.id; vendorId = v.id; verdict = "" }) {
                                Text(
                                    (if (vendorId == v.id) "◉ " else "○ ") + v.short,
                                    style = if (vendorId == v.id) Neph.type.bodyStrong else Neph.type.body,
                                )
                            }
                        }
                    }
                    Text(vendor.note, style = Neph.type.label, color = Neph.colors.muted)
                }
            }

            if (vendor == top.nephari.speech.TtsVendor.SYSTEM) {
                // ---------------- 系统兜底：引擎 / 音色 / 语速 / 音调 ＋ 试听 ----------------
                NephSectionHeader("系统自带引擎（android.speech.tts）")
                GlassCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                        Text("引擎：${sysEngine.ifBlank { "（系统默认）" }}", style = Neph.type.body)
                        if (engines.isNotEmpty()) {
                            Text("引擎清单（getEngines 拉）：${engines.joinToString(" / ")}", style = Neph.type.label, color = Neph.colors.muted)
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                                TextButton(onClick = { sysEngine = ""; Prefs.ttsSystemEngine = ""; tick++ }) { Text("用默认", style = Neph.type.body) }
                                engines.take(3).forEach { e ->
                                    TextButton(onClick = { sysEngine = e; Prefs.ttsSystemEngine = e; tick++ }) {
                                        Text(e.substringBefore('#').take(18), style = Neph.type.body)
                                    }
                                }
                            }
                        }
                        settingsSliderRow("语速", sysRate, 0.5f, 2.0f) { sysRate = it; Prefs.ttsSystemRate = it }
                        settingsSliderRow("音调", sysPitch, 0.5f, 2.0f) { sysPitch = it; Prefs.ttsSystemPitch = it }
                        Text("音色：" + sysVoice.ifBlank { "（系统默认）" }, style = Neph.type.body)
                        TextButton(onClick = { loadVoices() }) { Text(if (loading) "拉取中…" else "🔄 刷新音色（getVoices）", style = Neph.type.body) }
                        voiceNote.takeIf { it.isNotBlank() }?.let { Text(it, style = Neph.type.label, color = Neph.colors.muted) }
                        if (voices.isNotEmpty()) {
                            voices.take(24).forEach { vn ->
                                TextButton(onClick = { sysVoice = vn; Prefs.ttsSystemVoice = vn; tick++ }) {
                                    Text((if (sysVoice == vn) "◉ " else "○ ") + vn.substringBefore('#').take(28), style = Neph.type.body)
                                }
                            }
                        }
                        OutlinedTextField(
                            value = sysVoice, onValueChange = { sysVoice = it; Prefs.ttsSystemVoice = it },
                            label = { Text("音色（手动输入 voice_name）") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                        )
                    }
                }
            } else {
                // ---------------- 云端几家：统一字段 ----------------
                NephSectionHeader("云端接入点（统一字段）")
                GlassCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                        OutlinedTextField(
                            value = base, onValueChange = { base = it },
                            label = { Text("baseUrl（如 ${vendor.defaultBase}）") },
                            singleLine = true, modifier = Modifier.fillMaxWidth(),
                        )
                        OutlinedTextField(
                            value = model, onValueChange = { model = it },
                            label = { Text("model（如 ${vendor.defaultModel}）") },
                            singleLine = true, modifier = Modifier.fillMaxWidth(),
                        )
                        Text(
                            "apiKey：" + maskKey(Prefs.ttsKey(vendorId)) + "（空，改用系统引擎）",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                        OutlinedTextField(
                            value = keyIn, onValueChange = { keyIn = it },
                            label = { Text("apiKey（留空 = 不修改；只存本机保险柜）") },
                            singleLine = true, visualTransformation = PasswordVisualTransformation(),
                            modifier = Modifier.fillMaxWidth(),
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                            TextButton(onClick = {
                                val cm = ctx.getSystemService(android.content.ClipboardManager::class.java)
                                val t = cm?.primaryClip?.getItemAt(0)?.coerceToText(ctx)?.toString()?.trim().orEmpty()
                                if (t.isNotBlank()) { keyIn = t; verdict = "已从剪贴板导入（${t.length} 字符，未落盘）" }
                                else verdict = "剪贴板是空的（或没焦点读不到）—— 复制后重试"
                            }) { Text("从剪贴板导入", style = Neph.type.body) }
                            TextButton(onClick = { Prefs.clearTtsKey(vendorId); keyIn = ""; verdict = "已清除该家的 key"; tick++ }) {
                                Text("清除 key", style = Neph.type.body, color = Neph.colors.danger)
                            }
                        }
                        if (vendor.supportsSpeed) settingsSliderRow("语速", speed, 0.5f, 2.0f) { speed = it }
                        OutlinedTextField(
                            value = voice, onValueChange = { voice = it },
                            label = { Text(vendor.voiceLabel) },
                            supportingText = { Text(vendor.voiceHint, style = Neph.type.label) },
                            singleLine = true,
                            modifier = Modifier.fillMaxWidth(),
                        )
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                            TextButton(onClick = { loadVoices() }) { Text(if (loading) "拉取中…" else "🔄 刷新音色", style = Neph.type.body) }
                            TextButton(onClick = { voices = vendor.builtinVoices; voiceNote = "已切到内置清单（${vendor.builtinVoices.size} 个）" }) {
                                Text("用内置清单", style = Neph.type.body)
                            }
                        }
                        voiceNote.takeIf { it.isNotBlank() }?.let { Text(it, style = Neph.type.label, color = Neph.colors.muted) }
                    }
                }

                // 音色清单（点一下填进 voice）
                if (voices.isNotEmpty()) {
                    NephSectionHeader("音色清单（点一下填入，也可手动输入）")
                    GlassCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(12.dp)) {
                            FlowRow(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                            ) {
                                voices.forEach { vn ->
                                    TextButton(onClick = { voice = vn }) {
                                        Text((if (voice == vn) "◉ " else "○ ") + vn.take(14), style = Neph.type.body)
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // ---------------- 保存 / 试听 ----------------
            FlowRow(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
            ) {
                Button(onClick = {
                    if (vendor == top.nephari.speech.TtsVendor.SYSTEM) {
                        Prefs.ttsSystemEngine = sysEngine; Prefs.ttsSystemVoice = sysVoice
                        Prefs.ttsSystemRate = sysRate; Prefs.ttsSystemPitch = sysPitch
                    } else {
                        Prefs.saveTtsCfg(vendorId, base, model, voice, speed, keyIn)
                    }
                    keyIn = ""
                    verdict = "已保存（" + Prefs.ttsSummary() + "）"
                    tick++
                }) { Text("保存") }
                TextButton(onClick = {
                    if (vendor == top.nephari.speech.TtsVendor.SYSTEM) {
                        Prefs.ttsSystemEngine = sysEngine; Prefs.ttsSystemVoice = sysVoice
                        Prefs.ttsSystemRate = sysRate; Prefs.ttsSystemPitch = sysPitch
                    } else {
                        Prefs.saveTtsCfg(vendorId, base, model, voice, speed, keyIn)
                        keyIn = ""
                    }
                    verdict = "试听中…（失败会如实报）"
                    top.nephari.speech.TtsManager.play(ctx, "audition:" + System.nanoTime(), "你好，我是 Nephari，这是音色试听。", autoPlay = true)
                    tick++
                }) { Text("试听") }
                TextButton(onClick = { top.nephari.speech.TtsManager.stop() }) { Text("停止", style = Neph.type.body, color = Neph.colors.danger) }
            }

            val ttsUi by top.nephari.speech.TtsManager.ui.collectAsState()
            if (ttsUi.error.isNotBlank()) {
                Text("⚠️ " + ttsUi.error, style = Neph.type.body, color = Neph.colors.danger)
            } else if (ttsUi.provider.isNotBlank()) {
                Text("最近一次：" + ttsUi.provider + if (ttsUi.durationMs > 0) "（${ttsUi.durationMs} ms）" else "", style = Neph.type.label, color = Neph.colors.muted)
            }

            Text(
                "云端语音合成未配置或调用失败时，会自动改用系统自带引擎。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }
}

/** 一行「标签 + − 值 ＋」滑杆（TTS 页几处复用；改完即写 Prefs） */
@Composable
private fun settingsSliderRow(label: String, value: Float, min: Float, max: Float, onChange: (Float) -> Unit) {
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
        Text(label, style = Neph.type.body)
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
            TextButton(
                modifier = Modifier.a11yTouchTarget().a11yButton("减少$label"),
                onClick = { onChange((value - 0.1f).coerceIn(min, max)) },
            ) { Text("−", modifier = Modifier.a11yDecorative()) }
            Text(String.format(java.util.Locale.ROOT, "%.1f", value), style = Neph.type.bodyStrong)
            TextButton(
                modifier = Modifier.a11yTouchTarget().a11yButton("增加$label"),
                onClick = { onChange((value + 0.1f).coerceIn(min, max)) },
            ) { Text("＋", modifier = Modifier.a11yDecorative()) }
        }
    }
}

// ============================================================
// ★★ 2026-10-17（A3 · 作者）：**用量页**
//   UsageStore 一直在记（每轮 prompt/cached/miss/completion），但只有 `usage` 工具能看 ⇒ 给它一个界面。
//   口径照 58 §三①：看**绝对量**（次数 / 输入 / 全价 / 输出），命中率只作参考、不拿来跨会话比。
// ============================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun UsagePageScreen(onBack: () -> Unit) {
    val dayMs = 24L * 3600 * 1000
    var tick by remember { mutableStateOf(0) }
    // ★★ 2026-11-27（beta 0.5.0）：时间范围可选 7 / 30 / 90 天（记账只留 90 天，所以「全部」就是 90）
    var rangeDays by remember { mutableStateOf(7) }
    val key = tick to rangeDays
    val now = System.currentTimeMillis()
    val since = now - rangeDays * dayMs

    val range = remember(key) { top.nephari.data.UsageStore.stats(since) }
    // 上一个「同样长」的区间（用来做对照；只报绝对量，不算百分比涨幅当指标）
    val prevRange = remember(key) {
        val a = top.nephari.data.UsageStore.stats(since - rangeDays * dayMs)
        val b = top.nephari.data.UsageStore.stats(since)
        a - b
    }
    val today = remember(key) { top.nephari.data.UsageStore.stats(now - dayMs) }
    val models = remember(key) { top.nephari.data.UsageStore.byModel(since, 8) }
    val daily = remember(key) { top.nephari.data.UsageStore.daily(rangeDays) }
    val convs = remember(key) { top.nephari.data.UsageStore.byConversation(since, 5) }
    val peak = remember(key) { top.nephari.data.UsageStore.busiestDay(since) }
    val recent = remember(key) { top.nephari.data.UsageStore.recent(10) }
    // ★★ 2026-12-05：钱花在哪家（连接 / 供应商）
    val sources = remember(key) { top.nephari.data.UsageStore.bySource(since, 8) }
    // ★★ 2026-12-05：近三个月热力图（按 token 量）—— 一条 SQL，不跟上面的日期范围联动
    //   ★ 窗口取 91 天：`usage_log` 只留 90 天（PRUNE 的 KEEP_DAYS）⇒ 画半年会有半张空图
    val heat = remember(key) {
        runCatching {
            top.nephari.data.buildHeatmap(top.nephari.data.UsageStore.dailyTokens(91), days = 91)
        }.getOrNull()
    }

    fun k(n: Long): String = when {
        n >= 1_000_000 -> "%.1fM".format(n / 1_000_000.0)
        n >= 10_000 -> "%.0fk".format(n / 1000.0)
        else -> n.toString()
    }

    SettingsSubPage("用量", onBack) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            // ---------------- 范围 ----------------
            FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                listOf(7 to "近 7 天", 30 to "近 30 天", 90 to "近 90 天").forEach { (d, label) ->
                    val on = rangeDays == d
                    TextButton(
                        onClick = { rangeDays = d },
                        modifier = Modifier.clip(MaterialTheme.shapes.medium)
                            .background(if (on) Neph.colors.primaryContainer else Neph.colors.surface),
                        colors = ButtonDefaults.textButtonColors(
                            contentColor = ThemeColor.ensureContrast(
                                Neph.colors.primary,
                                if (on) Neph.colors.primaryContainer else Neph.colors.surface,
                                4.5,
                            ).first,
                        ),
                    ) { Text(label, style = if (on) Neph.type.bodyStrong else Neph.type.body) }
                }
            }

            // ---------------- 汇总 ----------------
            NephSectionHeader("汇总（绝对量 · 命中率只作参考）")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    FlowRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space4), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                        listOf("今天" to today, "近 $rangeDays 天" to range).forEach { (label, s) ->
                            Column(verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                                Text(label, style = Neph.type.label, color = Neph.colors.muted)
                                Text("${s.calls} 次", style = Neph.type.h1)
                                Text("入 ${k(s.input)} · 全价 ${k(s.miss)}", style = Neph.type.label, color = Neph.colors.muted)
                                Text("出 ${k(s.output)}", style = Neph.type.label, color = Neph.colors.muted)
                                if (s.input > 0) Text(
                                    "命中 %.0f%%".format(s.cacheRate * 100), style = Neph.type.label,
                                    color = Neph.colors.primary,
                                )
                            }
                        }
                    }
                    // 与「上一段同样长的时间」对照：只给数字，不吹涨跌幅
                    if (!prevRange.isEmpty) Text(
                        "上一段（之前 $rangeDays 天）：${prevRange.calls} 次 · 入 ${k(prevRange.input)} · 出 ${k(prevRange.output)}",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    peak?.let { (day, s) ->
                        Text(
                            "最费的一天：" + java.text.SimpleDateFormat("M 月 d 日", java.util.Locale.ROOT).format(java.util.Date(day)) +
                                "（${s.calls} 次 · 入 ${k(s.input)} · 出 ${k(s.output)}）",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                    }
                    if (range.isEmpty) Text(
                        "这 ${rangeDays} 天还没有记账 —— 聊一轮就有了（这页只读，不改任何东西）",
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                    TextButton(onClick = { tick++ }) { Text("刷新", style = Neph.type.body) }
                }
            }

            // ---------------- 按来源（连接 / 供应商） ----------------
            if (sources.isNotEmpty()) {
                NephSectionHeader("按来源（近 $rangeDays 天）")
                GlassCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                        sources.forEach { (name, st) ->
                            Column(Modifier.fillMaxWidth()) {
                                Text(name, style = Neph.type.body, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text(
                                    "${st.calls} 次 · 入 ${k(st.input)} · 出 ${k(st.output)}",
                                    style = Neph.type.label, color = Neph.colors.muted,
                                )
                            }
                        }
                        if (sources.any { it.first == "（未记录来源）" }) {
                            Text(
                                "「未记录来源」= 那一版还没记来源的老账，不是出错。",
                                style = Neph.type.label, color = Neph.colors.muted,
                            )
                        }
                    }
                }
            }

            // ---------------- 热力图（近半年） ----------------
            heat?.let { h ->
                NephSectionHeader("近三个月热力图（按 token 量）")
                GlassCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.fillMaxWidth().padding(12.dp), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                        HeatmapView(h)
                        Text(heatmapSummary(h), style = Neph.type.label, color = Neph.colors.muted)
                    }
                }
            }

            // ---------------- 趋势 ----------------
            if (daily.any { !it.second.isEmpty }) {
                NephSectionHeader("近 $rangeDays 天（按 token 量）")
                GlassCard(Modifier.fillMaxWidth()) {
                    val maxV = daily.maxOf { it.second.input + it.second.output }.coerceAtLeast(1)
                    Column(Modifier.fillMaxWidth().padding(12.dp)) {
                        // 柱子：只画柱，不塞字（90 天时每格只有十几像素，塞日期会竖着糊成一条）
                        Row(
                            Modifier.fillMaxWidth(),
                            // 图表 90 个数据柱的几何间隔，不是表单/文字行间距。
                            horizontalArrangement = Arrangement.spacedBy(if (rangeDays > 30) 1.dp else 4.dp),
                            verticalAlignment = Alignment.Bottom,
                        ) {
                            daily.forEach { (_, s) ->
                                val v = s.input + s.output
                                Box(
                                    Modifier
                                        .weight(1f)
                                        .height(((60.0 * v / maxV).toInt().coerceAtLeast(if (v > 0) 3 else 2)).dp)
                                        .clip(MaterialTheme.shapes.extraSmall)
                                        .background(
                                            if (v > 0) MaterialTheme.colorScheme.primary
                                            else MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)
                                        ),
                                )
                            }
                        }
                        // 日期只标首/中/尾，避免升到 label 字阶/大字体下每柱日期挤叠。
                        fun fmt(d: Long) = java.text.SimpleDateFormat("M/d", java.util.Locale.ROOT).format(java.util.Date(d))
                        Row(Modifier.fillMaxWidth().padding(top = 4.dp)) {
                            Text(fmt(daily.first().first), style = Neph.type.label, color = Neph.colors.muted)
                            Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
                                Text(fmt(daily[daily.size / 2].first), style = Neph.type.label, color = Neph.colors.muted)
                            }
                            Text(fmt(daily.last().first), style = Neph.type.label, color = Neph.colors.muted)
                        }
                    }
                }
            }

            // ---------------- 按模型 ----------------
            if (models.isNotEmpty()) {
                NephSectionHeader("按模型（近 $rangeDays 天 · 按调用次数）")
                GlassCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        val maxIn = models.maxOf { it.second.input }.coerceAtLeast(1)
                        models.forEach { (name, s) ->
                            Column(verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                                Column(verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                                    Text(name, style = Neph.type.bodyStrong)
                                    Text("${s.calls} 次 · 入 ${k(s.input)} · 出 ${k(s.output)}", style = Neph.type.label,
                                        color = Neph.colors.muted)
                                }
                                Box(
                                    Modifier.fillMaxWidth().height(4.dp).clip(MaterialTheme.shapes.extraSmall)
                                        .background(MaterialTheme.colorScheme.surfaceVariant),
                                ) {
                                    Box(
                                        Modifier.fillMaxWidth((s.input.toFloat() / maxIn).coerceIn(0.02f, 1f))
                                            .height(4.dp).clip(MaterialTheme.shapes.extraSmall)
                                            .background(MaterialTheme.colorScheme.primary),
                                    )
                                }
                            }
                        }
                    }
                }
            }

            // ---------------- 最费的会话 ----------------
            if (convs.isNotEmpty()) {
                NephSectionHeader("最费的会话（近 $rangeDays 天 · 按 token 量）")
                GlassCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                        convs.forEach { (convId, title, s) ->
                            Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text("#$convId ${title}", style = Neph.type.bodyStrong)
                                Text("${s.calls} 次 · 入 ${k(s.input)} · 出 ${k(s.output)}", style = Neph.type.label,
                                    color = Neph.colors.muted)
                            }
                        }
                    }
                }
            }

            // ---------------- 最近调用 ----------------
            if (recent.isNotEmpty()) {
                NephSectionHeader("最近 10 次调用")
                GlassCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        recent.forEach { Text(it, style = Neph.type.label, color = Neph.colors.muted) }
                    }
                }
            }
            Text(
                "记账是「观察」：异步落库、不占聊天线程；只留 90 天（超期自动清），所以「近 90 天」≈ 全部。" +
                    "价格不显示（各家的价目表不在 App 里）。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }
}

// ============================================================
// ★★ 2026-10-17（A4 · 作者）：**崩溃日志**
//   NephariApp 一直在把未捕获异常写到 `files/crash-*.txt`（最近 10 份），
//   但之前只能靠 adb 或导出整个数据目录才看得到 ⇒ 给它一个页面：列表 / 看全文 / 分享 / 删。
//   口径：**只读本地文件、不联网、不上报**（要不要发给谁由用户决定）。
// ============================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CrashLogsPageScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableStateOf(0) }
    val t = tick
    val files = remember(t) {
        runCatching {
            (ctx.filesDir.listFiles { f -> f.name.startsWith("crash-") && f.name.endsWith(".txt") } ?: emptyArray())
                .sortedByDescending { it.lastModified() }
        }.getOrDefault(emptyList())
    }
    var viewing by remember { mutableStateOf<java.io.File?>(null) }
    val body = remember(viewing) { viewing?.let { runCatching { it.readText() }.getOrDefault("（读不出来）") } ?: "" }

    fun share(f: java.io.File) {
        runCatching {
            val i = android.content.Intent(android.content.Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(android.content.Intent.EXTRA_SUBJECT, f.name)
                putExtra(android.content.Intent.EXTRA_TEXT, f.readText())
            }
            ctx.startActivity(android.content.Intent.createChooser(i, "分享崩溃日志"))
        }
    }

    SettingsSubPage("崩溃日志", onBack) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            NephSectionHeader("未捕获异常会自动写到文件（最多保留 10 份）")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    Text(
                        if (files.isEmpty()) "没有崩溃记录 —— 这是好事 "
                        else "共 ${files.size} 份 · 点一行看全文（含时间/线程/版本/机型 + 完整栈）",
                        style = Neph.type.body,
                    )
                    files.forEach { f ->
                        Column(
                            Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable { viewing = f }.padding(vertical = Neph.spacing.space2),
                            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                        ) {
                            Column {
                                Text(f.name, style = Neph.type.bodyStrong)
                                Text(
                                    java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT)
                                        .format(java.util.Date(f.lastModified())) +
                                        " · ${(f.length() / 1024).coerceAtLeast(1)} KB",
                                    style = Neph.type.label, color = Neph.colors.muted,
                                )
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                                TextButton(onClick = { share(f) }) { Text("分享", style = Neph.type.body) }
                                TextButton(onClick = { f.delete(); tick++ }) { Text("删除", style = Neph.type.body, color = Neph.colors.danger) }
                            }
                        }
                        HorizontalDivider()
                    }
                    if (files.isNotEmpty()) {
                        FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                            TextButton(onClick = { tick++ }) { Text("刷新", style = Neph.type.body) }
                            TextButton(onClick = { files.forEach { it.delete() }; tick++ }) {
                                Text("全部删除", style = Neph.type.body, color = Neph.colors.danger)
                            }
                        }
                    }
                }
            }
            Text(
                "只读本地文件、不联网、不上报。日志里不含会话正文和密钥（只有时间/线程/版本/机型 + 栈）。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }

    // 全文查看：对话框（长文可滚，选「全部选中」靠长按复制）
    viewing?.let { f ->
        AlertDialog(
            onDismissRequest = { viewing = null },
            title = { Text(f.name, style = Neph.type.h1) },
            text = {
                Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState())) {
                    Text(body, style = Neph.type.body)
                }
            },
            confirmButton = { TextButton(onClick = { share(f) }) { Text("分享") } },
            dismissButton = { TextButton(onClick = { viewing = null }) { Text("关闭") } },
        )
    }
}

// ============================================================
// ★★ 2026-10-17（A5 · 作者）：**模型参数**
//   以前 temperature / top_p / max_tokens 都是"按场景内置"，用户改不了。
//   这里按**模型**存（连接 id + modelId）：空 = 走服务端默认；填了才发。
//   ★ 只对 chat/completions 那条线生效；ChatGPT 套餐线（responses）不收这些字段（如实说明）。
// ============================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun ModelParamsPageScreen(onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    val t = tick
    var editing by remember { mutableStateOf<Pair<top.nephari.data.Connection, top.nephari.data.ModelEntry>?>(null) }
    val conns = remember(t) {
        runCatching { top.nephari.data.ModelStore.connections().filter { it.enabled } }.getOrDefault(emptyList())
    }

    SettingsSubPage("模型参数", onBack) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            Text(
                "设定单模型的生成参数，留空则使用服务端默认。注意：特定登录线路可能不支持此设置。",
                style = Neph.type.body, color = Neph.colors.muted,
            )
            conns.forEach { c ->
                NephSectionHeader("${c.name} · ${c.baseUrl}")
                GlassCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                        val models = c.models.filter { it.enabled }
                        if (models.isEmpty()) {
                            Text("（这条连接没有启用中的模型）", style = Neph.type.body, color = Neph.colors.muted)
                        } else models.forEach { m ->
                            val p = top.nephari.Prefs.modelParams(c.id, m.modelId)
                            Column(
                                Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable { editing = c to m }.padding(vertical = Neph.spacing.space2),
                                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                            ) {
                                Text(m.modelId, style = Neph.type.bodyStrong)
                                Text(
                                    if (p.isDefault) "默认"
                                    else listOfNotNull(
                                        p.temperature?.let { "t=$it" },
                                        p.topP?.let { "p=$it" },
                                        p.maxTokens?.let { "max=$it" },
                                    ).joinToString(" "),
                                    style = Neph.type.label,
                                    color = if (p.isDefault) Neph.colors.muted else Neph.colors.primary,
                                )
                            }
                            HorizontalDivider()
                        }
                    }
                }
            }
            if (conns.isEmpty()) Text("还没有启用的连接", style = Neph.type.body, color = Neph.colors.muted)
        }
    }

    editing?.let { (c, m) ->
        var temp by remember(c.id, m.modelId) { mutableStateOf(top.nephari.Prefs.modelParams(c.id, m.modelId).temperature?.toString() ?: "") }
        var topP by remember(c.id, m.modelId) { mutableStateOf(top.nephari.Prefs.modelParams(c.id, m.modelId).topP?.toString() ?: "") }
        var maxT by remember(c.id, m.modelId) { mutableStateOf(top.nephari.Prefs.modelParams(c.id, m.modelId).maxTokens?.toString() ?: "") }
        var bad by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { editing = null },
            title = { Text(m.modelId, style = Neph.type.h1) },
            text = {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text("留空则不传", style = Neph.type.label, color = Neph.colors.muted)
                    OutlinedTextField(
                        value = temp, onValueChange = { temp = it; bad = null },
                        label = { Text("temperature（0–2）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    )
                    OutlinedTextField(
                        value = topP, onValueChange = { topP = it; bad = null },
                        label = { Text("top_p（0–1）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal),
                    )
                    OutlinedTextField(
                        value = maxT, onValueChange = { maxT = it; bad = null },
                        label = { Text("max_tokens（正整数）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    )
                    bad?.let { Text(it, style = Neph.type.body, color = Neph.colors.danger) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val tv = temp.trim().takeIf { it.isNotEmpty() }?.toDoubleOrNull()
                    val pv = topP.trim().takeIf { it.isNotEmpty() }?.toDoubleOrNull()
                    val mv = maxT.trim().takeIf { it.isNotEmpty() }?.toIntOrNull()
                    when {
                        temp.isNotBlank() && tv == null -> bad = "temperature 不是数字"
                        tv != null && (tv < 0.0 || tv > 2.0) -> bad = "temperature 要在 0–2 之间"
                        topP.isNotBlank() && pv == null -> bad = "top_p 不是数字"
                        pv != null && (pv < 0.0 || pv > 1.0) -> bad = "top_p 要在 0–1 之间"
                        maxT.isNotBlank() && (mv == null || mv <= 0) -> bad = "max_tokens 要是正整数"
                        else -> {
                            top.nephari.Prefs.setModelParams(c.id, m.modelId, top.nephari.Prefs.ModelParams(tv, pv, mv))
                            editing = null; tick++
                        }
                    }
                }) { Text("保存") }
            },
            dismissButton = {
                Row {
                    TextButton(onClick = {
                        top.nephari.Prefs.setModelParams(c.id, m.modelId, top.nephari.Prefs.ModelParams())
                        editing = null; tick++
                    }) { Text("恢复默认", style = Neph.type.body) }
                    TextButton(onClick = { editing = null }) { Text("取消") }
                }
            },
        )
    }
}

// ============================================================
// ★★ 2026-10-17（B7 · 作者）：**定时提醒**
//   到点弹一条通知，**点开就是新会话并预填好那句话** —— 不是偷偷在后台替你跑模型（原因见 Schedule.kt 文件头）。
//   每天 / 只一次；开关、删除、加新的都在这页。
// ============================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SchedulePageScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    var tick by remember { mutableStateOf(0) }
    val t = tick
    val items = remember(t) { top.nephari.notif.ScheduleStore.list() }
    var adding by remember { mutableStateOf(false) }

    SettingsSubPage("定时提醒", onBack) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            Text(
                "定时发送通知，点击后开启新会话并预填文字，不在后台自动运行模型。",
                style = Neph.type.body, color = Neph.colors.muted,
            )
            FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                Button(onClick = { adding = true }) { Text("＋ 新建提醒") }
                TextButton(onClick = {
                    top.nephari.notif.ScheduleAlarms.rescheduleAll(ctx); tick++
                }) { Text("重新登记", style = Neph.type.body) }
            }
            if (items.isEmpty()) {
                Text("还没有提醒。", style = Neph.type.body, color = Neph.colors.muted)
            }
            items.forEach { s ->
                GlassCard(Modifier.fillMaxWidth()) {
                    Column(Modifier.padding(Neph.spacing.space3)) {
                        SettingsToggleRow(
                            title = s.title,
                            description = s.timeText() + if (s.text.isNotBlank()) "\n预填：" + s.text.take(40) else "",
                            checked = s.enabled,
                            onCheckedChange = { on ->
                                top.nephari.notif.ScheduleStore.setEnabled(s.id, on)
                                val now = top.nephari.notif.ScheduleStore.find(s.id)
                                if (now != null) top.nephari.notif.ScheduleAlarms.schedule(ctx, now)
                                tick++
                            },
                        )
                        TextButton(onClick = {
                            top.nephari.notif.ScheduleAlarms.cancel(ctx, s.id)
                            top.nephari.notif.ScheduleStore.remove(s.id)
                            tick++
                        }) { Text("删除", style = Neph.type.body, color = Neph.colors.danger) }
                    }
                }
            }
        }
    }

    if (adding) {
        var title by remember { mutableStateOf("") }
        var text by remember { mutableStateOf("") }
        var hour by remember { mutableStateOf("9") }
        var minute by remember { mutableStateOf("00") }
        var daily by remember { mutableStateOf(true) }
        var bad by remember { mutableStateOf<String?>(null) }
        AlertDialog(
            onDismissRequest = { adding = false },
            title = { Text("新建提醒", style = Neph.type.h1) },
            text = {
                Column(Modifier.heightIn(max = 480.dp).verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedTextField(
                        value = title, onValueChange = { title = it },
                        label = { Text("标题（通知上显示什么）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = text, onValueChange = { text = it },
                        label = { Text("到点预填的话（可空）") },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 60.dp), maxLines = 3,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        OutlinedTextField(
                            value = hour, onValueChange = { hour = it },
                            label = { Text("时") }, singleLine = true,
                            modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                        OutlinedTextField(
                            value = minute, onValueChange = { minute = it },
                            label = { Text("分") }, singleLine = true,
                            modifier = Modifier.weight(1f),
                            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                        )
                    }
                    SettingsToggleRow("每天重复", daily, { daily = it })
                    bad?.let { Text(it, style = Neph.type.body, color = Neph.colors.danger) }
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    val h = hour.trim().toIntOrNull()
                    val m = minute.trim().toIntOrNull()
                    when {
                        title.isBlank() -> bad = "标题别空着"
                        h == null || h !in 0..23 -> bad = "小时 0–23"
                        m == null || m !in 0..59 -> bad = "分钟 0–59"
                        else -> {
                            val s = top.nephari.notif.ScheduleStore.add(title, text.trim(), h, m, daily)
                            top.nephari.notif.ScheduleAlarms.schedule(ctx, s)
                            adding = false; tick++
                        }
                    }
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { adding = false }) { Text("取消") } },
        )
    }
}

// ============================================================
// ★★ 2026-10-17（B8 · 作者）：**语音唤醒**（本地 KWS · 音频不出本机）
//   引擎 = Vosk（AAR 在 Maven Central）；唤醒词走**语法白名单** ⇒ 随便写一句中文、保存即生效、不用录音训练。
//   ★ 代价如实写在页面上：模型 44MB、常听麦克风要前台服务常驻、会耗电、可能误唤醒。
// ============================================================
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun WakePageScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current
    val scope = rememberCoroutineScope()
    var tick by remember { mutableStateOf(0) }
    val t = tick
    var on by remember(t) { mutableStateOf(Prefs.wakeOn) }
    var phrase by remember(t) { mutableStateOf(Prefs.wakePhrase) }
    // ★★ 2026-10-17：模型已**打进球包**（assets/kws-model + sherpa so）⇒ 恒就绪，
    //   不再检查 Vosk 的下载目录（老逻辑会让人看到"开关打不开"）
    var ready by remember(t) { mutableStateOf(true) }
    var busy by remember { mutableStateOf(false) }
    var prog by remember { mutableStateOf(0) }
    var msg by remember { mutableStateOf("") }

    val permLauncher = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestMultiplePermissions(),
    ) { res ->
        val ok = res[android.Manifest.permission.RECORD_AUDIO] == true
        if (!ok) { on = false; Prefs.wakeOn = false; msg = "未授予麦克风权限，无法使用语音唤醒" }
        else if (on) top.nephari.speech.WakeWordService.start(ctx)
        tick++
    }

    SettingsSubPage("语音唤醒", onBack) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(16.dp).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(
                "离线关键词检测：始终在本机监听唤醒词，命中即打开语音。音频不上传；需常驻前台，会增加耗电及误唤醒概率。",
                style = Neph.type.body, color = Neph.colors.muted,
            )

            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    SettingsToggleRow(
                        title = "开启常听",
                        description = if (on) "正在听（前台服务）" else "关着 —— 不占麦克风",
                        checked = on,
                        onCheckedChange = changeListening@{ want ->
                            on = want; Prefs.wakeOn = want
                            if (want) {
                                if (!ready) { msg = "模型还没下载 —— 先点下面「下载模型」"; on = false; Prefs.wakeOn = false; tick++; return@changeListening }
                                permLauncher.launch(
                                    arrayOf(
                                        android.Manifest.permission.RECORD_AUDIO,
                                        android.Manifest.permission.POST_NOTIFICATIONS,
                                    ),
                                )
                            } else {
                                top.nephari.speech.WakeWordService.stop(ctx)
                                msg = "已停止常听"
                            }
                            tick++
                        },
                    )
                    OutlinedTextField(
                        value = phrase, onValueChange = { phrase = it },
                        label = { Text("唤醒词（逗号分隔可写多个）") },
                        singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    // ★ 2026-10-17（真机实测口径）：同一段 TTS 音频，0.8 倍速三次命中两次、原速三次命中一次；
                    //   生造词模型更没把握 ⇒ 如实写在页面上，别让人以为是"坏了"。
                    Text(
                        "命中率和「词」有关：日常说的两三字词组最稳（例：小秋小秋 / 你好尼法瑞）；" +
                            "生造词（如「尼法瑞」单个词）偏低 —— 实测同一句合成语音，慢速三次中两次、原速三次中一次。" +
                            "真机喊不中就换个词，或把整句说慢一点。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = {
                            Prefs.wakePhrase = phrase
                            msg = "已保存；重启常听后生效（也可以关了再开）"
                            tick++
                        }) { Text("保存唤醒词", style = Neph.type.body) }
                    }

                    // ★★ 2026-10-17（作者要的形态）：唤醒后**弹浮窗**，不切走当前界面
                    SettingsToggleRow(
                        title = "唤醒弹浮窗",
                        description = if (Prefs.wakeOverlay) "顶部灵动岛（点=展开 · 长按=收起；中间照常干你的事）"
                            else "关 —— 唤醒后切到全屏语音会话",
                        checked = Prefs.wakeOverlay,
                        onCheckedChange = { v ->
                            Prefs.wakeOverlay = v
                            msg = if (v) "已开启弹窗模式" else "已开启全屏模式"
                            tick++
                        },
                    )

                    // ★★ 2026-10-17（作者：「跟小爱一样 做个连续对话的开关」）：
                    //   答完继续听 —— 不用再喊唤醒词；12 秒没动静自动收
                    SettingsToggleRow(
                        title = "连续对话",
                        description = if (Prefs.voiceContinuous) "答完继续听（12 秒没说话才收）"
                            else "关 —— 答完就收，下次还得喊唤醒词",
                        checked = Prefs.voiceContinuous,
                        onCheckedChange = { v ->
                            Prefs.voiceContinuous = v
                            msg = if (v) "已开启连续聆听" else "已关闭连续聆听"
                            tick++
                        },
                    )

                    // ★★ 2026-10-17：**灵敏度**（真正控制 sherpa 的 keywords_score）
                    val sens = Prefs.wakeSensitivity
                    Column(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("灵敏度", style = Neph.type.bodyStrong)
                            Spacer(Modifier.weight(1f))
                            Text("$sens / 5（score=${Prefs.wakeScore}）", style = Neph.type.label,
                                color = Neph.colors.muted)
                        }
                        Slider(
                            value = sens.toFloat(), onValueChange = { v ->
                                Prefs.wakeSensitivity = v.toInt()
                                tick++
                            },
                            valueRange = 1f..5f, steps = 3,
                            // 改完立刻重启常听，让新 score 生效（不然要自己关了再开）
                            onValueChangeFinished = {
                                if (Prefs.wakeOn) {
                                    top.nephari.speech.WakeWordService.stop(ctx)
                                    top.nephari.speech.WakeWordService.start(ctx)
                                    msg = "灵敏度已改（score=${Prefs.wakeScore}），常听已重启"
                                }
                                tick++
                            },
                        )
                        Text(
                            "1 档最保守，5 档最灵敏。修改后将重启监听。",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                    }

                    // ★★ 2026-10-17：**唤醒成功率自测**（计划里那条）—— 30 秒内数命中几次
                    val bench by top.nephari.speech.WakeWordBench.state.collectAsState()
                    Column(Modifier.fillMaxWidth()) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text("自测", style = Neph.type.bodyStrong)
                            Spacer(Modifier.weight(1f))
                            Button(onClick = {
                                if (bench.running) top.nephari.speech.WakeWordBench.stop()
                                else top.nephari.speech.WakeWordBench.start(ctx, 30)
                                tick++
                            }) {
                                Text(if (bench.running) "停止" else "开始 30 秒", style = Neph.type.body)
                            }
                        }
                        Text(
                            if (bench.running) "还剩 ${bench.leftSec} 秒 · 已听到 ${bench.hits} 次（反复喊唤醒词）"
                            else bench.note.ifBlank { "点开始，然后反复喊唤醒词；命中只计数、不弹浮窗、不打开界面" },
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                    }
                }
            }

            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    Text("离线模型", style = Neph.type.bodyStrong)
                    Text(
                        "已内置（sherpa-onnx KWS · 中英 3M ≈ 4.8MB 模型 + 24MB so，装完即用，不下载）",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    if (busy) {
                        LinearProgressIndicator(
                            progress = { if (prog > 0) prog / 100f else 0f },
                            modifier = Modifier.fillMaxWidth(),
                        )
                        Text(if (prog > 0) "下载中 $prog%" else "下载中…", style = Neph.type.label, color = Neph.colors.muted)
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                        Button(
                            enabled = !busy,
                            onClick = {
                                busy = true; prog = 0; msg = ""
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) {
                                        top.nephari.speech.WakeWord.download(ctx) { p, _ ->
                                            prog = p
                                        }
                                    }
                                    busy = false
                                    ready = r.isSuccess && top.nephari.speech.WakeWord.isReady(ctx)
                                    msg = if (ready) "模型下载完成，可开启开关"
                                    else "下载失败：${r.exceptionOrNull()?.message ?: "未知原因"}"
                                    tick++
                                }
                            },
                        ) { Text(if (ready) "重新下载" else "下载模型", style = Neph.type.body) }
                        if (ready) TextButton(onClick = {
                            top.nephari.speech.WakeWord.modelDir(ctx).deleteRecursively()
                            ready = false; msg = "模型已删除"; tick++
                        }) { Text("删除模型", style = Neph.type.body, color = Neph.colors.danger) }
                    }
                    // ★★ 网络慢/离线时：电脑上下好 zip 拷进手机，直接选它导入
                    val zipPicker = androidx.activity.compose.rememberLauncherForActivityResult(
                        androidx.activity.result.contract.ActivityResultContracts.OpenDocument(),
                    ) { uri ->
                        if (uri == null) return@rememberLauncherForActivityResult
                        busy = true; msg = "导入中…"
                        scope.launch {
                            val r = withContext(Dispatchers.IO) {
                                runCatching {
                                    val input = ctx.contentResolver.openInputStream(uri)
                                        ?: error("打不开这个文件")
                                    input.use { top.nephari.speech.WakeWord.importZip(ctx, it).getOrThrow() }
                                }
                            }
                            busy = false
                            ready = r.isSuccess && top.nephari.speech.WakeWord.isReady(ctx)
                            msg = if (ready) "模型导入好了" else "导入失败：${r.exceptionOrNull()?.message}"
                            tick++
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextButton(onClick = { zipPicker.launch(arrayOf("application/zip", "application/octet-stream", "*/*")) }) {
                            Text("从 zip 导入", style = Neph.type.body)
                        }
                    }
                }
            }

            if (msg.isNotBlank()) Text(msg, style = Neph.type.label, color = Neph.colors.primary)

            Text(
                "使用体积小巧的本地唤醒引擎，无需录音训练，设定短语保存即生效。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }
}
