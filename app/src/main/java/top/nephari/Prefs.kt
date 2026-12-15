package top.nephari

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import top.nephari.security.SecretStore

/**
 * 一个模型的接入点
 *
 * ★ Q9：`apiKey` 是机密 —— **data class 自动生成的 `toString()` 会把它原样打出来**，
 *   一个 `Log.i(tag, "$ep")` 就漏了。所以这里**显式覆盖**成脱敏版（只报"已设/空"，连长度都不给）。
 *   自动生成的 `equals/hashCode/copy/componentN` 不动（去重、比较照旧要能比出差异）。
 * ★ r277：多带 `apiPath`（默认 `/chat/completions`）与 `sendReasoning`（回传历史思考，默认关）
 *   —— 由池子连接桥接过来，老构造点（3 参）因默认值零改动。
 */
data class Endpoint(
    val baseUrl: String,
    val apiKey: String,
    val model: String,
    val apiPath: String = "/chat/completions",
    val sendReasoning: Boolean = false,
) {
    /** ★ r277：请求 URL（去重斜杠） */
    val url: String get() = top.nephari.data.joinUrlPath(baseUrl, apiPath)

    override fun toString(): String =
        "Endpoint(baseUrl=$baseUrl, apiKey=" + (if (apiKey.isBlank()) "空" else "已设(******)") +
            ", model=$model, path=$apiPath, sendReasoning=$sendReasoning)"
}

/**
 * 模型槽位（chat / fast / translate / ocr / compress / image + 独立 TTS/ASR）
 *
 * ★ 2026-09-23 作者指出：**「留空」不能一律当"继承主模型"** —— 主模型不一定支持那种输入
 *   （看图要视觉、ASR 要音频、TTS 要音频输出）—— 但 2026-09-24 评审定案：**留空 = 回落**，
 *   前提是"主模型办得到"（由能力位裁决，不是靠假设）。
 *   所以规则分两类：
 *     · CHAT  ：主配置本身
 *     · FAST  ：留空**才**退回主模型（都是文本活，退回合理）
 *     · 看图 / 压缩 / ASR / TTS：**留空 = 回落**（10 号文档口径）—— 但"回落"能不能成，由**能力位**决定：
 *       看图→回落主模型(支持才行)；TTS/ASR→再不行走系统 TTS/语音识别；压缩→回落主模型（贵，UI 会提示）
 *   但 baseUrl / apiKey 三者留空可以**共用主配置**（同一家 provider 换个模型很常见）。
 */
enum class ModelRole(
    val label: String,
    val hint: String,
    /** 是否已经接了实现（没接的只留位，如实标注） */
    val wired: Boolean,
    /**
     * ★ 回落链的**后半段**（前半段永远是「主模型 —— 前提：能力位支持」）。
     *   `—` = 没有再往下的一级。
     */
    val nextFallback: String,
) {
    CHAT("主模型", "主对话与工具调用", true, "—"),
    FAST("轻量模型", "快速生成对话标题与简短处理", true, "—"),
    VISION("视觉模型", "当主模型不支持看图时自动调用", true, "无可用模型时隐藏图片上传"),
    COMPRESS("长文压缩", "超长会话历史摘要与上下文精简", false, "超出上限时安全截断"),
    ASR("语音识别", "语音转文字输入", true, "回退至系统语音识别"),
    TTS("语音合成", "文字转语音朗读", true, "回退至系统 TTS 引擎"),
    IMAGE("图像生成", "根据文本描述生成图片", true, "—"),
    // 留位（10 号表的后两格，暂未实现）：EMBEDDING 记忆检索（★ 唯一例外：大模型没这能力 ⇒ 单列）/ RERANK 重排
}

/**
 * embedding 数据集来源（45 号：「就做一个开关」）
 *   LOCAL = 内置 bge-small-zh（512 维、本地 ONNX）
 *   CLOUD = 云端 OpenAI 兼容 /embeddings（需配置 + 测通）
 */
/**
 * ★★ 2026-10-17（作者）：向量来源只留**两种** —— `本地模型` / `纯文本`。
 *   云端向量不做了（本地 bge-small-zh 调好就够了；云端要 key、要联网、结果还不稳）。
 *   `CLOUD` 只留作**老配置兼容**（读到就当 LOCAL，不再出现在界面上）。
 */
enum class EmbedSource(val label: String) {
    LOCAL("本地模型"),
    TEXT("纯文本"),
    CLOUD("本地模型"),   // 兼容老配置：语义等同 LOCAL
}

/** Legacy preference decoder only; the UI has a single integrated composer. */
enum class InputBoxStyle {
    A;

    companion object {
        /** Old B preferences and unknown future values safely use the sole layout. */
        fun fromStoredValue(value: String?): InputBoxStyle = when (value) {
            "a", "b" -> A
            else -> A
        }
    }
}

/**
 * ★★ r218（乙-27 · 第 4 件）· **对话样式**（作者 09-28 02:04：「那种带头像带气泡的对话；那就追加一个人格可自定义头像吧」）
 *
 *   · [AVATAR_BUBBLE] = **带头像气泡**（一等样式）：
 *       助手侧画**当前人格的头像** · 用户侧画**用户档案头像**（r210）；没有头像 ⇒ 默认占位（首字母）
 *       卡片（r200 内联卡 / r216 药丸卡）**仍通栏** ⇒ 与对话气泡不冲突 ✓
 *   · [BUBBLE_CARD]   = **气泡 ＋ 通栏卡（原样）**：气泡不画头像（回 r216 观感）
 *
 * ⚠️ 只存这里不够（sp 不是 Compose 状态）⇒ 要切的入口是 `ui/GenAnim.kt` 的 `ChatUiState.set()`
 *   （持久化 + 生效态两个一起写；同主题 / 输入框样式那套，切开不要求重启 ✓）
 */
enum class ChatStyle(val label: String, val short: String, val desc: String) {
    AVATAR_BUBBLE(
        "带头像气泡",
        "头像",
        "助手＝当前人格头像 · 你＝你的档案头像；没头像用首字母占位；卡片仍通栏",
    ),
    BUBBLE_CARD(
        "气泡 ＋ 通栏卡（原样）",
        "原样",
        "气泡不画头像（r216 观感）；过程/结果仍是通栏卡",
    ),
}

/** 最小配置：主模型 + 各角色覆盖（不引 DataStore，够用就行） */
object Prefs {

    private const val TAG = "NephariPrefs"

    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        sp = ctx.applicationContext.getSharedPreferences("agent", Context.MODE_PRIVATE)
        // ★★ Q9（2026-09-25）：密钥保险柜 + **首次启动自动迁移**（老版明文 → 加密存储）
        //   幂等；Keystore 不可用 / 迁移失败 ⇒ 老明文原样留着（绝不丢 key）
        SecretStore.init(ctx)
        // ★★ 乙-1（2026-09-27）：许可模型（三层 ＋ 记忆表）—— 与旧的 grant_* 开关同一份存储
        top.nephari.exec.Perms.init(ctx)
        top.nephari.exec.Perms.migrateOldGrants("grant_")
        // ★★ 乙-11（r202）：人格 / 工作区 —— 模型层初始化 + 幂等迁移
        //   （单人格 + 单沙盒 ⇒ 默认人格 ＋ 默认工作区；✗ 不丢现有配置）
        runCatching { top.nephari.data.PersonaStore.init(ctx) }
            .onFailure { Log.e(TAG, "PersonaStore 初始化失败", it) }
        // ★★ r210（乙-19）：用户档案（★ 全局一份，✗ 不绑人格）
        runCatching { top.nephari.data.UserProfileStore.init(ctx) }
            .onFailure { Log.e(TAG, "UserProfileStore 初始化失败", it) }
    }

    /** ★★ 乙-11（r202）：当前人格 id（0 = 还没迁移/未定） */
    var activePersona: Long
        get() = sp.getLong("active_persona", 0L)
        set(v) { sp.edit().putLong("active_persona", v).apply() }

    // ---------------- 主配置 ----------------

    /**
     * 主模型 API Key —— ★ Q9：**不再落 sp 明文**，走 [SecretStore]
     *   （Android Keystore AES-256-GCM，密文在 `nephari_secrets.xml`）
     * 写失败**绝不放行明文**（宁可这次没存上）
     */
    var apiKey: String
        get() = secret(SecretStore.K_API_KEY)
        set(v) {
            if (!SecretStore.put(SecretStore.K_API_KEY, v)) {
                Log.e(TAG, "保险柜写失败：主模型 key 未落盘（拒绝写明文）")
            }
        }

    /**
     * ★ Q9 读密钥的**唯一**入口：保险柜优先。
     * **兜底**：保险柜里没有（= 迁移还没跑成、老明文还在）才回退读老位置 ——
     *   这一读**只进内存**（进 Authorization 头），绝不回写明文；迁移成功后这条路自然走空。
     */
    private fun secret(name: String): String {
        val v = SecretStore.get(name)
        if (v.isNotBlank()) return v
        val old = sp.getString(name, "") ?: ""
        // 老位置若已是密文（不该发生）⇒ 不当密钥用；是明文且非空 ⇒ 兜底用上（迁移会来收）
        return if (SecretStore.isEncrypted(old)) "" else old
    }

    var baseUrl: String
        get() = sp.getString("base_url", DEFAULT_BASE) ?: DEFAULT_BASE
        set(v) { sp.edit().putString("base_url", v.trimEnd('/')).apply() }

    var model: String
        get() = sp.getString("model", DEFAULT_MODEL) ?: DEFAULT_MODEL
        set(v) { sp.edit().putString("model", v).apply() }

    /** 主题：0 = 跟随系统（默认），1 = 常暗，2 = 常亮 */
    var darkMode: Int
        get() = sp.getInt("dark_mode", 0)
        set(v) { sp.edit().putInt("dark_mode", v).apply() }

    // ★★ r224（乙-34 · A13 个性化主题）：主题全套（颜色 + 背景 + 不透明度 + 多套）落一份 JSON
    //   读写走 `ui.ThemeStore`（它负责 Compose 生效态）；这里只是**持久化一处**。
    var themeState: String
        get() = sp.getString("theme_state", "") ?: ""
        set(v) { sp.edit().putString("theme_state", v).apply() }

    // ---------------- ★ 输入框（个性化：样式 + 回车设置）----------------

    /**
     * ★★ 输入框样式：甲（一体式胶囊）/ 乙（分离式）—— 默认 **甲**。
     *   ⚠️ 只存这里不够：SharedPreferences 不是 Compose 状态 ⇒ 读它不会触发重组。
     *   **要切的入口**是 `ui/InputBar.kt` 的 `InputBarUiState.set()` —— 它「持久化 + 生效态」两个一起写 ✓
     *   （跟主题 `UiState.darkMode` 是同一套路：切开**不要求重启** ✓）
     */
    // Read compatibility without clearing preferences or rewriting unrelated settings.
    val inputBoxStyle: InputBoxStyle
        get() = InputBoxStyle.fromStoredValue(sp.getString("input_box_style", "a"))

    /** ★ 回车设置：开「回车即发」；关（**默认**）⇒ 回车只是换行 ✓ */
    var enterToSend: Boolean
        get() = sp.getBoolean("enter_to_send", false)
        set(v) { sp.edit().putBoolean("enter_to_send", v).apply() }

    /**
     * ★★ 2026-12-04：**后台子任务跑完要不要自动唤醒主模型**（默认开）。
     *   · 开：子任务变 DONE/FAILED/CANCELLED 且主会话空闲 ⇒ 自动跑一轮处理结果（允许链式，上限见 DelegateWake.MAX_CHAIN）
     *   · 关：**不自动跑**，结果只在**下一轮你说话时**静默注入（不打断、不烧钱）
     */
    var autoWakeOnDelegate: Boolean
        get() = sp.getBoolean("auto_wake_on_delegate", true)
        set(v) { sp.edit().putBoolean("auto_wake_on_delegate", v).apply() }

    // ---------------- ★★ r270：对话栏（输入栏）折叠记忆 -------------

    /**
     * ★★ r270：输入栏【状态行】是否展开 —— **默认收起**（= 极简一条，只报模型）；
     *   点一下展开成**完整档位**（模型 · 搜索 · 推理 · 技能）。**记住选择** ✓（退出重进 / 重启都还在）
     */
    var toolStatusExpanded: Boolean
        get() = sp.getBoolean("tool_status_expanded", false)
        set(v) { sp.edit().putBoolean("tool_status_expanded", v).apply() }

    /** ★★ r270：⋯ 面板「模型与能力」组是否**收起**（默认**展开** —— 常用组） */
    var toolPanelCapCollapsed: Boolean
        get() = sp.getBoolean("tool_panel_cap_collapsed", false)
        set(v) { sp.edit().putBoolean("tool_panel_cap_collapsed", v).apply() }

    /** ★★ r270：⋯ 面板「输入」组是否**收起**（默认**展开** —— 常用组） */
    var toolPanelInputCollapsed: Boolean
        get() = sp.getBoolean("tool_panel_input_collapsed", false)
        set(v) { sp.edit().putBoolean("tool_panel_input_collapsed", v).apply() }

    /** ★★ r270：⋯ 面板「更多 / 实验」组是否**展开**（默认**收起** —— 未接占位收在这里，✗ 不平铺占地方） */
    var toolPanelMoreExpanded: Boolean
        get() = sp.getBoolean("tool_panel_more_expanded", false)
        set(v) { sp.edit().putBoolean("tool_panel_more_expanded", v).apply() }

    // ---------------- ★ 对话样式（r218 乙-27 第 4 件：带头像气泡）----------------

    /**
     * ★★ 对话样式：**默认「带头像气泡」**（作者点名要的那种）—— 改它走 `ChatUiState.set()`
     *   （理由同输入框样式：sp 不是 Compose 状态，读它不触发重组）
     */
    var chatStyle: ChatStyle
        get() = if (sp.getString("chat_style", "avatar") == "plain") ChatStyle.BUBBLE_CARD
        else ChatStyle.AVATAR_BUBBLE
        set(v) { sp.edit().putString("chat_style", if (v == ChatStyle.BUBBLE_CARD) "plain" else "avatar").apply() }

    // ---------------- 记忆检索条数（★ r88："能配的别写死"）----------------

    /**
     * 按需检索一次拿几条（默认 10，范围 1~50）。
     * ★ 评审 52 §五.2：**它是纯参数，而且将来还会再调**（尤其 `updated_at` 通道修完之后，
     *   最优 k 可能变）⇒ 做成设置项，**下次调它不用改代码、不用重发版**。
     *   依据（`r84`，两机一致）：8→10 把"掉出候选的相关项"从 4 条降到 1 条，`@1/@3/@5` 不变。
     */
    var searchLimit: Int
        get() = sp.getInt("search_limit", top.nephari.memory.MemoryStore.SEARCH_LIMIT).coerceIn(1, 50)
        set(v) { sp.edit().putInt("search_limit", v.coerceIn(1, 50)).apply() }

    // ---------------- ★ 会话级模型覆盖（G2）----------------

    /**
     * 会话级覆盖：**只覆盖「模型名」**，base/key 仍旧用主配置（同一家 provider 换模型的常见场景）。
     * 解析顺序（**唯一出处 = [modelForConv]**）：**会话覆盖 → 主配置**。
     * ⚠️ 存 Prefs（按 convId 一条 key）而不是加 DB 列 —— 避免又一次 schema 迁移（纪律九）。
     */
    fun convModel(convId: Long): String = sp.getString(kConv(convId), "") ?: ""

    fun setConvModel(convId: Long, model: String) {
        sp.edit().apply { putOrRemove(kConv(convId), model.trim()) }.apply()
    }

    /** ★ 解析：这一轮到底用哪个模型（引擎与自检钩子**共用这一个函数**，不各写一份） */
    fun modelForConv(convId: Long): String = convModel(convId).ifBlank { model }

    // ---------------- ★ 岗位「上次实际用了谁」（G1 第四态 · 评审 54 §2.1）----------------

    /**
     * ★ 记一笔"这个岗位上次实际用到了谁" —— **"配了"和"用上了"是两件事**：
     *   用户配了看图模型，但主模型自己能吃图 ⇒ 看图模型**永远不被调用**，他会以为"配了就在用"。
     * 记法：`last_used_<role>` = `<model>|<ts>`；**解析即被用**（本工程里，解析点就是使用点）。
     */
    fun markUsed(role: ModelRole, model: String) {
        if (model.isBlank()) return
        sp.edit().putString(
            "last_used_" + role.name.lowercase(),
            model.trim() + "|" + System.currentTimeMillis(),
        ).apply()
    }

    /** @return (模型, 时间戳)；null = 从没用过 */
    fun lastUsed(role: ModelRole): Pair<String, Long>? {
        val raw = sp.getString("last_used_" + role.name.lowercase(), null) ?: return null
        val p = raw.split('|')
        if (p.size < 2 || p[0].isBlank()) return null
        return p[0] to (p[1].toLongOrNull() ?: 0L)
    }

    /** 来源（可观测用）：`会话覆盖` / `主配置` */
    fun modelSourceForConv(convId: Long): String =
        if (convModel(convId).isNotBlank()) "会话覆盖" else "主配置"

    private fun kConv(convId: Long) = "conv_model_$convId"

    // ==================== ★★ r238（乙-49 · A9）：统一导航（NAV）====================
    /**
     * 上次停留的目标页 id（抽屉里标「上次」用；见 `ui.NavDrawer`）。
     * ★ 只是**记一笔**（可观测），✗ 不改冷启落点（冷启仍是会话列表 —— 不破坏既有入口）。
     */
    var navLast: String
        get() = sp.getString("nav_last", "") ?: ""
        set(v) { sp.edit().putString("nav_last", v.trim()).apply() }

    // ==================== ★★ r254（乙-65）：收藏页排序口径 ====================
    /**
     * 收藏页排序：`time`（最新在前，默认）/ `timeasc`（最早在前）/ `conv`（按会话）。
     * ★ 落盘 ⇒ **退出 App 再进仍是上次选的** ✓（UI 进出时读它、改动时写它，见 ui/FavoritesScreen.kt）。
     * ★ 解析认不出 ⇒ 由 `FavoritesRepo.sortFromKey` 回默认（✗ 不崩）。
     */
    var favSort: String
        get() = sp.getString("fav_sort", "time") ?: "time"
        set(v) { sp.edit().putString("fav_sort", v.trim()).apply() }

    // ---------------- ★ G3 默认值③：请求里最多带几张图 ----------------

    /**
     * **只有最近 N 张图进上下文**，更早的置换成文字标记（评审 `56` §四③）。
     * 为什么：旧会话带图 ⇒ **越滚越重**（每轮都要把历史图重新算 token）。
     */
    var visionKeepImages: Int
        get() = sp.getInt("vision_keep_images", 2).coerceIn(0, 10)
        set(v) { sp.edit().putInt("vision_keep_images", v.coerceIn(0, 10)).apply() }

    // ==================== ★★ r262（乙-69）：推理档（思维链） ====================
    /**
     * 全局默认推理档（id：off/auto/low/medium/high/xhigh/max）。★ **默认 `off`** ——
     *   保持老行为（请求体不带任何推理参数）⇒ ✗ 不打断既有对话。
     *   ★ 解析认不出由 `engine.ReasoningLevel.of` 回落 OFF（✗ 不崩）。
     */
    var reasoningLevel: String
        get() = sp.getString("reasoning_level", "off") ?: "off"
        set(v) { sp.edit().putString("reasoning_level", v.trim().lowercase()).apply() }

    /**
     * 会话级覆盖（每条会话可不同）。空串 = 跟全局。
     * ★ 存 Prefs（按 convId 一条 key）而不是加 DB 列 —— 避免 schema 迁移（与 [convModel] 同纪律）。
     */
    fun convReasoningLevel(convId: Long): String = sp.getString(kConvReason(convId), "") ?: ""

    fun setConvReasoningLevel(convId: Long, id: String) {
        sp.edit().apply { putOrRemove(kConvReason(convId), id.trim().lowercase()) }.apply()
    }

    /** ★ 唯一解析口：会话覆盖 → 全局默认（引擎与 UI 共用，✗ 别各写一份） */
    fun reasoningForConv(convId: Long): String =
        convReasoningLevel(convId).ifBlank { reasoningLevel }

    /** 来源（可观测）：`会话覆盖` / `全局默认` */
    fun reasoningSourceForConv(convId: Long): String =
        if (convReasoningLevel(convId).isNotBlank()) "会话覆盖" else "全局默认"

    private fun kConvReason(convId: Long) = "conv_reasoning_$convId"

    /**
     * 思考段**默认展开**（默认关 = 收起）。★ 只影响 `ReasoningFold` 的初始态，可记住 ✓
     * （与「该条会话的推理档」互不影响：一个是请求侧，一个是展示侧）
     */
    var reasoningExpanded: Boolean
        get() = sp.getBoolean("reasoning_expanded", false)
        set(v) { sp.edit().putBoolean("reasoning_expanded", v).apply() }

    /**
     * 展示侧总开关：**是否显示思维链**（默认开）。关掉 ⇒ 气泡上不画折叠区（模型仍然可以思考，
     * 只是不展示；与请求侧的推理档 [reasoningLevel] 互不影响）。2026-12-06 作者要「思维链可选」。
     */
    var showReasoning: Boolean
        get() = sp.getBoolean("show_reasoning", true)
        set(v) { sp.edit().putBoolean("show_reasoning", v).apply() }

    // ---------------- ★★ r174：语音（ASR / TTS） ----------------

    /**
     * 模型调 `text_to_speech` 时**自动播**（默认开）。
     * 关掉 = 只挂语音条、等用户自己点（口径「按需出现」的那条路仍然在）。
     */
    var ttsAutoPlay: Boolean
        get() = sp.getBoolean("tts_autoplay", true)
        set(v) { sp.edit().putBoolean("tts_autoplay", v).apply() }

    /** 一行 dump（设置页 / 钩子都能用，**如实**写系统兜底到底行不行）—— 要探 TTS 引擎 ⇒ suspend */
    suspend fun voiceLine(ctx: android.content.Context): String =
        "ASR：" + top.nephari.speech.AsrRouter.describe(ctx) +
            "｜TTS：" + top.nephari.speech.TtsRouter.describe(ctx) +
            "（" + top.nephari.speech.TtsRouter.availabilityText(ctx) + "）" +
            "｜自动播=" + if (ttsAutoPlay) "开" else "关"

    // ==================== ★★ r198（乙-7）：多家 TTS ====================
    //   硬口径①：**统一字段** `家(下拉) · baseUrl · apiKey · model · voice(＋speed)`
    //     ✗ 不必每家一个 data class；内部按家改请求形状与字段名（见 speech/TtsVendors.kt / CloudTtsProvider）
    //   硬口径②：音色 **能拉就拉 · 拉不到给内置 · 永远能手填**（带 🔄刷新）
    //   ★ key 走**保险柜**（✗ 拒绝写明文）；★ 留空 / 失败 ⇒ 回落系统兜底

    /** 当前选的家（存 id；默认 = 系统兜底） */
    var ttsVendorId: String
        get() = sp.getString("tts_vendor", "system") ?: "system"
        set(v) { sp.edit().putString("tts_vendor", v).apply() }

    /** 某家的 baseUrl（没存过 ⇒ 该家默认） */
    fun ttsBase(id: String): String =
        (sp.getString("tts_base_$id", "") ?: "").ifBlank { top.nephari.speech.TtsCatalog.of(id).defaultBase }

    fun ttsModel(id: String): String =
        (sp.getString("tts_model_$id", "") ?: "").ifBlank { top.nephari.speech.TtsCatalog.of(id).defaultModel }

    fun ttsVoice(id: String): String =
        (sp.getString("tts_voice_$id", "") ?: "").ifBlank { top.nephari.speech.TtsCatalog.of(id).defaultVoice }

    fun ttsSpeed(id: String): Float = sp.getFloat("tts_speed_$id", 1.0f).coerceIn(0.2f, 4f)

    /** ★ key 走保险柜（`tts_key_<家id>`；✗ 明文不落盘） */
    fun ttsKey(id: String): String = secret(SecretStore.ttsKey(id))

    /** 一次性写某家的几格（key 留空 = 不动原 key）；★ 走保险柜 */
    fun saveTtsCfg(id: String, base: String, model: String, voice: String, speed: Float, key: String) {
        sp.edit()
            .putString("tts_base_$id", base.trim())
            .putString("tts_model_$id", model.trim())
            .putString("tts_voice_$id", voice.trim())
            .putFloat("tts_speed_$id", speed.coerceIn(0.2f, 4f))
            .apply()
        if (key.isNotBlank()) {
            if (!SecretStore.put(SecretStore.ttsKey(id), key.trim())) {
                Log.e(TAG, "保险柜写失败：TTS 家 $id 的 key 未落盘（拒绝写明文）")
            }
        } else if (key.isEmpty() && secret(SecretStore.ttsKey(id)).isNotBlank()) {
            // 显式传空串 ⇒ 不清（用 clearTtsKey 才清）；保持「留空 = 不修改」的老口径
        }
    }

    /** 清掉某家的 key（设置页「清除」用） */
    fun clearTtsKey(id: String) { SecretStore.remove(SecretStore.ttsKey(id)) }

    // —— 系统兜底那家自己的几格（引擎 / 音色 / 语言 / 语速 / 音调）——
    var ttsSystemEngine: String
        get() = sp.getString("tts_sys_engine", "") ?: ""
        set(v) { sp.edit().putString("tts_sys_engine", v.trim()).apply() }
    var ttsSystemVoice: String
        get() = sp.getString("tts_sys_voice", "") ?: ""
        set(v) { sp.edit().putString("tts_sys_voice", v.trim()).apply() }
    var ttsSystemRate: Float
        get() = sp.getFloat("tts_sys_rate", 1.0f).coerceIn(0.2f, 3f)
        set(v) { sp.edit().putFloat("tts_sys_rate", v.coerceIn(0.2f, 3f)).apply() }
    var ttsSystemPitch: Float
        get() = sp.getFloat("tts_sys_pitch", 1.0f).coerceIn(0.2f, 3f)
        set(v) { sp.edit().putFloat("tts_sys_pitch", v.coerceIn(0.2f, 3f)).apply() }

    /** 一行 dump（设置页 / 钩子共用；如实） */
    fun ttsSummary(): String {
        val v = top.nephari.speech.TtsCatalog.of(ttsVendorId)
        if (v == top.nephari.speech.TtsVendor.SYSTEM) {
            return "系统 TTS（引擎=${ttsSystemEngine.ifBlank { "默认" }} · 音色=${ttsSystemVoice.ifBlank { "默认" }} · " +
                "语速=${ttsSystemRate} · 音调=${ttsSystemPitch}）"
        }
        val keyed = if (ttsKey(v.id).isNotBlank()) "key 已设" else "⚠️ 缺 key（⇒ 回落系统）"
        return "${v.short}｜${ttsModel(v.id)}｜${ttsVoice(v.id)}｜$keyed"
    }

    // ---------------- embedding 来源（45 号：内置 / 云端）----------------

    /**
     * ★★ 2026-10-17（作者）：**就一个开关** —— 本地向量模型开 / 关。
     *   · 关 = 纯文本档（关键词 + 中文 bigram）—— 这是**正式产品**，不是凑合版
     *   · 开（★ 默认，2026-10-17 作者拍板）= 本地向量 + 纯文本，RRF 合（专名靠字面、口语靠语义）
     *   ★ 不做"检索未命中时弹提示"那套 —— 用户自己去设置里开就行（作者：别折腾）。
     *   老配置里的 "cloud" 一律当关（云端向量已下线）。
     */
    var embedSource: EmbedSource
        // ★ 默认开（作者 2026-10-17 看完对照实验拍板）；老配置 "text"/"cloud" 照旧解析
        get() = if (sp.getString("embed_source", "local") == "local") EmbedSource.LOCAL else EmbedSource.TEXT
        set(v) { sp.edit().putString("embed_source", if (v == EmbedSource.LOCAL) "local" else "text").apply() }

    /**
     * ★★ 2026-10-17（作者）：**别名表** —— 指标↔缩写、口语↔正式说法、外号↔人名。
     *   只作用于**字面那一路**（纯文本/混合两档里的关键词打分），向量不动。
     *   存法：`主词=别名1,别名2\n主词2=别名3`（人可读，几十条手维护够用）。
     */
    var aliasRaw: String
        get() = sp.getString(
            "alias_table",
            "指标=Hcy,ALT,CA724\n罚钱=罚款,违章\n那个卡=沈栀,信用卡",
        ) ?: ""
        set(v) = sp.edit().putString("alias_table", v).apply()

    /** 解析后的别名组（主词 → 全部同义词，含主词自己） */
    fun aliasMap(): Map<String, List<String>> = runCatching {
        aliasRaw.lines().mapNotNull { line ->
            val t = line.trim()
            if (t.isEmpty() || !t.contains('=')) return@mapNotNull null
            val main = t.substringBefore('=').trim()
            val alts = t.substringAfter('=').split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }
            if (main.isEmpty() || alts.isEmpty()) null else main to (listOf(main) + alts)
        }.toMap()
    }.getOrDefault(emptyMap())

    /** 设置页开关用：本地向量模型是否开着 */
    var localVectorOn: Boolean
        get() = embedSource == EmbedSource.LOCAL
        set(v) { embedSource = if (v) EmbedSource.LOCAL else EmbedSource.TEXT }

    /** 云端接入点。★ apiKey **只存在这一处**（保险柜 `nephari_secrets.xml`）—— 不进日志/命令行/其它文件 */
    var embedBase: String
        get() = sp.getString("embed_base", "") ?: ""
        set(v) { sp.edit().apply { putOrRemove("embed_base", v.trim()); invalidateEmbedTest() }.apply() }

    var embedKey: String
        get() = secret(SecretStore.K_EMBED_KEY)
        set(v) {
            if (!SecretStore.put(SecretStore.K_EMBED_KEY, v.trim())) {
                Log.e(TAG, "保险柜写失败：云端 embedding key 未落盘（拒绝写明文）")
            }
            sp.edit().apply { invalidateEmbedTest() }.apply()
        }

    var embedModel: String
        get() = sp.getString("embed_model", "") ?: ""
        set(v) { sp.edit().apply { putOrRemove("embed_model", v.trim()); invalidateEmbedTest() }.apply() }

    /** 「测试云端」的结论：true = 测通（才允许走云端） */
    var embedCloudOk: Boolean
        get() = sp.getBoolean("embed_cloud_ok", false)
        set(v) { sp.edit().putBoolean("embed_cloud_ok", v).apply() }

    /** 测通时记下的返回维度 */
    var embedCloudDim: Int
        get() = sp.getInt("embed_cloud_dim", 0)
        set(v) { sp.edit().putInt("embed_cloud_dim", v).apply() }

    /** 一次性写入云端接入点（设置页「保存」/adb 钩子用）—— ★ 改配置 ⇒ 测试结论作废 */
    fun setEmbedEndpoint(base: String, key: String, model: String) {
        sp.edit().apply {
            putOrRemove("embed_base", base.trim())
            putOrRemove("embed_model", model.trim())
            invalidateEmbedTest()
        }.apply()
        // ★ Q9：key 走保险柜（本地只此一处；空 = 删）
        if (!SecretStore.put(SecretStore.K_EMBED_KEY, key.trim())) {
            Log.e(TAG, "保险柜写失败：云端 embedding key 未落盘（拒绝写明文）")
        }
    }

    /** 「测试云端」写回结论（成功才记维度） */
    fun setEmbedCloudResult(ok: Boolean, dim: Int) {
        sp.edit().putBoolean("embed_cloud_ok", ok).putInt("embed_cloud_dim", if (ok) dim else 0).apply()
    }

    /** ★ 改过云端配置 ⇒ 上一次的「测通」不能再算数（必须重测） */
    private fun SharedPreferences.Editor.invalidateEmbedTest() {
        putBoolean("embed_cloud_ok", false); putInt("embed_cloud_dim", 0)
    }

    // ---------------- 角色覆盖 ----------------

    fun modelOverride(role: ModelRole): String = sp.getString(kModel(role), "") ?: ""

    // ★★ G1 压缩岗（2026-09-25）—— 两条旋钮 + 一条模板
    //   依据：10 号文档 + 外部源码对照（ChatService.kt:920-990 · commit 4391d5a）
    /** 自动压缩线：超过这么多【轮】就自动压（★ 比提醒线晚 10 轮 ⇒ 先提醒、后自动 ✓） */
    val compressTriggerTurns: Int get() = sp.getInt("compress_trigger_turns", 30)
    /** 保留：最近这么多【轮】原文 ★ 按轮不按条 —— 抗工具调用灌爆（作者 11:21 定 6 轮 ✓） */
    val compressKeepTurns: Int get() = sp.getInt("compress_keep_turns", 6)
    /** ★ 提醒开关（作者 11:21：设置里给一个，可不提醒 ✓） */
    val compressWarnEnabled: Boolean get() = sp.getBoolean("compress_warn_enabled", true)
    /** ★★ 两段式（作者 2026-09-25 11:12 定的）：**先提醒，到线才自动** ✓
     *   ① 到 `compressWarnTurns` 轮 ⇒ **提醒**（不花钱、不改模型看到的东西 ✓）
     *   ② 再到 `compressTriggerTurns` 轮 ⇒ **自动压**（★ 因为已经提醒过 ⇒ 不突然 ✓）
     *   ⇒ 想"只提醒、不自动" ⇒ 把这个开关关掉 ✓ */
    val compressAuto: Boolean get() = sp.getBoolean("compress_auto", true)
    /** 提醒线（轮）—— 到这儿就在当轮结算行里提一句 ✓ */
    val compressWarnTurns: Int get() = sp.getInt("compress_warn_turns", 20)
    /** 压缩提示词模板（占位符 `{content}` / `{locale}`）；空 = 用内置默认 ✓（模板可配 ✓） */
    val compressPrompt: String get() = sp.getString("compress_prompt", "") ?: ""

    // ★★ 上下文窗口 + 三条 token 线（2026-09-25 作者拍板 A 方案）
    //   数照 OpenClaw：reserve 16384 / soft 4000 / 保留 20000 ✓
    /** 上下文窗口人工覆盖（0 = 自动：种子表 → 兜底 128k ✓） */
    val contextWindowOverride: Int get() = sp.getInt("ctx_window_override", 0)
    /** 自动压线 = 窗口 − 这个预留（照 OpenClaw 的 reserveTokens ✓） */
    val compressReserveTokens: Int get() = sp.getInt("compress_reserve_tokens", 16_384)
    /** 软线（提醒线）= 自动线 − 这个（照 OpenClaw 的 softThresholdTokens ✓） */
    val compressSoftTokens: Int get() = sp.getInt("compress_soft_tokens", 4_000)
    /** 保留尾部 ≈ 这么多 token（照 OpenClaw 的 keepRecentTokens ✓） */
    val compressKeepTokens: Int get() = sp.getInt("compress_keep_tokens", 20_000)
    // ★★ 测试钩子用（TEST_PREF）：只暴露这几个【特定 setter】✓
    //   —— 不开“任意 key 的写口” ✗（安全：测试钩子不能变成后门 ✓）
    fun testSetWindowOverride(v: Int) { sp.edit().putInt("ctx_window_override", v).apply() }
    fun testSetCompressAuto(v: Boolean) { sp.edit().putBoolean("compress_auto", v).apply() }
    fun testSetWarnEnabled(v: Boolean) { sp.edit().putBoolean("compress_warn_enabled", v).apply() }
    fun testSetCompressTurns(warn: Int, auto: Int) {
        sp.edit().putInt("compress_warn_turns", warn).putInt("compress_trigger_turns", auto).apply()
    }
    fun testSetCompressTokens(reserve: Int, soft: Int, keep: Int) {
        sp.edit().putInt("compress_reserve_tokens", reserve)
            .putInt("compress_soft_tokens", soft).putInt("compress_keep_tokens", keep).apply()
    }
    /** 清回默认（把测试改过的键删掉 ⇒ 读的时候自然回默认值 ✓） */
    fun testResetCompress() {
        sp.edit().remove("ctx_window_override").remove("compress_auto").remove("compress_warn_enabled")
            .remove("compress_warn_turns").remove("compress_trigger_turns").remove("compress_keep_turns")
            .remove("compress_reserve_tokens").remove("compress_soft_tokens").remove("compress_keep_tokens")
            .apply()
    }
    /** 一行 dump（钩子 / UI 都能用 ✓） */
    fun dumpCompress(): String =
        "窗口覆盖=${contextWindowOverride} · auto=${compressAuto} · 提醒开=${compressWarnEnabled} · " +
            "轮线(warn=${compressWarnTurns}/auto=${compressTriggerTurns}) · " +
            "token 线(reserve=${compressReserveTokens}/soft=${compressSoftTokens}/keep=${compressKeepTokens})"

    // ---------------- ★★ 四档权限（2026-09-26 · 用户层：允许用哪几档 + 自动） ----------------
    //   规格：内部设计文档「两层」那一节
    //     · 用户管“用不用”（这一节）· 系统管“怎么用”（exec/TierRouter）
    //     · 默认：☑su ☑管理员 ☑adb ☐app ＋【自动】**默认开**
    //     · 关掉的档 ⇒ **永不使用**（TierRouter 会跳过并留日志）

    /** 某档是否被用户放行（★ 关了 = 永不使用） */
    /**
     * ★★ 口径 2026-09-26 21:10：**默认全关** ✗（开箱什么都不放行 ✓）
     *   用户开一次 ⇒ 长期有效（存设置、重启保留 ✓）；随时可关 ⇒ 关了**立即失效** ✓
     */
    fun tierEnabled(t: top.nephari.exec.PrivTier): Boolean = sp.getBoolean(kTier(t), false)

    fun setTierEnabled(t: top.nephari.exec.PrivTier, on: Boolean) {
        sp.edit().putBoolean(kTier(t), on).apply()
    }

    /**
     * ★★ 2026-11-27（su-inside-poc）：原 `helperEnabled`（助手总开关）改名为 `rootGranted` ——
     *   自研 root helper 已删，现在没有"助手"这个概念了；开关本身就是 **su 通道授权**，
     *   与【权限（四档）】的 su 档勾选框**同一口径**（一处开关、两处可见：
     *   勾上 ⇒ 立刻试 `su`，拿得到 uid=0 就算可用）。
     *   默认关 ✗；关着 ⇒ su 档如实不可用。
     */
    var rootGranted: Boolean
        get() = tierEnabled(top.nephari.exec.PrivTier.SU)
        set(v) { setTierEnabled(top.nephari.exec.PrivTier.SU, v) }

    /** 【自动】开关：默认开 —— 自动挑“最合适且可用”的那档；关 = 只试首选档、不降级 */
    var tierAuto: Boolean
        get() = sp.getBoolean("tier_auto", true)
        set(v) { sp.edit().putBoolean("tier_auto", v).apply() }

    private fun kTier(t: top.nephari.exec.PrivTier) = "tier_on_" + t.id

    /**
     * ★★ 2026-10-11（作者）：**沙盒「真 root 档」（不设防）—— 默认关**。
     *   · **关（默认）= 盒中 root**：沙盒内仍是 uid 0，但 helper 起沙盒时从 **bounding set** 摘掉
     *     能捅破盒子的能力（sys_admin / mknod / sys_ptrace / sys_rawio / sys_module / …）
     *     ⇒ 屋里 `apt` 照常，**出门那个 0 不算数**（这个思路与 user ns 同源，见 内部设计文档）
     *   · **开 = 真 root**：不裁能力 ＋ 挂载尊重 rw —— ⚠️ 沙盒里 `dd` 一条命令就能写砖
     *   ★ **权威在 helper 侧**（`<instDir>/.sandbox-tier`）。这里只是 App 记一份、进页面先显示；
     *     真实状态一律以 `sandbox.tier get` 的返回为准（进页面会刷一次、切档后回读一次）。
     */
    var sandboxTrueRoot: Boolean
        // ★★ 2026-10-17：两层 root —— 默认**受限**（false）；显式开 = 不受限
        get() = sp.getBoolean("sandbox_true_root", false)
        set(v) { sp.edit().putBoolean("sandbox_true_root", v).apply() }

    /**
     * ★★ 通用口 `host.PHONE_ROOT_EXEC`（口径 20:09：**别为了安全把 root 阉掉** ✗）
     *   开了 = **真·整机 root**（改系统 / 塞开机脚本 / 装东西 都能干）—— 不半吊子 ✗；
     *   但默认**不开** ＋ **显式开** ＋ 状态可见 ＋ 每条有记录 ＋ **能一键收回**（就是这个开关）。
     */
    /** ★ 通用口 host.exec 的授权（= 能力位 `host_exec`；旧名保留为别名。★ 默认「禁止」） */
    var phoneRootExec: Boolean
        get() = dangerGranted("host_exec")          // ★ 默认关
        set(v) { setDangerGranted("host_exec", v) }

    // ==================== ★★ 调用许可（口径 2026-09-26 20:27；乙-1 落模型 2026-09-27）====================
    // ① 一次授权 ⇒ 终身免验证（存设置、重启保留）✓ ② 用户随时能关掉 ⇒ 关掉即失效 ✓
    // ③ 危险动作默认**禁止**（= 旧的「默认关」）✓ ④ 判口 = 【唯一路由】（所有宿主动作只从 TierRouter 进）✓
    // ★★ 乙-1：粗/细粒度统一进 `exec.Perms`（三层：全局默认 / 按能力位 / 一次授权终身免验证）。
    //   下面这两个函数是**兼容壳**：旧键名（host_exec / uninstall / read_file / …）→ 新能力位。
    //   · dangerGranted(k)==true ⇔ 该能力位**有效态=自动**
    //   · setDangerGranted(k,true) ⇒ 设「自动」；false ⇒ 设「禁止」（都可随时改回）
    private fun kDangGuard(k: String) = "grant_" + k
    fun dangerGranted(k: String): Boolean {
        val slot = top.nephari.exec.PermSlot.entries.firstOrNull { it.id == k }
            ?: return sp.getBoolean(kDangGuard(k), false)
        return top.nephari.exec.Perms.effective(slot) == top.nephari.exec.PermState.AUTO
    }
    fun setDangerGranted(k: String, v: Boolean) {
        val slot = top.nephari.exec.PermSlot.entries.firstOrNull { it.id == k }
        if (slot != null) {
            top.nephari.exec.Perms.setSlot(
                slot, if (v) top.nephari.exec.PermState.AUTO else top.nephari.exec.PermState.DENY,
            )
        } else sp.edit().putBoolean(kDangGuard(k), v).apply()
    }

    /** 危险动作清单（★ 默认全关；名字可对账） */
    val DANGEROUS: List<Pair<String, String>> = listOf(
        "host_exec" to "通用口 host.exec（真·整机 root，一条命令）",
        "uninstall" to "卸载应用（host.uninstall）",
        // ★★ r172：文件进出口三件套（读 / 写 / 删）—— **一个组、开关分设、默认全关**
        "read_file" to "读文件（host.read_file；★ 读【受保护目录】只有 su）",
        "write_file" to "写文件（host.write_file；★ 写的是手机上的真文件）",
        "delete_file" to "删文件（host.delete_file；★ 删了就真没了）",
        "settings_put" to "改系统设置（host.settings.put）",
        // ★★ 2026-10-11（作者）：「沙盒真 root 档」**也是一个档位** —— 开一次长期有效，与 `host_exec` 同类
        //   ⇒ 进这张表、走**同一个**警告弹框（✗ 不再另写一个）。
        //   ⚠️ 区别在**确认之后干什么**：它不开宿主动作许可，而是切 **helper 的沙盒档位**（`<instDir>/.sandbox-tier`）。
        //     所以本表里记的是**「用户同意过」**，**实际开没开以 helper 为准**（`sandbox.tier get`）。
        //   ★ 设置页渲染危险动作列表时会**跳过它** —— 它有自己的卡片（「沙盒档位」那一节）。
        "sandbox_true_root" to "不受限 root（能碰分区/裸盘）",
        // ★★ 乙-4（2026-09-27）：`ui_control` 那格**已退役** —— 具体 `ui.*` 动作进许可表（能力位 `ui_actions`，
        //   默认**每次问**）；无障碍**档**本身由「无障碍执行器」那块管。✗ 不再留两套闸。
    )
    fun dangerLine(): String = "危险动作：" + DANGEROUS.joinToString("｜") { it.first + "=" + (if (dangerGranted(it.first)) "授权" else "关") }

    /** ★★ 乙-1：许可模型一行 dump（给设置页 / 钩子） */
    fun permLine(): String = top.nephari.exec.Perms.stateLine() + " ｜ " +
        top.nephari.exec.PermSlot.entries.joinToString("｜") { s ->
            s.id + "=" + top.nephari.exec.Perms.effective(s).label +
                "(" + top.nephari.exec.Perms.sourceOf(s) + ")"
        }

    // ==================== ★★ r182：本地工具（`local` 域）**域总闸** ====================
    //   形态定稿（作者 2026-09-27 02:59「行 听你的」⇒ 取①）：**拆掉 r179 那 6 个单独开关** ⇒ 只留两样：
    //     ① **一个「本地工具」域总闸**（默认开；关掉 ⇒ 这批工具**都不进模型清单** ＋ 调用**如实拒**）
    //     ② 一页**只读「能力清单」**（✅ 能用 / ⚠️ 要权限（点这里去授权）/ ✗ 用不了＋为什么；见 `LocalTools.capability`）
    //   ★ 要权限 / 碰隐私的工具 ⇒ **系统权限本身就是闸**（不给权限＝用不了，如实报 + 给跳转）
    //     —— ✗ 不自造第二套 per-tool 开关
    var localDomainOn: Boolean
        get() = sp.getBoolean("local_on", true)
        set(v) { sp.edit().putBoolean("local_on", v).apply() }
    /** ★ 秒表状态（单调时钟 `SystemClock.elapsedRealtime`，切后台照样走；存的是单调量不是 wall clock） */
    var swRunning: Boolean
        get() = sp.getBoolean("sw_running", false)
        set(v) { sp.edit().putBoolean("sw_running", v).apply() }
    var swStartElapsed: Long
        get() = sp.getLong("sw_start_elapsed", 0L)
        set(v) { sp.edit().putLong("sw_start_elapsed", v).apply() }
    var swAccumMs: Long
        get() = sp.getLong("sw_accum", 0L)
        set(v) { sp.edit().putLong("sw_accum", v).apply() }
    /** 一行 dump（设置页 / 钩子共用；如实） */
    fun localToolsLine(): String =
        "域总闸=" + (if (localDomainOn) "开" else "关") + "｜" +
            top.nephari.tools.LocalTool.entries.joinToString("｜") { t ->
                t.label + "=" + top.nephari.tools.LocalTools.capability(t).state
            }

    // ==================== ★★ r256：权限声明页「单个权限独立开关」的落盘 ====================
    //   口径（作者 2026-09-29 10:15「能不能给单个权限做单独开关」/ 10:21「原始权限名不显示」）：
    //     · 权限声明页每个「**App 侧可自控**」的权限给一个开关；
    //     · ✗ 这不是**系统授权**（那要去系统页手点）—— 是 **App 自己用不用**
    //       （关掉 ⇒ App **真的不调用**该功能，如实拒，✗ 不静默放行）；
    //     · 按【功能组】存：同组权限（如「图片 / 音频 / 外置存储」= 媒体）共用一个开关，
    //       切一处 ⇒ 同组各行**同步**亮暗（语义一致，✗ 不出现半开半关）；
    //     · 默认 **开**（保持既有行为，✗ 不改老用户）。
    fun permFeatureOn(feature: String): Boolean = sp.getBoolean("permfeature_" + feature, true)
    fun setPermFeature(feature: String, on: Boolean) {
        sp.edit().putBoolean("permfeature_" + feature, on).apply()
    }
    /** 一行 dump（设置页 / 自检钩子共用；如实） */
    fun permFeaturesLine(): String =
        top.nephari.tools.PermGate.ALL.joinToString("｜") { f ->
            f + "=" + (if (permFeatureOn(f)) "开" else "关")
        }

    // ==================== ★★ r186：沙盒网络开关（`unshare -n`） ====================
    //   口径（作者 2026-09-27 03:34 定）：**默认【开】**。
    //   关 ⇒ 起沙盒时用 busybox `unshare -n`（新 network namespace ⇒ **无网**）——
    //       沙盒里 apt/curl **失败要如实报**；★ App 侧功能（天气那种）**不受影响**。
    //   切换后**下次沙盒调用即生效**（持久化在 Prefs）。
    var sandboxNetOn: Boolean
        get() = sp.getBoolean("sandbox_net_on", true)
        set(v) { sp.edit().putBoolean("sandbox_net_on", v).apply() }

    /** 一行 dump（设置页 / 钩子共用；如实） */
    fun sandboxNetLine(): String =
        "沙盒网络=" + (if (sandboxNetOn) "开" else "关（unshare -n ⇒ 沙盒内无网）")

    // ==================== ★★ r184：天气（`local_weather`）＋ 位置来源 ====================
    //   口径（交接 r184）：数据源 Open-Meteo（免费免 key）；位置来源两档
    //     ① 手动城市（**默认**、零权限）② **取一次**粗定位（ACCESS_COARSE_LOCATION，用户开了权限才用）
    //   ★ 系统权限就是闸 —— 没授权 ⇒ 如实报「没位置权限」＋给跳转（✗ 不自造第二套开关）
    //   ✗ 不后台定位、✗ 不申请 ACCESS_BACKGROUND_LOCATION

    /** 手动城市（默认来源；★ 默认值设为常用城市，让开箱即可用） */
    var weatherCity: String
        get() = sp.getString("weather_city", "北京")?.trim().orEmpty()
        set(v) { sp.edit().putString("weather_city", v.trim()).apply() }

    /** 位置来源：`city`（手动城市，默认）/ `coarse`（取一次粗定位） */
    var weatherSource: String
        get() = if (sp.getString("weather_source", "city") == "coarse") "coarse" else "city"
        set(v) { sp.edit().putString("weather_source", if (v == "coarse") "coarse" else "city").apply() }

    /** 最近一次取到的粗定位（给设置页显示；★ 只存坐标，不存任何其他位置信息） */
    var weatherLat: Double
        get() = Double.fromBits(sp.getLong("weather_lat_bits", 0L))
        set(v) { sp.edit().putLong("weather_lat_bits", v.toBits()).apply() }
    var weatherLon: Double
        get() = Double.fromBits(sp.getLong("weather_lon_bits", 0L))
        set(v) { sp.edit().putLong("weather_lon_bits", v.toBits()).apply() }
    var weatherLocAt: Long
        get() = sp.getLong("weather_loc_at", 0L)
        set(v) { sp.edit().putLong("weather_loc_at", v).apply() }

    // ★★ r279（A2）：`local_location` 工具 —— **默认关**（给模型主动问「你在哪」的能力）。
    //   用一次取一次 · ✗ 不后台/不引 SDK · 权限缺/取不到 ⇒ 如实报原文。
    var locationToolOn: Boolean
        get() = sp.getBoolean("local_location_on", false)
        set(v) { sp.edit().putBoolean("local_location_on", v).apply() }

    // ★★ r288：`local_wifi`（WiFi 信息）—— **默认关**（与 `local_location` 一致）。
    //   ★ SSID 要「定位权限」（Android 10+）⇒ 没授权如实说「要定位权限」（✗ 不谎报成 WiFi 名）。
    //   ★ ✗ 不能程序化开/关 WiFi（Android 10+ 基本禁止）⇒ 只能如实说「请你自己开」。
    var wifiToolOn: Boolean
        get() = sp.getBoolean("local_wifi_on", false)
        set(v) { sp.edit().putBoolean("local_wifi_on", v).apply() }

    // ★★ r288：`local_bluetooth`（蓝牙）—— **默认关**（与 `local_location` / `local_wifi` 一致）。
    //   ★ 只给**设备名 / 类型**，✗ **不给 MAC / 地址**；✗ 不能程序化开/关蓝牙；✗ 不后台/定时扫描。
    var bluetoothToolOn: Boolean
        get() = sp.getBoolean("local_bluetooth_on", false)
        set(v) { sp.edit().putBoolean("local_bluetooth_on", v).apply() }

    /** 一行 dump（设置页 / 钩子共用；如实报位置来源与上次粗定位） */
    fun weatherLine(): String {
        val src = if (weatherSource == "coarse") "取一次粗定位" else "手动城市"
        val city = if (weatherCity.isBlank()) "（未设）" else weatherCity
        val fix = if (weatherLocAt > 0) {
            val ts = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT)
                .format(java.util.Date(weatherLocAt))
            String.format(java.util.Locale.ROOT, "上次粗定位 %.4f,%.4f（%s）", weatherLat, weatherLon, ts)
        } else "未取过粗定位"
        return "来源=$src｜城市=$city｜$fix"
    }

    // ==================== ★★ r176：adb 无线调试「配对」身份（无 root 机的正路） ====================
    //   配对成功 ⇒ 设备把本 App 的证书公钥记进信任账 ⇒ 之后走「已配对通道」直连无线 connect 口。
    //   ★ 6 位码**不落盘**（只在内存里用一次）。
    var adbPaired: Boolean
        get() = sp.getBoolean("adb_paired", false)
        set(v) { sp.edit().putBoolean("adb_paired", v).apply() }

    /** 上次配对用的端口（仅供参考/复连提示；端口每次都可能变） */
    var adbPairPort: Int
        get() = sp.getInt("adb_pair_port", 0)
        set(v) { sp.edit().putInt("adb_pair_port", v).apply() }

    var adbPairedAt: Long
        get() = sp.getLong("adb_paired_at", 0L)
        set(v) { sp.edit().putLong("adb_paired_at", v).apply() }

    // ==================== ★★ r194（乙-3）：adb 档合并后「状态面」====================
    //   有线/无线只是同一档的两种接入法 ⇒ 记「当前选哪一种」+「上次连接结果」（UI 状态卡用）
    /** 接入法：wireless（推荐）/ wired */
    var adbMode: String
        get() = sp.getString("adb_mode", "wireless") ?: "wireless"
        set(v) { sp.edit().putString("adb_mode", v).apply() }
    var adbLastOk: Boolean
        get() = sp.getBoolean("adb_last_ok", false)
        set(v) { sp.edit().putBoolean("adb_last_ok", v).apply() }
    var adbLastLineText: String
        get() = sp.getString("adb_last_line", "") ?: ""
        set(v) { sp.edit().putString("adb_last_line", v).apply() }
    var adbLastAt: Long
        get() = sp.getLong("adb_last_at", 0L)
        set(v) { sp.edit().putLong("adb_last_at", v).apply() }

    /** 上次成功/失败 一行如实描述（UI 状态卡用） */
    fun adbLastLine(): String {
        if (adbLastAt <= 0L) return "还没记录（点「连接」或「重连」会有）"
        val ts = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.ROOT)
            .format(java.util.Date(adbLastAt))
        return (if (adbLastOk) "✓ " else "✗ ") + ts + " ｜ " + adbLastLineText
    }

    /** 一行如实描述（UI / 钩子共用） */
    fun adbPairLine(): String {
        if (!adbPaired) return "未配对（无线 connect 口会因「证书不被信任」被拒 ⇒ 先在这里配对一次）"
        val ts = if (adbPairedAt > 0) java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT)
            .format(java.util.Date(adbPairedAt)) else "?"
        return "已配对 ✓（$ts ｜ 上次配对端口 ${if (adbPairPort > 0) adbPairPort else "?"}）"
    }

    // ==================== ★★ r175：无障碍（ui 域「眼睛和手」） ====================
    /** 「无障碍曾被开过」—— 用于识别 Android 14+ 装/更新 App 后被吊销的情形 */
    var a11yWasOn: Boolean
        get() = sp.getBoolean("a11y_was_on", false)
        set(v) { sp.edit().putBoolean("a11y_was_on", v).apply() }

    /** 装包后**自动重开**无障碍（默认开；走 adb/su 自开；关 = 只提示不自动动） */
    var a11yAutoReenable: Boolean
        get() = sp.getBoolean("a11y_auto_reenable", true)
        set(v) { sp.edit().putBoolean("a11y_auto_reenable", v).apply() }

    // ==================== ★★ 文件进出口（授权目录）—— 清单**只在设置页变** ====================
    //  ① 清单存 **App 私有** ✓（模型改不到）② 只在设置页变 ✓ ③ helper 校验来路 ✓
    //  ④ 界面可见、可撤 ✓ ⑤ 模型只能【**申请**】✓（申请 ≠ 清单）
    fun mountList(): List<String> = (sp.getStringSet("mount_list", emptySet()) ?: emptySet()).sorted()
    /**
     * ★★ 口径更正 2026-09-26 21:16（作者）：**沙盒里【不许有可写挂载】**
     *   读 ⇒ 只读挂载 ✓ ／ 写 ⇒ **只走 `host.*`** ✓
     *   理由：可写挂载 = 又开一条“在沙盒里动手机”的路（只能靠说明/日志提醒 = **软约束** ✗）；
     *        只读则从**根上不存在**“在沙盒里删手机文件”（**硬约束** ✓）
     *   ⇒ 所以 `ro` 参数**忽略**、一律只读（保留参数仅为兼容调用点）
     */
    fun addMount(path: String, ro: Boolean = true) {
        val p = path.trim().trimEnd('/').ifBlank { return }
        val s = (sp.getStringSet("mount_list", emptySet()) ?: emptySet()).toMutableSet()
        s.removeAll { it.substringBefore('|') == p }
        s.add(p + "|ro")          // ★ 永远只读
        sp.edit().putStringSet("mount_list", s).apply()
        // 加进清单就不再算“申请”
        val q = (sp.getStringSet("mount_requests", emptySet()) ?: emptySet()).toMutableSet()
        q.removeAll { it.substringBefore('|') == p }
        sp.edit().putStringSet("mount_requests", q).apply()
    }
    fun removeMount(path: String) {
        val p = path.trim().trimEnd('/')
        val s = (sp.getStringSet("mount_list", emptySet()) ?: emptySet()).toMutableSet()
        s.removeAll { it.substringBefore('|') == p }
        sp.edit().putStringSet("mount_list", s).apply()
    }

    /** ★ 模型只能【申请】：写到这里（给用户看），**不进清单** ✗ */
    fun mountRequests(): List<String> = (sp.getStringSet("mount_requests", emptySet()) ?: emptySet()).sorted()

    /** ★ 用户在设置页点【拒绝】⇒ 把这笔申请丢掉（**不进清单** ✗） */
    fun rejectMountRequest(path: String) {
        val p = path.trim().trimEnd('/')
        val q = (sp.getStringSet("mount_requests", emptySet()) ?: emptySet()).toMutableSet()
        q.removeAll { it.substringBefore('|') == p }
        sp.edit().putStringSet("mount_requests", q).apply()
    }

    fun requestMount(path: String, why: String = "") {
        val p = path.trim().trimEnd('/').ifBlank { return }
        val q = (sp.getStringSet("mount_requests", emptySet()) ?: emptySet()).toMutableSet()
        q.add(p)
        sp.edit().putStringSet("mount_requests", q).apply()
    }

    fun mountLine(): String {
        val l = mountList(); val q = mountRequests()
        return "授权目录：" + (if (l.isEmpty()) "（无）" else l.joinToString(" ")) +
            "｜申请中：" + (if (q.isEmpty()) "（无）" else q.joinToString(" "))
    }

    // ==================== ★★ 授权形态两档（作者 21:09）====================
    /** A · 全权授权：允许**模型自己挂任何目录**（= 能碰整个手机）；★ 默认关 */
    var allowModelMount: Boolean
        get() = sp.getBoolean("allow_model_mount", false)
        set(v) { sp.edit().putBoolean("allow_model_mount", v).apply() }

    /**
     * B · 常用文件夹预设 —— ★ 用**系统真实的公共目录** ✗别硬编码猜路径（不同 ROM 会踩空）
     *   用户勾一个 = 一个目录进挂载清单 ✓（支持「＋自定义」走 addMount ✓）
     */
    fun commonFolders(): List<Pair<String, String>> {
        fun pub(d: String) = runCatching {
            android.os.Environment.getExternalStoragePublicDirectory(d).absolutePath
        }.getOrDefault("")
        return listOf(
            "下载" to pub(android.os.Environment.DIRECTORY_DOWNLOADS),
            "图片" to pub(android.os.Environment.DIRECTORY_PICTURES),
            "相机" to pub(android.os.Environment.DIRECTORY_DCIM),
            "文档" to pub(android.os.Environment.DIRECTORY_DOCUMENTS),
            "音乐" to pub(android.os.Environment.DIRECTORY_MUSIC),
            "影片" to pub(android.os.Environment.DIRECTORY_MOVIES),
            // ★ 2026-09-26：「文件管理（挂载）」页要的那几项（桌面是作者点名的）
            //   ⚠️ 桌面：Android **没有** DIRECTORY_DESKTOP 这个常量 ⇒ 只能走同一个 API 用字面量 "Desktop"
            //      （仍然**不是**手写路径 —— 由 Environment 解析，拿不到就自然为空 ⇒ 被下面 filter 掉 ✓）
            "桌面" to pub("Desktop"),
        ).distinctBy { it.second.trimEnd('/') }.filter { it.second.isNotBlank() }
    }

    /**
     * ★★ 常用文件夹的**面板**口径（给「文件管理（挂载）」页显示用）
     *   · label = 人话名；path = 系统真实公共目录（`Environment` 读出来的，**不硬编码猜**）
     *   · 探不到 / 不存在的目录**不列**（宁可少列，不可列个点不动的 ✗）
     */
    fun commonFoldersPresent(): List<Pair<String, String>> = commonFolders().filter { (_, path) ->
        runCatching { java.io.File(path).exists() }.getOrDefault(false)
    }

    /** 界面用：“沙盒现在能看见：下载 ✓ 图片 ✓ …”（取消勾选 ⇒ 下一条命令起就不挂 ✓） */
    fun sandboxVisibleLine(): String {
        val allowed = mountList().map { it.substringBefore('|') }
        val hit = commonFolders().filter { allowed.contains(it.second.trimEnd('/')) }.map { it.first }
        val custom = allowed.filter { p -> commonFolders().none { it.second.trimEnd('/') == p } }
        val s = buildString {
            if (hit.isNotEmpty()) append(hit.joinToString(" / "))
            if (custom.isNotEmpty()) { if (isNotEmpty()) append(" / "); append(custom.joinToString(" / ")) }
        }
        val head = if (allowModelMount) "沙盒现在能看见：**全部**（A · 全权已开）" else "沙盒现在能看见："
        return head + if (s.isEmpty() && !allowModelMount) "（无）" else s
    }

    /** 清单 → 下发给 helper 的 plan（JSON 原文；签名就对它算） */
    fun planJson(): String {
        val arr = org.json.JSONArray()
        mountList().forEach { e ->
            val p = e.substringBefore('|')
            val name = p.trimEnd('/').substringAfterLast('/').ifBlank { "root" }
            // ★ 口径 21:16：一律 ro（沙盒里**不存在可写挂载**）
            arr.put(org.json.JSONObject().apply { put("src", p); put("name", name); put("ro", true) })
        }
        return arr.toString()
    }

    fun baseOverride(role: ModelRole): String = sp.getString(kBase(role), "") ?: ""

    // ───────────────────────── ★★ 2026-10-17（B8）：语音唤醒 ─────────────────────────

    /** 常听开关（默认关 —— 一直占麦克风、耗电，得用户自己点头） */
    var wakeOn: Boolean
        get() = sp.getBoolean("wake_on", false)
        set(v) = sp.edit().putBoolean("wake_on", v).apply()

    /** 唤醒词（逗号分隔可写多个，如「尼法瑞,嘿 尼法瑞」）—— 走 Vosk 语法白名单，保存即生效 */
    var wakePhrase: String
        get() = sp.getString("wake_phrase", "尼法瑞") ?: "尼法瑞"
        set(v) = sp.edit().putString("wake_phrase", v).apply()

    /**
     * ★★ 2026-10-17（作者要的「顶部灵动岛 + 底部 Siri 球」）：唤醒后**弹浮窗**而不是切全屏。
     *   默认开 —— 唤醒是为了"说一句话就走"，不该把人从正在做的事里拽出去。
     *   浮窗靠无障碍的 TYPE_ACCESSIBILITY_OVERLAY（不需要「显示在其他应用上层」）；
     *   无障碍没开时自动回落到原来的全屏语音会话，不静默失败。
     */
    var wakeOverlay: Boolean
        get() = sp.getBoolean("wake_overlay", true)
        set(v) = sp.edit().putBoolean("wake_overlay", v).apply()

    /**
     * ★★ 2026-10-17（作者要的"灵敏度"）：唤醒灵敏度档位 1..5。
     *   映射到 sherpa 的 `keywords_score`（离线实测：1.5→2/6、3→3/6、4.5→?、6→4/6、9→?）。
     *   改完要重启常听才生效（引擎启动时才读）。
     */
    var wakeSensitivity: Int
        get() = sp.getInt("wake_sensitivity", 4)
        set(v) = sp.edit().putInt("wake_sensitivity", v.coerceIn(1, 5)).apply()

    /** 档位 → keywords_score */
    val wakeScore: Float
        get() = when (wakeSensitivity.coerceIn(1, 5)) {
            1 -> 1.5f
            2 -> 3.0f
            3 -> 4.5f
            4 -> 6.0f
            else -> 9.0f
        }

    /**
     * ★★ 2026-10-17（作者：「跟小爱一样 做个连续对话的开关」）：浮窗答完后**继续听**，
     *   不用重新喊唤醒词；一段时间没说话就自己收。
     */
    var voiceContinuous: Boolean
        get() = sp.getBoolean("voice_continuous", false)
        set(v) = sp.edit().putBoolean("voice_continuous", v).apply()

    /** 浮窗那条对话的会话 id（0 = 还没建，第一次唤醒时建一条叫「唤醒浮窗」的） */
    var wakeOverlayConv: Long
        get() = sp.getLong("wake_overlay_conv", 0L)
        set(v) = sp.edit().putLong("wake_overlay_conv", v).apply()

    /** ★ 原样读写一个字符串键（给"列表类"配置用；✗ 不另造一堆强类型 API） */
    fun rawString(key: String): String = sp.getString(key, "") ?: ""
    fun putRawString(key: String, value: String) = sp.edit().putString(key, value).apply()

    // ───────────────────────── ★★ 2026-10-17（A5）：每个模型的请求参数 ─────────────────────────

    /** 一条模型参数（null = 不传，走服务端默认） */
    data class ModelParams(val temperature: Double? = null, val topP: Double? = null, val maxTokens: Int? = null) {
        val isDefault: Boolean get() = temperature == null && topP == null && maxTokens == null
        fun toJson(): String = org.json.JSONObject().apply {
            temperature?.let { put("temperature", it) }
            topP?.let { put("top_p", it) }
            maxTokens?.let { put("max_tokens", it) }
        }.toString()
    }

    fun modelParams(connId: String, model: String): ModelParams {
        val raw = sp.getString("mparam_" + connId + "_" + model, "") ?: ""
        if (raw.isBlank()) return ModelParams()
        return runCatching {
            val o = org.json.JSONObject(raw)
            ModelParams(
                temperature = if (o.has("temperature")) o.getDouble("temperature") else null,
                topP = if (o.has("top_p")) o.getDouble("top_p") else null,
                maxTokens = if (o.has("max_tokens")) o.getInt("max_tokens") else null,
            )
        }.getOrDefault(ModelParams())
    }

    fun setModelParams(connId: String, model: String, p: ModelParams) {
        val k = "mparam_" + connId + "_" + model
        if (p.isDefault) sp.edit().remove(k).apply() else sp.edit().putString(k, p.toJson()).apply()
    }

    /**
     * ★★ 2026-12-05：**模型级提示词**（只对这一个模型生效）。
     *   用途：同一把 key 下，某些模型要额外的"说话方式/格式/领域"约束。
     *   ★ 只追加到 system 末尾（最低优先级）；✗ 不加参数、不改工具表。
     */
    fun modelPrompt(connId: String, model: String): String =
        sp.getString("mprompt_" + connId + "_" + model, "") ?: ""

    fun setModelPrompt(connId: String, model: String, text: String) {
        val k = "mprompt_" + connId + "_" + model
        if (text.isBlank()) sp.edit().remove(k).apply() else sp.edit().putString(k, text.trim()).apply()
    }

    /**
     * ★★ 2026-12-05：**人格级**模型参数（优先级高于连接/模型级）。
     *   存 sp 而不是加列 —— 无需迁移；`extras`（外部包导入）由 `PersonaStore.paramsOf` 兜底。
     */
    fun personaParams(personaId: Long): ModelParams {
        if (personaId <= 0L) return ModelParams()
        val raw = sp.getString("pparam_" + personaId, "") ?: ""
        return parseParams(raw)
    }

    fun setPersonaParams(personaId: Long, p: ModelParams) {
        if (personaId <= 0L) return
        val k = "pparam_" + personaId
        if (p.isDefault) sp.edit().remove(k).apply() else sp.edit().putString(k, p.toJson()).apply()
    }

    /**
     * ★★ 2026-12-05：**人格级能力开关**（每人格独立）。
     * 目前四把：`websearch`（联网搜索工具）、`mcp`（MCP 服务器工具）、`convsys`（会话能否覆盖 system）、
     * `device`（★ 允许操作手机：宿主域 `host_*` ＋ 点屏输入 `ui_*`）。
     * 默认 **true = 不额外限制**（关掉才是不给）；`device` 另有一条口径：**角色卡人格没设过就是不给**
     * （见 `tools/ToolRegistry.kt` 的 `deviceAllowed`）。
     */
    fun personaFlag(personaId: Long, key: String): Boolean =
        if (personaId <= 0L) true else sp.getBoolean("pflag_" + personaId + "_" + key, true)

    /** 同上，但**默认值由调用方给**（`device` 这种「不同人格默认不同」的开关要用它） */
    fun personaFlag(personaId: Long, key: String, def: Boolean): Boolean =
        if (personaId <= 0L) def else sp.getBoolean("pflag_" + personaId + "_" + key, def)

    /** 这个开关**用户显式设过**吗（✗ 别拿默认值当已设置；角色卡默认关就靠它分「没设过」） */
    fun hasPersonaFlag(personaId: Long, key: String): Boolean =
        personaId > 0L && sp.contains("pflag_" + personaId + "_" + key)

    fun setPersonaFlag(personaId: Long, key: String, on: Boolean) {
        if (personaId <= 0L) return
        sp.edit().putBoolean("pflag_" + personaId + "_" + key, on).apply()
    }

    /** ★★ 2026-12-05：人格级正则替换（存 sp JSON；空 = 没自定义，回落 extras 里的导入值） */
    fun personaRegexes(personaId: Long): String =
        if (personaId <= 0L) "" else (sp.getString("preg_" + personaId, "") ?: "")

    fun setPersonaRegexes(personaId: Long, json: String) {
        if (personaId <= 0L) return
        val k = "preg_" + personaId
        if (json.isBlank()) sp.edit().remove(k).apply() else sp.edit().putString(k, json).apply()
    }

    /** JSON → [ModelParams]（连接级与人格级共用同一套解析，✗ 别各写一份） */
    fun parseParams(raw: String): ModelParams {
        if (raw.isBlank()) return ModelParams()
        return runCatching {
            val o = org.json.JSONObject(raw)
            ModelParams(
                temperature = if (o.has("temperature")) o.getDouble("temperature") else null,
                topP = if (o.has("top_p")) o.getDouble("top_p") else null,
                maxTokens = if (o.has("max_tokens")) o.getInt("max_tokens") else null,
            )
        }.getOrDefault(ModelParams())
    }

    /** ★★ 2026-10-17（A6）：多 key 轮换的下标（按连接记；重启后接着轮，不从头开始） */
    fun keyRR(connId: String): Int = sp.getInt("keyrr_" + connId, 0)
    fun setKeyRR(connId: String, v: Int) = sp.edit().putInt("keyrr_" + connId, v).apply()

    /** 有多少模型设了自定义参数（设置页副标题用） */
    fun customParamCount(): Int = runCatching {
        sp.all.keys.count { it.startsWith("mparam_") }
    }.getOrDefault(0)

    // ───────────────────────── ★★ 2026-10-17：回复完成通知的细化（A2）─────────────────────────

    /** 单个会话**静音**（会话列表长按菜单里切） */
    fun convMuted(convId: Long): Boolean = sp.getBoolean("notify_mute_" + convId, false)
    fun setConvMuted(convId: Long, on: Boolean) {
        sp.edit().putBoolean("notify_mute_" + convId, on).apply()
    }

    /** 免打扰总开关（只在**关掉**的那段时间不弹；跨夜按 start>end 处理） */
    var notifyDndOn: Boolean
        get() = sp.getBoolean("notify_dnd_on", false)
        set(v) { sp.edit().putBoolean("notify_dnd_on", v).apply() }

    /** 免打扰开始/结束（当天分钟数；默认 22:00 → 08:00） */
    var notifyDndStart: Int
        get() = sp.getInt("notify_dnd_start", 22 * 60)
        set(v) { sp.edit().putInt("notify_dnd_start", v).apply() }
    var notifyDndEnd: Int
        get() = sp.getInt("notify_dnd_end", 8 * 60)
        set(v) { sp.edit().putInt("notify_dnd_end", v).apply() }

    /** 现在是不是在免打扰时段里（纯函数在 [inWindow]，单测直接测它） */
    fun inDndNow(nowMin: Int = currentMinutes()): Boolean =
        notifyDndOn && inWindow(nowMin, notifyDndStart, notifyDndEnd)

    /**
     * ★★ 2026-10-17：免打扰**时间窗**（纯函数，不碰设置 ⇒ 可单测）。
     *   `start < end` 当天窗口；`start > end` 跨夜（22:00–08:00）；相等 = 空窗（不打扰）。
     */
    fun inWindow(nowMin: Int, start: Int, end: Int): Boolean {
        if (start == end) return false
        val s = ((start % 1440) + 1440) % 1440
        val e = ((end % 1440) + 1440) % 1440
        val n = ((nowMin % 1440) + 1440) % 1440
        return if (s < e) n in s until e else (n >= s || n < e)
    }

    private fun currentMinutes(): Int {
        val c = java.util.Calendar.getInstance()
        return c.get(java.util.Calendar.HOUR_OF_DAY) * 60 + c.get(java.util.Calendar.MINUTE)
    }

    /** ★ Q9：岗位 key 走保险柜（不在 sp 明文里） */
    fun keyOverride(role: ModelRole): String = secret(kKey(role))

    fun setRole(role: ModelRole, model: String, base: String, key: String) {
        sp.edit().apply {
            putOrRemove(kModel(role), model.trim())
            putOrRemove(kBase(role), base.trim())
        }.apply()
        if (!SecretStore.put(kKey(role), key.trim())) {
            Log.e(TAG, "保险柜写失败：岗位 " + role.name + " 的 key 未落盘（拒绝写明文）")
        }
    }

    /**
     * 解析该角色的接入点。null = **主模型也没配**（App 等于没脑子）。
     *
     * ★ r90 修 bug（G1 判据「无值的走回落链」）：
     *   之前 `VISION/COMPRESS/ASR/TTS` 的 `needsOwnModel=true` ⇒ **留空 = 未配置、根本不回落**，
     *   与 doc 10 定案（**留空 = 回落主模型，能不能用由能力位裁决**）不一致。
     *   ⇒ 现在：**非主模型岗位留空 ⇒ 一律回落主模型**。
     *   ⚠️ **能力位由调用点判**：主模型没那个能力（视觉 / 音频输入出 / 长上下文）时，调用点要走
     *   `nextFallback` 那一级，**别把图直接发给看不了图的模型** —— 那是 doc 10 点名的坑。
     */
    /**
     * ★★ 2026-12-05：**唯一的 endpoint 解析口**（✗ 不写 last_used —— 那是 [endpointFor] 的事）。
     *
     * 为什么要它：`AgentEngine.client()` / `TavernModelSeat` / `MemoryDream` / `VisionRouter` 这些
     * 地方原来各自拼一份「baseUrl + apiKey + model」，**而 key 的常态存放处是连接池** ⇒
     * 主配置空的时候它们全发不出 `Authorization` 头（DeepSeek 回 `Authentication Fails (governor)`）。
     * 口径一旦分散，就漏一处算一处 —— 所以往后**只准从这里拿 endpoint**。
     *
     * @param preferredModel 非空优先（主模型要吃 `resolvedModel()` 那层会话/人格覆盖）
     */
    fun resolveEndpoint(role: ModelRole, preferredModel: String = ""): Endpoint? {
        val m = if (role == ModelRole.CHAT) {
            preferredModel.ifBlank { model }
        } else {
            preferredModel.ifBlank { modelOverride(role) }.ifBlank { model }   // ★ 留空 = 回落主模型
        }
        if (m.isBlank()) return null
        val b = if (role == ModelRole.CHAT) baseUrl else baseOverride(role).ifBlank { baseUrl }
        return Endpoint(b, effectiveKey(role, b), m, pathFor(b), reasoningFor(b))
    }

    /**
     * ★★ 2026-12-05：**唯一的 key 解析口** —— 岗位 key → 主配置 key → 池里同 baseUrl 那条连接的 key。
     *   最后一跳是 r318 才补上的（以前只有 UI 会回落、引擎不会）。
     *   ✗ 别在调用点再写 `ifBlank { … }`：漏一处就是一个 401 governor。
     */
    fun effectiveKey(role: ModelRole, base: String = baseUrl): String =
        KeyChain.pick(
            roleKey = if (role == ModelRole.CHAT) "" else keyOverride(role),
            mainKey = apiKey,
            poolKey = runCatching { top.nephari.data.ModelStore.keyForBase(base) }.getOrDefault(""),
        )

    /**
     * 解析该角色的接入点。null = **主模型也没配**（App 等于没脑子）。
     *
     * ★ r90 修 bug（G1 判据「无值的走回落链」）：
     *   之前 `VISION/COMPRESS/ASR/TTS` 的 `needsOwnModel=true` ⇒ **留空 = 未配置、根本不回落**，
     *   与 doc 10 定案（**留空 = 回落主模型，能不能用由能力位裁决**）不一致。
     *   ⇒ 现在：**非主模型岗位留空 ⇒ 一律回落主模型**。
     *   ⚠️ **能力位由调用点判**：主模型没那个能力（视觉 / 音频输入出 / 长上下文）时，调用点要走
     *   `nextFallback` 那一级，**别把图直接发给看不了图的模型** —— 那是 doc 10 点名的坑。
     */
    fun endpointFor(role: ModelRole, preferredModel: String = ""): Endpoint? {
        val ep = resolveEndpoint(role, preferredModel) ?: return null
        markUsed(role, ep.model)                 // ★ G1 第四态：解析即被用
        return ep
    }

    /** ★ r277：该 baseUrl 对应的池子连接决定生效路径（没对上 ⇒ 默认 `/chat/completions`） */
    private fun pathFor(base: String): String =
        runCatching { top.nephari.data.ModelStore.pathForBase(base) }.getOrDefault("/chat/completions")

    /** ★ r277：该 baseUrl 是否回传历史思考（认不出的家 ⇒ false，一个字段都不发） */
    private fun reasoningFor(base: String): Boolean =
        runCatching { top.nephari.data.ModelStore.sendReasoningForBase(base) }.getOrDefault(false)

    fun isConfigured(role: ModelRole): Boolean = endpointFor(role) != null

    // ==================== ★★ r204（乙-13）：备份 / 还原设置 ====================
    //   口径（设计 §3）：本地/SAF 目录（零特殊权限）＋ 自动备份开关（频率 ＋ 保留 N 份轮转）
    //   ★ key 一定要带（作者 09-27 17:04 定）⇒ 含 key 即要求口令；口令**不存**（每次导出时现输入）

    /** 备份内容开关（“备份内容：☑设置 ☑人格 ☑记忆 ☑会话 ☐工作区文件 ☑用户档案 ☑key”） */
    fun backupOptions(): top.nephari.backup.BackupManager.Options = top.nephari.backup.BackupManager.Options(
        settings = sp.getBoolean("bk_settings", true),
        personas = sp.getBoolean("bk_personas", true),
        memories = sp.getBoolean("bk_memories", true),
        conversations = sp.getBoolean("bk_conversations", true),
        workspaceFiles = sp.getBoolean("bk_wsfiles", false),
        keys = sp.getBoolean("bk_keys", true),
        profile = sp.getBoolean("bk_profile", true),
    )

    fun setBackupOptions(o: top.nephari.backup.BackupManager.Options) {
        sp.edit()
            .putBoolean("bk_settings", o.settings).putBoolean("bk_personas", o.personas)
            .putBoolean("bk_memories", o.memories).putBoolean("bk_conversations", o.conversations)
            .putBoolean("bk_wsfiles", o.workspaceFiles).putBoolean("bk_keys", o.keys)
            .putBoolean("bk_profile", o.profile)
            .apply()
    }

    /** SAF 目标目录（空 = 用本机目录）；由 ACTION_OPEN_DOCUMENT_TREE 选后持久化 */
    var backupDirUri: String
        get() = sp.getString("bk_dir_uri", "") ?: ""
        set(v) { sp.edit().putString("bk_dir_uri", v.trim()).apply() }

    /** 自动备份开关 */
    var backupAuto: Boolean
        get() = sp.getBoolean("bk_auto", false)
        set(v) { sp.edit().putBoolean("bk_auto", v).apply() }

    /** 频率（天）：1 = 每天，7 = 每周 */
    var backupIntervalDays: Int
        get() = sp.getInt("bk_interval", 1).coerceIn(1, 30)
        set(v) { sp.edit().putInt("bk_interval", v.coerceIn(1, 30)).apply() }

    /** 保留份数（轮转；<=0 = 不滚） */
    var backupKeep: Int
        get() = sp.getInt("bk_keep", 5).coerceIn(0, 100)
        set(v) { sp.edit().putInt("bk_keep", v.coerceIn(0, 100)).apply() }

    /** 上次自动备份时间 */
    var backupLastAt: Long
        get() = sp.getLong("bk_last_at", 0L)
        set(v) { sp.edit().putLong("bk_last_at", v).apply() }

    /** ★ 自动备份口令（★ **不存明文** —— 存保险柜；自动备份没口令就跳过并如实提示） */
    var backupAutoPass: String
        get() = secret(SecretStore.K_AUTO_PASS)
        set(v) { if (v.isBlank()) SecretStore.remove(SecretStore.K_AUTO_PASS) else SecretStore.put(SecretStore.K_AUTO_PASS, v) }

    /** ★★ r209：保险柜一览（★ 业务 key 与**本机自用口令**分开报）—— 设置页/自检共用（只给名字/条数，✗ 不给值） */
    fun vaultLine(): String {
        val biz = SecretStore.businessNames()
        val res = SecretStore.reservedNames()
        // ★ r318：登录凭据（ChatGPT 套餐的 token）单列，✗ 不混进「业务 key」那栏
        val login = SecretStore.loginNames()
        return "业务 key ${biz.size} 把" + (if (biz.isEmpty()) "" else "（${biz.joinToString(", ")}）") +
            "｜本机自用口令 ${res.size} 条" + (if (res.isEmpty()) "" else "（${res.joinToString(", ")}）") +
            "｜登录凭据 ${login.size} 条" + (if (login.isEmpty()) "" else "（${login.joinToString(", ")}）") +
            "｜自动备份口令=" + (if (backupAutoPass.isBlank()) "未设" else "已设")
    }

    /** 一行 dump（设置页 / 钩子共用；如实） */
    fun backupLine(): String {
        val o = backupOptions()
        val dir = backupDirUri.ifBlank { "（本机）" }
        return "内容=" + o.summary() + "｜自动=" + (if (backupAuto) "开(${backupIntervalDays}天/留$backupKeep 份)" else "关") +
            "｜目标=$dir｜上次=" + (if (backupLastAt > 0) java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT).format(java.util.Date(backupLastAt)) else "从未")
    }

    // ==================== ★★ beta 0.3.x：WebDAV 备份出口 ====================
    //   口径（作者 2026-11-27）：「得做本地备份啊，不能只这一个」⇒ 本地快照是主，WebDAV 是**副本**。
    //   顺序固定：先在本机出包成功 ⇒ 再 PUT 一份到远端；远端失败只报告，绝不动本地那份。

    /** WebDAV 目录 URL（空 = 没配；例 `http://192.0.2.10:5005/nephari`） */
    var webdavUrl: String
        get() = sp.getString("wd_url", "") ?: ""
        set(v) { sp.edit().putString("wd_url", v.trim()).apply() }

    /** WebDAV 用户名（空 = 匿名） */
    var webdavUser: String
        get() = sp.getString("wd_user", "") ?: ""
        set(v) { sp.edit().putString("wd_user", v.trim()).apply() }

    /** WebDAV 口令 —— ★ **保险柜**，不落 sp 明文、不进备份包 */
    var webdavPass: String
        get() = secret(SecretStore.K_WEBDAV_PASS)
        set(v) { if (v.isBlank()) SecretStore.remove(SecretStore.K_WEBDAV_PASS) else SecretStore.put(SecretStore.K_WEBDAV_PASS, v) }

    /** 自动备份成功后是否也传一份到远端（默认开；URL 没配时自然不传） */
    var webdavAuto: Boolean
        get() = sp.getBoolean("wd_auto", true)
        set(v) { sp.edit().putBoolean("wd_auto", v).apply() }

    /** 远端保留份数（<=0 = 不轮转；只删我们自己 `nephari-*.zip`） */
    var webdavKeep: Int
        get() = sp.getInt("wd_keep", 5).coerceIn(0, 100)
        set(v) { sp.edit().putInt("wd_keep", v.coerceIn(0, 100)).apply() }

    /** 上次 WebDAV 上传时间（0 = 从未） */
    var webdavLastAt: Long
        get() = sp.getLong("wd_last_at", 0L)
        set(v) { sp.edit().putLong("wd_last_at", v).apply() }

    /** 一行 dump（设置页 / 自检共用；★ 只报有没有口令，不给值） */
    fun webdavLine(): String {
        if (webdavUrl.isBlank()) return "WebDAV 未配置（本地快照照常）"
        val last = if (webdavLastAt > 0)
            java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT).format(java.util.Date(webdavLastAt))
        else "从未"
        return "URL=$webdavUrl｜用户=${webdavUser.ifBlank { "（匿名）" }}｜口令=" +
            (if (webdavPass.isBlank()) "未设" else "已设") +
            "｜自动上传=" + (if (webdavAuto) "开" else "关") + "｜远端留 $webdavKeep 份｜上次=$last"
    }

    /** 是否到点该自动备份 */
    fun backupDue(now: Long = System.currentTimeMillis()): Boolean {
        if (!backupAuto) return false
        val gap = backupIntervalDays.toLong() * 86_400_000L
        return now - backupLastAt >= gap
    }

    // ==================== ★★ 生图（image_gen）每日配额 ====================
    //   口径（设计汇总 2026-12-01 §2.2）：付费可控 —— 每日上限，用完**如实拒绝**，✗ 不静默重试、✗ 不伪造图。
    //   ★ 日期/计数存**这里**（不改 DB schema）；判断逻辑是纯函数 `rollGenQuota`（`data/ImageGenClient.kt`）
    //   ★ 「自然日」按设备本地时区，跨日自动归零。

    /** 配额所属日期（`yyyyMMdd`；空 = 从未画过） */
    var genDate: String
        get() = sp.getString("gen_date", "") ?: ""
        set(v) { sp.edit().putString("gen_date", v).apply() }

    /** 当日已成功生成的张数（失败不计） */
    var genCount: Int
        get() = sp.getInt("gen_count", 0)
        set(v) { sp.edit().putInt("gen_count", v.coerceAtLeast(0)).apply() }

    /** 每日上限（默认 20；≤0 = 一张也不让画） */
    var genDailyLimit: Int
        get() = sp.getInt("gen_daily_limit", DEFAULT_GEN_LIMIT)
        set(v) { sp.edit().putInt("gen_daily_limit", v.coerceAtLeast(0)).apply() }

    /** 当前配额现状（跨日已自动归零；**只读**，不落盘） */
    fun genQuota(now: Long = System.currentTimeMillis()): top.nephari.data.GenQuota =
        top.nephari.data.rollGenQuota(genDate, genCount, top.nephari.data.genToday(now), genDailyLimit)

    /** 成功画出一张 ⇒ 记一笔（★ 失败不计；写之前先按当前日期归零） */
    fun genMarkUsed(now: Long = System.currentTimeMillis()) {
        val q = genQuota(now)
        sp.edit().putString("gen_date", q.date).putInt("gen_count", q.used + 1).apply()
    }

    /** 可选画幅（白名单 · 顺序即设置页展示顺序）；不在表里的一律当「自动」 */
    val GEN_ASPECTS = listOf("1:1", "16:9", "9:16", "4:3", "3:4")

    /**
     * 默认画幅 —— `image_gen` **没显式传 ratio 时**的兜底；空串 = 自动（不传 `aspect_ratio`）。
     * ★ 明确给了参数就听参数的（这里只是默认值，✗ 不覆盖显式指令）。
     * ★ 供应商不认 `aspect_ratio` 时由 `ImageGenClient` 的参数回退**自动去掉**（不报错、不瞎改尺寸）。
     */
    var genAspect: String
        get() = sp.getString("gen_aspect", "") ?: ""
        set(v) {
            val t = v.trim()
            sp.edit().putString("gen_aspect", if (t.isEmpty() || t in GEN_ASPECTS) t else "").apply()
        }

    /** 每日生图上限定值（设置里可改） */
    const val DEFAULT_GEN_LIMIT = 20

    // ==================== ★★ 生视频（video_gen）每日配额 ====================
    //   口径与生图同一套（`rollGenQuota` 纯函数、自然日重置、失败不计）：视频比图贵得多，默认只给 5 条。
    //   ★ 图/视频**各记各的**（不是共用一个池子）—— 上限各自可调，语义清楚。

    /** 视频配额所属日期（`yyyyMMdd`；空 = 从未生成过） */
    var videoGenDate: String
        get() = sp.getString("vgen_date", "") ?: ""
        set(v) { sp.edit().putString("vgen_date", v).apply() }

    /** 当日已成功生成的视频条数（失败不计） */
    var videoGenCount: Int
        get() = sp.getInt("vgen_count", 0)
        set(v) { sp.edit().putInt("vgen_count", v.coerceAtLeast(0)).apply() }

    /** 每日上限（默认 5；≤0 = 一条也不让生成） */
    var videoDailyLimit: Int
        get() = sp.getInt("vgen_daily_limit", DEFAULT_VIDEO_GEN_LIMIT)
        set(v) { sp.edit().putInt("vgen_daily_limit", v.coerceAtLeast(0)).apply() }

    fun videoQuota(now: Long = System.currentTimeMillis()): top.nephari.data.GenQuota =
        top.nephari.data.rollGenQuota(videoGenDate, videoGenCount, top.nephari.data.genToday(now), videoDailyLimit)

    fun videoMarkUsed(now: Long = System.currentTimeMillis()) {
        val q = videoQuota(now)
        sp.edit().putString("vgen_date", q.date).putInt("vgen_count", q.used + 1).apply()
    }

    const val DEFAULT_VIDEO_GEN_LIMIT = 5

    // ---------------- 内部 ----------------

    private fun kModel(r: ModelRole) = "model_" + r.name.lowercase()
    private fun kBase(r: ModelRole) = "base_" + r.name.lowercase()

    /** ★ Q9：岗位 key 的**保险柜名**（迁移用同一个名字，一处定义） */
    private fun kKey(r: ModelRole) = SecretStore.roleKey(r.name)

    private fun SharedPreferences.Editor.putOrRemove(k: String, v: String) =
        if (v.isEmpty()) remove(k) else putString(k, v)

    /** DS V4-Flash（OpenAI 兼容）
     *  ★ 2026-09-23 实测定名：API 只认 deepseek-flash / deepseek-v4-pro
     *    （拿 deepseek-v4-flash、deepseek-flash 实跑都是 200；deepseek-v4.1-flash 报 400
     *     "The supported API model names are deepseek-flash, deepseek-v4-pro"）
     */
    const val DEFAULT_MODEL = "deepseek-v4-flash"
    const val DEFAULT_BASE = "https://api.deepseek.com/v1"
}
