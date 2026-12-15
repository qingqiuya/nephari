package top.nephari.ui

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import top.nephari.Prefs

/** 文件进出口仍只由用户操作；此页仅整理展示，不改变挂载/授权回调。 */
@Composable
internal fun MountPageScreen(onBack: () -> Unit) {
    var tick by remember { mutableStateOf(0) }
    @Suppress("UNUSED_EXPRESSION") tick
    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = { NephTopBar("文件管理（挂载）", onBack) },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            Text(
                "沙盒默认什么都看不见。这里决定哪些目录能进沙盒 —— 清单只在这页变，模型只能【申请】（申请 ≠ 进清单）。改动下一条命令起生效，随时可撤。",
                style = Neph.type.body, color = Neph.colors.primary,
            )
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                    Text("挂进来的目录永远只读；要写手机请用宿主动作。", style = Neph.type.bodyStrong)
                    Text(
                        "沙盒环境内不支持可写挂载，无法在沙盒中直接修改或删除本机文件。如需写入或删除设备文件，请通过受权限控制的宿主动作（如 host.write_file / host.delete_file）执行。",
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                }
            }
            NephSectionHeader("A · 全权授权")
            val full = Prefs.allowModelMount
            GlassCard(
                Modifier.fillMaxWidth(),
                color = if (full) MaterialTheme.colorScheme.errorContainer else Neph.colors.surface,
            ) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    SettingsToggleRow(
                        "允许模型自己挂目录", full, { Prefs.allowModelMount = it; tick++ },
                        description = "默认关闭。开启后，模型在执行任务时可直接挂载任意路径，不受目录白名单限制。",
                    )
                    Text(
                        if (full) "现在：模型能看到整个手机的文件（＝ 能读整个手机）"
                        else "关闭时，模型仅可读取下方已勾选的目录；如需访问其他路径需向用户申请",
                        style = Neph.type.bodyStrong, color = if (full) Neph.colors.danger else Neph.colors.primary,
                    )
                    Text(
                        "打开 = 模型能看到整个手机的文件（读权全给）；但沙盒还是沙盒，特权接口（socket / 锚点）永远不挂，开关开不开都一样。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }
            NephSectionHeader("B · 常用文件夹")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    Text("勾一个 = 一个目录进沙盒（都按只读挂）", style = Neph.type.label, color = Neph.colors.muted)
                    val allowed = Prefs.mountList().map { it.substringBefore('|') }
                    val folders = Prefs.commonFoldersPresent()
                    if (folders.isEmpty()) {
                        Text("（这台机器读不到系统公共目录 —— 用下面的「＋ 自定义文件夹」加）", style = Neph.type.label, color = Neph.colors.muted)
                    }
                    folders.forEach { (label, path) ->
                        val key = path.trimEnd('/')
                        val on = allowed.contains(key)
                        Row(
                            Modifier.fillMaxWidth().heightIn(min = 48.dp).toggleable(on, role = Role.Checkbox) { c ->
                                if (c) Prefs.addMount(path) else Prefs.removeMount(path)
                                tick++
                            }, verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Checkbox(checked = on, onCheckedChange = null)
                            Column(Modifier.weight(1f)) {
                                Text(label + "（手机）", style = Neph.type.body)
                                Text(path, style = Neph.type.label, color = Neph.colors.muted)
                            }
                        }
                    }
                    HorizontalDivider(color = Neph.colors.outline)
                    var np by remember { mutableStateOf("") }
                    OutlinedTextField(
                        value = np, onValueChange = { np = it }, modifier = Modifier.fillMaxWidth(),
                        label = { Text("＋ 自定义文件夹，如 /sdcard/Download") }, singleLine = true,
                    )
                    TextButton(onClick = {
                        if (np.isNotBlank()) { Prefs.addMount(np); np = ""; tick++ }
                    }) { Text("加（只读）") }
                }
            }
            NephSectionHeader("沙盒现在能看见")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    Text(Prefs.sandboxVisibleLine(), style = Neph.type.bodyStrong,
                        color = if (full) Neph.colors.danger else Neph.colors.primary)
                    val mounts = Prefs.mountList()
                    if (mounts.isEmpty()) {
                        Text("· （手机）挂进来的：无", style = Neph.type.label, color = Neph.colors.muted)
                    } else {
                        mounts.forEach { e ->
                            val p = e.substringBefore('|')
                            val ro = e.substringAfter('|', "ro").startsWith("ro")
                            Column {
                                Text("· $p  ${if (ro) "[只读]" else "[读写]"}（手机）", style = Neph.type.body)
                                TextButton(onClick = { Prefs.removeMount(p); tick++ }) { Text("撤销", color = Neph.colors.danger) }
                            }
                        }
                    }
                    Text("· （沙盒）沙盒自己的：/（沙盒根） /tmp /work /root —— 随便删，重解包就回来", style = Neph.type.label, color = Neph.colors.muted)
                    Text("取消勾选后，下一条命令即解除挂载（无需重启）。", style = Neph.type.label, color = Neph.colors.muted)
                }
            }
            NephSectionHeader("模型申请列表")
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    val reqs = Prefs.mountRequests()
                    if (reqs.isEmpty()) {
                        Text("（没有申请）", style = Neph.type.label, color = Neph.colors.muted)
                    } else {
                        Text("申请中：", style = Neph.type.caption)
                        reqs.forEach { p ->
                            Column {
                                Text("$p（手机）", style = Neph.type.body)
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                                    TextButton(onClick = { Prefs.addMount(p); tick++ }) { Text("同意（只读）") }
                                    TextButton(onClick = { Prefs.rejectMountRequest(p); tick++ }) { Text("拒绝") }
                                }
                            }
                        }
                    }
                    Text("同意后方可加入清单（列表仅在此处更新）。", style = Neph.type.label, color = Neph.colors.muted)
                }
            }
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                    Text("模型需区分以下两类路径", style = Neph.type.bodyStrong)
                    Text("· /mnt/phone/… ：设备实际存储路径，修改或删除需通过受权限保护的宿主动作，改动具有持久性。", style = Neph.type.body, color = Neph.colors.danger)
                    Text("· /、/tmp、/work ：沙盒内部环境目录，重置沙盒即可恢复初始状态。", style = Neph.type.body, color = Neph.colors.muted)
                }
            }
        }
    }
}
