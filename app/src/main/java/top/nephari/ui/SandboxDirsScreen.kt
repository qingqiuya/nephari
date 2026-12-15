package top.nephari.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephTextButton as TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import top.nephari.data.PersonaStore
import top.nephari.data.WorkspaceStore

/**
 * ★★ r241（乙-52 · A11）· **沙盒（工作区）· 可写目录**页
 *
 * 依据：内部设计文档 §2「一个工作区 = 一套沙盒（只读底座 ＋ 自己的可写工作目录 ＋ 自己的开关）」
 *   ＋ r202 §7 遗留「多套沙盒各自绑不同可写目录（本棒只到工作区模型 + 目录；沙盒执行体下一棒按需接）」
 *
 * 口径（守的）：
 *   · ★ **白名单式**：每套沙盒只列「允许写的」；不在此列的沙盒目录一律**只读**（写 ⇒ 内核拒绝 = 明确报错）
 *   · ★ **安全默认**：新建沙盒白名单为空 ⇒ **只有它自己的工作目录可写**（✗ 不是默认全开）
 *   · ★ 配置**落库**（workspaces.write_dirs）＋**随备份走**（加法式）
 *   · ★ 新控件语义走 `ui/A11y.kt`（✗ 不自己造）
 *   · ✗ 不动挂载页（手机目录那条线）/ 不动权限页 / 不动引擎
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SandboxDirsScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    var tick by remember { mutableStateOf(0) }
    @Suppress("UNUSED_EXPRESSION") tick

    val me = PersonaStore.active()
    val meId = PersonaStore.activeId()
    val activeWs = runCatching { WorkspaceStore.byId(me?.workspaceId ?: 0L) }.getOrNull()
        ?: runCatching { WorkspaceStore.byId(WorkspaceStore.ensureDefault(ctx)) }.getOrNull()
    val activeId = activeWs?.id ?: 0L

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar("沙盒（工作区 · 可写目录）", onBack)
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            Text(
                "沙盒按工作区相互隔离。此处仅列出允许写入沙盒的白名单目录；" +
                    "未在名单内的路径无法在沙盒中写入，尝试写入将明确报错。",
                style = Neph.type.body, color = Neph.colors.primary,
            )

            // ---------------- 当前沙盒 ----------------
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                    Text(
                        "当前沙盒：#$activeId " + (activeWs?.name ?: "（未定）") +
                            "　·　人格：" + (me?.name ?: "?"),
                        style = Neph.type.bodyStrong,
                    )
                    if (activeWs != null) {
                        Text(activeWs.rootDir, style = Neph.type.label, color = Neph.colors.muted)
                        Text(
                            WorkspaceStore.writeListLine(activeWs.id) + "（其余沙盒目录 = 不进沙盒／不给写入口）",
                            style = Neph.type.label, color = Neph.colors.primary,
                        )
                    }
                    Text(
                        "沙盒根文件系统（/）不受此名单限制，沙盒内部的 apt 与 pip 等工具可正常使用。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }

            // ---------------- 新建 ----------------
            var newName by remember { mutableStateOf("") }
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    Text("新建沙盒（默认最小权限：只有它自己的目录可写）", style = Neph.type.bodyStrong)
                    Row(
                        Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedTextField(
                            value = newName, onValueChange = { newName = it },
                            modifier = Modifier.weight(1f),
                            label = { Text("新沙盒名字") }, singleLine = true,
                        )
                        TextButton(
                            modifier = Modifier.a11yRoleButton(),
                            onClick = {
                                if (newName.isNotBlank()) {
                                    val id = WorkspaceStore.create(newName.trim(), true, ctx)
                                    WorkspaceStore.syncWritePerms(activeId)
                                    newName = ""
                                    @Suppress("UNUSED_EXPRESSION") id
                                    tick++
                                }
                            },
                        ) { Text("新建") }
                    }
                }
            }

            HorizontalDivider()
            NephSectionHeader("全部沙盒（${WorkspaceStore.list().size} 套）")

            // ---------------- 每套一行 ----------------
            WorkspaceStore.list().forEach { w ->
                val isActive = w.id == activeId
                val writable = WorkspaceStore.writeDirsOf(w.id).toSet()
                GlassCard(
                    Modifier.fillMaxWidth(),
                    color = if (isActive) MaterialTheme.colorScheme.surfaceVariant
                    else MaterialTheme.colorScheme.surface,
                ) {
                    Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Column(Modifier.weight(1f)) {
                                Text(
                                    "#${w.id} ${w.name}" + (if (isActive) "　当前" else ""),
                                    style = Neph.type.bodyStrong,
                                )
                                Text(w.rootDir, style = Neph.type.label, color = Neph.colors.muted)
                            }
                            TextButton(
                                modifier = Modifier.a11yRoleButton(if (isActive) "已是当前" else null),
                                enabled = !isActive,
                                onClick = {
                                    PersonaStore.setWorkspace(meId, w.id)
                                    runCatching { WorkspaceStore.syncWritePerms(w.id); top.nephari.tools.ExecTool.activeWorkspaceId() }
                                    ChatUiState.bump()
                                    tick++
                                },
                            ) { Text(if (isActive) "当前" else "设为当前") }
                        }

                        HorizontalDivider()
                        // —— 可写目录白名单 ——
                        Text("可写目录（白名单 · 只列允许写进沙盒的）", style = Neph.type.caption)
                        val own = w.rootDir.trimEnd('/')
                        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                            Text("· $own（自身目录 · 固定）", Modifier.weight(1f), style = Neph.type.label)
                        }
                        WorkspaceStore.explicitWriteDirs(w.id).forEach { p ->
                            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                Text("· $p", Modifier.weight(1f), style = Neph.type.body)
                                TextButton(
                                    modifier = Modifier.a11yButton("取消可写", p),
                                    onClick = { WorkspaceStore.removeWriteDir(w.id, p); tick++ },
                                ) { Text("取消可写") }
                            }
                        }
                        // —— 可加：其它已知沙盒目录（勾上 = 允许写；默认全不勾 = 只读）——
                        val others = WorkspaceStore.knownDirs().filter { it.second.trimEnd('/') != own }
                        if (others.isNotEmpty()) {
                            Text("其它沙盒目录（不勾 = 不进沙盒）：", style = Neph.type.label, color = Neph.colors.muted)
                            others.forEach { (oid, p) ->
                                val on = writable.contains(p.trimEnd('/'))
                                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                                    Text("· #$oid $p", Modifier.weight(1f), style = Neph.type.body)
                                    TextButton(
                                        modifier = Modifier.a11yButton(if (on) "取消可写" else "允许写", p),
                                        onClick = {
                                            if (on) WorkspaceStore.removeWriteDir(w.id, p) else WorkspaceStore.addWriteDir(w.id, p)
                                            tick++
                                        },
                                    ) { Text(if (on) "只读" else "允许写") }
                                }
                            }
                        }

                        HorizontalDivider()
                        Row(
                            Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            var rn by remember { mutableStateOf("") }
                            OutlinedTextField(
                                value = rn, onValueChange = { rn = it },
                                modifier = Modifier.weight(1f),
                                label = { Text("改名为") }, singleLine = true,
                            )
                            TextButton(
                                modifier = Modifier.a11yRoleButton(),
                                onClick = { if (rn.isNotBlank()) { WorkspaceStore.rename(w.id, rn.trim()); rn = ""; tick++ } },
                            ) { Text("改名") }
                            val inUse = runCatching { WorkspaceStore.personasUsing(w.id).isNotEmpty() }.getOrDefault(false)
                            TextButton(
                                modifier = Modifier.a11yButton("删除沙盒", if (inUse) "使用中，不能删" else null),
                                enabled = !inUse,
                                onClick = {
                                    val root = WorkspaceStore.rootOf(w.id)
                                    WorkspaceStore.delete(w.id)
                                    runCatching { root?.deleteRecursively() }
                                    tick++
                                },
                            ) { Text(if (inUse) "使用中" else "删除") }
                        }
                    }
                }
            }

            Text(
                "说明：仅白名单目录具备沙盒写入权限；未授权目录的写入操作均会明确报错。新建目录默认遵循最小权限原则，配置随备份同步。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }
}
