package top.nephari.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephAlertDialog as AlertDialog
import top.nephari.ui.NephButton as Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import top.nephari.ui.NephTextButton as TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.nephari.data.PersonaStore
import top.nephari.data.Workspace
import top.nephari.data.WorkspaceStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ★★ r274（P4）：**当前工作区的文件管理页**（聊天栏 ⋯ →「📁 工作区」打开）。
 *
 * 依据：作者 2026-09-29 16:17/16:41 定的口径 —— 文件塞进工作区、给模型回填沙盒路径 ⇒ 这里就是那个「工作区」的入口。
 *   · 列表：名 / 大小 / 时间 ＋ **沙盒路径**（`/work/xxx`）
 *   · 添加 / 删除（确认弹窗）/ 重命名 / 新建文件夹 / 导出到手机
 *   · 空目录提示
 *   · ★ **只动当前工作区自己的可写目录**（✗ 不越界到其它目录 / 只读底座）
 *   · 新控件语义走 `ui/A11y.kt`
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun WorkspaceScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()
    val snackbar = remember { SnackbarHostState() }
    var tick by remember { mutableStateOf(0) }

    val me = remember { runCatching { PersonaStore.active() }.getOrNull() }
    val ws: Workspace? = remember(tick) {
        runCatching {
            WorkspaceStore.byId(me?.workspaceId ?: 0L)
                ?: WorkspaceStore.byId(WorkspaceStore.ensureDefault(ctx))
        }.getOrNull()
    }
    val wsId = ws?.id ?: 0L
    val root: File? = remember(wsId) {
        if (wsId > 0L) WorkspaceStore.rootOf(wsId)?.apply { mkdirs() } else null
    }

    val files = remember(root, tick) {
        root?.listFiles()?.sortedWith(compareBy({ !it.isDirectory }, { it.name.lowercase() })) ?: emptyList()
    }

    var renameTarget by remember { mutableStateOf<File?>(null) }
    var deleteTarget by remember { mutableStateOf<File?>(null) }
    var newFolder by remember { mutableStateOf(false) }

    // 添加文件（系统选择器 · 任意类型 · 可多选）⇒ 复制进当前工作区（重名不覆盖）
    val addPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNullOrEmpty() || root == null) return@rememberLauncherForActivityResult
        scope.launch {
            val notes = withContext(Dispatchers.IO) {
                val out = mutableListOf<String>()
                var ok = 0
                for (u in uris) {
                    val display = queryName(ctx, u) ?: "file_${System.currentTimeMillis()}"
                    val safe = uniqueName(root, display)
                    if (safe != display) out += "重名未覆盖，已加序号：$display → $safe"
                    val dst = File(root, safe)
                    val n = runCatching {
                        ctx.contentResolver.openInputStream(u)?.use { ins -> copyCapped(ins, dst, WORKSPACE_COPY_MAX) }
                    }.getOrNull()
                    if (n == null) out += "添加失败（文件超过 ${humanBytes(WORKSPACE_COPY_MAX)} 或读取出错）：$display" else ok++
                }
                out.add(0, "已添加 $ok 个文件")
                out
            }
            tick++
            snackbar.showSnackbar(notes.joinToString("\n"))
        }
    }

    // 导出到手机（SAF CreateDocument）
    var exportTarget by remember { mutableStateOf<File?>(null) }
    val exportPicker = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("*/*")) { uri ->
        val f = exportTarget
        exportTarget = null
        if (uri == null || f == null) return@rememberLauncherForActivityResult
        scope.launch {
            val msg = withContext(Dispatchers.IO) {
                runCatching {
                    ctx.contentResolver.openOutputStream(uri)?.use { out -> f.inputStream().use { it.copyTo(out) } }
                        ?: return@runCatching "打不开目标文件"
                    "已导出到手机：${f.name}"
                }.getOrElse { "导出失败：${it.message}" }
            }
            snackbar.showSnackbar(msg)
        }
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        snackbarHost = { SnackbarHost(snackbar) },
        topBar = {
            NephTopBar("工作区文件", onBack)
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
        ) {
            GlassCard(Modifier.fillMaxWidth()) {
                Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                    Text(
                        "工作区 #$wsId · ${ws?.name ?: "未命名"} · 人格：${me?.name ?: "未知"}",
                        style = Neph.type.bodyStrong,
                    )
                    Text(
                        "沙盒路径：$SANDBOX_WORK_DIR/（本工作区专属的可写目录）",
                        style = Neph.type.label, color = Neph.colors.primary,
                    )
                    Text(root?.absolutePath ?: "当前没有可用的工作区", style = Neph.type.label, color = Neph.colors.muted)
                }
            }

            FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                Button(onClick = { addPicker.launch(arrayOf("*/*")) }, enabled = root != null, modifier = Modifier.a11yButton("添加文件")) { Text("添加") }
                OutlinedButton(onClick = { newFolder = true }, enabled = root != null, modifier = Modifier.a11yButton("新建文件夹")) { Text("新建文件夹") }
            }

            HorizontalDivider()
            NephSectionHeader("文件（${files.size}）")

            if (files.isEmpty()) {
                EmptyState(IcBook, "工作区还是空的", "点「添加」放文件进来，或者新建一个文件夹。")
            } else {
                files.forEach { f ->
                    GlassCard(Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Text(
                                    if (f.isDirectory) "📁" else attachIconOf(attachKindOf(f.name)),
                                    style = Neph.type.h2, modifier = Modifier.a11yDecorative(),
                                )
                                Spacer(Modifier.width(Neph.spacing.space2))
                                Column(Modifier.weight(1f)) {
                                    Text(f.name, style = Neph.type.bodyStrong, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        (if (f.isDirectory) "${f.listFiles()?.size ?: 0} 项" else humanBytes(f.length())) +
                                            " · " + wsFmtTime(f.lastModified()),
                                        style = Neph.type.label, color = Neph.colors.muted,
                                    )
                                    Text("$SANDBOX_WORK_DIR/${f.name}", style = Neph.type.label, color = Neph.colors.primary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                                }
                            }
                            FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                                TextButton(onClick = { renameTarget = f }, modifier = Modifier.a11yButton("重命名", f.name)) { Text("重命名") }
                                if (!f.isDirectory) {
                                    TextButton(onClick = { exportTarget = f; exportPicker.launch(f.name) }, modifier = Modifier.a11yButton("导出到手机", f.name)) { Text("导出") }
                                }
                                TextButton(onClick = { deleteTarget = f }, modifier = Modifier.a11yButton("删除", f.name)) { Text("删除", color = Neph.colors.danger) }
                            }
                        }
                    }
                }
            }

            Text(
                "操作只作用于当前工作区自己的可写目录，不会碰其他目录或沙盒底层。删除文件夹时，里面的文件会一并删掉。",
                style = Neph.type.label, color = Neph.colors.muted,
            )
        }
    }

    // 删除（确认弹窗）
    deleteTarget?.let { f ->
        AlertDialog(
            onDismissRequest = { deleteTarget = null },
            title = { Text("删除", style = Neph.type.h1) },
            text = {
                Text("删除「${f.name}」" + (if (f.isDirectory && (f.listFiles()?.isNotEmpty() == true)) "（连同里面的内容）" else "") + "？删除后无法恢复。")
            },
            confirmButton = {
                TextButton(onClick = { runCatching { f.deleteRecursively() }; deleteTarget = null; tick++ }) {
                    Text("删除", color = Neph.colors.danger)
                }
            },
            dismissButton = { TextButton(onClick = { deleteTarget = null }) { Text("取消") } },
        )
    }

    // 重命名
    renameTarget?.let { f ->
        var name by remember(f) { mutableStateOf(f.name) }
        AlertDialog(
            onDismissRequest = { renameTarget = null },
            title = { Text("重命名", style = Neph.type.h1) },
            text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text("新名字") }) },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    val n = File(name).name
                    val dst = File(f.parentFile, n)
                    val ok = if (dst.exists()) false else runCatching { f.renameTo(dst) }.getOrDefault(false)
                    scope.launch { snackbar.showSnackbar(if (ok) "已重命名：$n" else "重命名失败（名称冲突或没有权限）") }
                    renameTarget = null; tick++
                }) { Text("保存") }
            },
            dismissButton = { TextButton(onClick = { renameTarget = null }) { Text("取消") } },
        )
    }

    // 新建文件夹
    if (newFolder) {
        var name by remember { mutableStateOf("新建文件夹") }
        AlertDialog(
            onDismissRequest = { newFolder = false },
            title = { Text("新建文件夹", style = Neph.type.h1) },
            text = { OutlinedTextField(value = name, onValueChange = { name = it }, singleLine = true, label = { Text("文件夹名") }) },
            confirmButton = {
                TextButton(enabled = name.isNotBlank(), onClick = {
                    val r = root
                    val safe = File(name).name
                    val ok = r != null && runCatching { File(r, safe).mkdirs() }.getOrDefault(false)
                    scope.launch { snackbar.showSnackbar(if (ok) "已新建文件夹：$safe" else "新建文件夹失败（名称冲突或没有权限）") }
                    newFolder = false; tick++
                }) { Text("新建") }
            },
            dismissButton = { TextButton(onClick = { newFolder = false }) { Text("取消") } },
        )
    }
}

/** 文件管理页「添加」的单文件上限（防未知大小时的无限拷贝；✗ 与消息附件三档无关） */
private const val WORKSPACE_COPY_MAX = 200L * 1024 * 1024

private val wsTimeFmt = SimpleDateFormat("MM-dd HH:mm", Locale.getDefault())
private fun wsFmtTime(ms: Long): String = wsTimeFmt.format(Date(ms))
