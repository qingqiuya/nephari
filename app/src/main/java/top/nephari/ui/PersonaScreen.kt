package top.nephari.ui

import android.net.Uri
import top.nephari.Prefs
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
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
import top.nephari.ui.NephButton as Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import top.nephari.ui.NephOutlinedButton as OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import top.nephari.ui.NephTextButton as TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.nephari.backup.BackupManager
import top.nephari.data.CardWorldBook
import top.nephari.data.PersonaStore
import top.nephari.data.RpCard
import top.nephari.tools.deviceAllowed

/**
 * ★★ r218（乙-27 · 第 4 件）· **人格**页（人格管理 ＋ 头像可自定义）
 *
 * 依据：内部设计文档（人格 = 记忆/提示词/工作区/会话的容器）
 *   · 列表：每个人格一行（**头像** ＋ 名字 ＋ 当前标记）—— 头像用 [AvatarImage]（异步 ＋ 缓存）
 *   · 编辑：名字 / 提示词 / 模型（＋ 工作区只读展示）
 *   · ★ **头像可自定义**：SAF / 相册选图 ⇒ 存 **App 私有目录**（`files/personas/`，✗ 不上传）
 *       照 r210 用户档案头像那条做法；★ 选中的东西**必须是图片**才收（否则如实拒）
 *   · 改完 ⇒ `ChatUiState.bump()` ⇒ 聊天页头像**立刻生效**（判据⑨）
 *
 * ★ 本页只碰 `PersonaStore`（数据层原样），✗ 不动引擎 / 记忆 / 权限口径
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PersonaListPageScreen(onBack: () -> Unit) {
    val ctx = LocalContext.current.applicationContext
    var tick by remember { mutableStateOf(0) }
    fun refresh() { tick++ }
    // 正在编辑的人格（0 = 列表态）
    var editId by remember { mutableLongStateOf(0L) }
    var msg by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()

    // ★ 2026-12-05：角色卡（PNG tEXt / JSON）导入 —— 和 Backup 页同一个 importCard，
    //   只是把入口放到人格页（备份页那个保留给批量迁移）。
    val pickCard = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        scope.launch {
            val bytes = withContext(Dispatchers.IO) {
                runCatching { ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() } }.getOrNull()
            }
            if (bytes == null) {
                msg = "读不到这个文件（权限或格式不对）"
                return@launch
            }
            val r = withContext(Dispatchers.IO) {
                BackupManager.importCard(ctx, bytes, uri.lastPathSegment ?: "角色卡")
            }
            msg = if (r.ok) "已导入：${r.selfCheck}" else "导入失败：${r.error}"
            if (r.ok) {
                // 把新卡设成当前人格：回会话列表点「新会话」就能用它的开场白。
                PersonaStore.list().maxByOrNull { it.createdAt }?.let {
                    PersonaStore.setActive(it.id)
                    ChatUiState.bump()
                }
            }
            refresh()
        }
    }

    // ★ 头像选图（★ r275 走**相册** Photo Picker）：零特殊权限；选中后拷进私有目录（✗ 不上传）
    val pickAvatar = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia()) { uri: Uri? ->
        if (uri == null) return@rememberLauncherForActivityResult
        val id = editId
        if (id <= 0) return@rememberLauncherForActivityResult
        val path = PersonaStore.adoptAvatar(ctx, id, uri)
        if (path != null) {
            msg = "头像已更新（本地存储，未上传）"
            ChatUiState.bump()          // ★ 聊天页立刻换头像（判据⑨）
        } else {
            msg = "选取的不是有效图片，或文件无法读取"
        }
        refresh()
    }

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar(
                title = if (editId > 0) "人格 · 编辑" else "人格",
                onBack = {
                    if (editId > 0) { editId = 0; msg = ""; refresh() } else onBack()
                },
            )
        },
    ) { pad ->
        val personas = remember(tick) { PersonaStore.list() }
        if (editId > 0) {
            val p = remember(tick, editId) { PersonaStore.byId(editId) }
            if (p == null) { editId = 0 } else {
                var name by remember(p.id, tick) { mutableStateOf(p.name) }
                var prompt by remember(p.id, tick) { mutableStateOf(p.systemPrompt) }
                var model by remember(p.id, tick) { mutableStateOf(p.modelRef) }
                // ★★ 2026-12-05：人格级模型参数（留空 = 跟连接/模型级走）
                val eff = remember(p.id, tick) { PersonaStore.paramsOf(p) }
                var temperature by remember(p.id, tick) {
                    mutableStateOf(eff?.temperature?.toString().orEmpty())
                }
                var topP by remember(p.id, tick) { mutableStateOf(eff?.topP?.toString().orEmpty()) }
                var maxTokens by remember(p.id, tick) {
                    mutableStateOf(eff?.maxTokens?.toString().orEmpty())
                }
                // ★★ 2026-12-05：人格级正则替换（改了就存，不依赖下面那个总保存按钮）
                var regexes by remember(p.id, tick) {
                    mutableStateOf(PersonaStore.regexesOf(p))
                }
                fun saveRgx(list: List<top.nephari.data.PersonaRegex>) {
                    regexes = list
                    Prefs.setPersonaRegexes(p.id, top.nephari.data.RegexRules.toJson(list))
                    ChatUiState.bump()
                }
                var webOn by remember(p.id, tick) {
                    mutableStateOf(Prefs.personaFlag(p.id, "websearch"))
                }
                var mcpOn by remember(p.id, tick) {
                    mutableStateOf(Prefs.personaFlag(p.id, "mcp"))
                }
                var convSysOn by remember(p.id, tick) {
                    mutableStateOf(Prefs.personaFlag(p.id, "convsys"))
                }
                // ★★ 2026-12-06：**允许操作手机**（宿主域 host_* ＋ 点屏输入 ui_*）
                //   ★ 初始值用**生效值** [deviceAllowed]（角色卡没设过 ⇒ 关着显示，✗ 不是默认 true）
                //   ★ 是否是角色卡 ＋ 有没有显式设过，只用来决定要不要给那句灰字提示
                val deviceIsCard = remember(p.id, tick) { PersonaStore.isCardPersona(p.id) }
                val deviceExplicit = remember(p.id, tick) { Prefs.hasPersonaFlag(p.id, "device") }
                var deviceOn by remember(p.id, tick) { mutableStateOf(deviceAllowed(p.id)) }
                var rgxFind by remember(p.id) { mutableStateOf("") }
                var rgxReplace by remember(p.id) { mutableStateOf("") }
                var rgxUser by remember(p.id) { mutableStateOf(false) }
                var rgxSample by remember(p.id) { mutableStateOf("") }
                Column(
                    Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
                ) {
                    // ---------------- 头像 ----------------
                    GlassRow(color = MaterialTheme.colorScheme.surfaceVariant, shape = MaterialTheme.shapes.small, modifier = Modifier.fillMaxWidth()) {
                        Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                            Text("头像（本地选取，不上传）", style = Neph.type.bodyStrong)
                            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space4)) {
                                AvatarImage(
                                    PersonaStore.avatarPathOf(p).takeIf { it.isNotBlank() },
                                    p.name, 72.dp,
                                )
                                Column(verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                                    OutlinedButton(onClick = { pickAvatar.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }) {
                                        Text("从相册选一张（＋）", style = Neph.type.body)
                                    }
                                    if (PersonaStore.avatarPathOf(p).isNotBlank()) {
                                        TextButton(onClick = {
                                            PersonaStore.clearAvatar(ctx, p.id); msg = "已清除头像"; ChatUiState.bump(); refresh()
                                        }) { Text("清除", style = Neph.type.body) }
                                    }
                                }
                            }
                            Text(
                                "只存在本机 App 私有目录（files/personas/），不上传。\n" +
                                    "没有头像时聊天页用首字母占位（不空白）。",
                                style = Neph.type.label, color = Neph.colors.muted,
                            )
                        }
                    }

                    // ★ 2026-12-05：角色卡字段（只读摘要 + 清除；详细编辑先在卡里改再重导）
                    val rp = remember(tick, p.id) { RpCard.fromPersona(p) }
                    if (rp != null) {
                        GlassRow(
                            color = MaterialTheme.colorScheme.surfaceVariant,
                            shape = MaterialTheme.shapes.small,
                            modifier = Modifier.fillMaxWidth(),
                        ) {
                            Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                                Text("角色卡", style = Neph.type.bodyStrong)
                                // 卡里带了几条设定（只解一次；别在每次重组里重解一遍 JSON）
                                val bookCount = remember(tick, p.id) { CardWorldBook.countEntries(rp.characterBook) }
                                Text(
                                    buildList {
                                        add("开场白 " + if (rp.firstMes.isBlank()) "无" else "${rp.firstMes.length} 字")
                                        if (rp.alternateGreetings.isNotEmpty()) add("备选 ${rp.alternateGreetings.size} 条")
                                        add("示例 " + if (rp.mesExample.isBlank()) "无" else "${rp.mesExample.length} 字")
                                        add("后置 " + if (rp.postHistory.isBlank()) "无" else "${rp.postHistory.length} 字")
                                        if (bookCount > 0) add("卡内设定 $bookCount 条")
                                    }.joinToString(" ｜ "),
                                    style = Neph.type.label, color = Neph.colors.muted,
                                )
                                Text(
                                    "新会话会自动放开场白；示例与后置指令在每轮 system 里。",
                                    style = Neph.type.label, color = Neph.colors.muted,
                                )
                                // ★★ 2026-12-06：卡里带了设定 ⇒ 在这张卡自己的详情区补一个入口
                                //   （新导入的卡落库时已经自动挂好；这一行是给以前导进来的老卡补的，可重复点，重建条目）
                                if (bookCount > 0) {
                                    Text(
                                        "这张卡带了设定（$bookCount 条），还没挂成世界书就点下面这个。",
                                        style = Neph.type.label, color = Neph.colors.muted,
                                    )
                                    OutlinedButton(
                                        onClick = {
                                            scope.launch {
                                                val r = withContext(Dispatchers.IO) {
                                                    CardWorldBook.import(p.id, p.name, rp.characterBook)
                                                }
                                                msg = r.note
                                                refresh()
                                            }
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                    ) { Text("导入为世界书", style = Neph.type.body) }
                                }
                                TextButton(onClick = {
                                    PersonaStore.setExtras(p.id, RpCard.withoutCard(p.extras))
                                    msg = "已清除角色卡字段（其他 extras 保留）"
                                    refresh()
                                }) { Text("清除角色卡字段", style = Neph.type.body) }
                            }
                        }
                    }

                    OutlinedTextField(
                        value = name, onValueChange = { name = it },
                        label = { Text("人格名") }, singleLine = true, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = prompt, onValueChange = { prompt = it },
                        label = { Text("提示词（留空 = 用内置那份）") },
                        minLines = 3, maxLines = 10, modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = model, onValueChange = { model = it },
                        label = { Text("模型（留空 = 跟全局主模型）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    // ★★ 2026-12-05：人格级模型参数 —— 以前只在 extras 里保真存着，引擎没接
                    Row(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                        OutlinedTextField(
                            value = temperature, onValueChange = { temperature = it },
                            label = { Text("温度") }, singleLine = true,
                            supportingText = { Text("0～2，留空=默认", style = Neph.type.footnote) },
                            modifier = Modifier.weight(1f),
                        )
                        OutlinedTextField(
                            value = topP, onValueChange = { topP = it },
                            label = { Text("top_p") }, singleLine = true,
                            supportingText = { Text("0～1，留空=默认", style = Neph.type.footnote) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                    OutlinedTextField(
                        value = maxTokens, onValueChange = { maxTokens = it },
                        label = { Text("单次最大输出 token（留空 = 默认）") }, singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Text(
                        "这三个是这个**人格**的参数，优先级高于连接里的同名设置；" +
                            "从 RikkaHub 导入的人格会自动带出它原来的值。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                    // ★★ 2026-12-05：人格级能力开关（关掉 ⇒ 工具清单里根本不出现，模型看不到也就不会去调）
                    GlassRow(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                            Text("能力开关", style = Neph.type.bodyStrong)
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = webOn, onCheckedChange = {
                                    webOn = it; Prefs.setPersonaFlag(p.id, "websearch", it); ChatUiState.bump()
                                })
                                Text("联网搜索（web_search）", style = Neph.type.body)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = mcpOn, onCheckedChange = {
                                    mcpOn = it; Prefs.setPersonaFlag(p.id, "mcp", it); ChatUiState.bump()
                                })
                                Text("MCP 服务器工具（mcp__*）", style = Neph.type.body)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = convSysOn,
                                    onCheckedChange = {
                                        convSysOn = it; Prefs.setPersonaFlag(p.id, "convsys", it); ChatUiState.bump()
                                    },
                                )
                                Text("允许会话单独覆盖 system 提示词", style = Neph.type.body)
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(
                                    checked = deviceOn,
                                    onCheckedChange = {
                                        deviceOn = it; Prefs.setPersonaFlag(p.id, "device", it); ChatUiState.bump()
                                    },
                                )
                                Column {
                                    Text("允许操作手机", style = Neph.type.body)
                                    Text(
                                        "宿主域（装包 / 改设置 / 动手机文件）与点屏输入；关掉后只能在自己沙盒里折腾",
                                        style = Neph.type.label, color = Neph.colors.muted,
                                    )
                                    // ★ 角色卡且没显式设过 ⇒ 说清楚这是「默认不给」，不是用户自己关的
                                    if (deviceIsCard && !deviceExplicit) {
                                        Text(
                                            "这是角色卡，默认不给（要用就手动打开上面那把）",
                                            style = Neph.type.label, color = Neph.colors.muted,
                                        )
                                    }
                                }
                            }
                            Text(
                                "默认都开。关掉只会让这个人格看不到那些工具（其它人格不受影响）；" +
                                    "联网搜索还需要在「设置 → 搜索」里选一家源才真的能用。" +
                                    "\n「会话覆盖」关掉后，这条人格的所有会话都不吃会话级 system。" +
                                    "\n「允许操作手机」是唯一例外：**角色卡人格默认关**（一张别人做的卡不该能装包、删文件、点你的屏幕）。",
                                style = Neph.type.label, color = Neph.colors.muted,
                            )
                        }
                    }

                    // ★★ 2026-12-05：正则替换 —— 提示词管不住模型的习惯时，用它硬改
                    GlassRow(
                        color = MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(Modifier.padding(Neph.spacing.space3), verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                            Text("正则替换", style = Neph.type.bodyStrong)
                            Text(
                                "「只改显示」= 屏幕上改掉，复制/导出/模型下一轮仍是原文；" +
                                    "「改我发出去的内容」= 你打的字在发给模型前被替换（屏幕仍显示原文）。",
                                style = Neph.type.label, color = Neph.colors.muted,
                            )
                            if (regexes.isEmpty()) {
                                Text("还没有规则。", style = Neph.type.label, color = Neph.colors.faint)
                            }
                            regexes.forEachIndexed { idx, r ->
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                                ) {
                                    Column(Modifier.weight(1f)) {
                                        Text(
                                            (r.name.ifBlank { "规则 ${idx + 1}" }) + " · " +
                                                if (r.scope == top.nephari.data.PersonaRegex.Scope.USER_INPUT)
                                                    "改我发出去的内容" else "只改显示",
                                            style = Neph.type.label, color = Neph.colors.muted,
                                        )
                                        Text(
                                            r.find + "  →  " + (r.replace.ifBlank { "（删除）" }),
                                            style = Neph.type.body,
                                        )
                                        if (top.nephari.data.RegexRules.compile(r.find) == null) {
                                            Text("✗ 正则写错了，这条不会生效", style = Neph.type.label, color = Neph.colors.danger)
                                        }
                                    }
                                    Checkbox(
                                        checked = r.enabled,
                                        onCheckedChange = { on ->
                                            saveRgx(regexes.toMutableList().also { it[idx] = r.copy(enabled = on) })
                                        },
                                    )
                                    TextButton(onClick = {
                                        saveRgx(regexes.toMutableList().also { it.removeAt(idx) })
                                    }) { Text("删除", style = Neph.type.body) }
                                }
                            }
                            OutlinedTextField(
                                value = rgxFind, onValueChange = { rgxFind = it },
                                label = { Text("匹配（正则）") }, singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            OutlinedTextField(
                                value = rgxReplace, onValueChange = { rgxReplace = it },
                                label = { Text("替换成（留空 = 删掉匹配部分）") }, singleLine = true,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Checkbox(checked = rgxUser, onCheckedChange = { rgxUser = it })
                                Text(
                                    "改我发出去的内容（不勾 = 只改显示）",
                                    style = Neph.type.label, color = Neph.colors.muted,
                                )
                            }
                            Text(
                                "示例：匹配 `好的[，,]?\\s*我明白了[。.]?` 替换留空 ⇒ 模型的「好的，我明白了」直接被吃掉。",
                                style = Neph.type.footnote, color = Neph.colors.muted,
                            )
                            Button(
                                enabled = rgxFind.isNotBlank(),
                                onClick = {
                                    val bad = top.nephari.data.RegexRules.compile(rgxFind) == null
                                    if (bad) {
                                        msg = "这条正则编译不过（检查括号/转义），先别加"
                                    } else {
                                        saveRgx(
                                            regexes + top.nephari.data.PersonaRegex(
                                                name = "规则 ${regexes.size + 1}",
                                                find = rgxFind,
                                                replace = rgxReplace,
                                                scope = if (rgxUser) top.nephari.data.PersonaRegex.Scope.USER_INPUT
                                                else top.nephari.data.PersonaRegex.Scope.DISPLAY,
                                            ),
                                        )
                                        rgxFind = ""; rgxReplace = ""
                                        msg = "已加规则并保存"
                                    }
                                },
                                modifier = Modifier.fillMaxWidth(),
                            ) { Text("添加规则") }
                            OutlinedTextField(
                                value = rgxSample, onValueChange = { rgxSample = it },
                                label = { Text("试一下：填一段文字看改后效果（按「只改显示」那批算）") },
                                minLines = 2, maxLines = 4,
                                modifier = Modifier.fillMaxWidth(),
                            )
                            if (rgxSample.isNotBlank()) {
                                val out = top.nephari.data.RegexRules.test(
                                    regexes, rgxSample, top.nephari.data.PersonaRegex.Scope.DISPLAY,
                                ).second
                                Text("→ " + out.ifBlank { "（全被删光了）" }, style = Neph.type.body)
                            }
                        }
                    }

                    Text(
                        "工作区 #${p.workspaceId}（沙盒实例，本页不动它）｜ 创建于 ${MemoryUi.timeText(p.createdAt)}",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )

                    if (PersonaStore.activeId() != p.id) {
                        OutlinedButton(
                            onClick = {
                                PersonaStore.setActive(p.id)
                                ChatUiState.bump()
                                msg = "已设为当前人格；回会话列表点「新会话」就能用这张卡开场"
                                refresh()
                            },
                            modifier = Modifier.fillMaxWidth(),
                        ) { Text("设为当前人格") }
                    }

                    Button(
                        onClick = {
                            PersonaStore.rename(p.id, name)
                            PersonaStore.setPrompt(p.id, prompt)
                            PersonaStore.setModel(p.id, model)
                            // ★★ 2026-12-05：人格级参数（留空/非法 ⇒ 清掉，回落连接级）
                            Prefs.setPersonaParams(
                                p.id,
                                Prefs.ModelParams(
                                    temperature = temperature.trim().toDoubleOrNull(),
                                    topP = topP.trim().toDoubleOrNull(),
                                    maxTokens = maxTokens.trim().toIntOrNull(),
                                ),
                            )
                            ChatUiState.bump()
                            msg = "已保存"
                            Toast.makeText(ctx, "人格已保存", Toast.LENGTH_SHORT).show()
                            refresh()
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("保存") }

                    TextButton(
                        onClick = {
                            val who = PersonaStore.byId(p.id)?.name ?: "#${p.id}"
                            if (PersonaStore.activeId() == p.id) {
                                msg = "无法删除当前正在使用的人格，请先切换"
                            } else {
                                PersonaStore.delete(p.id)
                                ChatUiState.bump()
                                msg = "已删除：$who"
                                editId = 0
                                refresh()
                            }
                        },
                        modifier = Modifier.fillMaxWidth(),
                    ) { Text("删除这个人格", style = Neph.type.body, color = Neph.colors.danger) }

                    if (msg.isNotEmpty()) {
                        Text(msg, style = Neph.type.label, color = Neph.colors.primary)
                    }
                    Text(
                        "此处仅修改人格自身属性（名称、提示词、模型、头像）；关联的记忆与会话归属保持不变。",
                        style = Neph.type.label, color = Neph.colors.muted,
                    )
                }
            }
        } else {
            Column(
                Modifier.fillMaxSize().padding(pad).padding(Neph.spacing.space4).verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                Text(
                    "人格决定「谁在跟你说话」：提示词、默认模型、记忆和会话都挂在人格下面，点一行就能改。",
                    style = Neph.type.body, color = Neph.colors.muted,
                )
                OutlinedButton(
                    onClick = { pickCard.launch(arrayOf("image/png", "application/json")) },
                    modifier = Modifier.fillMaxWidth(),
                ) { Text("导入角色卡（PNG / JSON）") }
                Text(
                    "角色卡里带的开场白、对话示例和后置指令会一起导入。",
                    style = Neph.type.footnote, color = Neph.colors.muted,
                )
                if (personas.isEmpty()) {
                    EmptyState(
                        icon = IcBulb,
                        title = "还没有人格",
                        description = "在下面起个名字新建一个 —— 它自带一套工作区。",
                    )
                }
                personas.forEach { p ->
                    val active = p.id == PersonaStore.activeId()
                    GlassRow(
                        color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surfaceVariant,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier.fillMaxWidth().clickable { editId = p.id; msg = "" },
                    ) {
                        Row(
                            Modifier.padding(Neph.spacing.space3),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
                        ) {
                            AvatarImage(
                                PersonaStore.avatarPathOf(p).takeIf { it.isNotBlank() },
                                p.name, 40.dp,
                            )
                            Column(
                                Modifier.weight(1f),
                                verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                                ) {
                                    Text(p.name, style = Neph.type.bodyStrong, color = Neph.colors.text)
                                    if (active) NephStatusPill("当前", NephTone.OK)
                                }
                                FlowRow(
                                    horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                                    verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                                ) {
                                    NephStatusPill(
                                        p.modelRef.ifBlank { "跟全局模型" },
                                        if (p.modelRef.isBlank()) NephTone.IDLE else NephTone.INFO,
                                    )
                                    NephStatusPill(
                                        if (p.systemPrompt.isBlank()) "内置提示词" else "提示词 ${p.systemPrompt.length} 字",
                                        NephTone.IDLE,
                                    )
                                }
                            }
                            Icon(IcChevronRight, contentDescription = null, tint = Neph.colors.muted, modifier = Modifier.width(20.dp).a11yDecorative())
                        }
                    }
                }
                HorizontalDivider(Modifier.padding(vertical = Neph.spacing.space2))
                // 新建（原 create：每人格默认自带一套工作区）
                var newName by remember { mutableStateOf("") }
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    OutlinedTextField(
                        value = newName, onValueChange = { newName = it },
                        label = { Text("给新人格起个名字") }, singleLine = true, modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.width(8.dp))
                    Button(onClick = {
                        val n = newName.trim()
                        if (n.isNotBlank()) {
                            val id = PersonaStore.create(n)
                            newName = ""
                            msg = "已建：$n（#${id}）"
                            refresh()
                        }
                    }) { Text("新建") }
                }
                if (msg.isNotEmpty()) Text(msg, style = Neph.type.label, color = Neph.colors.primary)
            }
        }
    }
}
