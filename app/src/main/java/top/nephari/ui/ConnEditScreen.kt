package top.nephari.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import top.nephari.auth.ChatGptAuth
import top.nephari.data.Connection
import top.nephari.data.ModelStore
import top.nephari.data.VENDOR_PRESETS
import top.nephari.data.presetOf
import top.nephari.ui.NephAlertDialog as AlertDialog
import top.nephari.ui.NephTextButton as TextButton
import top.nephari.ui.NephTextField as OutlinedTextField

/**
 * 连接（模型服务商）**全屏三卡编辑页** —— 2026-12-06 重构（原 `ConnEditorDialog` 的小弹窗撑不住）。
 *
 * 形态：父页（[ModelPoolScreen] / [MediaProviderScreen]）在 `editing != null || adding` 时**直接切整页**，
 *   ✗ 不再往弹窗里塞十几个输入框（小窗 + 键盘 = 字段被挤成一条缝）。
 *
 * 三张卡：
 *   ① 基础连接与预置服务商 —— 名称 / 预置胶囊 / Base URL / 供应商 / API 路径 / 启用开关
 *   ② 认证与密钥安全保险柜 —— ChatGPT 登录态（重新登录、退出）或 API Key（👁 明文）＋ 备用密钥轮换池
 *   ③ 高级网络通道与账户余额 —— 单连接代理 / 自定义请求头 / 回传思考过程 / 余额接口与实时测试
 *
 * ★ 底线（一条都不许破）：
 *   · key 走密码框，默认掩码，👁 只在本页内明文，退出页面即回掩码（state 随 initial.id 重建）；
 *   · key 留空 = 不改动已存的；备用密钥仍存保险柜 `conn_<id>_k2..kn`；
 *   · 存储接口原样：`ModelStore.upsertConnection / setExtraKeys / newConnectionId / fetchBalance`，
 *     登录态走 `ChatGptAuth.statusLine / logout`。
 */
@Composable
internal fun ConnEditScreen(
    initial: Connection?,
    onDismiss: () -> Unit,
    onNotice: (String) -> Unit,
    onDone: () -> Unit,
    /** ★★ r318：ChatGPT 登录的连接 ⇒「重新登录」（交给池页那个登录对话框处理） */
    onRelogin: (String) -> Unit = {},
    /** ★★ 2026-12-05 媒体页：新增时预填的 API 路径（空 = 老行为） */
    defaultApiPath: String = "",
    /** ★★ 2026-12-05 媒体页：多一段「这条连接是给图/视频用的」说明（标签也跟着变） */
    mediaHint: Boolean = false,
) {
    val scope = rememberCoroutineScope()

    // ★ 已保存的形态（保存后原地更新 ⇒ 新建的连接再点一次保存不会又建一条）
    var base by remember(initial?.id) { mutableStateOf(initial) }
    val isNew = base == null
    val isChatGpt = base?.authKind == ChatGptAuth.KIND

    var name by remember(initial?.id) { mutableStateOf(initial?.name ?: "") }
    var baseUrl by remember(initial?.id) { mutableStateOf(initial?.baseUrl ?: "") }
    var key by remember(initial?.id) { mutableStateOf("") }
    var vendor by remember(initial?.id) { mutableStateOf(initial?.vendor ?: "") }
    var apiPath by remember(initial?.id) { mutableStateOf(initial?.apiPath ?: defaultApiPath) }
    var enabled by remember(initial?.id) { mutableStateOf(initial?.enabled ?: true) }
    var sendReasoning by remember(initial?.id) { mutableStateOf(initial?.sendReasoning ?: false) }
    var fetchBalance by remember(initial?.id) { mutableStateOf(initial?.fetchBalance ?: false) }
    var balancePath by remember(initial?.id) { mutableStateOf(initial?.balancePath ?: "") }
    var balanceJsonPath by remember(initial?.id) { mutableStateOf(initial?.balanceJsonPath ?: "") }
    // ★★ 2026-10-17（B12）：连接级代理 + 自定义请求头
    var proxy by remember(initial?.id) { mutableStateOf(initial?.proxy ?: "") }
    var headers by remember(initial?.id) { mutableStateOf(initial?.headers ?: "") }
    var showKey by remember(initial?.id) { mutableStateOf(false) }
    // ★★ 2026-10-17（A6）：备用密钥（一行一个；存在保险柜 conn_<id>_k2..）
    var extraKeys by remember(initial?.id) {
        mutableStateOf(
            runCatching {
                val c = initial ?: return@runCatching ""
                (2..c.keyCount.coerceAtLeast(1)).mapNotNull { i ->
                    top.nephari.security.SecretStore.get(
                        top.nephari.security.SecretStore.connKey(c.id) + "_k" + i
                    ).takeIf { it.isNotBlank() }
                }.joinToString("\n")
            }.getOrDefault("")
        )
    }

    var balance by remember(initial?.id) { mutableStateOf<String?>(null) }
    var balanceBusy by remember(initial?.id) { mutableStateOf(false) }
    var pageNote by remember(initial?.id) { mutableStateOf("") }
    var askDiscard by remember { mutableStateOf(false) }
    var askDelete by remember { mutableStateOf(false) }

    fun current() = ConnDraft(
        name = name.trim(), baseUrl = baseUrl.trim(), vendor = vendor.trim(), apiPath = apiPath.trim(),
        enabled = enabled, sendReasoning = sendReasoning, fetchBalance = fetchBalance,
        balancePath = balancePath.trim(), balanceJsonPath = balanceJsonPath.trim(),
        proxy = proxy.trim(), headers = headers.trim(), extraKeys = extraKeys.trim(), key = key,
    )
    var baseline by remember(initial?.id) { mutableStateOf(current()) }

    val dirty = current() != baseline
    val canSave = name.isNotBlank() && baseUrl.isNotBlank()
    val whyNot = when {
        canSave -> null
        name.isBlank() && baseUrl.isBlank() -> "还差：连接名称与 API Base Url"
        name.isBlank() -> "还差：连接名称"
        else -> "还差：API Base Url"
    }

    /** 保存（不退出）。返回是否成功；失败原因进 pageNote。 */
    fun persist(): Boolean {
        if (!canSave) { pageNote = whyNot ?: ""; return false }
        val prev = base
        val id = prev?.id ?: ModelStore.newConnectionId()
        val c = if (isChatGpt && prev != null) {
            // ★★ r318：ChatGPT 登录的连接 —— 这里只改名字/开关/网络；
            //   认证方式与接入点不由本页改（改不了，也没必要改）
            prev.copy(name = name.trim(), enabled = enabled, proxy = proxy.trim(), headers = headers.trim())
        } else {
            Connection(
                id = id, name = name.trim(),
                baseUrl = baseUrl.trim().trimEnd('/'), apiKey = key.ifBlank { prev?.apiKey ?: "" },
                models = prev?.models ?: emptyList(), vendor = vendor.trim(),
                enabled = enabled, apiPath = apiPath.trim(),
                sendReasoning = sendReasoning, fetchBalance = fetchBalance,
                balancePath = balancePath.trim(), balanceJsonPath = balanceJsonPath.trim(),
                // ★ r318：老连接（空串）语义不变；新加的普通连接也走默认
                authKind = prev?.authKind ?: "",
                authAccount = prev?.authAccount ?: "",
                proxy = proxy.trim(), headers = headers.trim(),
            )
        }
        val extras = extraKeys.split('\n').map { it.trim() }.filter { it.isNotBlank() }
        val saved = c.copy(keyCount = extras.size + 1)
        ModelStore.upsertConnection(saved)
        runCatching { ModelStore.setExtraKeys(saved, extras) }
        base = saved
        key = ""
        showKey = false
        baseline = current()
        pageNote = ""
        onNotice(
            "已保存「${saved.name}」" +
                (if (extras.isEmpty()) "" else " · ${extras.size + 1} 把密钥轮换中")
        )
        return true
    }

    fun requestExit() { if (dirty) askDiscard = true else onDismiss() }
    BackHandler(onBack = { requestExit() })

    Scaffold(
        modifier = Modifier.fillMaxSize().imePadding(),
        topBar = {
            NephTopBar(
                title = if (isNew) "新增模型服务商连接" else "编辑连接",
                subtitle = if (dirty) "有未保存的修改" else null,
                onBack = { requestExit() },
                actions = {
                    TextButton(
                        enabled = canSave,
                        onClick = { if (persist()) onDone() },
                    ) { Text("保存", style = Neph.type.body) }
                },
            )
        },
    ) { pad ->
        Column(
            Modifier.fillMaxSize().padding(pad).verticalScroll(rememberScrollState())
                .padding(horizontal = Neph.spacing.space4, vertical = Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            // ───────────── 卡 1：基础连接与预置服务商 ─────────────
            ConnCard("基础连接与预置服务商", IcPlace) {
                OutlinedTextField(
                    value = name, onValueChange = { name = it },
                    label = { Text("连接名称") },
                    placeholder = { Text("自己认得出就行，如「DS 官方」「OpenAI 套餐」") },
                    singleLine = true,
                    modifier = Modifier.fillMaxWidth(),
                )

                if (isChatGpt) {
                    // ★★ r318：ChatGPT 登录的连接 —— 接入点固定，✗ 不给可编辑的 Base URL
                    Text(
                        "ChatGPT 登录（套餐额度）· 账号「${base?.authAccount?.ifBlank { "default" } ?: "default"}」",
                        style = Neph.type.bodyStrong, color = Neph.colors.text,
                    )
                    Text(
                        "接入点固定：https://api.openai.com/v1/responses（官方套餐线 · 只走 responses，" +
                            "不收 temperature / max_output_tokens 那类字段）",
                        style = Neph.type.footnote, color = Neph.colors.muted,
                    )
                } else {
                    // 点一下把地址填好 —— ✗ 逼人背 URL。地址都写在 VENDOR_PRESETS，只此一处。
                    Text("预置服务商：点一下填地址", style = Neph.type.label, color = Neph.colors.muted)
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                    ) {
                        VENDOR_PRESETS.forEach { p ->
                            val picked = presetOf(baseUrl)?.key == p.key
                            TextButton(onClick = {
                                baseUrl = p.baseUrl
                                if (apiPath.isBlank()) apiPath = p.apiPath
                                if (name.isBlank()) name = p.label
                            }) {
                                Text(
                                    p.label, style = Neph.type.body,
                                    color = if (picked) Neph.colors.primary else Neph.colors.text,
                                )
                            }
                        }
                    }
                    presetOf(baseUrl)?.let { p ->
                        Text(
                            buildString {
                                append(p.label).append("：").append(p.note)
                                if (p.models.isNotEmpty()) {
                                    append(" · 常填 model：").append(p.models.joinToString(" / "))
                                }
                            },
                            style = Neph.type.footnote, color = Neph.colors.muted,
                        )
                    }
                    OutlinedTextField(
                        value = baseUrl, onValueChange = { baseUrl = it },
                        label = { Text("API Base Url（到 /v1 为止）") },
                        placeholder = { Text("https://api.deepseek.com/v1") },
                        singleLine = true,
                        isError = baseUrl.isNotBlank() &&
                            !(baseUrl.trim().startsWith("http://") || baseUrl.trim().startsWith("https://")),
                        supportingText = {
                            Text(
                                if (baseUrl.isNotBlank() &&
                                    !(baseUrl.trim().startsWith("http://") || baseUrl.trim().startsWith("https://"))
                                ) "地址需要以 http:// 或 https:// 开头"
                                else "填到 /v1 为止，后面的接口路径由下面那一格决定",
                                style = Neph.type.footnote, color = Neph.colors.muted,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = vendor, onValueChange = { vendor = it },
                        label = { Text("供应商（留空 = 自动推断）") },
                        placeholder = { Text("如：DeepSeek / 某中转站") },
                        singleLine = true,
                        supportingText = {
                            Text(
                                "留空则按 URL 自动推断归属厂商（中转站可能归为自身的名称）。",
                                style = Neph.type.footnote, color = Neph.colors.muted,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = apiPath, onValueChange = { apiPath = it },
                        label = {
                            Text(
                                if (mediaHint) "API 路径（媒体连接一般留空 —— 见图/视频各走各的）"
                                else "API 路径（留空 = 默认 /chat/completions）"
                            )
                        },
                        placeholder = { Text("/chat/completions") },
                        singleLine = true,
                        supportingText = {
                            Text(
                                if (mediaHint) {
                                    "留空：生图自动走 /images/generations、生视频自动走 /videos/generations（按岗位分别拼）。" +
                                        "只有这家两个接口不在这套路径下时才填。"
                                } else {
                                    "拼接时自动去重斜杠，生效路径：${top.nephari.data.joinUrlPath(baseUrl, apiPath)}"
                                },
                                style = Neph.type.footnote, color = Neph.colors.muted,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                SettingsToggleRow(
                    "启用这条连接", enabled, { enabled = it },
                    description = "停用时它的模型不进模型清单，也不参与岗位分工",
                )
            }

            // ───────────── 卡 2：认证与密钥安全保险柜 ─────────────
            ConnCard("认证与密钥安全保险柜", IcBulb) {
                if (isChatGpt) {
                    // ★ ChatGPT 登录的连接 —— **没有 API Key 这一格**
                    //   ✗ 不显示空 key 框（会让人以为"忘了填"）；token 在保险柜里，会过期会自动续
                    Text(
                        "账号标签「${base?.authAccount?.ifBlank { "default" } ?: "default"}」",
                        style = Neph.type.bodyStrong, color = Neph.colors.text,
                    )
                    Text(
                        ChatGptAuth.statusLine(base?.authAccount?.ifBlank { "default" } ?: "default"),
                        style = Neph.type.body, color = Neph.colors.muted,
                    )
                    Text(
                        "凭据存放在本机保险柜，过期会自动续；换账号或掉登录时点「重新登录」。",
                        style = Neph.type.footnote, color = Neph.colors.muted,
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
                        verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1),
                    ) {
                        TextButton(onClick = {
                            onRelogin(base?.authAccount?.ifBlank { "default" } ?: "default")
                        }) { Text("重新登录", style = Neph.type.body) }
                        TextButton(onClick = {
                            val acc = base?.authAccount?.ifBlank { "default" } ?: "default"
                            // ⚠️ 远端撤销要联网 ⇒ 放 IO 线程（别卡住界面）
                            scope.launch {
                                val ok = withContext(Dispatchers.IO) {
                                    runCatching { ChatGptAuth.logout(acc) }.getOrDefault(false)
                                }
                                onNotice(
                                    if (ok) "已退出 ChatGPT 登录（$acc）"
                                    else "本地已退出（$acc）；远端撤销没确认 —— 去 ChatGPT 设置里断开 Nephari",
                                )
                            }
                        }) { Text("退出登录", style = Neph.type.body, color = Neph.colors.danger) }
                    }
                } else {
                    base?.let {
                        val kt = when {
                            it.apiKey.isNotBlank() -> maskKey(it.apiKey)
                            ModelStore.keyState(it.id) == ModelStore.KeyState.BROKEN ->
                                "解不开（重装 / 换签名让密钥保险柜失效了）—— 重新填一遍即可"
                            else -> "未设置"
                        }
                        Text("当前 Key：$kt", style = Neph.type.label, color = Neph.colors.muted)
                    }
                    OutlinedTextField(
                        value = key, onValueChange = { key = it },
                        label = { Text(if (isNew) "主 API Key" else "主 API Key（留空 = 不改动已存的）") },
                        placeholder = { Text("sk-…") },
                        singleLine = true,
                        visualTransformation = if (showKey) VisualTransformation.None
                        else PasswordVisualTransformation(),
                        trailingIcon = {
                            // 👁 明文查看（只在本页内；退出页面自动回到掩码）
                            TextButton(onClick = { showKey = !showKey }) {
                                Text(if (showKey) "🙈 隐藏" else "👁", style = Neph.type.body)
                            }
                        },
                        supportingText = {
                            Text(
                                "存于本机硬件 / 系统保险柜，不进日志、不进备份包、不进导出。",
                                style = Neph.type.footnote, color = Neph.colors.muted,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )

                    OutlinedTextField(
                        value = extraKeys, onValueChange = { extraKeys = it },
                        label = { Text("备用密钥轮换池（一行一个 · 可选）") },
                        placeholder = { Text("sk-…（第二把）\nsk-…（第三把）") },
                        minLines = 2,
                        maxLines = 6,
                        supportingText = {
                            Text(
                                "填写多项时每次请求轮换一把；某把被判无效（401/403）⇒ 熔断 120 秒不再选用。" +
                                    "留空则只用主密钥。",
                                style = Neph.type.footnote, color = Neph.colors.muted,
                            )
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }

            // ───────────── 卡 3：高级网络通道与账户余额 ─────────────
            ConnCard("高级网络通道与账户余额", IcTerminal) {
                OutlinedTextField(
                    value = proxy, onValueChange = { proxy = it },
                    label = { Text("这条连接专属代理（host:port · 留空 = 直连）") },
                    placeholder = { Text("127.0.0.1:7890") },
                    singleLine = true,
                    supportingText = {
                        Text(
                            "只影响这条连接的请求（例如本机 Clash：127.0.0.1:7890），不影响 App 其它网络。",
                            style = Neph.type.footnote, color = Neph.colors.muted,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )
                OutlinedTextField(
                    value = headers, onValueChange = { headers = it },
                    label = { Text("自定义请求头（一行一个 Key: Value · 可选）") },
                    placeholder = { Text("X-Api-Version: 2024-01-01") },
                    minLines = 2,
                    maxLines = 6,
                    supportingText = {
                        Text(
                            "给中转站/自建网关要的 X-… 头用。Authorization / Content-Type 由客户端管，写了会被忽略。",
                            style = Neph.type.footnote, color = Neph.colors.muted,
                        )
                    },
                    modifier = Modifier.fillMaxWidth(),
                )

                SettingsToggleRow(
                    "回传历史思考过程", sendReasoning, { sendReasoning = it },
                    description = "把历史 assistant 的 reasoning 回传给模型；认不出的家一个都不发。",
                )

                SettingsToggleRow(
                    "获取账户余额", fetchBalance, { fetchBalance = it },
                    description = "默认不显示；勾上才出现。走各家自己的接口，路径/取值可改。",
                )
                if (fetchBalance) {
                    val preset = ModelStore.balancePreset(baseUrl.trim().trimEnd('/'))
                    Text(
                        if (preset != null) "预置（留空用）：${preset.first} · 取值 ${preset.second}"
                        else "这家没预置余额接口 —— 请自行填写路径与取值",
                        style = Neph.type.footnote, color = Neph.colors.muted,
                    )
                    OutlinedTextField(
                        value = balancePath, onValueChange = { balancePath = it },
                        label = { Text("余额接口路径（留空 = 用预置）") },
                        placeholder = { Text("/user/balance") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    OutlinedTextField(
                        value = balanceJsonPath, onValueChange = { balanceJsonPath = it },
                        label = { Text("取值路径（JSON，如 balance_infos[0].total_balance）") },
                        singleLine = true,
                        modifier = Modifier.fillMaxWidth(),
                    )
                    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                        TextButton(
                            enabled = !balanceBusy && baseUrl.isNotBlank(),
                            onClick = {
                                balanceBusy = true; balance = null
                                val k = key.ifBlank { base?.apiKey ?: "" }
                                val u = baseUrl.trim().trimEnd('/')
                                val bp = balancePath.trim()
                                val bj = balanceJsonPath.trim()
                                scope.launch {
                                    val r = withContext(Dispatchers.IO) {
                                        runCatching { ModelStore.fetchBalance(u, k, bp, bj) }
                                    }
                                    balanceBusy = false
                                    balance = r.getOrNull()?.getOrElse { "拉不到：" + (it.message ?: "未知错误") }
                                        ?: "拉不到：请求没能发出去"
                                }
                            },
                        ) { Text(if (balanceBusy) "获取中…" else "测试获取", style = Neph.type.body) }
                        Spacer(Modifier.width(Neph.spacing.space2))
                        Text(
                            balance ?: "（还没拉）",
                            style = Neph.type.label,
                            color = if (balance == null) Neph.colors.muted else Neph.colors.primary,
                        )
                    }
                }
            }

            pageNote.takeIf { it.isNotBlank() }?.let {
                Text(it, style = Neph.type.caption, color = Neph.colors.danger)
            }

            // 删除（只在编辑已有连接时出现；被岗位引用会被拦下）
            if (base != null) {
                TextButton(onClick = { askDelete = true }) {
                    Text("删除这条连接", style = Neph.type.body, color = Neph.colors.danger)
                }
            }
            Spacer(Modifier.height(Neph.spacing.space4))
        }
    }

    // ---- 未保存就退出：二次确认 ----
    if (askDiscard) {
        AlertDialog(
            onDismissRequest = { askDiscard = false },
            title = { Text("还有没保存的修改", style = Neph.type.h2) },
            text = { Text("返回会丢掉这次改的内容。", style = Neph.type.body) },
            confirmButton = {
                TextButton(
                    enabled = canSave,
                    onClick = { if (persist()) { askDiscard = false; onDone() } },
                ) { Text("保存并退出") }
            },
            dismissButton = {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
                    TextButton(onClick = { askDiscard = false; onDismiss() }) {
                        Text("放弃修改", color = Neph.colors.danger)
                    }
                    TextButton(onClick = { askDiscard = false }) { Text("继续编辑") }
                }
            },
        )
    }

    // ---- 删除确认 ----
    if (askDelete && base != null) {
        val c = base!!
        AlertDialog(
            onDismissRequest = { askDelete = false },
            title = { Text("删除这条连接？", style = Neph.type.h2) },
            text = {
                Text(
                    "「${c.name.ifBlank { "（未命名）" }}」会连同它的 ${c.models.size} 个模型一起删掉，删了不可恢复。\n" +
                        "被岗位引用的连接无法删除（会提示是哪几个岗位）。",
                    style = Neph.type.body,
                )
            },
            confirmButton = {
                TextButton(onClick = {
                    val refs = ModelStore.removeConnection(c.id)
                    askDelete = false
                    if (refs.isEmpty()) { onNotice("已删除「${c.name}」"); onDone() }
                    else pageNote = "无法删除：当前正被 ${refs.joinToString("、") { it.label }} 引用（请先在模型分工中解绑）"
                }) { Text("删除", color = Neph.colors.danger) }
            },
            dismissButton = { TextButton(onClick = { askDelete = false }) { Text("取消") } },
        )
    }
}

/** 编辑页的草稿快照（只装用户可改的字段，用来算 dirty） */
private data class ConnDraft(
    val name: String = "",
    val baseUrl: String = "",
    val vendor: String = "",
    val apiPath: String = "",
    val enabled: Boolean = true,
    val sendReasoning: Boolean = false,
    val fetchBalance: Boolean = false,
    val balancePath: String = "",
    val balanceJsonPath: String = "",
    val proxy: String = "",
    val headers: String = "",
    val extraKeys: String = "",
    val key: String = "",
)

/** 卡片外壳：玻璃底 ＋ space3 内边距 ＋ 卡内 space3 行距（与全 App 其它编辑页同款） */
@Composable
private fun ConnCard(title: String, icon: ImageVector, content: @Composable ColumnScope.() -> Unit) {
    GlassCard(Modifier.fillMaxWidth()) {
        Column(
            Modifier.padding(Neph.spacing.space3),
            verticalArrangement = Arrangement.spacedBy(Neph.spacing.space3),
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(Neph.spacing.space2),
            ) {
                Icon(icon, contentDescription = null, tint = Neph.colors.primary, modifier = Modifier.size(18.dp))
                Text(title, style = Neph.type.h2, color = Neph.colors.text)
            }
            content()
        }
    }
}

/**
 * **兼容层**：老调用点仍在用 `ConnEditorDialog`。
 *   内部就是 [ConnEditScreen]（整窗 Dialog，`usePlatformDefaultWidth = false`）——
 *   新调用点请直接切全屏页，别再加新用法。
 */
@Composable
internal fun ConnEditorDialog(
    initial: Connection?,
    onDismiss: () -> Unit,
    onNotice: (String) -> Unit,
    onDone: () -> Unit,
    onRelogin: (String) -> Unit = {},
    defaultApiPath: String = "",
    mediaHint: Boolean = false,
) {
    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Surface(Modifier.fillMaxSize(), color = Neph.colors.background) {
            ConnEditScreen(
                initial = initial,
                onDismiss = onDismiss,
                onNotice = onNotice,
                onDone = onDone,
                onRelogin = onRelogin,
                defaultApiPath = defaultApiPath,
                mediaHint = mediaHint,
            )
        }
    }
}
