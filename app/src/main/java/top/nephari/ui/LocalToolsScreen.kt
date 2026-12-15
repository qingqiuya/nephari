package top.nephari.ui

import android.content.Intent
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.ui.semantics.Role
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.*
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.nephari.Prefs
import top.nephari.tools.LocalTool
import top.nephari.tools.LocalTools
import top.nephari.tools.Weather

/**
 * ★★ r182 · 二级页【设置 → 本地工具】（`local` 域）—— **形态定稿**
 *
 * 口径（作者 2026-09-27 02:59「行 听你的」⇒ 取①）：
 *   · ✗ **拆掉 r179 那 6 个单独开关**（不再 per-tool 开关）
 *   · ① **一个「本地工具」域总闸**（默认开）：关掉 ⇒ 这批工具**都不进模型清单** ＋ 调用**如实拒**
 *   · ② 一页**只读「能力清单」**：每项 ✅ 能用 ｜ ⚠️ 要权限（点这里去授权） ｜ ✗ 用不了＋为什么
 *   · ★ **闸在哪**：零权限无隐私项（时间/时钟/TTS/询问）⇒ **无闸**（就是 App 的本事）；
 *     要权限 / 碰隐私（剪贴板/屏幕时间/日历…）⇒ ★ **系统权限本身就是闸**（不给权限＝用不了，如实报 + 给跳转）
 *     —— ✗ 不自造第二套 per-tool 开关
 * ★ 本页除「域总闸」与「去授权」两个动作外，**全是只读展示**（状态一律取自 `LocalTools.capability`，如实）。
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun LocalToolsPageScreen(onBack: () -> Unit, onOpenPermDecl: () -> Unit = {}, onOpenPerms: () -> Unit = {}) {
    val ctx = LocalContext.current.applicationContext
    var tick by remember { mutableStateOf(0) }

    // ★ 2026-12-06：从系统设置里授权/改权限后回到 App ⇒ 刷一次状态（Compose 不会因 onResume 自动重组）
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    @Suppress("UNUSED_EXPRESSION") tick

    fun openUsageAccess() {
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_USAGE_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    // ★★ 乙-14（r205）· C 组：两个**特殊权限**的跳转（通知使用权 / 勿扰访问）
    fun openNotifAccess() {
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    fun openDndAccess() {
        runCatching {
            ctx.startActivity(
                Intent(Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar(title = "本地工具", onBack = onBack)
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            Text(
                "本组工具由域总闸统一控制。总闸关闭时，相关工具不会注册给模型，" +
                    "被调用时直接拒绝；涉及系统权限的工具，未授权时将无法使用，" +
                    "页面已标注状态并提供权限设置入口。",
                style = Neph.type.body, color = Neph.colors.primary,
            )

            // ★★ 2026-10-17（作者「1 2可以」）：**环境感知**两项特殊权限的入口 ——
            //   local_env 想看到"前台是哪个 App / 最近通知"就必须有它们；没给 ⇒ 工具里如实说"拿不到"。
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    Text("环境感知（给模型用）", style = Neph.type.h2)
                    Text(
                        "想了解「你正在用哪个 App」「刚来了什么通知」，就需要下面两项权限。没给也能用，只是这两类信息会如实报「拿不到」。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    val usageOk = LocalTools.hasUsageAccess(ctx)
                    val notifOk = top.nephari.notif.NephariNotificationListener.isConnected()
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            (if (usageOk) "✅ " else "⚠️ ") + "使用情况访问（前台 App）",
                            style = Neph.type.body, modifier = Modifier.weight(1f),
                        )
                        if (!usageOk) OutlinedButton(onClick = { openUsageAccess(); tick++ }) { Text("去授权") }
                    }
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(
                            (if (notifOk) "✅ " else "⚠️ ") + "通知使用权（最近通知）",
                            style = Neph.type.body, modifier = Modifier.weight(1f),
                        )
                        if (!notifOk) OutlinedButton(onClick = { openNotifAccess(); tick++ }) { Text("去授权") }
                    }
                }
            }

            // ---------------- ① 域总闸（唯一的开关） ----------------
            GlassCard(Modifier.fillMaxWidth()) {
                SettingsToggleRow(
                    "本地工具域总闸", Prefs.localDomainOn,
                    { Prefs.localDomainOn = it; tick++ }, Modifier.padding(Neph.spacing.space3),
                    description = if (Prefs.localDomainOn) "开 —— 这批工具进模型清单"
                        else "关 —— 这批工具都不进模型清单，调用如实拒",
                )
            }

            // ---------------- ①b ★★ r279（A2）：定位（`local_location`）单独开关（★默认关） ----------------
            //   · 用一次取一次 · ✗ 后台/✗ 前台服务 · 权限缺/取不到 ⇒ 如实报原文
            GlassCard(Modifier.fillMaxWidth()) {
                SettingsToggleRow(
                    "地理位置", Prefs.locationToolOn,
                    { Prefs.locationToolOn = it; tick++ }, Modifier.padding(Neph.spacing.space3),
                    description = if (Prefs.locationToolOn)
                        "开启：允许模型按需获取一次位置（城市与地名），不常驻后台"
                        else "关闭（默认）：模型无法获取位置，开启后方可使用",
                )
            }

            // ---------------- ①c ★★ r288：WiFi 信息（`local_wifi`）单独开关（★默认关） ----------------
            //   · SSID 要定位权限（没授权 ⇒ 如实报「要定位权限」）· ✗ 不能程序化开/关 WiFi
            GlassCard(Modifier.fillMaxWidth()) {
                SettingsToggleRow(
                    "Wi-Fi 信息", Prefs.wifiToolOn,
                    { Prefs.wifiToolOn = it; tick++ }, Modifier.padding(Neph.spacing.space3),
                    description = if (Prefs.wifiToolOn)
                        "开启：允许模型按需读取 Wi-Fi 名称、信号与网络类型（获取名称需定位权限）"
                        else "关闭（默认）：模型无法获取 Wi-Fi 信息，开启后方可使用",
                )
            }

            // ---------------- ①d ★★ r288：蓝牙（`local_bluetooth`）单独开关（★默认关） ----------------
            //   · 要 BLUETOOTH_CONNECT · ✗ 不给 MAC/地址 · ✗ 不后台/定时扫描 · ✗ 不能程序化开关蓝牙
            GlassCard(Modifier.fillMaxWidth()) {
                SettingsToggleRow(
                    "蓝牙", Prefs.bluetoothToolOn,
                    { Prefs.bluetoothToolOn = it; tick++ }, Modifier.padding(Neph.spacing.space3),
                    description = if (Prefs.bluetoothToolOn)
                        "开启：允许模型读取蓝牙开关与已配对设备（仅名称与类型，需 BLUETOOTH_CONNECT 权限）"
                        else "关闭（默认）：模型无法获取蓝牙信息，开启后方可使用",
                )
            }

            // ---------------- ② 能力清单（只读） ----------------
            NephSectionHeader("能力清单（只读）")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(vertical = Neph.spacing.space1)) {
                    LocalTool.entries.forEachIndexed { i, t ->
                        if (i > 0) HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant)
                        CapabilityRow(
                            t = t,
                            gateOff = !Prefs.localDomainOn,
                            onOpenUsageAccess = { openUsageAccess() },
                            onOpenNotifAccess = { openNotifAccess() },
                            onOpenDndAccess = { openDndAccess() },
                            onChanged = { tick++ },
                        )
                    }
                }
            }

            // ---------------- ★★ r184：天气 · 位置来源（配置：不是开关，是参数） ----------------
            WeatherConfigCard(ctx = ctx, enabled = Prefs.localDomainOn, onChanged = { tick++ })

            // ---------------- ★★ r186：沙盒网络开关（默认开；显示在能力清单页） ----------------
            SandboxNetCard(onChanged = { tick++ })

            // ---------------- ★★ r194（乙-3）：【许可表】页入口（分工互链：清单=能不能做 / 许可表=允不允许做） ----------------
            GlassCard(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(Neph.spacing.space3),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("许可表（允不允许做）", style = Neph.type.bodyStrong)
                        Text(
                            "本页展示功能可用状态（可用 / 需授权 / 不可用）；如需配置操作放行策略（自动放行 / 每次询问 / 禁止），请前往「权限（四档）」页面。",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                    }
                    TextButton(onClick = onOpenPerms) { Text("打开") }
                }
            }

            // ---------------- ★★ r186：【权限声明】页入口（与能力清单相邻） ----------------
            GlassCard(Modifier.fillMaxWidth()) {
                Row(
                    Modifier.fillMaxWidth().padding(Neph.spacing.space3),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(Modifier.weight(1f)) {
                        Text("权限声明", style = Neph.type.bodyStrong)
                        Text(
                            "App 声明了哪些权限（从 manifest 自动枚举）＋ 用途 ＋ 状态 ＋ 去授权",
                            style = Neph.type.label, color = Neph.colors.muted,
                        )
                    }
                    TextButton(onClick = onOpenPermDecl) { Text("打开") }
                }
            }

            Text(
                "权限与控制说明：\n" +
                    "· 时间 / 时钟 / 文字转语音 / 询问用户：无需特殊权限，随时可用。\n" +
                    "· 剪贴板：Android 10+ 读取需要应用处于前台且屏幕解锁；读取失败时明确报错。\n" +
                    "· 应用信息：应用列表无需额外权限；查看使用时长与当前前台应用需授予「使用情况访问」权限。\n" +
                    "· 日历：需授予日历读写权限（READ/WRITE_CALENDAR）。\n" +
                    "· 天气：默认使用手动指定的城市（零权限）；切换为粗略定位时需授予大致位置权限（单次获取，不常驻后台）。\n" +
                    "· 设备状态类：设备信息 / 音量 / 深色模式 / 手电筒 / 传感器 / 打开界面 / 红外 —— 无需额外权限；无对应硬件时明确提示不支持。\n" +
                    "· 系统内容类：联系人 / 媒体 / 蓝牙 / Wi-Fi 名称 —— 未授权时无法调用，可前往授权；相机与拨号仅调起系统界面，无需直接权限。\n" +
                    "· 网络与定位（Wi-Fi / 蓝牙 / 定位）：各自独立控制，默认关闭（开启后才对模型可用）；不采集 MAC 地址，不进行后台扫描。\n" +
                    "· 通知与勿扰：读取通知需「通知使用权」，设置勿扰需「勿扰访问权限」；未授权时明确提示，通知内容仅保存在内存中，不落盘。\n" +
                    "· 系统级特权与危险操作：由对应的「权限（四档）」与「文件挂载」页面独立控制。",
                style = Neph.type.body, color = Neph.colors.muted,
            )

            Text(
                "当前持久化状态：" + Prefs.localToolsLine() + " ｜ " + Prefs.sandboxNetLine(),
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }
}

/**
 * ★★ r186 · 沙盒网络开关（默认**开**）
 *   口径（作者 2026-09-27 03:34 定）：
 *     · 开（默认）—— 沙盒里可 apt / 联网（能装包、查资料）
 *     · 关 —— 起沙盒时用 busybox `unshare -n`（新 network namespace ⇒ **无网**）：
 *         沙盒里 `apt`/`curl` **失败要如实报**；★ **App 侧功能不受影响**（天气那种是 App 侧网络）
 *     · 切换后**下次沙盒调用即生效**（持久化）
 */
@Composable
private fun SandboxNetCard(onChanged: () -> Unit) {
    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(Neph.spacing.space3)) {
            SettingsToggleRow(
                "沙盒网络", Prefs.sandboxNetOn, { Prefs.sandboxNetOn = it; onChanged() },
                description = if (Prefs.sandboxNetOn) "开启：沙盒内允许网络访问（如 apt、curl 等）"
                    else "关闭：沙盒处于隔离网络命名空间，无法访问网络",
            )
            Text(
                "关闭后沙盒内将无法联网或安装软件包，相关命令会明确报错；应用自身功能不受影响。设置在下次启动沙盒时生效。\n" +
                    "实现原理：启动沙盒时通过 busybox unshare -n 隔离网络命名空间，无需额外特权。",
                style = Neph.type.label, color = Neph.colors.muted,
                modifier = Modifier.padding(top = Neph.spacing.space1),
            )
        }
    }
}

@Composable
private fun CapabilityRow(
    t: LocalTool,
    gateOff: Boolean,
    onOpenUsageAccess: () -> Unit,
    onOpenNotifAccess: () -> Unit,
    onOpenDndAccess: () -> Unit,
    onChanged: () -> Unit,
) {
    val ctx = LocalContext.current
    val cap = LocalTools.capability(t)
    // ★★ r190：该工具要哪些运行时权限（缺哪个就补哪个；零权限工具为空）
    val needPerms = LocalTools.runtimePermsFor(t)
    val missing = needPerms.filter {
        ctx.checkSelfPermission(it) != android.content.pm.PackageManager.PERMISSION_GRANTED
    }
    val permLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions(),
    ) { onChanged() }

    // 总闸关 ⇒ 一律按“停用”如实显示（但底层能力状态照写，别骗人）
    val (mark, color) = when {
        gateOff -> "⏸ 域总闸关着（全部停用）" to MaterialTheme.colorScheme.onSurfaceVariant
        cap.state == LocalTools.Cap.OK -> "✅ 能用" to Neph.colors.positive
        cap.state == LocalTools.Cap.NEED_PERM -> "⚠️ 要权限（点这里去授权）" to Neph.colors.warning
        else -> "不可用" to Neph.colors.danger
    }
    Column(Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space3, vertical = Neph.spacing.space2)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t.label, style = Neph.type.bodyStrong)
                Text(t.desc, style = Neph.type.caption, color = Neph.colors.muted)
            }
            Text(mark, style = Neph.type.label, color = color, modifier = Modifier.weight(1f))
        }
        Text(
            "原因 / 现状：" + cap.why,
            style = Neph.type.label, color = Neph.colors.muted,
            modifier = Modifier.padding(top = Neph.spacing.space1),
        )
        // ★★ r190：「去授权」行 —— 缺运行时权限就现申请；APPS 走「使用情况访问」特殊权限
        val appOpsRow = !gateOff && t == LocalTool.APPS && cap.state == LocalTools.Cap.NEED_PERM
        // ★★ 乙-14（r205）：两个**特殊权限**直接跳系统页（不是弹框）
        val specialJump: Pair<String, () -> Unit>? = when {
            gateOff || cap.state != LocalTools.Cap.NEED_PERM -> null
            t == LocalTool.NOTIFICATIONS -> "通知使用权" to onOpenNotifAccess
            t == LocalTool.DND -> "勿扰访问" to onOpenDndAccess
            else -> null
        }
        if (!gateOff && (missing.isNotEmpty() || appOpsRow || specialJump != null)) {
            Row(Modifier.fillMaxWidth().padding(top = Neph.spacing.space1), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when {
                        specialJump != null -> "↓ 去系统页开「" + specialJump.first + "」（特殊权限，弹框要不到，只能手点）"
                        appOpsRow -> "↓ 去开「使用情况访问」（特殊权限，弹框要不到，只能手点）"
                        else -> "↓ 去开这个权限（开了才读得到 / 用得了）：" + missing.joinToString("、") { top.nephari.tools.LocalPermTools.cn(it) }
                    },
                    style = Neph.type.label, color = Neph.colors.warning, modifier = Modifier.weight(1f),
                )
                TextButton(onClick = {
                    when {
                        specialJump != null -> specialJump.second()
                        appOpsRow -> onOpenUsageAccess()
                        missing.isNotEmpty() -> permLauncher.launch(missing.toTypedArray())
                    }
                }) {
                    Text(if (specialJump != null || appOpsRow) "去开启" else "去授权")
                }
            }
        }
    }
}

/**
 * ★★ r184 · 天气配置（**参数、不是开关**）：
 *   · 默认城市（零权限）· 位置来源：手动城市 / 取一次粗定位
 *   · 「取一次粗定位」：没权限 ⇒ 弹权限；有权限 ⇒ 取一次并落盘（只一次，✗ 不留后台）
 */
@Composable
private fun WeatherConfigCard(ctx: android.content.Context, enabled: Boolean, onChanged: () -> Unit) {
    var city by remember { mutableStateOf(Prefs.weatherCity) }
    var source by remember { mutableStateOf(Prefs.weatherSource) }
    var msg by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    GlassCard(Modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth().padding(Neph.spacing.space3)) {
            Text("天气 · 位置来源", style = Neph.type.h2)
            Text(
                "数据源 Open-Meteo（免费免 key）。默认用手动城市（零权限）；" +
                    "也可取一次粗定位（要「大致位置」权限，不做后台定位）。",
                style = Neph.type.label, color = Neph.colors.muted,
                modifier = Modifier.padding(bottom = Neph.spacing.space2),
            )

            OutlinedTextField(
                value = city,
                onValueChange = {
                    city = it
                    Prefs.weatherCity = it
                    onChanged()
                },
                label = { Text("默认城市") },
                singleLine = true,
                enabled = enabled,
                modifier = Modifier.fillMaxWidth(),
            )

            Spacer(Modifier.height(Neph.spacing.space2))
            Column(Modifier.selectableGroup()) {
                listOf("city" to "手动城市（零权限）", "coarse" to "取一次粗定位（要权限）").forEach { (key, label) ->
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp)
                            .selectable(selected = source == key, enabled = enabled, role = Role.RadioButton) {
                                source = key; Prefs.weatherSource = key; onChanged()
                            },
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        RadioButton(selected = source == key, onClick = null, enabled = enabled)
                        Text(label, style = Neph.type.body)
                    }
                }
            }

            if (source == "coarse") {
                val granted = Weather.hasCoarsePerm(ctx)
                Spacer(Modifier.height(Neph.spacing.space1))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val permLauncher = rememberLauncherForActivityResult(
                        ActivityResultContracts.RequestPermission(),
                    ) { onChanged() }
                    Text(
                        if (granted) "「大致位置」已授权" else "未授予「大致位置」权限",
                        style = Neph.type.label,
                        color = if (granted) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.error,
                        modifier = Modifier.weight(1f),
                    )
                    TextButton(
                        enabled = enabled,
                        onClick = {
                            if (!granted) permLauncher.launch(android.Manifest.permission.ACCESS_COARSE_LOCATION)
                            else scope.launch {
                                msg = "取位置中…"
                                msg = withContext(Dispatchers.IO) { Weather.grabCoarseOnce(ctx) }
                                onChanged()
                            }
                        },
                    ) {
                        Text(if (granted) "取一次" else "去授权")
                    }
                }
            }

            if (msg.isNotBlank()) {
                Text(msg, style = Neph.type.label, color = Neph.colors.primary, modifier = Modifier.padding(top = Neph.spacing.space1))
            }
            Text(
                "现状：" + Prefs.weatherLine(),
                style = Neph.type.label, color = Neph.colors.muted,
                modifier = Modifier.padding(top = Neph.spacing.space1),
            )
        }
    }
}
