package top.nephari.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import top.nephari.ui.NephTextButton as TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import top.nephari.tools.AppPermissions
import top.nephari.tools.PermGate

/**
 * ★★ 二级页【设置 → 权限声明】（r186 立项 · 2026-12-06 权限页整体重构）
 *
 * 口径（作者 2026-09-27「有什么权限列出来」＋ 2026-12-06「权限二级菜单文案页面都要重新设计」）：
 *   · ★ 清单仍从 App 自己的声明**自动枚举**（`AppPermissions.enumerate`）⇒ 新加权限自动出现；
 *   · ★ 界面**只讲人话**：中文权限名 ＋ 一句用途 ＋ 状态徽章 ＋ 一个动作按钮；
 *   · ★ **App 侧开关**（App 用不用）与**系统授权**（Android 允不允许）分成两种清晰的操作；
 *   · ★ 原始权限名 / 声明原文 / 状态判据 全部收进页尾「开发者信息」，默认不打扰。
 *
 * ★ 本页只管「具体权限」；「特权通道（四档）」在【系统高权通道】页，两者互不替代。
 */

/** 去掉底层文本里的 markdown 星号（那些字符串是给模型看的，界面上不该出现 `**`） */
private fun plain(s: String): String = s.replace("**", "")

/** ★ 权限分组（只影响界面的归类与顺序，不影响数据来源：清单永远来自 manifest 实测枚举） */
private class PermGroupSpec(val title: String, val note: String, val names: Set<String>)

private val PERM_GROUPS = listOf(
    PermGroupSpec(
        "存储与文件",
        "读写你交给助手的图片、音频与文件。",
        setOf(
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.READ_MEDIA_IMAGES",
            "android.permission.READ_MEDIA_AUDIO",
            "android.permission.READ_MEDIA_VIDEO",
            "android.permission.READ_MEDIA_VISUAL_USER_SELECTED",
            "android.permission.MANAGE_EXTERNAL_STORAGE",
        ),
    ),
    PermGroupSpec(
        "音频与媒体",
        "麦克风等采集类能力，只在你主动说话时使用。",
        setOf(
            "android.permission.RECORD_AUDIO",
            "android.permission.CAMERA",
        ),
    ),
    PermGroupSpec(
        "网络连接",
        "让助手能访问网络、判断当前网络状态。",
        setOf(
            "android.permission.INTERNET",
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.ACCESS_WIFI_STATE",
            "android.permission.CHANGE_WIFI_STATE",
            "android.permission.NEARBY_WIFI_DEVICES",
        ),
    ),
    PermGroupSpec(
        "通知与后台运行",
        "长回答、配对这类耗时任务需要常驻一会儿，结果也需要通知告诉你。",
        setOf(
            "android.permission.POST_NOTIFICATIONS",
            "android.permission.FOREGROUND_SERVICE",
            "android.permission.FOREGROUND_SERVICE_DATA_SYNC",
            "android.permission.FOREGROUND_SERVICE_MICROPHONE",
            "android.permission.RECEIVE_BOOT_COMPLETED",
            "android.permission.WAKE_LOCK",
            "android.permission.REQUEST_IGNORE_BATTERY_OPTIMIZATIONS",
        ),
    ),
    PermGroupSpec(
        "位置",
        "只在你问天气、要位置时才取一次，不做后台定位。",
        setOf(
            "android.permission.ACCESS_COARSE_LOCATION",
            "android.permission.ACCESS_FINE_LOCATION",
            "android.permission.ACCESS_BACKGROUND_LOCATION",
        ),
    ),
    PermGroupSpec(
        "日历、联系人与时钟",
        "查日历、读联系人、设闹钟这些「你让它做」的日常动作。",
        setOf(
            "android.permission.READ_CALENDAR",
            "android.permission.WRITE_CALENDAR",
            "android.permission.READ_CONTACTS",
            "android.permission.WRITE_CONTACTS",
            "com.android.alarm.permission.SET_ALARM",
        ),
    ),
    PermGroupSpec(
        "蓝牙与红外",
        "连蓝牙设备、发红外信号。",
        setOf(
            "android.permission.BLUETOOTH",
            "android.permission.BLUETOOTH_ADMIN",
            "android.permission.BLUETOOTH_CONNECT",
            "android.permission.BLUETOOTH_SCAN",
            "android.permission.TRANSMIT_IR",
        ),
    ),
    PermGroupSpec(
        "系统高级能力",
        "需要你在系统里单独开启的特殊权限，App 无法代劳。",
        setOf(
            "android.permission.PACKAGE_USAGE_STATS",
            "android.permission.QUERY_ALL_PACKAGES",
            "android.permission.WRITE_SECURE_SETTINGS",
            "android.permission.SYSTEM_ALERT_WINDOW",
            "android.permission.BIND_ACCESSIBILITY_SERVICE",
            "android.permission.DUMP",
            "top.nephari.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION",
        ),
    ),
)

private data class PermGrouped(
    val title: String,
    val note: String,
    val items: List<AppPermissions.Item>,
)

private fun groupItems(items: List<AppPermissions.Item>): List<PermGrouped> {
    val known = PERM_GROUPS.map { g -> g to mutableListOf<AppPermissions.Item>() }.toMap()
    val others = mutableListOf<AppPermissions.Item>()
    items.forEach { item ->
        val g = PERM_GROUPS.firstOrNull { item.name in it.names }
        if (g == null) others.add(item) else known.getValue(g).add(item)
    }
    val out = PERM_GROUPS.mapNotNull { g ->
        val list = known.getValue(g)
        if (list.isEmpty()) null else PermGrouped(g.title, g.note, list)
    }.toMutableList()
    if (others.isNotEmpty()) {
        out.add(PermGrouped("其他声明", "清单里还有这些声明，功能尚未归类，状态同样如实显示。", others))
    }
    return out
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun PermissionDeclScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    var tick by remember { mutableStateOf(0) }

    // ★ 2026-12-06：从系统设置里授权/改权限后回到 App ⇒ 刷一次状态（Compose 不会因 onResume 自动重组）
    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val obs = LifecycleEventObserver { _, e -> if (e == Lifecycle.Event.ON_RESUME) tick++ }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }
    var showRaw by remember { mutableStateOf(false) }   // ★ 原始权限名（默认藏，收在页尾「开发者信息」）

    val items = remember(tick) { AppPermissions.enumerate(ctx) }
    val groups = remember(items) { groupItems(items) }
    val granted = items.count { it.state == AppPermissions.State.GRANTED }
    val denied = items.count { it.state == AppPermissions.State.DENIED }
    val na = items.count { it.state == AppPermissions.State.NA }
    val unmappedCount = items.count { !it.mapped }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar(
                title = "权限声明",
                onBack = onBack,
                subtitle = if (items.isEmpty()) null else "共 ${items.size} 项 · 已允许 $granted",
                actions = { TextButton(onClick = { tick++ }) { Text("刷新") } },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            // ---------------- ① 一眼看状态 ----------------
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space4),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
                ) {
                    Text("权限一览", style = Neph.type.h2)
                    Text(
                        "为了让助手能读写你指定的目录、使用麦克风或访问网络，需要向 Android 系统申请下面这些权限。" +
                            "我们只申请真正用得上的，每一条你都能在这里看清、也能在这里关掉。",
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                    Row(Modifier.fillMaxWidth()) {
                        PermStat("已允许", granted, Neph.colors.positive, Modifier.weight(1f))
                        PermStat("未开启", denied, Neph.colors.warning, Modifier.weight(1f))
                        PermStat("用不上", na, Neph.colors.muted, Modifier.weight(1f))
                    }
                    Text(
                        "清单来自安装包的真实声明，App 新增权限时会自动出现在这里。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }

            // ---------------- ② 两种开关的分工（一句话说清） ----------------
            GlassCard(Modifier.fillMaxWidth()) {
                Column(
                    Modifier.padding(Neph.spacing.space3),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                ) {
                    Text("这里的开关管「用不用」，系统授权管「给不给」", style = Neph.type.bodyStrong)
                    Text(
                        "App 内开关关掉后，助手真的不会再调用这一项；Android 的授权则需要点「去开启」到系统页面确认一次，" +
                            "App 不能替你点，也不会假装拿到了权限。",
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                }
            }

            // ---------------- ③ 分组清单 ----------------
            if (items.isEmpty()) {
                GlassCard(Modifier.fillMaxWidth()) {
                    Text(
                        "当前系统没有读取到任何权限声明。",
                        style = Neph.type.body, color = Neph.colors.muted,
                        modifier = Modifier.padding(Neph.spacing.space4),
                    )
                }
            } else {
                groups.forEach { g ->
                    NephSectionHeader(g.title)
                    GlassCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(vertical = Neph.spacing.space1)) {
                            Column(
                                Modifier.padding(
                                    horizontal = Neph.spacing.space3,
                                    vertical = Neph.spacing.space2,
                                ),
                                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                            ) {
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text(g.title, style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
                                    NephStatusPill(
                                        "${g.items.count { it.state == AppPermissions.State.GRANTED }}/${g.items.size} 已允许",
                                        if (g.items.all { it.state == AppPermissions.State.GRANTED }) NephTone.OK else NephTone.IDLE,
                                    )
                                }
                                Text(g.note, style = Neph.type.label, color = Neph.colors.muted)
                            }
                            HorizontalDivider(Modifier.padding(top = Neph.spacing.space1))
                            g.items.forEachIndexed { i, item ->
                                if (i > 0) {
                                    HorizontalDivider(
                                        Modifier.padding(start = Neph.spacing.space3),
                                        color = MaterialTheme.colorScheme.outlineVariant,
                                    )
                                }
                                PermItem(
                                    item = item,
                                    showRaw = showRaw,
                                    onJump = { runCatching { ctx.startActivity(AppPermissions.jumpIntent(ctx, item)) } },
                                    onToggle = { on -> AppPermissions.setGate(item.name, on); tick++ },
                                )
                            }
                        }
                    }
                }
            }

            // ---------------- ④ 开发者信息（默认收起） ----------------
            NephFoldCard(
                title = "开发者信息",
                subtitle = "原始权限名 · 声明原文 · 状态是怎么判断的",
            ) {
                SettingsToggleRow(
                    title = "显示原始权限名",
                    checked = showRaw,
                    onCheckedChange = { showRaw = it },
                    description = "以 android.permission.… 的形式显示，方便排查问题；平时不用开。",
                )
                if (unmappedCount > 0) {
                    Text(
                        "有 $unmappedCount 条系统声明尚未收录中文名，界面已按原名如实显示（不乱翻）。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
                HorizontalDivider()
                Text("声明原文", style = Neph.type.bodyStrong)
                Text(plain(AppPermissions.DECLARATION), style = Neph.type.footnote, color = Neph.colors.muted)
                HorizontalDivider()
                Text("状态是怎么来的", style = Neph.type.bodyStrong)
                Text(
                    "· 状态每次都实测（系统授权检查 / 使用情况访问），不按声明猜；\n" +
                        "· 「用不上」= 当前系统版本没有这个权限，或它只授予系统应用；\n" +
                        "· 普通权限在安装时就已默认允许，系统设置里没有单独开关，所以只显示状态。",
                    style = Neph.type.footnote, color = Neph.colors.muted,
                )
            }
        }
    }
}

@Composable
private fun PermStat(label: String, value: Int, color: androidx.compose.ui.graphics.Color, modifier: Modifier = Modifier) {
    Column(modifier, verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
        Text(value.toString(), style = Neph.type.h1, color = color)
        Text(label, style = Neph.type.label, color = Neph.colors.muted)
    }
}

@Composable
private fun PermItem(
    item: AppPermissions.Item,
    showRaw: Boolean,
    onJump: () -> Unit,
    onToggle: (Boolean) -> Unit,
) {
    val (statusText, tone) = when (item.state) {
        AppPermissions.State.GRANTED -> "已允许" to NephTone.OK
        AppPermissions.State.DENIED -> "未开启" to NephTone.WARN
        AppPermissions.State.NA -> "用不上" to NephTone.IDLE
    }
    val gateOn = item.feature.isEmpty() || PermGate.on(item.feature)
    val special = item.protection.contains("特殊")
    val hint = when (item.state) {
        AppPermissions.State.GRANTED ->
            if (item.action.isEmpty()) "安装时已默认允许，系统里没有单独开关" else "已允许，需要时可以在这里撤销"
        AppPermissions.State.DENIED ->
            if (special) "需要到系统页面手动开启，App 无法代办" else "点下面的按钮，在系统弹窗里允许一次"
        AppPermissions.State.NA -> "当前系统用不到这一项"
    }

    Column(
        Modifier.fillMaxWidth()
            .padding(horizontal = Neph.spacing.space3, vertical = Neph.spacing.space2),
        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            Text(item.display, style = Neph.type.bodyStrong, modifier = Modifier.weight(1f))
            NephStatusPill(statusText, tone)
        }
        Text(
            if (item.mapped) item.desc else "系统声明项，用途说明暂未收录。",
            style = Neph.type.caption, color = Neph.colors.muted,
        )
        if (showRaw) {
            Text(item.name, style = Neph.type.footnote, color = Neph.colors.faint)
        }

        if (item.controllable) {
            SettingsToggleRow(
                title = "App 内启用",
                checked = gateOn,
                onCheckedChange = onToggle,
                description = if (gateOn) "关闭后助手不再使用「${PermGate.label(item.feature)}」，直到你重新打开"
                else "已关闭：助手不会调用这一项（改回打开即恢复）",
            )
        } else {
            Text(hint, style = Neph.type.label, color = Neph.colors.muted)
        }

        if (item.action.isNotEmpty()) {
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
                TextButton(onClick = onJump) { Text(item.action, style = Neph.type.body) }
            }
        }
    }
}
