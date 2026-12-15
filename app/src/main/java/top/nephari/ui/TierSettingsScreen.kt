package top.nephari.ui

import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import top.nephari.ui.NephAlertDialog as AlertDialog
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import top.nephari.Prefs
import top.nephari.a11y.A11yExecutor
import top.nephari.exec.CapsTable
import top.nephari.exec.Executors
import top.nephari.exec.Mark
import top.nephari.exec.PermSlot
import top.nephari.exec.PermState
import top.nephari.exec.Perms
import top.nephari.exec.PrivTier
import top.nephari.exec.TierRouter
import top.nephari.priv.PrivilegeManager
import top.nephari.tools.HostShell
import kotlinx.coroutines.delay

/**
 * ★★ 二级页【系统高权通道】（r171 立项 · 2026-12-06 排版与文案重构）
 *
 * 规格：内部设计文档
 *   · 【用户选】允许用哪几档；关掉的档 **永不使用**；界面必须显示**现在实际能用哪档**
 *   · 【系统挑】放行之后，具体动作按类型挑通道（管「怎么用」在 TierRouter）
 *   · 危险动作默认全关；打开前先说明它能做什么（关→开必须弹警告）
 *
 * ★ 本棒只改「怎么排、怎么说」：判据、SharedPreferences 键、PrivTier / PermSlot 枚举、
 *   helper 协议、TierRouter 调用一律不动；四档语义不变、危险动作仍默认全关。
 */

private fun noMd(s: String): String = s.replace("**", "")

private fun tierUiName(t: PrivTier): String = when (t) {
    PrivTier.SU -> "Root"
    PrivTier.ADMIN -> "设备管理员"
    PrivTier.ADB -> "ADB"
    PrivTier.APP -> "标准应用"
}

private fun tierUiDesc(t: PrivTier): String = when (t) {
    PrivTier.SU -> "以 root 身份执行，能力最强，需要系统把 root 授予本应用。"
    PrivTier.ADMIN -> "系统认可的「设备管理员」身份，适合管理类动作；它没有眼睛和手，代替不了截屏与输入。"
    PrivTier.ADB -> "以手机端调试身份执行，不需要 root；首次接入要你手动确认一次。"
    PrivTier.APP -> "不申请任何特权。做不了的动作会如实告诉你没权限，不会假装成功。"
}

private fun tierUiPrereq(t: PrivTier): String = when (t) {
    PrivTier.SU -> "前提：手机已 root（Magisk / KernelSU），并在 root 管理器里放行本应用。"
    PrivTier.ADMIN -> "前提：本应用已被系统设为设备管理员。"
    PrivTier.ADB -> "前提：在「ADB 通道」页完成配对，或用电脑接线执行一条命令。"
    PrivTier.APP -> "无需任何前提，系统一直允许它存在。"
}

private fun permStateUi(st: PermState): String = when (st) {
    PermState.AUTO -> "自动放行"
    PermState.ASK -> "每次询问"
    PermState.DENY -> "禁止"
}

/**
 * ★★ r171：危险动作【人话警告】正文 —— 关→开前必须让用户看清“开了能干什么”。
 */
/**
 * ★★ r248（乙-59）：su 点火失败 ⇒ **具体原因**（✗ 不含糊成「不可用」）。
 *   覆盖：无 root / 授权被拒 / 其它（把原文抬出来）。
 */
private fun suFailReason(out: String): String {
    val o = out.lowercase()
    return when {
        o.contains("error=13") || o.contains("cannot run program") ->
            "无法调用 su（KernelSU 未放行应用或无 root 权限）。请在 KernelSU 管理器中放行本应用，若无 root 权限可改走 adb 档"
        o.contains("no such file") ->
            "未检测到 su 路径或无 root 权限，无法启动 root 助手（可改走 adb 档）"
        o.contains("denied") || o.contains("deny") || o.contains("not allowed") || o.contains("permission") ->
            "root 授权被拒绝，请在 root 管理器（Magisk 或 KernelSU）中为本应用授予超级用户权限"
        out.isBlank() -> "启动失败（无输出）—— 多为未授予 root 权限或无 root 环境，请授权后重试"
        else -> "启动失败：" + out.trim().take(300)
    }
}

private fun dangerExplain(k: String, name: String): String = when (k) {
    "host_exec" -> "开了它，模型就能在手机上跑任意命令（真·整机 root：改系统、写系统文件、装卸都行）"
    "uninstall" -> "开了它，模型就能卸载手机上的应用（不可逆，数据一起没）"
    "read_file" -> "开了它，模型就能读手机上的文件（读【受保护目录】只有 su 档拿得到）"
    "write_file" -> "开了它，模型就能写手机上的文件（写的是手机上的真文件）"
    "delete_file" -> "开了它，模型就能删手机上的文件（删了就真没了，沙盒重解也回不来）"
    "settings_put" -> "开了它，模型就能改系统设置（WiFi / 时间 / 亮度 / 开发者选项…）"
    // ★★ 2026-10-11（作者）：沙盒真 root 档 —— 它**不是**"宿主动作许可"，而是**沙盒内部的档位**
    "sandbox_true_root" ->
        "不受限 root（第二层）：沙盒里全能力 —— 能 mount 宿主分区、能 dd 裸分区" +
            "（一条命令就能把手机写砖）、能 insmod、能 ptrace；宿主面的防砖闸也一并放行。\n" +
            "默认是「受限 root」：uid 0、有网、能装包，但那六条「一碰就砖」的路被堵着。" +
            "不是绕过判口，是这层本来就不设限。"
    else -> "开了它，模型就能在手机上执行【$name】这个危险动作。"
}

/**
 * ★★ 2026-10-17：沙盒 root 两层的**单选行**（受限 / 不受限）。
 *   · 用 RadioButton 而不是 Switch：这是**二选一**，不是"开/关某个功能"
 *   · 不受限那行给红字，并且点了要先过危险确认（pendingDanger 那套）
 */
@Composable
private fun SandboxTierOption(
    title: String,
    desc: String,
    checked: Boolean,
    enabled: Boolean,
    accent: androidx.compose.ui.graphics.Color?,
    onClick: () -> Unit,
) {
    Row(
        Modifier.fillMaxWidth().heightIn(min = 48.dp)
            .selectable(selected = checked, enabled = enabled, role = Role.RadioButton, onClick = onClick),
        verticalAlignment = Alignment.Top,
    ) {
        RadioButton(selected = checked, onClick = null, enabled = enabled)
        Column(Modifier.weight(1f).padding(start = Neph.spacing.space1), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
            Text(
                title,
                style = Neph.type.bodyStrong,
                color = accent ?: MaterialTheme.colorScheme.onSurface,
            )
            Text(desc, style = Neph.type.body, color = Neph.colors.muted)
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun TierPageScreen(onBack: () -> Unit, onGoMount: () -> Unit = {}, onGoCaps: () -> Unit = {}) {
    val ctx = LocalContext.current.applicationContext
    var tick by remember { mutableStateOf(0) }

    // ★ 2026-12-06：从系统设置里授权/改权限后回到 App ⇒ 刷一次状态（Compose 不会因 onResume 自动重组）
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    val r = tick  // 读一下触发重组
    // ★ r175：无障碍一键开/关的结果（如实回显）
    var uiResult by remember { mutableStateOf("") }
    // ★ r171 口径：危险开关【关→开】先弹人话警告（AlertDialog ＋ 待确认态）；取消 ⇒ 不授权
    var pendingDanger by remember { mutableStateOf<String?>(null) }
    // ★★ r194（乙-3）：adb 档二级菜单（有线/无线合并成一档）—— 进去就整页切走
    var subAdb by remember { mutableStateOf(false) }
    // ★★ 2026-11-27（su-inside-poc）：**勾选框本身就是授权动作** —— 勾上就试 su（没有「点火」这回事了）
    //   成功 ⇒ 「✓ 可用（uid 0）」；失败 ⇒ suFailReason 的具体原因（✗ 不含糊成「不可用」）
    var suBusy by remember { mutableStateOf(false) }
    var suMsg by remember { mutableStateOf("") }
    fun probeSu(grant: Boolean) {
        suBusy = true; suMsg = if (grant) "正在试 su（会请求 root 授权）…" else "正在收回 su 授权…"
        Thread {
            if (grant) Prefs.setTierEnabled(PrivTier.SU, true) else Prefs.setTierEnabled(PrivTier.SU, false)
            val r = PrivilegeManager.startHelper()
            suMsg = if (!grant) "已收回 su 档授权（永不使用）"
            else if (r.ok) "可用（uid 0）｜" + r.output.lineSequence().firstOrNull().orEmpty()
            else "" + suFailReason(r.output)
            suBusy = false; tick++
        }.start()
    }
    // ★★ r277（作者 19:25）：adb 档「用 adb 启用助手」—— 走已激活的 adb 拉起助手；未激活 ⇒ 如实报
    var adbBusy by remember { mutableStateOf(false) }
    var adbMsg by remember { mutableStateOf("") }
    fun igniteAdb(c: android.content.Context) {
        adbBusy = true; adbMsg = "启用中…（走 adb 档拉起助手）"
        Thread {
            val res = runCatching {
                top.nephari.priv.adb.AdbHelperWatch.ensure(preferWireless = Prefs.adbMode != "wired")
            }.getOrNull()
            adbMsg = if (res == null) "adb 启用失败（异常，未连接/未激活？）"
            else (if (res.ok) "" else "") + "[" + res.how + "/" + (if (res.reused) "复用" else "启动") + "] " + res.detail
            adbBusy = false; tick++
        }.start()
    }
    // ★★ 2026-10-11（作者）：沙盒「真 root 档」（不设防）—— **默认关，显式开**
    //   ★ 权威现在在 **SuBackend**（`<filesDir>/.su-sandbox-tier`）；App 侧 Prefs.sandboxTrueRoot 只用于"先显示"，
    //     真实状态一律以 `sandbox.tier get` 的返回为准（进页面读一次、切档后回读一次）。
    var trueRoot by remember { mutableStateOf(Prefs.sandboxTrueRoot) }
    var tierBusy by remember { mutableStateOf(false) }
    var tierMsg by remember { mutableStateOf("") }
    fun refreshSandboxTier() {
        Thread {
            val s = runCatching {
                val res = PrivilegeManager.call("sandbox.tier", "get")
                res.takeIf { it.ok }?.data
            }.getOrNull()
            if (s != null) {
                val on = s.contains("tier=true")
                Prefs.sandboxTrueRoot = on
                trueRoot = on
                tierMsg = s
            } else if (tierMsg.isEmpty()) {
                tierMsg = "su 通道未就绪，无法读取档位状态（请先在下方为 su 档授予权限）"
            }
            tick++
        }.start()
    }
    fun applySandboxTier(on: Boolean) {
        tierBusy = true
        tierMsg = if (on) "切换中…（不受限 root · 全能力）" else "切换中…（受限 root · 不碰分区/砖）"
        Thread {
            val out = runCatching {
                val res = PrivilegeManager.call("sandbox.tier", if (on) "true" else "guard")
                if (res.ok) {
                    Prefs.sandboxTrueRoot = on; trueRoot = on
                    "" + (res.data ?: "已切换（下一次 exec 生效）")
                } else "" + (res.error ?: "切换失败")
            }.getOrElse { "" + (it.message ?: "异常") }
            tierMsg = out; tierBusy = false; tick++
        }.start()
    }
    // 进页面读一次真实档位（助手没在跑就静默留着 App 记的值）
    LaunchedEffect(Unit) { refreshSandboxTier() }

    if (subAdb) { AdbTierScreen(onBack = { subAdb = false }); return }

    // ★★ 2026-11-27：su 通道状态**实时刷新**（授权后这一档立即变可用，✗ 不用手动刷新）
    //   只在状态真的变化时才 tick++（避免每 2s 全页重组）
    LaunchedEffect(Unit) {
        var last = PrivilegeManager.available()
        while (true) {
            val cur = PrivilegeManager.available()
            if (cur != last) { last = cur; tick++ }
            delay(2000)
        }
    }

    val tierReport = Executors.tierReport(ctx)
    val usableTiers = tierReport.filter { it.second }.map { it.first }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar(
                "系统高权通道", onBack,
                subtitle = if (usableTiers.isEmpty()) "当前没有可用通道" else "可用：" + usableTiers.joinToString(" / ") { tierUiName(it) },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad)
                .padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space3)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            // ==================== ① 当前执行通道 ====================
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Text("现在能用哪几条", style = Neph.type.h2)
                    Text(
                        "助手要改手机上的东西时，只走你在这里开启、并且当下真的可用的通道。没开启的通道永远不会被调用，" +
                            "做不到的时候会直接告诉你没权限。",
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                    tierReport.forEach { (t, usable, _) ->
                        val on = Prefs.tierEnabled(t)
                        Row(
                            Modifier.fillMaxWidth().padding(top = Neph.spacing.space1),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                        ) {
                            Text(tierUiName(t), style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
                            NephStatusPill(
                                when {
                                    !on -> "已关闭"
                                    usable -> "可用"
                                    else -> "待激活"
                                },
                                when {
                                    !on -> NephTone.IDLE
                                    usable -> NephTone.OK
                                    else -> NephTone.WARN
                                },
                            )
                        }
                        Text(
                            when {
                                !on -> "你关掉了这一档，任何动作都不会走它。"
                                usable -> "现在可以直接用。"
                                else -> tierUiPrereq(t)
                            },
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                    }
                    Text(
                        "自动选择通道：" + (if (Prefs.tierAuto) "已开启 —— 首选不可用时按顺序降级"
                        else "已关闭 —— 只用首选，失败就如实报错"),
                        style = Neph.type.label,
                        color = if (Prefs.tierAuto) Neph.colors.primary else Neph.colors.warning,
                    )
                    HorizontalDivider()
                    Text(
                        "通道可用不等于动作被允许：改手机的危险动作还有单独的放行开关，默认全关，随时可以收回。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }

            // ==================== ② 通道开关 ====================
            NephSectionHeader("通道开关")

            // ---- Root ----
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    val suOn = Prefs.tierEnabled(PrivTier.SU)
                    val suReady = PrivilegeManager.available()
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        Text("Root", style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
                        NephStatusPill(
                            when {
                                !suOn -> "已关闭"
                                suReady -> "可用"
                                else -> "待授权"
                            },
                            when {
                                !suOn -> NephTone.IDLE
                                suReady -> NephTone.OK
                                else -> NephTone.WARN
                            },
                        )
                    }
                    Text(tierUiDesc(PrivTier.SU), style = Neph.type.caption, color = Neph.colors.muted)
                    Text(tierUiPrereq(PrivTier.SU), style = Neph.type.label, color = Neph.colors.muted)

                    // 勾上即授权（勾上就试 su —— 没有单独的「点火」步骤）
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .toggleable(suOn, enabled = !suBusy, role = Role.Checkbox) { want -> probeSu(want) },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Checkbox(checked = suOn, enabled = !suBusy, onCheckedChange = null)
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                            Text(if (suOn) "已授权使用 Root" else "未授权，永不使用", style = Neph.type.body)
                            Text(
                                "勾上就会向 root 管理器申请一次授权；成功后 App 在需要时自行提权，不常驻进程、不自启。",
                                style = Neph.type.label, color = Neph.colors.muted,
                            )
                        }
                    }
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(enabled = !adbBusy, onClick = { igniteAdb(ctx) }) {
                            Text(if (adbBusy) "启用中…" else "用 ADB 启用助手", style = Neph.type.body)
                        }
                        Text("需要 ADB 通道已连接", style = Neph.type.label, color = Neph.colors.muted)
                    }
                    if (adbMsg.isNotBlank()) {
                        Text(adbMsg, style = Neph.type.label, color = Neph.colors.muted)
                    }
                    if (suMsg.isNotBlank()) {
                        Text(
                            suMsg, style = Neph.type.label,
                            color = if (suMsg.startsWith("可用")) Neph.colors.positive else Neph.colors.danger,
                        )
                    }
                }
            }

            // ---- ADB ----
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    val adbOn = Prefs.tierEnabled(PrivTier.ADB)
                    val adbUsable = usableTiers.contains(PrivTier.ADB)
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        Text("ADB", style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
                        NephStatusPill(
                            when {
                                !adbOn -> "已关闭"
                                adbUsable -> "已连接"
                                else -> "待连接"
                            },
                            when {
                                !adbOn -> NephTone.IDLE
                                adbUsable -> NephTone.OK
                                else -> NephTone.WARN
                            },
                        )
                    }
                    Text(tierUiDesc(PrivTier.ADB), style = Neph.type.caption, color = Neph.colors.muted)
                    Text(tierUiPrereq(PrivTier.ADB), style = Neph.type.label, color = Neph.colors.muted)
                    SettingsToggleRow(
                        "允许使用 ADB 通道",
                        adbOn,
                        { Prefs.setTierEnabled(PrivTier.ADB, it); tick++ },
                        description = if (adbOn) "已开启" else "已关闭，永不使用",
                    )
                    Text(adbTierSummary(), style = Neph.type.label, color = Neph.colors.muted)
                    OutlinedButton(onClick = { subAdb = true }) {
                        Text("打开配对与连接", style = Neph.type.body)
                    }
                }
            }

            // ---- 设备管理员 ----
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    val adminOn = Prefs.tierEnabled(PrivTier.ADMIN)
                    val adminUsable = usableTiers.contains(PrivTier.ADMIN)
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        Text("设备管理员", style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
                        NephStatusPill(
                            when {
                                !adminOn -> "已关闭"
                                adminUsable -> "可用"
                                else -> "未获授权"
                            },
                            when {
                                !adminOn -> NephTone.IDLE
                                adminUsable -> NephTone.OK
                                else -> NephTone.WARN
                            },
                        )
                    }
                    Text(tierUiDesc(PrivTier.ADMIN), style = Neph.type.caption, color = Neph.colors.muted)
                    Text(tierUiPrereq(PrivTier.ADMIN), style = Neph.type.label, color = Neph.colors.muted)
                    SettingsToggleRow(
                        "允许使用设备管理员",
                        adminOn,
                        { Prefs.setTierEnabled(PrivTier.ADMIN, it); tick++ },
                        description = if (adminOn) "已开启" else "已关闭，永不使用",
                    )
                }
            }

            // ---- 标准应用 ----
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    val appOn = Prefs.tierEnabled(PrivTier.APP)
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        Text("标准应用", style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
                        NephStatusPill(if (appOn) "始终可用" else "已关闭", if (appOn) NephTone.INFO else NephTone.IDLE)
                    }
                    Text(tierUiDesc(PrivTier.APP), style = Neph.type.caption, color = Neph.colors.muted)
                    SettingsToggleRow(
                        "允许回退到标准应用",
                        appOn,
                        { Prefs.setTierEnabled(PrivTier.APP, it); tick++ },
                        description = "关掉后，其它通道都不可用时动作会直接失败。",
                    )
                }
            }

            // ---- 自动选择 ----
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                ) {
                    SettingsToggleRow(
                        title = "自动选择可用通道",
                        description = if (Prefs.tierAuto) "已开启：首选不可用时按顺序换下一个可用的通道"
                        else "已关闭：只用首选通道，失败就如实报错（不降级）",
                        checked = Prefs.tierAuto,
                        onCheckedChange = { Prefs.tierAuto = it; tick++ },
                    )
                    Text(
                        "顺序：管理类动作优先设备管理员，其余动作优先 Root，再不行降级到 ADB 与标准应用。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }

            // ==================== ③ 放行策略 ====================
            NephSectionHeader("放行策略")

            // 整机命令执行（当前运行态）
            val rootState = Perms.effective(PermSlot.SYS_EXEC)
            GlassCard(
                Modifier.fillMaxWidth(),
                color = if (rootState != PermState.DENY) MaterialTheme.colorScheme.errorContainer
                else MaterialTheme.colorScheme.surface,
            ) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        Text("整机命令执行", style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
                        NephStatusPill(
                            permStateUi(rootState),
                            if (rootState == PermState.DENY) NephTone.OK else NephTone.BAD,
                        )
                    }
                    Text(
                        when (rootState) {
                            PermState.AUTO -> "已放行：助手可以在手机上执行任意命令，包括改系统文件。"
                            PermState.ASK -> "每次执行前都会先问你一次，允许过的目标不会被重复打扰。"
                            PermState.DENY -> "默认禁止。只有在下面的许可表里主动放开，才可能被执行。"
                        },
                        style = Neph.type.body,
                        color = if (rootState == PermState.DENY) Neph.colors.primary else Neph.colors.danger,
                    )
                    Text(noMd(TierRouter.phoneRootLine()), style = Neph.type.label, color = Neph.colors.muted)
                }
            }

            // 许可表说明 ＋ 入口
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                ) {
                    Text("逐项放行", style = Neph.type.bodyStrong)
                    Text(
                        "「能力清单」看的是现在能不能做；这张表决定允不允许做。两项互相独立，表格里没有的动作不受这里限制。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    OutlinedButton(onClick = onGoCaps) { Text("去看能力清单 ›", style = Neph.type.body) }
                }
            }

            // 许可表（每项一张卡）
            PermTableCard(refreshKey = r, onChanged = { tick++ })

            // 已记住的授权
            RememberedAuthCard(refreshKey = r, onChanged = { tick++ })

            // ==================== ④ 其他能力 ====================
            NephSectionHeader("其他能力")

            // 危险动作（默认收起）
            NephFoldCard(
                title = "危险动作开关",
                subtitle = "默认全关；打开前会先说明该动作能做什么",
            ) {
                Text(
                    "授权会一直保留，随时可以关掉；关掉立即失效。读文件、写文件、删文件各自独立，没授权的一律直接拒绝。",
                    style = Neph.type.body, color = Neph.colors.muted,
                )
                Prefs.DANGEROUS.forEach { (k, name) ->
                    // `sandbox_true_root` 的开关落在上面的「沙盒 root 档位」里，这里不重复渲染
                    if (k == "sandbox_true_root") return@forEach
                    SettingsToggleRow(
                        title = name,
                        checked = Prefs.dangerGranted(k),
                        onCheckedChange = { want ->
                            if (want && !Prefs.dangerGranted(k)) pendingDanger = k
                            else { Prefs.setDangerGranted(k, false); tick++ }
                        },
                    )
                }
                Text(
                    noMd(TierRouter.phoneRootLine()),
                    style = Neph.type.label,
                    color = if (Prefs.dangerGranted("host_exec")) Neph.colors.danger else Neph.colors.muted,
                )
            }

            // 沙盒 root 档位（默认收起）
            NephFoldCard(
                title = "沙盒 root 档位",
                subtitle = if (trueRoot) "当前：不受限 root（不设防）" else "当前：受限 root（默认）",
            ) {
                Text(
                    "沙盒里都是 uid 0、都有网络。两个档位的区别只在「能不能碰分区 / 裸盘」。",
                    style = Neph.type.body, color = Neph.colors.muted,
                )
                Column(Modifier.fillMaxWidth().selectableGroup(), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3)) {
                    SandboxTierOption(
                        title = "受限 root（默认 · 推荐）",
                        desc = "装包、编译、写文件照常。只挡住会造成设备损坏的六类操作：dd 裸分区 · mknod · mount 宿主 · ptrace · insmod · 改分区表。",
                        checked = !trueRoot,
                        enabled = !tierBusy,
                        accent = null,
                    ) { if (trueRoot) applySandboxTier(false) }

                    HorizontalDivider()

                    SandboxTierOption(
                        title = "不受限 root（不设防）",
                        desc = "全能力：能 mount 宿主分区、dd 裸分区、insmod、ptrace —— 一条命令就可能把手机写坏。只在确实需要时开启，干完记得关回去。",
                        checked = trueRoot,
                        enabled = !tierBusy,
                        accent = Neph.colors.danger,
                    ) {
                        if (!trueRoot) {
                            if (Prefs.dangerGranted("sandbox_true_root")) applySandboxTier(true)
                            else pendingDanger = "sandbox_true_root"
                        }
                    }
                }
                Text(
                    "当前实际档位：" + tierMsg.ifBlank { "尚未读取（助手未运行？先在上方启用通道）" },
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                Row(
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    TextButton(onClick = { if (!tierBusy) refreshSandboxTier() }, enabled = !tierBusy) {
                        Text("刷新档位", style = Neph.type.body)
                    }
                    Text("切换对下一次执行生效", style = Neph.type.label, color = Neph.colors.muted)
                }
            }

            // 无障碍执行器（默认收起）
            NephFoldCard(
                title = "无障碍执行器",
                subtitle = "当前：" + A11yExecutor.statusLine(ctx),
            ) {
                Text(noMd(A11yExecutor.whyNotLine(ctx)), style = Neph.type.body, color = Neph.colors.muted)
                Text(
                    "屏幕操作许可：" + permStateUi(Perms.effective(PermSlot.UI_ACTIONS)) +
                        "（" + Perms.sourceOf(PermSlot.UI_ACTIONS) + "）—— 默认每次询问。",
                    style = Neph.type.label,
                    color = if (Perms.effective(PermSlot.UI_ACTIONS) == PermState.DENY) Neph.colors.muted
                    else Neph.colors.primary,
                )
                Text("执行顺序：无障碍（优先）→ Root → ADB；都不可用就如实报错。", style = Neph.type.body, color = Neph.colors.muted)
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                ) {
                    OutlinedButton(onClick = {
                        Thread {
                            val o = TierRouter.runOnTier(ctx, PrivTier.ADB, "host.a11y.enable", by = "user")
                            uiResult = (if (o.ok) "✓ " else "✗ ") + "【ADB 通道】" + o.detail
                            tick++
                        }
                    }) { Text("用 ADB 打开", style = Neph.type.body) }
                    OutlinedButton(onClick = {
                        Thread {
                            val o = TierRouter.runOnTier(ctx, PrivTier.SU, "host.a11y.enable", by = "user")
                            uiResult = (if (o.ok) "✓ " else "✗ ") + "【Root 通道】" + o.detail
                            tick++
                        }
                    }) { Text("用 Root 打开", style = Neph.type.body) }
                    OutlinedButton(onClick = {
                        Thread {
                            val o = A11yExecutor.enableViaRouter(ctx)
                            uiResult = (if (o.ok) "✓ " else "✗ ") + "由【" + TierRouter.doneBy(o) + "】｜" + o.detail
                            tick++
                        }
                    }) { Text("自动打开", style = Neph.type.body) }
                    OutlinedButton(onClick = {
                        Thread {
                            val o = A11yExecutor.disableViaRouter(ctx)
                            uiResult = (if (o.ok) "✓ " else "✗ ") + "由【" + TierRouter.doneBy(o) + "】｜" + o.detail
                            tick++
                        }
                    }) { Text("关闭无障碍", style = Neph.type.body) }
                }
                if (uiResult.isNotBlank()) Text(uiResult, style = Neph.type.label, color = Neph.colors.muted)
                SettingsToggleRow(
                    title = "更新应用后自动重开",
                    description = "Android 14+ 在安装或更新应用后会重置无障碍权限；开启后可在应用启动时自动恢复。",
                    checked = Prefs.a11yAutoReenable,
                    onCheckedChange = { Prefs.a11yAutoReenable = it; tick++ },
                )
                Text(
                    "无障碍能读取屏幕内容并模拟手势，关闭后立即失效；部分系统的侧载应用还受「受限设置」限制，可用上面的按钮一键开启。",
                    style = Neph.type.label, color = Neph.colors.danger,
                )
            }

            // 文件进出口（导航）
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Text("文件进出口（授权目录）", style = Neph.type.bodyStrong)
                    Text(
                        "沙盒能看见哪些目录，在「文件管理（挂载）」页维护。模型只能申请，最终由你决定。",
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                    Text(
                        noMd(Prefs.sandboxVisibleLine()),
                        style = Neph.type.label,
                        color = if (Prefs.allowModelMount) Neph.colors.danger else Neph.colors.primary,
                    )
                    OutlinedButton(onClick = onGoMount) { Text("去「文件管理（挂载）」页 ›", style = Neph.type.body) }
                }
            }

            // ==================== ⑤ 记录 ====================
            NephSectionHeader("执行记录")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Text(
                        "最近执行过的系统命令（时间 / 命令 / 退出码 / 耗时 / 谁批准的）。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    Text(
                        runCatching { TierRouter.execAuditText(8) }.getOrDefault("（读不到执行记录）"),
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                    Row(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                        OutlinedButton(onClick = { tick++ }) { Text("刷新", style = Neph.type.body) }
                        TextButton(onClick = { TierRouter.clearExecAudit(); tick++ }) {
                            Text("清空记录", style = Neph.type.body)
                        }
                    }
                }
            }

            // ==================== ⑥ 开发者底层日志（默认收起） ====================
            NephFoldCard(
                title = "开发者：路由日志与能力矩阵",
                subtitle = "哪条通道执行的、为什么降级、各通道能力对照（普通使用不需要）",
            ) {
                Text("最近路由日志", style = Neph.type.bodyStrong)
                Text(
                    runCatching { TierRouter.tail(12) }.getOrDefault("（读不到路由日志）"),
                    style = Neph.type.footnote, color = Neph.colors.muted,
                )
                Row(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    OutlinedButton(onClick = { tick++ }) { Text("刷新", style = Neph.type.body) }
                    TextButton(onClick = { TierRouter.clearLog(); tick++ }) { Text("清空日志", style = Neph.type.body) }
                }

                HorizontalDivider()
                Text("能力矩阵", style = Neph.type.bodyStrong)
                Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                    val tiers = PrivTier.entries
                    Row(Modifier.fillMaxWidth()) {
                        Text("能力位", style = Neph.type.caption, modifier = Modifier.weight(1.6f))
                        tiers.forEach { t ->
                            Text(
                                t.short,
                                style = Neph.type.caption,
                                modifier = Modifier.weight(1f),
                                color = if (Prefs.tierEnabled(t)) Neph.colors.text else Neph.colors.muted,
                            )
                        }
                    }
                    HorizontalDivider()
                    CapsTable.rows.forEach { row ->
                        Row(Modifier.fillMaxWidth().padding(vertical = Neph.spacing.space1)) {
                            Text(row.name, style = Neph.type.caption, modifier = Modifier.weight(1.6f))
                            tiers.forEach { t ->
                                val m = row.mark(t)
                                Text(
                                    m.glyph,
                                    style = Neph.type.body,
                                    modifier = Modifier.weight(1f),
                                    color = when {
                                        !Prefs.tierEnabled(t) -> Neph.colors.muted
                                        m == Mark.NO -> Neph.colors.danger
                                        m == Mark.PART -> MaterialTheme.colorScheme.tertiary
                                        else -> MaterialTheme.colorScheme.primary
                                    },
                                )
                            }
                        }
                        Text(row.note, style = Neph.type.label, color = Neph.colors.muted)
                    }
                    Text("△ = 只有白名单那部分做得到", style = Neph.type.label, color = Neph.colors.muted)
                    Text(CapsTable.ADMIN_WHITELIST_NOTE, style = Neph.type.body, color = Neph.colors.muted)
                }

                HorizontalDivider()
                Text(
                    "沙盒侧只发语义化动作（host.*），由 App 按动作类型挑通道。可用动作：" +
                        HostShell.actions().keys.joinToString(" · "),
                    style = Neph.type.footnote, color = Neph.colors.muted,
                )
            }
        }

        // ---------------- ★★ 危险动作【关→开】确认弹框（r171 口径：取消 ⇒ 不授权）----------------
        pendingDanger?.let { k ->
            val name = Prefs.DANGEROUS.firstOrNull { it.first == k }?.second ?: k
            AlertDialog(
                onDismissRequest = { pendingDanger = null },   // 点外部 / 返回 = 取消 ⇒ 不授权
                title = { Text("开这个开关？", style = Neph.type.h1) },
                text = {
                    Column(
                        Modifier.heightIn(max = 440.dp).verticalScroll(rememberScrollState()),
                        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        Text(name, style = Neph.type.bodyStrong)
                        Text(dangerExplain(k, name), style = Neph.type.body)
                        Text(
                            "一次授权，终身免验证（直到你关掉它）；关掉即失效。",
                            style = Neph.type.body, color = Neph.colors.muted,
                        )
                    }
                },
                confirmButton = {
                    TextButton(onClick = {
                        Prefs.setDangerGranted(k, true)
                        pendingDanger = null
                        // ★ 2026-10-11：除此之外，**只有**沙盒真 root 档在授权后还要真把档切过去
                        //   （其余 k 只是记授权，实际动作由 TierRouter 在每次调用时按许可执行）
                        if (k == "sandbox_true_root") applySandboxTier(true)
                        tick++
                    }) {
                        Text("我明白，打开")
                    }
                },
                dismissButton = {
                    TextButton(onClick = { pendingDanger = null }) { Text("取消") }
                },
            )
        }
    }
}
