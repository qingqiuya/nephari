package top.nephari.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Add
import androidx.compose.material.icons.filled.Clear
import androidx.compose.material.icons.filled.MoreVert
import androidx.compose.material3.*
import top.nephari.ui.NephTextField as OutlinedTextField
import top.nephari.ui.NephButton as Button
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import top.nephari.ui.NephAlertDialog as AlertDialog
import top.nephari.ui.NephDropdownMenu as DropdownMenu
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.nephari.data.PersonaStore
import top.nephari.data.SkillFs
import top.nephari.data.SkillRepo

/**
 * ★★ r234（乙-45 · A5）技能库 → ★★ **r293（P1 · 目录版）**。
 *
 *   · 技能 = **一个目录 ＋ `SKILL.md`**（frontmatter name/description ＋ 正文 = 指令）
 *   · ★ **按人格开关**（挂到「人格」上 · **默认关**）：行尾开关 = 当前人格是否启用
 *   · ★ **导入**：zip / 链接（校验有 SKILL.md 且有 name/description，否则**如实拒**）
 *   · ★ **双入口保留**：本页 CRUD ＋ 聊天输入栏「技能」⇒ 把正文插进输入框（老路）
 *   · ★ 模型侧：system 里只列「名 ＋ 描述」，按需调 `use_skill` 取正文（见 `tools/SkillUse.kt`）
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun SkillsScreen(
    onBack: () -> Unit,
) {
    val ctx = LocalContext.current.applicationContext
    SkillRepo.init(ctx)
    var tick by remember { mutableStateOf(0) }
    val list = remember(tick) { SkillRepo.list() }
    val personaId = remember(tick) { runCatching { PersonaStore.activeId() }.getOrDefault(0L) }
    val personaName = remember(tick) { runCatching { PersonaStore.active()?.name ?: "默认人格" }.getOrDefault("默认人格") }
    val enabled = remember(tick) { runCatching { PersonaStore.enabledSkillDirs(personaId).toSet() }.getOrDefault(emptySet()) }

    var editing by remember { mutableStateOf<EditDraft?>(null) }
    var menuFor by remember { mutableStateOf<Long?>(null) }
    var showImport by remember { mutableStateOf(false) }
    var linkDialog by remember { mutableStateOf(false) }
    var msg by remember { mutableStateOf<String?>(null) }
    // ★★ 2026-11-27：按「名 / 描述 / 正文」搜索（外部有，我们也该有）—— 技能多了以后翻列表找到眼花
    var query by remember { mutableStateOf("") }
    val shown = remember(list, query) {
        val q = query.trim()
        if (q.isBlank()) list
        else list.filter {
            it.name.contains(q, true) || it.description.contains(q, true) ||
                it.body.contains(q, true) || it.dirName.contains(q, true)
        }
    }
    val scope = rememberCoroutineScope()

    val pickZip = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) scope.launch {
            msg = withContext(Dispatchers.IO) {
                val bytes = runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
                if (bytes == null) "导入失败：读不到选中的文件"
                else when (val r = SkillFs.importZip(ctx, bytes)) {
                    is SkillFs.ImportResult.Ok -> "导入成功：${r.names.joinToString("、")}"
                    is SkillFs.ImportResult.Partial -> "导入 ${r.names.joinToString("、")}；跳过 ${r.skipped.size} 个（${r.skipped.joinToString("；")}）"
                    is SkillFs.ImportResult.Fail -> "导入被拒：${r.reason}"
                }
            }
            tick++
        }
    }

    Scaffold(
        topBar = {
            NephTopBar(
                title = "技能库",
                subtitle = "${list.size} 条 · 当前人格：$personaName",
                onBack = onBack,
                actions = {
                    IconButton(onClick = { showImport = true }) {
                        Icon(IcDownload, contentDescription = "导入技能（zip / 链接）")
                    }
                    IconButton(onClick = { editing = EditDraft(0L, "", "", "", "", "") }) {
                        Icon(Icons.Default.Add, contentDescription = "新建技能")
                    }
                },
            )
        },
    ) { pad ->
        Column(Modifier.fillMaxSize().padding(pad)) {
            // 说明使用 label，不能把三行必读信息压成 10sp 徽标字阶。
            Text(
                "· 每个技能包含名称、描述与指令正文\n" +
                    "· 右侧开关可将技能分配给当前人格「$personaName」（默认关闭；开启后模型方可使用）\n" +
                    "· 聊天输入栏点击「技能」可将指令正文插入输入框",
                Modifier.padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space2),
                style = Neph.type.label,
                color = Neph.colors.muted,
            )
            OutlinedTextField(
                value = query, onValueChange = { query = it },
                label = { Text("搜索技能（名 / 描述 / 正文）", style = Neph.type.label) },
                textStyle = Neph.type.body,
                singleLine = true,
                trailingIcon = if (query.isBlank()) null else {
                    { IconButton(onClick = { query = "" }) { Icon(Icons.Default.Clear, contentDescription = "清空搜索") } }
                },
                modifier = Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space1),
            )
            msg?.let {
                Text(
                    it,
                    Modifier.padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space1),
                    style = Neph.type.label,
                    color = Neph.colors.primary,
                )
            }
            if (list.isEmpty()) {
                EmptyState(
                    icon = IcBulb,
                    title = "还没有技能",
                    description = "点右上角 ＋ 新建，或点 ⤓ 导入（zip / 链接）。",
                )
            }
            if (list.isNotEmpty() && shown.isEmpty()) {
                EmptyState(
                    icon = IcBulb,
                    title = "没有匹配「$query」的技能",
                    description = "共 ${list.size} 条",
                )
            }
            LazyColumn(Modifier.fillMaxSize()) {
                items(shown, key = { it.id }) { s ->
                    val on = s.dirName.isNotBlank() && s.dirName in enabled
                    SkillRow(
                        skill = s,
                        enabled = on,
                        onToggle = { v -> SkillRepo.setEnabled(personaId, s.dirName, v); tick++ },
                        onEdit = {
                            editing = EditDraft(s.id, s.name, s.icon, s.description, s.body, s.extra)
                        },
                        menuFor = menuFor == s.id,
                        onMenu = { menuFor = s.id },
                        onDismissMenu = { menuFor = null },
                        onAction = { act ->
                            menuFor = null
                            when (act) {
                                SkillAct.EDIT -> editing = EditDraft(s.id, s.name, s.icon, s.description, s.body, s.extra)
                                SkillAct.DUPLICATE -> SkillRepo.duplicate(s.id)
                                SkillAct.UP -> SkillRepo.move(s.id, -1)
                                SkillAct.DOWN -> SkillRepo.move(s.id, +1)
                                SkillAct.DELETE -> SkillRepo.delete(s.id)
                            }
                            tick++
                        },
                    )
                    HorizontalDivider(color = Neph.colors.outline)
                }
            }
        }
    }

    if (showImport) {
        AlertDialog(
            onDismissRequest = { showImport = false },
            title = { Text("导入技能") },
            text = {
                Column {
                    Text(
                        "导入前将校验包内是否包含有效的 SKILL.md 及名称、描述字段，不合规将拒绝导入。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    Spacer(Modifier.height(Neph.spacing.space3))
                    Button(onClick = { showImport = false; pickZip.launch(arrayOf("*/*")) }, modifier = Modifier.fillMaxWidth()) {
                        Text("📦 从 zip 文件导入（选包）")
                    }
                    Spacer(Modifier.height(Neph.spacing.space2))
                    OutlinedButton(onClick = { showImport = false; linkDialog = true }, modifier = Modifier.fillMaxWidth()) {
                        Text("🔗 从链接导入（GitHub 目录 / SKILL.md / .zip）")
                    }
                }
            },
            confirmButton = { TextButton(onClick = { showImport = false }) { Text("取消") } },
        )
    }

    if (linkDialog) {
        var url by remember { mutableStateOf("") }
        var busy by remember { mutableStateOf(false) }
        AlertDialog(
            onDismissRequest = { if (!busy) linkDialog = false },
            title = { Text("从链接导入技能") },
            text = {
                Column {
                    Text(
                        "支持：GitHub 仓库/目录链接、SKILL.md 直链、.zip 直链。\n" +
                            "例：https://github.com/owner/repo/tree/main/skills/foo",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    Spacer(Modifier.height(Neph.spacing.space2))
                    OutlinedTextField(
                        value = url, onValueChange = { url = it },
                        label = { Text("链接") }, singleLine = true,
                        keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done),
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            },
            confirmButton = {
                TextButton(enabled = url.isNotBlank() && !busy, onClick = {
                    busy = true
                    scope.launch {
                        msg = withContext(Dispatchers.IO) {
                            when (val r = SkillFs.importLink(ctx, url)) {
                                is SkillFs.ImportResult.Ok -> "导入成功：${r.names.joinToString("、")}"
                                is SkillFs.ImportResult.Partial -> "导入 ${r.names.joinToString("、")}；跳过 ${r.skipped.size} 个（${r.skipped.joinToString("；")}）"
                                is SkillFs.ImportResult.Fail -> "导入被拒：${r.reason}"
                            }
                        }
                        busy = false; linkDialog = false; tick++
                    }
                }) { Text(if (busy) "导入中…" else "导入") }
            },
            dismissButton = { TextButton(enabled = !busy, onClick = { linkDialog = false }) { Text("取消") } },
        )
    }

    editing?.let { d ->
        SkillEditDialog(
            draft = d,
            onDismiss = { editing = null },
            onSave = { name, icon, desc, body, extra ->
                val saved = runCatching {
                    if (d.id == 0L) SkillRepo.create(name, icon, desc, body, extra) > 0L
                    else SkillRepo.update(d.id, name, icon, desc, body, extra) == 1
                }.getOrDefault(false)
                if (saved) { editing = null; tick++ }
                saved
            },
        )
    }
}

/** 技能行菜单动作（从行内 ▾ 派发） */
private enum class SkillAct { EDIT, DUPLICATE, UP, DOWN, DELETE }

/**
 * ★ 技能行：图标块 ＋ 名称/描述/正文预览 ＋ 开关/菜单。
 *
 * 层级：名称 bodyStrong 为主体 → 描述 caption 次之 → 正文预览 footnote 静默（可省）。
 * 行底不用卡片：直接铺 surface 由分隔线切分，一屏能扫过更多条。
 */
@Composable
private fun SkillRow(
    skill: SkillRepo.Skill,
    enabled: Boolean,
    onToggle: (Boolean) -> Unit,
    onEdit: () -> Unit,
    menuFor: Boolean,
    onMenu: () -> Unit,
    onDismissMenu: () -> Unit,
    onAction: (SkillAct) -> Unit,
) {
    Row(
        Modifier.fillMaxWidth()
            .clickable { onEdit() }
            .padding(
                start = Neph.spacing.space4,
                end = Neph.spacing.space1,
                top = Neph.spacing.space3,
                bottom = Neph.spacing.space3,
            ),
        verticalAlignment = Alignment.Top,
    ) {
        // 图标块：有 emoji 用 emoji，否则退到圆点 —— 固定 28dp 保证左侧对齐线
        Box(
            Modifier.size(28.dp).background(Neph.colors.primaryContainer, MaterialTheme.shapes.extraSmall),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                skill.icon.ifBlank { "•" },
                style = Neph.type.body,
                color = Neph.colors.primary,
                maxLines = 1,
            )
        }
        Spacer(Modifier.width(Neph.spacing.space3))
        Column(Modifier.weight(1f)) {
            Text(
                skill.name,
                style = Neph.type.bodyStrong,
                color = Neph.colors.text,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            if (skill.description.isNotBlank()) {
                Text(
                    skill.description,
                    style = Neph.type.caption,
                    color = Neph.colors.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            val preview = skill.body.replace('\n', ' ').take(60)
            if (preview.isNotBlank()) {
                Text(
                    preview,
                    style = Neph.type.caption,
                    color = Neph.colors.muted,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(top = Neph.spacing.space1),
                )
            }
            Text(
                "目录：${skill.dirName.ifBlank { "(未物化)" }}" + if (skill.extra.isNotBlank()) " ｜ 附加参数：${skill.extra.take(20)}" else "",
                style = Neph.type.label,
                color = Neph.colors.muted,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            Switch(
                checked = enabled,
                enabled = skill.dirName.isNotBlank(),
                onCheckedChange = onToggle,
                modifier = Modifier.a11ySwitch("给当前人格启用技能 ${skill.name}", enabled),
            )
            Box {
                IconButton(onClick = onMenu) {
                    Icon(Icons.Default.MoreVert, contentDescription = "更多")
                }
                DropdownMenu(expanded = menuFor, onDismissRequest = onDismissMenu) {
                    MenuEntry("编辑") { onAction(SkillAct.EDIT) }
                    MenuEntry("复制") { onAction(SkillAct.DUPLICATE) }
                    MenuEntry("上移") { onAction(SkillAct.UP) }
                    MenuEntry("下移") { onAction(SkillAct.DOWN) }
                    MenuEntry("删除") { onAction(SkillAct.DELETE) }
                }
            }
        }
    }
}

/** 菜单项（统一字阶） */
@Composable
private fun MenuEntry(text: String, onClick: () -> Unit) {
    DropdownMenuItem(
        text = { Text(text, style = Neph.type.body, color = Neph.colors.text) },
        onClick = onClick,
    )
}

/** 编辑草稿（id=0 ⇒ 新建） */
data class EditDraft(
    val id: Long,
    val name: String,
    val icon: String,
    val description: String,
    val body: String,
    val extra: String,
)

/**
 * ★ 技能编辑弹窗 —— 五个字段（名称 / 图标 / 描述 / 正文 / 附加参数）。
 *   ★ 明说口径：套用 = 把正文**插进输入框**（用户可改可撤）
 *   ★ 明说附加参数：套用时**追加在正文后**（空行分隔）
 */
@Composable
fun SkillEditDialog(
    draft: EditDraft,
    onDismiss: () -> Unit,
    onSave: (name: String, icon: String, desc: String, body: String, extra: String) -> Boolean,
) {
    var name by remember(draft) { mutableStateOf(draft.name) }
    var icon by remember(draft) { mutableStateOf(draft.icon) }
    var desc by remember(draft) { mutableStateOf(draft.description) }
    var body by remember(draft) { mutableStateOf(draft.body) }
    var extra by remember(draft) { mutableStateOf(draft.extra) }
    var saveFailed by remember(draft) { mutableStateOf(false) }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = {
            Column {
                Text(if (draft.id == 0L) "新建技能" else "编辑技能")
                if (saveFailed) Text("保存失败，请重试（草稿已保留）", style = Neph.type.label, color = MaterialTheme.colorScheme.error)
            }
        },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                Text(
                    "· 保存后将覆盖本地技能文件\n" +
                        "· 在聊天时套用技能，会将正文插入输入框，如有附加参数则追加在后",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                Spacer(Modifier.height(Neph.spacing.space2))
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("名称（= SKILL.md 的 name）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(Neph.spacing.space2))
                OutlinedTextField(
                    value = icon, onValueChange = { icon = it },
                    label = { Text("图标 / emoji") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(Neph.spacing.space2))
                OutlinedTextField(
                    value = desc, onValueChange = { desc = it },
                    label = { Text("描述（= SKILL.md 的 description，给模型看的一句话）") }, singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(Neph.spacing.space2))
                OutlinedTextField(
                    value = body, onValueChange = { body = it },
                    label = { Text("正文（提示词 / 指令）") },
                    minLines = 3, maxLines = 6,
                    modifier = Modifier.fillMaxWidth(),
                )
                Spacer(Modifier.height(Neph.spacing.space2))
                OutlinedTextField(
                    value = extra, onValueChange = { extra = it },
                    label = { Text("附加参数（可选，仅套用路径用；不进 SKILL.md）") },
                    minLines = 1, maxLines = 3,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            TextButton(
                enabled = name.isNotBlank() && body.isNotBlank(),
                onClick = { saveFailed = !onSave(name, icon, desc, body, extra) },
            ) { Text("保存") }
        },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}

/**
 * ★★ r234（乙-45 · A5）：**技能选择器**（聊天输入栏「技能」胶囊 ⇒ 弹这个）。
 *
 * 选中一条 ⇒ `onApply(技能)`（ChatScreen 把正文插进输入框）；底部可去「管理技能库」。
 */
@Composable
fun SkillPickerDialog(
    onDismiss: () -> Unit,
    onApply: (SkillRepo.Skill) -> Unit,
    onManage: () -> Unit,
) {
    SkillRepo.init(LocalContext.current.applicationContext)
    var tick by remember { mutableStateOf(0) }
    val list = remember(tick) { SkillRepo.list() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("技能 · ${list.size}", style = Neph.type.h2, color = Neph.colors.text) },
        text = {
            Column {
                Text(
                    "选择一条技能，将其指令正文插入当前输入框（可手动修改）",
                    style = Neph.type.label, color = Neph.colors.muted,
                )
                Spacer(Modifier.height(Neph.spacing.space2))
                if (list.isEmpty()) {
                    Text(
                        "还没有技能 —— 点下面「管理技能库」新建一条。",
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                }
                LazyColumn(Modifier.heightIn(max = 360.dp)) {
                    items(list, key = { it.id }) { s ->
                        Column(
                            Modifier.fillMaxWidth().clickable { onApply(s) }
                                .padding(vertical = Neph.spacing.space2, horizontal = Neph.spacing.space1),
                        ) {
                            Text("${s.icon.ifBlank { "•" }} ${s.name}", style = Neph.type.bodyStrong, color = Neph.colors.text, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            if (s.description.isNotBlank()) Text(s.description, style = Neph.type.label, color = Neph.colors.muted, maxLines = 1, overflow = TextOverflow.Ellipsis)
                            Text(
                                s.body.replace('\n', ' ').take(50),
                                style = Neph.type.footnote, maxLines = 1, overflow = TextOverflow.Ellipsis,
                                color = Neph.colors.faint,
                            )
                        }
                        HorizontalDivider()
                    }
                }
            }
        },
        confirmButton = { TextButton(onClick = { onManage() }) { Text("管理技能库") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("取消") } },
    )
}
