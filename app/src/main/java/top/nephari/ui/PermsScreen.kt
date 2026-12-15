package top.nephari.ui

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectableGroup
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import top.nephari.Prefs
import top.nephari.exec.Executors
import top.nephari.exec.PermClass
import top.nephari.exec.PermSlot
import top.nephari.exec.PermState
import top.nephari.exec.Perms
import top.nephari.exec.PrivTier
import top.nephari.net.AdbLauncher
import top.nephari.net.AdbPairingClient
import top.nephari.priv.adb.AdbHelperService
import top.nephari.priv.adb.AdbHelperWatch
import top.nephari.priv.adb.AdbPairingService
import top.nephari.priv.adb.ClipboardPairActivity
import top.nephari.priv.adb.PairState
import top.nephari.priv.adb.ShellBinderHub
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ★★ 许可表（能力位 × 三态）＋ adb 通道二级页（r194 立项 · 2026-12-06 排版与文案重构）
 *
 * 规格：内部设计文档
 *   · 许可表 = **允不允许做**；能力清单 = **能不能做**（`tools/LocalTools`）—— 两边互不改写
 *   · 三态：自动放行 / 每次询问 / 禁止；逐条能改、改完立即生效
 *   · adb 通道：无线配对三步走，底层命令收进「高级开发者选项」
 *
 * ★ 本棒只改「怎么排、怎么说」：判据、存储键、Intent、PrivTier / PermSlot 枚举、helper 调用一律不动。
 */

/** ★ 能力位 → 界面用的中文短名（只影响显示；`PermSlot.label` 里那些 host.* 原文留给模型/日志） */
internal fun slotUiTitle(s: PermSlot): String = when (s) {
    PermSlot.SYS_EXEC -> "执行系统命令"
    PermSlot.UNINSTALL -> "卸载应用"
    PermSlot.READ_FILE -> "读取文件"
    PermSlot.WRITE_FILE -> "写入文件"
    PermSlot.DELETE_FILE -> "删除文件"
    PermSlot.SETTINGS_PUT -> "修改系统设置"
    PermSlot.PKG_INSTALL -> "安装系统软件包"
    PermSlot.UI_ACTIONS -> "屏幕操作"
    PermSlot.INFO_READ -> "读取设备信息"
    PermSlot.APP_CONTROL -> "启动与停止应用"
}

/** ★ 能力位 → 一句人话（许可表用；危险/信息都覆盖，✗ 不留空） */
internal fun permHuman(s: PermSlot): String = when (s) {
    PermSlot.SYS_EXEC -> "在设备上执行任意 root 命令（高风险操作）"
    PermSlot.UNINSTALL -> "卸载设备上的应用（不可逆，应用数据将一并清除）"
    PermSlot.READ_FILE -> "读取设备文件（受保护的系统目录仅 root 档可读）"
    PermSlot.WRITE_FILE -> "写入或修改设备中的文件"
    PermSlot.DELETE_FILE -> "删除设备中的文件（删除后无法恢复）"
    PermSlot.SETTINGS_PUT -> "修改系统设置（如 Wi-Fi、时间、亮度、开发者选项等）"
    PermSlot.PKG_INSTALL -> "在沙盒环境中通过 apt 安装软件包（仅影响沙盒环境）"
    PermSlot.UI_ACTIONS -> "通过无障碍读取屏幕内容并模拟点击、输入与手势（涉及屏幕隐私，默认每次询问）"
    PermSlot.INFO_READ -> "读取设备信息与系统状态（dumpsys / settings get 等只读命令）"
    PermSlot.APP_CONTROL -> "启动或停止应用、获取应用界面结构"
}

/** ★ 三态 → 界面文案（比 enum 里的「自动 / 每次问 / 禁止」更像人话） */
private fun stateUiLabel(st: PermState): String = when (st) {
    PermState.AUTO -> "自动放行"
    PermState.ASK -> "每次询问"
    PermState.DENY -> "禁止"
}

private fun slotLabel(id: String): String =
    PermSlot.entries.firstOrNull { it.id == id }?.let { slotUiTitle(it) } ?: id

private fun fmtAt(at: Long): String =
    if (at <= 0) "?" else SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(Date(at))

/** ★ 三态选择器（自动放行 / 每次询问 / 禁止）—— 等宽对齐，一处定义全页共用 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun StateChips(current: PermState, onChange: (PermState) -> Unit) {
    Row(
        Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        PermState.entries.forEach { st ->
            FilterChip(
                selected = current == st,
                onClick = { onChange(st) },
                label = { Text(stateUiLabel(st), style = Neph.type.label) },
            )
        }
    }
}

/**
 * ★★ 许可表（能力位 × 三态）—— 每项一张卡：中文名 ＋ 风险标识 ＋ 一句用途 ＋ 三态 ＋ 来源说明。
 *   数据一律来自 `exec.Perms`（✗ 不另建一份），改完立即 `onChanged()` 让页面重组。
 */
@Composable
internal fun PermTableCard(refreshKey: Int, onChanged: () -> Unit) {
    @Suppress("UNUSED_EXPRESSION") refreshKey  // ★ 传值参数：点改变后强制重组（否则 lambdas 被记忆化 ⇒ 子组合体被跳过、界面不刷新）
    Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3)) {
        // ---------------- 全局默认 ----------------
        GlassCard(Modifier.fillMaxWidth()) {
            Column(
                Modifier.padding(Neph.spacing.space3),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                Text("没单独设置的项，都按这一条来", style = Neph.type.bodyStrong)
                Text(
                    "这是全局默认。下面每一项都可以单独改；没有单独改过的项，就跟随这里。",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                StateChips(current = Perms.globalState(), onChange = { Perms.setGlobal(it); onChanged() })
                Text(
                    "当前：" + stateUiLabel(Perms.globalState()) +
                        (if (Perms.globalTouched()) "（你设的）" else "（尚未自定义 —— 各项按出厂默认）"),
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                if (Perms.globalTouched()) {
                    TextButton(onClick = { Perms.clearGlobal(); onChanged() }) {
                        Text("恢复出厂（各项回到自己的默认）", style = Neph.type.body)
                    }
                }
            }
        }

        // ---------------- 逐项放行 ----------------
        PermSlot.entries.forEach { s ->
            val cur = Perms.effective(s)
            val sourceUi = when {
                Perms.explicit(s) != null -> "你单独设的"
                Perms.globalTouched() -> "跟随全局默认"
                else -> "出厂默认"
            }
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        Text(slotUiTitle(s), style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
                        if (s.klass == PermClass.DANGER) {
                            NephStatusPill("高风险", NephTone.BAD)
                        } else if (s.klass == PermClass.TOUCH) {
                            NephStatusPill("涉及隐私", NephTone.WARN)
                        }
                        NephStatusPill(
                            stateUiLabel(cur),
                            when (cur) {
                                PermState.AUTO -> NephTone.OK
                                PermState.ASK -> NephTone.INFO
                                PermState.DENY -> NephTone.IDLE
                            },
                        )
                    }
                    Text(permHuman(s), style = Neph.type.caption, color = Neph.colors.muted)
                    StateChips(current = cur, onChange = { Perms.setSlot(s, it); onChanged() })
                    Text(
                        "来源：" + sourceUi + "　·　出厂默认：" + stateUiLabel(s.builtin),
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    if (Perms.isSet(s)) {
                        TextButton(onClick = { Perms.clearSlot(s); onChanged() }) {
                            Text("恢复默认（撤销这一项的单独设置）", style = Neph.type.body)
                        }
                    }
                }
            }
        }
    }
}

/**
 * ★★ 已记住的授权（何时 / 什么动作 / 结果 ＋ 撤销）—— 撤销后下次执行会重新询问。
 */
@Composable
internal fun RememberedAuthCard(refreshKey: Int, onChanged: () -> Unit) {
    @Suppress("UNUSED_EXPRESSION") refreshKey  // ★ 同上：撤销后必须立即刷新列表
    val mem = Perms.memory()
    GlassCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("记住的授权", style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
                NephStatusPill("${mem.size} 条", if (mem.isEmpty()) NephTone.IDLE else NephTone.OK)
            }
            Text(
                if (mem.isEmpty()) "还没有记住的授权。在「每次询问」下允许一次并勾选记住，就会出现在这里。"
                else "这些操作下次不会再问。撤销后，下次执行会重新弹窗询问。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
            mem.forEachIndexed { i, m ->
                if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                Column(
                    Modifier.fillMaxWidth().padding(vertical = Neph.spacing.space2),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                ) {
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        Text(slotLabel(m.slot), style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
                        TextButton(onClick = { Perms.revoke(m.hash); onChanged() }) {
                            Text("撤销", style = Neph.type.body)
                        }
                    }
                    Text(m.action, style = Neph.type.label, color = Neph.colors.muted)
                    Text(
                        "对象：" + m.target.ifBlank { "（无具体目标）" },
                        style = Neph.type.body,
                    )
                    Text(
                        fmtAt(m.at) + "　·　" + m.result + "　·　调用方 " + m.by,
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    Text("记录编号 " + m.hash.take(8), style = Neph.type.footnote, color = Neph.colors.faint)
                }
            }
            if (mem.isNotEmpty()) {
                HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                TextButton(onClick = { Perms.clearMemory(); onChanged() }) {
                    Text("清空全部记录", style = Neph.type.body)
                }
            }
        }
    }
}

// ============================================================
// adb 通道 · 二级菜单（有线/无线合并成一档）
// ============================================================

/**
 * ★ adb 档「App 自己点火」发的**那一条**点火命令（源码 `net/AdbLauncher.kt` 的 launch）。
 *   ★ 从源码常量拼（✗ 不手写死路径/类名）—— 保证 UI 文案与**实际发的命令**一致（判据 ⑥）。
 *   口径（设计 §4）：电脑上真正必须的只有 `adb tcpip 5555`（让 adbd 在 TCP 上听）；
 *   点火与后续全由 App 自己做 —— 这一条只是**备用（一次性手点火）**。
 */
internal object AdbBootScript {
    const val NAME = "nephari-boot.sh"

    /** 电脑端真正必须的那 16 个字符 */
    const val TCPIP_CMD = "adb tcpip 5555"

    /** App 自己点火发的那一条（= AdbLauncher 里的 launch 串） */
    fun launchCommand(): String =
        "CLASSPATH=${AdbLauncher.DEX_REMOTE} setsid /system/bin/app_process /system/bin " +
            "--nice-name=nephari_shell ${AdbLauncher.SHELL_MAIN} </dev/null >/dev/null 2>&1 & echo launched=\$!"

    /** 备用短命令（App 把脚本写到公共目录后，电脑端一条就够） */
    const val SHORT_CMD = "adb shell sh /sdcard/Android/data/top.nephari/files/nephari-boot.sh"

    fun file(ctx: Context): File? = ctx.getExternalFilesDir(null)?.let { File(it, NAME) }

    /** ★ 顺手把脚本写到 `/sdcard/Android/data/top.nephari/files/`（App 自己写） */
    fun write(ctx: Context): String {
        val f = file(ctx) ?: return "没有外部存储目录（getExternalFilesDir=null）"
        return runCatching {
            f.parentFile?.mkdirs()
            f.writeText(
                "#!/system/bin/sh\n" +
                    "# Nephari adb 档 · 一次性启动（App 自己写；电脑端 adb shell sh <这个文件> 即可）\n" +
                    "# 前提：/data/local/tmp/${File(AdbLauncher.DEX_REMOTE).name} 已就位（正常由 App 自己投递）\n" +
                    launchCommand() + "\n",
            )
            "已写入 ${f.absolutePath}（${f.length()}B）"
        }.getOrElse { "写入失败：" + it.javaClass.simpleName + ": " + it.message }
    }

    /** 一行「上次 App 自己点火」的如实回显（读 files/last-adb-launch.json；没有就空） */
    fun lastLaunch(ctx: Context): String = runCatching {
        val f = File(ctx.filesDir, "last-adb-launch.json")
        if (!f.exists()) return@runCatching ""
        val o = org.json.JSONObject(f.readText())
        "App 自启动：ok=" + o.optBoolean("ok") + " how=" + o.optString("how") +
            " stage=" + o.optString("stage") + " ms=" + o.optLong("ms")
    }.getOrDefault("")
}

private fun copyToClipboard(ctx: Context, text: String) {
    val cm = ctx.getSystemService(ClipboardManager::class.java)
    cm?.setPrimaryClip(ClipData.newPlainText("Nephari", text))
}

/** 一行可复制命令块（点右侧「复制」） */
@Composable
private fun CmdLine(ctx: Context, cmd: String, note: String = "") {
    var copied by remember { mutableStateOf(false) }
    GlassCard(
        Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(
            Modifier.padding(Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
        ) {
            Text(cmd, style = Neph.type.bodyStrong)
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (note.isNotBlank()) {
                    Text(note, style = Neph.type.label, color = Neph.colors.muted, modifier = Modifier.weight(1f))
                } else Spacer(Modifier.weight(1f))
                TextButton(onClick = { copyToClipboard(ctx, cmd); copied = true }) {
                    Text(if (copied) "已复制" else "复制", style = Neph.type.body)
                }
            }
        }
    }
}

/** 步骤序号徽标：未完成 = 主色，已完成 = 绿色对勾 */
@Composable
private fun StepBadge(step: Int, done: Boolean = false) {
    Box(
        Modifier.size(24.dp).clip(CircleShape)
            .background(if (done) Neph.colors.positive else Neph.colors.primary),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            if (done) "✓" else step.toString(),
            style = Neph.type.labelStrong,
            color = MaterialTheme.colorScheme.onPrimary,
        )
    }
}

/** 向导卡片：序号 ＋ 标题 ＋ 内容 */
@Composable
private fun StepCard(
    step: Int,
    title: String,
    done: Boolean = false,
    content: @Composable ColumnScope.() -> Unit,
) {
    GlassCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                StepBadge(step, done)
                Text(title, style = Neph.type.bodyStrong, color = Neph.colors.text, modifier = Modifier.weight(1f))
                if (done) NephStatusPill("完成", NephTone.OK)
            }
            Column(verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2), content = content)
        }
    }
}

/** 醒目状态条：已连接 = 绿底，未连接 = 普通底 */
@Composable
private fun AdbStatusBanner(connected: Boolean, title: String, detail: String) {
    GlassCard(
        Modifier.fillMaxWidth(),
        color = if (connected) Neph.colors.positive.copy(alpha = 0.14f)
        else MaterialTheme.colorScheme.surfaceVariant,
    ) {
        Column(
            Modifier.padding(Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title,
                    style = Neph.type.bodyStrong,
                    color = if (connected) Neph.colors.positive else Neph.colors.text,
                    modifier = Modifier.weight(1f),
                )
                NephStatusPill(
                    if (connected) "已连接" else "未连接",
                    if (connected) NephTone.OK else NephTone.IDLE,
                )
            }
            Text(detail, style = Neph.type.label, color = Neph.colors.muted)
        }
    }
}

/**
 * ★★ 二级页【ADB 通道】—— 3 步配对向导（无线）＋ 有线快捷流程。
 *   · 普通用户只看三步：开无线调试 → 填 6 位码 → 一键配对并连接；
 *   · 底层细节（dex 路径、mDNS 服务名、电脑端命令、点火脚本）全部收进「高级开发者选项」，默认收起。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun AdbTierScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val act = LocalContext.current
    var tick by remember { mutableStateOf(0) }

    // ★ 2026-12-06：从系统设置里授权/改权限后回到 App ⇒ 刷一次状态（Compose 不会因 onResume 自动重组）
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    @Suppress("UNUSED_EXPRESSION") tick

    var busy by remember { mutableStateOf(false) }
    var lastMsg by remember { mutableStateOf("") }
    var bootMsg by remember { mutableStateOf("") }
    var showCmd by remember { mutableStateOf(false) }

    var pairCode by remember { mutableStateOf("") }
    var pairPortText by remember { mutableStateOf(if (Prefs.adbPairPort > 0) Prefs.adbPairPort.toString() else "") }
    var pairBusy by remember { mutableStateOf(false) }
    var pairStage by remember { mutableStateOf("") }
    var pairError by remember { mutableStateOf("") }

    val pairSnap by PairState.flow.collectAsState()
    LaunchedEffect(Unit) { PairState.reload() }

    val notifPerm = androidx.activity.compose.rememberLauncherForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) AdbPairingService.startFlow(ctx)
        else pairError = "没有通知权限，无法在通知栏填码；可以直接在上面的输入框里填这 6 位数字。"
    }

    fun record(line: String) {
        Prefs.adbLastLineText = line
        Prefs.adbLastAt = System.currentTimeMillis()
        lastMsg = line
    }

    fun connect(reconnect: Boolean) {
        busy = true
        lastMsg = if (reconnect) "正在重新连接…" else "正在连接…"
        Thread {
            if (reconnect) {
                AdbHelperWatch.stopWatchdog()
                ShellBinderHub.clear()
                Thread.sleep(300)
            }
            val r = runCatching { AdbHelperWatch.ensure(preferWireless = Prefs.adbMode != "wired") }.getOrNull()
            if (r == null) {
                Prefs.adbLastOk = false
                record("连接失败：内部异常，请确认手机已开启无线（或有线）调试后重试。")
            } else {
                Prefs.adbLastOk = r.ok
                record("[" + r.how + "/" + (if (r.reused) "复用" else "启动") + "] " + r.detail)
            }
            busy = false; tick++
        }.start()
    }

    fun disconnect() {
        AdbHelperService.stop(ctx)
        ShellBinderHub.clear()
        Prefs.adbLastOk = false
        record("已断开（已停止看护并清除 App 侧连接；助手进程可能仍在，重连可复用）")
        tick++
    }

    /** 一键：发现配对端口 → 配对 → 立即连接 */
    fun pairAndConnect() {
        if (pairBusy) return
        pairBusy = true; pairError = ""; pairStage = "正在查找手机的配对端口…"
        PairState.start("app")
        Thread {
            val manualPort = pairPortText.trim().toIntOrNull()
            val port = manualPort ?: runCatching { AdbPairingClient.discoverPairPort(ctx, 8_000) }.getOrNull()
            if (port == null) {
                pairStage = ""
                pairError = "没有找到配对端口。请确认手机上「使用配对码配对设备」的弹窗还开着；也可以在上方手动填写端口号。"
                PairState.finish(false, "未发现配对端口")
            } else {
                pairStage = "正在配对（端口 $port）…"
                val r = runCatching { AdbPairingClient.pair(ctx, port, pairCode) }
                    .getOrElse { AdbPairingClient.Result(false, it.javaClass.simpleName + ": " + it.message, "exception") }
                if (!r.ok) {
                    pairStage = ""
                    pairError = r.message
                    PairState.finish(false, r.message)
                } else {
                    pairPortText = port.toString()
                    PairState.finish(true, Prefs.adbPairLine())
                    pairStage = "配对成功，正在连接…"
                    val c = runCatching { AdbHelperWatch.ensure(preferWireless = true) }.getOrNull()
                    if (c == null) {
                        pairError = "配对已成功，但连接时内部异常，请点下方「连接」重试。"
                    } else {
                        Prefs.adbLastOk = c.ok
                        record("[" + c.how + "/" + (if (c.reused) "复用" else "启动") + "] " + c.detail)
                        if (!c.ok) pairError = "配对已成功，但连接失败：" + c.detail
                    }
                    pairStage = ""
                }
            }
            pairBusy = false; tick++
        }.start()
    }

    val connected = ShellBinderHub.connected || Prefs.adbLastOk
    val wireless = Prefs.adbMode != "wired"
    val tierOn = Prefs.tierEnabled(PrivTier.ADB)

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar(
                title = "ADB 通道",
                onBack = onBack,
                subtitle = if (!tierOn) "已关闭" else if (connected) "已连接" else "未连接",
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad)
                .padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space3)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            // ---------------- 这一档是什么 ----------------
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Text(
                        "以手机端调试身份（shell）执行动作，能力弱于 Root、强于普通应用。不需要 root，首次接入要你手动确认一次。",
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                    SettingsToggleRow(
                        "允许使用 ADB 通道",
                        tierOn,
                        { Prefs.setTierEnabled(PrivTier.ADB, it); tick++ },
                        description = if (tierOn) "已开启 —— 关掉后这一档永远不会被使用"
                        else "已关闭 —— 需要 adb 的动作会如实告诉你没有权限",
                    )
                }
            }

            // ---------------- 当前状态 ----------------
            AdbStatusBanner(
                connected = connected,
                title = if (connected) "已连接 · 手机端 shell 身份" else "还没连上",
                detail = if (connected) "配对与连接都已完成，可以直接使用下面的连接管理。"
                else if (wireless) "按下面三步完成无线配对即可使用。"
                else "按下面两步用电脑接线激活即可使用。",
            )
            if (Prefs.adbPaired) {
                Text(Prefs.adbPairLine(), style = Neph.type.label, color = Neph.colors.positive)
            }
            if (lastMsg.isNotBlank()) {
                Text(lastMsg, style = Neph.type.label, color = Neph.colors.muted)
            }

            // ---------------- 接入方式 ----------------
            NephSectionHeader("怎么接入")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3).selectableGroup()) {
                    SettingsRadioRow(
                        "无线配对（推荐）", wireless,
                        { Prefs.adbMode = "wireless"; tick++ },
                        description = "不接线，用「无线调试」里的配对码连接",
                    )
                    SettingsRadioRow(
                        "有线 / TCP", !wireless,
                        { Prefs.adbMode = "wired"; tick++ },
                        description = "用数据线接电脑，首次需要电脑执行一条命令",
                    )
                }
            }

            if (wireless) {
                // ---------------- 第一步：打开无线调试 ----------------
                StepCard(1, "在手机上打开「无线调试」") {
                    Text(
                        "进入「设置 → 开发者选项 → 无线调试」，把开关打开，再点「使用配对码配对设备」。",
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                    OutlinedButton(onClick = {
                        val ok = runCatching {
                            act.startActivity(
                                android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS)
                                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK),
                            )
                        }.isSuccess
                        if (!ok) lastMsg = "无法直接打开开发者选项，请手动进入「设置 → 关于手机」连点版本号后再试。"
                    }) { Text("打开开发者选项", style = Neph.type.body) }
                    Text(
                        "看不到「开发者选项」？在「关于手机」里连点「版本号」7 次就会出现。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }

                // ---------------- 第二步：填配对码 ----------------
                StepCard(2, "填上屏幕上的 6 位配对码", done = pairCode.length == 6) {
                    Text(
                        "配对码几分钟后过期；过期就重新打开一次配对面板，取新的数字。",
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        OutlinedTextField(
                            value = pairCode,
                            onValueChange = { v -> if (v.length <= 6 && v.all { it.isDigit() }) pairCode = v },
                            label = { Text("6 位配对码", style = Neph.type.caption) },
                            singleLine = true,
                            enabled = !pairBusy,
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                keyboardType = androidx.compose.ui.text.input.KeyboardType.NumberPassword,
                            ),
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = pairPortText,
                            onValueChange = { v -> if (v.length <= 5 && v.all { it.isDigit() }) pairPortText = v },
                            label = { Text("端口（可留空）", style = Neph.type.caption) },
                            singleLine = true,
                            enabled = !pairBusy,
                            keyboardOptions = androidx.compose.foundation.text.KeyboardOptions(
                                keyboardType = androidx.compose.ui.text.input.KeyboardType.Number,
                            ),
                            modifier = Modifier.width(132.dp),
                        )
                    }
                    Text(
                        "端口留空会自动查找；找不到再填配对面板上显示的那个端口号。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                    ) {
                        TextButton(onClick = {
                            pairError = ""
                            if (android.os.Build.VERSION.SDK_INT >= 33 &&
                                act.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                                android.content.pm.PackageManager.PERMISSION_GRANTED
                            ) notifPerm.launch(android.Manifest.permission.POST_NOTIFICATIONS)
                            else {
                                AdbPairingService.startFlow(ctx)
                                pairStage = "已发送配对通知，请下拉通知栏输入 6 位配对码。"
                            }
                        }) { Text("改用通知栏填码", style = Neph.type.body) }
                        TextButton(onClick = {
                            pairError = ""
                            runCatching {
                                act.startActivity(android.content.Intent(act, ClipboardPairActivity::class.java))
                            }.onSuccess { pairStage = "请先在「无线调试」面板长按复制那 6 位数字。" }
                        }) { Text("从剪贴板取码", style = Neph.type.body) }
                    }
                }

                // ---------------- 第三步：一键配对并连接 ----------------
                StepCard(3, "一键配对并连接", done = connected) {
                    Button(
                        enabled = !pairBusy && pairCode.length == 6,
                        onClick = { pairAndConnect() },
                    ) {
                        Text(
                            when {
                                pairBusy -> "处理中…"
                                connected -> "重新配对并连接"
                                else -> "一键配对并连接"
                            },
                            style = Neph.type.body,
                        )
                    }
                    if (pairCode.length != 6) {
                        Text("填满 6 位配对码，按钮才会亮起。", style = Neph.type.label, color = Neph.colors.muted)
                    }
                    if (pairStage.isNotBlank()) {
                        Text(pairStage, style = Neph.type.label, color = Neph.colors.primary)
                    }
                    if (pairError.isNotBlank()) {
                        Text(pairError, style = Neph.type.label, color = Neph.colors.danger)
                    }
                    if (connected) {
                        Text(
                            "连接已建立。配对成功一次以后就不用再配对了。",
                            style = Neph.type.label, color = Neph.colors.positive,
                        )
                    }
                }

                // 连接管理
                Row(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    OutlinedButton(enabled = !busy, onClick = { connect(false) }) {
                        Text(if (busy) "…" else "连接", style = Neph.type.body)
                    }
                    OutlinedButton(enabled = !busy, onClick = { connect(true) }) {
                        Text("重连", style = Neph.type.body)
                    }
                    OutlinedButton(enabled = !busy, onClick = { disconnect() }) {
                        Text("断开", style = Neph.type.body)
                    }
                }

                Text(
                    "部分系统（如 MIUI）首次连接仍会弹「允许 USB 调试」，需要你在手机上点一次确认，这是系统限制，无法自动跳过。",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
            } else {
                // ---------------- 有线 / TCP：两步 ----------------
                StepCard(1, "电脑上执行一条命令") {
                    Text(
                        "用数据线连上电脑，在电脑终端执行下面这一行，让手机的调试服务在网络里监听。",
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                    CmdLine(ctx, AdbBootScript.TCPIP_CMD, note = "电脑端只需要这一条")
                    Text(
                        "首次使用时手机会弹「允许 USB 调试」，勾选「始终允许」并确认。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
                StepCard(2, "回到这里点「连接」", done = connected) {
                    Text(
                        "App 会自己把助手拉起来，后续操作都由它接管。",
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                    ) {
                        Button(enabled = !busy, onClick = { connect(false) }) {
                            Text(if (busy) "连接中…" else "连接", style = Neph.type.body)
                        }
                        OutlinedButton(enabled = !busy, onClick = { connect(true) }) {
                            Text("重连", style = Neph.type.body)
                        }
                        OutlinedButton(enabled = !busy, onClick = { disconnect() }) {
                            Text("断开", style = Neph.type.body)
                        }
                    }
                    if (connected) {
                        Text("已连接，可以开始使用。", style = Neph.type.label, color = Neph.colors.positive)
                    }
                }
            }

            // ---------------- 高级开发者选项（默认收起） ----------------
            NephFoldCard(
                title = "高级开发者选项",
                subtitle = "底层命令、脚本与协议细节（普通使用不需要）",
            ) {
                Text(
                    "助手程序位置：" + AdbLauncher.DEX_REMOTE,
                    style = Neph.type.footnote, color = Neph.colors.muted,
                )
                Text(
                    "配对端口自动发现：mDNS 服务 _adb-tls-pairing._tcp（对应 connect 口 _adb-tls-connect._tcp）。",
                    style = Neph.type.footnote, color = Neph.colors.muted,
                )
                if (pairSnap.line.isNotBlank()) {
                    Text(pairSnap.line, style = Neph.type.label, color = Neph.colors.muted)
                }
                Text(ShellBinderHub.statusLine(), style = Neph.type.label, color = Neph.colors.muted)
                val ll = AdbBootScript.lastLaunch(ctx)
                if (ll.isNotBlank()) Text(ll, style = Neph.type.label, color = Neph.colors.muted)

                HorizontalDivider()
                Text("电脑端启动命令（一次性，备用）", style = Neph.type.bodyStrong)
                CmdLine(ctx, AdbBootScript.launchCommand(), note = "与 App 实际启动助手的命令一致")
                Text("备用短命令（脚本已写到公共目录）", style = Neph.type.bodyStrong)
                CmdLine(ctx, AdbBootScript.SHORT_CMD, note = "脚本：" + AdbBootScript.NAME)
                Row(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    OutlinedButton(onClick = { bootMsg = AdbBootScript.write(ctx); tick++ }) {
                        Text("写入 / 刷新启动脚本", style = Neph.type.body)
                    }
                    OutlinedButton(onClick = { showCmd = true }) {
                        Text("查看全部指令", style = Neph.type.body)
                    }
                }
                if (bootMsg.isNotBlank()) Text(bootMsg, style = Neph.type.label, color = Neph.colors.muted)

                HorizontalDivider()
                Row(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    OutlinedButton(onClick = { tick++ }) { Text("刷新状态", style = Neph.type.body) }
                    TextButton(onClick = { AdbBootScript.write(ctx); tick++ }) {
                        Text("重新生成脚本", style = Neph.type.body)
                    }
                }
                Text(
                    "看护：助手进程被杀后，「连接 / 重连」会把它拉回来；「断开」= 停看护 + 清 App 侧连接（助手进程可能仍在，重连可复用）。",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
            }
        }
    }

    // ---------------- 「查看全部指令」弹窗 ----------------
    if (showCmd) {
        AlertDialog(
            onDismissRequest = { showCmd = false },
            title = { Text("adb 通道 · 全部指令") },
            text = {
                Column(
                    Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                ) {
                    Text("① 电脑端必须的一条：", style = Neph.type.bodyStrong)
                    Text(AdbBootScript.TCPIP_CMD, style = Neph.type.footnote)
                    Text("② 一次性启动助手（App 自己发的就是这条）：", style = Neph.type.bodyStrong)
                    Text(AdbBootScript.launchCommand(), style = Neph.type.footnote)
                    Text("③ 备用短命令（启动脚本已在公共目录）：", style = Neph.type.bodyStrong)
                    Text(AdbBootScript.SHORT_CMD, style = Neph.type.footnote)
                    Text(
                        "有线首次还要在手机弹窗上点一次「允许 USB 调试」并勾选「始终允许」。",
                        style = Neph.type.caption, color = Neph.colors.muted,
                    )
                }
            },
            confirmButton = {
                TextButton(onClick = {
                    copyToClipboard(
                        ctx,
                        AdbBootScript.TCPIP_CMD + "\n" + AdbBootScript.launchCommand() + "\n" + AdbBootScript.SHORT_CMD,
                    )
                }) { Text("复制全部") }
            },
            dismissButton = {
                TextButton(onClick = { copyToClipboard(ctx, AdbBootScript.TCPIP_CMD) }) { Text("只复制①") }
            },
        )
    }
}

/** ★ 给设置页用的「adb 通道」一行摘要（进二级菜单前一眼看到状态） */
internal fun adbTierSummary(): String {
    val mode = if (Prefs.adbMode == "wired") "有线/TCP" else "无线（推荐）"
    return "接入法：" + mode + "　·　" + Prefs.adbLastLine()
}

/** ★ 给设置页用的四档位行摘要（复用 Executors.tierReport 的既有口径） */
internal fun adbAvailability(ctx: Context): String {
    val (_, why) = top.nephari.exec.TierRouter.availability(ctx, PrivTier.ADB)
    return why
}

@Suppress("unused")
private val keepImports = listOf(Executors::class)
