package top.nephari.data

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 模型池（**三级**）· 依据 `10-模型岗位设计.md` + 作者 2026-09-25 18:57 定调
 *
 *   【资源侧】**供应商**（★ 从 baseUrl 推、允许用户改）→ **连接**（用户命名，可多份）→ **模型**
 *   【岗位侧】岗位分配 —— SlotRef（**只存引用**：哪条连接 / 哪个 model_id）
 *
 * ★ 主模型（2026-09-25）：**跟其他岗位同一套机制** —— `SlotRole.MAIN` 绑一条池里的引用，
 *   界面上只有「岗位表的 主模型 行」一处能改（池页只展示「当前主模型」卡 + 一键入池）。
 *   引擎仍读 Prefs（`endpointFor`）⇒ 选的时候把该连接的 base/key/model **桥接**写进 Prefs
 *   （详见 `ui/SettingsScreen.kt` 的 onPick）；旧数据由 [ModelStore.adoptMainIntoPool] 平滑。
 *
 * ★ 三条硬规矩：
 *   ① **岗位不带参数覆盖**（同一个模型被多个岗位引用是常态 ⇒ 岗位级参数那层是多余的）
 *   ② 参数按**调用场景内置**；真有用户级参数**挂在模型上**，只有一份
 *   ③ 显示一律 `连接名 / model_id`（防重名：池里可以有两个 `deepseek-chat`，官方一个、代理一个）
 *
 * ★ 安全：`apiKey` **不进 models.xml**（JSON 里只留空串占位），真值在 `SecretStore`
 *   （Android Keystore AES-256-GCM）。新加的东西（供应商等）同样不含 key。
 *
 * 能力位不在本表里 —— 在 `CapabilityStore`（键 = provider + base_url + model_id）
 */
data class ModelEntry(
    val modelId: String,
    val favorite: Boolean = false,
    /**
     * ★ r277（模型页改造 · 第二步 11）：**停用该模型** —— 与「删除」不同：
     *   停用 ⇒ 该模型**不进模型清单**（岗位候选/能力位/聊天切模型里都不出现），但**留在连接里**（不删）。
     *   默认 `true`（启用）；旧数据没有这字段 ⇒ 反序列化补 `true`（语义不变 ✓）。
     */
    val enabled: Boolean = true,
)

data class Connection(
    val id: String,
    val name: String,                     // 用户命名（如「DS 官方」）
    val baseUrl: String,
    val apiKey: String,
    /**
     * ★★ 2026-10-17（A6）：这条连接有**几把 key**（1 = 只有主 key）。
     *   多把 ⇒ 引擎轮换着用（一把挂了不拖死整条连接）。备用 key 存在保险柜 `conn_<id>_k2..N`。
     */
    val keyCount: Int = 1,
    /**
     * ★★ 2026-10-17（B12）：**这条连接的代理**（`host:port`，留空 = 直连/跟随系统代理）。
     *   家里有 Clash 这类的情况：只让模型请求走代理，不影响 App 其他网络。
     */
    val proxy: String = "",
    /**
     * ★★ 2026-10-17（B12）：**自定义请求头**（一行一个 `Key: Value`）。
     *   给中转站/自建网关要的 `X-...` 头用。★ `Authorization` / `Content-Type` 由客户端管，这里设了会被忽略。
     */
    val headers: String = "",
    val models: List<ModelEntry> = emptyList(),
    /**
     * ★ 三级①：**供应商**（用户可改）。默认空 = 自动（拉到的 `owned_by` → 按 URL 推）。
     *   中转站归「它自己」（别硬塞进某家大厂）。空串不写进 JSON 语义负担 —— 兼容旧数据。
     */
    val vendor: String = "",
    /**
     * ★★ 追加（作者 18:59）：从 `/models` 拉到的 **`owned_by`** 汇成的**连接级**供应商
     *   （多个来源时取**众数**；不一致由 UI 明示，**不静默挑一个**）。
     *   优先级：`vendor`（手改） > `vendorApi`（拉到的） > [vendorFromUrl]（按 URL 推）。
     */
    val vendorApi: String = "",
    /** ★ 拉到的**全部**不同来源（去重、按出现顺序）；`size > 1` ⇒ UI 要提示“来自 N 个来源” */
    val vendorApiSources: List<String> = emptyList(),
    /**
     * ★ r277（第一步 4）：**连接级启用/停用** —— 默认启用。
     *   停用 ⇒ **这家连接的所有模型都不进模型清单**（岗位/能力位/聊天切模型里都不出现）。
     */
    val enabled: Boolean = true,
    /**
     * ★ r277（第四步 6）：**API 路径** —— 默认空 = `/chat/completions`。
     *   ★ 老数据兼容：空值 = 默认（`effectivePath` 兜底）；✗ 不改 baseUrl 语义。
     */
    val apiPath: String = "",
    /**
     * ★★ 2026-12-05：**视频接口规范**（空 = 按 baseUrl 自动推断，见 `VideoApi.effectiveVideoApi`）。
     *   录制 `VideoApi.name`（`ark` / `dashscope` / `zhipu` / `minimax` / `vidu` / `kling` / `openai` / `xai` / `generic`）。
     *   ★ 只有生视频用它；聊天和生图不看这个字段。
     */
    val videoApi: String = "",
    /**
     * ★★ 2026-12-05：**媒体附加查询参数**（一行一个 `k=v`，拼到提交/轮询 URL 上）。
     *   例：MiniMax 老接口要 `GroupId=123456`；有的中转站要 `api-version=…`。
     *   ★ 只用于视频接口；✗ 不进聊天/生图请求。
     */
    val mediaParams: String = "",
    /**
     * ★ r277（第四步 7）：**回传历史思考过程** —— 默认关。
     *   开 ⇒ 历史 assistant 的 reasoning 回传给模型；★ 各家字段名不同 ⇒ 认不出的家一个都不发（如实）。
     */
    val sendReasoning: Boolean = false,
    /**
     * ★ r277（第四步 8）：**获取账户余额** —— 默认关。
     *   开 ⇒ 按供应商**预置**（DeepSeek `/user/balance` 等）拉一次显示金额；拉不到如实说。
     *   ✗ 不加权限、✗ 不进包、不写日志。
     *   ★★ 口径（作者 19:05）：**可自定义** ⇒ 下面两个可被用户覆盖；**默认不显示**（开关不勾 ⇒ 界面完全不出余额）。
     */
    val fetchBalance: Boolean = false,
    /** ★ r277 追加：余额接口路径（可相对 baseUrl；留空 = 按供应商预置） */
    val balancePath: String = "",
    /** ★ r277 追加：余额取值路径（JSON，如 `balance_infos[0].total_balance`；留空 = 按供应商预置） */
    val balanceJsonPath: String = "",
    /**
     * ★★ r318（2026-10-17）：**认证方式** —— 空串 = 传统 API Key（老数据全落这一档，语义不变）。
     *   `"chatgpt"` = 用 ChatGPT 账号登录换的 token（Sign in with ChatGPT，套餐额度）。
     *   ⚠️ 这种连接 **`apiKey` 恒为空** —— token 在保险柜里（`ChatGptAuth`），会过期、会自动续；
     *      ✗ 别把 access token 写进 `apiKey`（那会把"会过期的凭据"当成静态 key）。
     */
    val authKind: String = "",
    /** ★ r318：这种认证方式下的**账号标签**（= 保险柜里的那条凭据名；空 = `default`） */
    val authAccount: String = "",
) {
    /** provider 标识：★ 与 CapabilityStore 共用同一推导（一处定义，别再各写一份） */
    val provider: String get() = CapabilityStore.providerKey(baseUrl)

    /** 显示 / 分组用的供应商：**手改 > 拉到的 owned_by > 按 URL 推**（一处推导，UI 别各写一份） */
    val vendorDisplay: String get() =
        vendor.trim().ifBlank { vendorApi.trim().ifBlank { vendorFromUrl(baseUrl) } }

    /** 这个供应商名是**怎么来的**（一句话交代，别让用户猜） */
    val vendorOrigin: String get() = when {
        vendor.isNotBlank() -> "已手改"
        vendorApi.isNotBlank() -> "拉到的 owned_by"
        else -> "按 URL 推"
    }

    /** ★ 拉到的来源不止一个 ⇒ 界面要**显式提示**（别静默挑一个） */
    val vendorSplit: Boolean get() = vendorApiSources.size > 1

    /** ★ r277：生效的 API 路径 —— 空 = 默认 `/chat/completions`（老数据兼容） */
    val effectivePath: String get() = normalizeApiPath(apiPath)

    /** ★ r277：这条连接的请求 URL（**去重斜杠**，✗ 不破坏 baseUrl 语义） */
    fun endpointUrl(): String = joinUrlPath(baseUrl, effectivePath)

    /**
     * ★ Q9：`apiKey` 是机密 —— **data class 自动生成的 `toString()` 会把它原样打出来**，
     *   一个 `Log.i(tag, "$conn")` 就漏了。显式覆盖成脱敏版（字段/结构/Signature 都不动）。
     */
    override fun toString(): String =
        "Connection(id=$id, name=$name, vendor=$vendorDisplay($vendorOrigin), baseUrl=$baseUrl, " +
            "apiKey=" + (if (apiKey.isBlank()) "空" else "已设(******)") +
            (if (authKind.isBlank()) "" else ", auth=$authKind/$authAccount") + ", models=$models)"
}

/** 岗位（岗位侧） */
enum class SlotRole(val label: String, val needs: Capability?) {
    MAIN("主模型", null),                              // 能对话（基本都有）
    VISION("看图模型", Capability.IMAGE_IN),            // 只列能吃图的
    COMPRESS("压缩", null),                            // ⚠️ 还要"上下文够"（另行校验）
    TTS("TTS 语音合成", Capability.AUDIO_OUT),
    ASR("ASR 语音识别", Capability.AUDIO_IN),
    /** ★★ 2026-12-04：生图模型（文字 → 图片）；请求走 `/images/generations`，不是 `/chat/completions` */
    IMAGE("生图模型", Capability.IMAGE_OUT),
    /**
     * ★★ 2026-12-05：视频模型（文字 → 视频）。
     *   ★ 视频走**异步任务**：`POST /videos/generations` 拿 `request_id` → 轮询 `GET /videos/{id}`
     *     （见 `data/VideoGenClient.kt`）；× 不跟生图共用 `IMAGE_OUT` —— 两码事，别混一个格子。
     *   ★ 与生图一样**没有回落**：主模型不会生视频，没配 ⇒ `video_gen` 如实拒绝。
     */
    VIDEO("视频模型", Capability.VIDEO_OUT),
    EMBEDDING("Embedding（留位）", null),
}

/** 岗位引用：**只有引用，没有参数** */
data class SlotRef(val connectionId: String, val modelId: String)

/**
 * ★ 三级①：**从 baseUrl 推供应商** —— 纯函数，一处定义（UI 别各写一份）。
 *
 *   规则：① 认识的大厂 ⇒ 归到品牌名；② 其它（含**中转站**、自建）⇒ 归**它自己的域名**
 *        （★ 别把 `api.xx-relay.top` 硬塞进某家大厂）；③ 内网/本机 ⇒ 「本机 / 内网」。
 *   例：`https://api.deepseek.com/v1` → `DeepSeek`
 *      `https://api.moonshot.cn/v1`  → `Moonshot (Kimi)`
 *      `https://api.xx-relay.top/v1` → `xx-relay.top`（中转站归它自己）
 *      `http://192.0.2.10:8000/v1`  → `本机 / 内网`
 */
fun vendorFromUrl(baseUrl: String): String {
    val host = runCatching { java.net.URI(baseUrl.trim()).host ?: "" }.getOrDefault("")
        .lowercase().removePrefix("www.")
    if (host.isBlank()) return "未指定"
    if (host == "localhost" || host == "127.0.0.1" || host.startsWith("192.168.") ||
        host.startsWith("10.") || host.startsWith("172.")
    ) return "本机 / 内网"
    KNOWN_VENDORS.firstOrNull { (suffix, _) ->
        host == suffix || host.endsWith(".$suffix")
    }?.let { return it.second }
    // 中转站 / 自建：取「注册域名」（末两段）—— 够认得出，又不会把不同的站并成一堆
    val parts = host.split('.').filter { it.isNotBlank() }
    return if (parts.size >= 2) parts.takeLast(2).joinToString(".") else host
}

/** 认识的大厂（**后缀匹配**：`api.deepseek.com` / `*.deepseek.com` 都归 DeepSeek） */
private val KNOWN_VENDORS: List<Pair<String, String>> = listOf(
    "deepseek.com" to "DeepSeek",
    "openai.com" to "OpenAI",
    "anthropic.com" to "Anthropic",
    "moonshot.cn" to "Moonshot (Kimi)",
    "moonshot.ai" to "Moonshot (Kimi)",
    "bigmodel.cn" to "智谱 GLM",
    "zhipuai.cn" to "智谱 GLM",
    "aliyuncs.com" to "阿里通义",
    "volces.com" to "火山方舟",
    "siliconflow.cn" to "硅基流动",
    "siliconflow.com" to "硅基流动",
    "baidubce.com" to "百度千帆",
    "minimax.chat" to "MiniMax",
    "minimaxi.com" to "MiniMax",
    "stepfun.com" to "阶跃星辰",
    "openrouter.ai" to "OpenRouter",
    "groq.com" to "Groq",
    "mistral.ai" to "Mistral",
    "x.ai" to "xAI",
    "hunyuan.tencent.com" to "腾讯混元",
)

/** `/models` 里一条模型（★ 追加：多带一个 `owned_by` —— 供应商的**正路**来源） */
data class FetchedModel(val id: String, val ownedBy: String = "")

/**
 * ★★ 2026-11-29：**供应商地址预置** —— 新增连接时点一下就把 Base Url 填好（✗ 逼人背 URL）。
 *
 * 口径（作者 2026-11-29：「主流供应商地址预置」）：
 *  · 只放**官方 OpenAI 兼容**接入点：App 走 `/chat/completions`，不兼容的家（如 Anthropic 原生）✗ 不放，
 *    放进去只会让人白填一遍再报错。
 *  · `domestic = true` 只表示「国内直连能到」，不是商业判断；海外家照实写需要外网。
 *  · 地址都是去官方文档核过的（千帆 `/v2`、MiniMax 国内站起来后是 `api.minimax.cn/v1`）；
 *    再改就写清是哪里核的 —— 错的预置比没有预置更坏。
 *  · ✗ 不往 `vendor` 字段里写东西：供应商名仍由 [vendorFromUrl] 按域名推（写死就成「已手改」，语义变了）。
 */
data class VendorPreset(
    val key: String,
    val label: String,
    val baseUrl: String,
    /** 空 = 默认 `/chat/completions`（与 [normalizeApiPath] 一致） */
    val apiPath: String = "",
    /** 常用 model id（仅作提示，✗ 不自动下发；真实清单靠「重新拉取」） */
    val models: List<String> = emptyList(),
    val note: String = "",
    val domestic: Boolean = true,
)

/** 预置清单（顺序 = 上手顺序：先国内常用的，再海外的） */
val VENDOR_PRESETS: List<VendorPreset> = listOf(
    VendorPreset(
        key = "deepseek", label = "DeepSeek", baseUrl = "https://api.deepseek.com/v1",
        models = listOf("deepseek-chat", "deepseek-reasoner"),
        note = "国内直连 · 便宜，官方就这一个域名",
    ),
    VendorPreset(
        key = "moonshot", label = "Moonshot (Kimi)", baseUrl = "https://api.moonshot.cn/v1",
        models = listOf("kimi-k2-0905-preview", "moonshot-v1-32k"),
        note = "国内直连 · 长上下文",
    ),
    VendorPreset(
        key = "zhipu", label = "智谱 GLM", baseUrl = "https://open.bigmodel.cn/api/paas/v4",
        models = listOf("glm-4.6", "glm-4-flash"),
        note = "国内直连 · 注意路径是 /api/paas/v4，不是 /v1",
    ),
    VendorPreset(
        key = "qwen", label = "阿里通义", baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1",
        models = listOf("qwen-plus", "qwen3-max"),
        note = "国内直连 · 走 compatible-mode（兼容模式）那条",
    ),
    VendorPreset(
        key = "siliconflow", label = "硅基流动", baseUrl = "https://api.siliconflow.cn/v1",
        note = "国内直连 · 中转很多开源模型",
    ),
    VendorPreset(
        key = "ark", label = "火山方舟", baseUrl = "https://ark.cn-beijing.volces.com/api/v3",
        note = "国内直连 · 模型要填推理接入点 ID（ep-…）",
    ),
    VendorPreset(
        key = "qianfan", label = "百度千帆", baseUrl = "https://qianfan.baidubce.com/v2",
        note = "国内直连 · 官方 OpenAI 兼容口就是 /v2",
    ),
    VendorPreset(
        key = "hunyuan", label = "腾讯混元", baseUrl = "https://api.hunyuan.cloud.tencent.com/v1",
        models = listOf("hunyuan-turbos-latest"),
        note = "国内直连",
    ),
    VendorPreset(
        key = "minimax", label = "MiniMax", baseUrl = "https://api.minimax.cn/v1",
        note = "国内直连 · 海外站是 api.minimaxi.com/v1（两套 Key 不通用）",
    ),
    VendorPreset(
        key = "stepfun", label = "阶跃星辰", baseUrl = "https://api.stepfun.com/v1",
        note = "国内直连",
    ),
    // ★★ 2026-12-05：视频专用口（Base URL 就是各家的 API 根；聊天别选这几个）
    VendorPreset(
        key = "dashscope-video", label = "阿里百炼 · 视频", baseUrl = "https://dashscope.aliyuncs.com/api/v1",
        note = "视频用 /api/v1（不是 compatible-mode）· Wan 文生视频",
    ),
    VendorPreset(
        key = "vidu", label = "Vidu · 视频", baseUrl = "https://api.vidu.cn",
        note = "国内直连 · 认证是 Token 头（客户端自动加）",
    ),
    VendorPreset(
        key = "kling", label = "可灵 Kling · 视频", baseUrl = "https://api-beijing.klingai.com",
        note = "官方要 ak/sk 签 JWT；只接 Bearer 中转站",
    ),
    VendorPreset(
        key = "openai", label = "OpenAI", baseUrl = "https://api.openai.com/v1",
        models = listOf("gpt-5", "gpt-5-mini"),
        note = "海外 · 需要外网出口", domestic = false,
    ),
    VendorPreset(
        key = "openrouter", label = "OpenRouter", baseUrl = "https://openrouter.ai/api/v1",
        note = "海外 · 一家转所有家，model 写 vendor/model", domestic = false,
    ),
    VendorPreset(
        key = "groq", label = "Groq", baseUrl = "https://api.groq.com/openai/v1",
        note = "海外 · 路径带 /openai", domestic = false,
    ),
    VendorPreset(
        key = "xai", label = "xAI", baseUrl = "https://api.x.ai/v1",
        models = listOf("grok-4"),
        note = "海外", domestic = false,
    ),
    VendorPreset(
        key = "mistral", label = "Mistral", baseUrl = "https://api.mistral.ai/v1",
        note = "海外", domestic = false,
    ),
    VendorPreset(
        key = "gemini", label = "Google Gemini", baseUrl = "https://generativelanguage.googleapis.com/v1beta/openai",
        models = listOf("gemini-3.8-flash", "gemini-3.1-pro-preview"),
        note = "海外 · 这是 Google 的 OpenAI 兼容层（原生口不认 /chat/completions，所以尾巴是 /v1beta/openai）",
        domestic = false,
    ),
    VendorPreset(
        key = "local", label = "本机 / 局域网", baseUrl = "http://127.0.0.1:1234/v1",
        note = "LM Studio 默认 1234；llama.cpp 是 8080；Ollama 是 11434（都接 /v1）",
    ),
)

/** 当前 baseUrl 是不是预置里的（用于显示那句实话；匹配时忽略末尾斜杠） */
fun presetOf(baseUrl: String): VendorPreset? {
    val b = baseUrl.trim().trimEnd('/')
    if (b.isBlank()) return null
    return VENDOR_PRESETS.firstOrNull { it.baseUrl.trimEnd('/').equals(b, ignoreCase = true) }
}

/**
 * ★ r277（第四步 6）：**API 路径归一** —— 空值/空白 ⇒ 默认 `/chat/completions`。
 *   保证开头有 `/`、合并重复斜杠（✗ 不改 baseUrl 本身的语义）。
 */
fun normalizeApiPath(raw: String): String {
    var p = raw.trim()
    if (p.isBlank()) return "/chat/completions"
    if (!p.startsWith("/")) p = "/$p"
    while (p.contains("//")) p = p.replace("//", "/")
    return p
}

/**
 * ★ r277（第四步 6）：拼 baseUrl + path —— **去重斜杠**。
 *   例：`https://api.x.com/v1/` + `/chat/completions` ⇒ `https://api.x.com/v1/chat/completions`。
 */
fun joinUrlPath(baseUrl: String, apiPath: String): String {
    val b = baseUrl.trim().trimEnd('/')
    return b + normalizeApiPath(apiPath)
}

/**
 * ★ r277（第四步 7）：**回传历史思考过程**的字段名 —— **认不出的家一个都不发**。
 *
 *   各家把历史 assistant 的思考段回传时用的字段名不同：
 *     · DeepSeek / Moonshot(Kimi) / 暂认的 OpenAI 兼容家 ⇒ `reasoning_content`
 *     · ✗ 认不出的 host ⇒ `null`（⇒ 一个字段都不发，如实）
 *
 *   ★ 只负责“回传”：与接收侧的 `ReasoningWire` 同风格但职责不同（接收认 `reasoning_content`/`reasoning`）。
 */
fun reasoningFieldFor(baseUrl: String): String? {
    val host = runCatching { java.net.URI(baseUrl.trim()).host ?: "" }.getOrDefault("").lowercase()
    if (host.isBlank()) return null
    // 已实测/已知回传用 reasoning_content 的家
    val known = listOf("deepseek.com", "moonshot.cn", "moonshot.ai", "bigmodel.cn", "zhipuai.cn", "siliconflow.cn", "siliconflow.com")
    return if (known.any { host == it || host.endsWith(".$it") }) "reasoning_content" else null
}

/**
 * ★★ 追加（作者 18:59）：`owned_by` → 供应商名（**正路**）。
 *
 *   只做两件事：**去空白** + **已知小写 token 的大小写归一**（`openai` → `OpenAI`）。
 *   ★ **不自己编名字**：认不出来就**原样用**；空 ⇒ 返回 `""`（交给下一级兜底，UI 显「未指定」）。
 *   例：`"openai"` → `OpenAI` · `"deepseek"` → `DeepSeek` · `"acme-proxy"` → `acme-proxy` · `""` → `""`
 */
fun vendorFromOwnedBy(raw: String): String {
    val t = raw.trim()
    if (t.isBlank()) return ""
    OWNED_BY_TOKEN_CASING[t.lowercase()]?.let { return it }
    return t
}

/** 已知 `owned_by` token 的**大小写归一**（不是厂商白名单 —— 认不出的照样原样用） */
private val OWNED_BY_TOKEN_CASING: Map<String, String> = mapOf(
    "openai" to "OpenAI", "azure" to "Azure", "anthropic" to "Anthropic",
    "deepseek" to "DeepSeek", "moonshot" to "Moonshot (Kimi)", "kimi" to "Moonshot (Kimi)",
    "google" to "Google", "gemini" to "Google", "meta" to "Meta", "meta-llama" to "Meta",
    "mistralai" to "Mistral", "mistral" to "Mistral", "qwen" to "阿里通义",
    "alibaba" to "阿里通义", "zhipu" to "智谱 GLM", "z-ai" to "智谱 GLM",
    "minimax" to "MiniMax", "xai" to "xAI", "x-ai" to "xAI", "cohere" to "Cohere",
    "groq" to "Groq", "perplexity" to "Perplexity", "siliconflow" to "硅基流动",
    "volcengine" to "火山方舟", "stepfun" to "阶跃星辰",
)

object ModelStore {

    private lateinit var sp: SharedPreferences
    fun init(ctx: Context) {
        sp = ctx.applicationContext.getSharedPreferences("models", Context.MODE_PRIVATE)
        top.nephari.security.SecretStore.init(ctx)   // ★ Q9：key 的存取要保险柜就绪
    }

    /**
     * ★ 幂等初始化（2026-09-25 补）—— **`ModelStore.init` 此前全仓没有任何调用点**：
     *   现象：`connections()` 永远返回空（池子空的）、`upsertConnection()` 直接 lateinit 崩、
     *   聊天页「切模型」没得选。⇒ 凡是要读写池子的 UI 入口都先叫一次（重复调用无副作用）。
     *   ⚠️ 它**正位**本该在 `MainActivity.onCreate`（跟 Prefs/CapabilityStore 并排）；
     *   本任务范围只到 ui/ + 本文件，所以先在 UI 侧兜底。
     */
    fun ensureInit(ctx: Context) { if (!::sp.isInitialized) init(ctx) }

    private const val K_CONNS = "connections"

    /** 新连接 id —— **一处生成**，别让 UI 各拼一份（时间戳 + 随机后缀，防同毫秒撞号） */
    fun newConnectionId(): String =
        "c" + System.currentTimeMillis().toString(36) + Integer.toHexString((0x100..0xFFF).random())

    // ---------------- 资源侧：连接 ----------------

    fun connections(): List<Connection> {
        if (!::sp.isInitialized) return emptyList()
        val raw = sp.getString(K_CONNS, null) ?: return emptyList()
        return runCatching { decodeConns(raw) }.getOrDefault(emptyList())
    }

    fun connection(id: String?): Connection? = id?.let { cid -> connections().firstOrNull { it.id == cid } }

    fun upsertConnection(c: Connection) {
        val list = connections().toMutableList()
        val i = list.indexOfFirst { it.id == c.id }
        if (i >= 0) list[i] = c else list.add(c)
        saveConns(list)
    }

    /**
     * 删连接 —— ★ **删除保护**：只要有任何岗位引用它，就拒绝并返回被谁引用（`10` 号坑①）
     * @return 引用它的岗位列表（空 = 删成功）
     */
    fun removeConnection(id: String): List<SlotRole> {
        val refs = SlotRole.entries.filter { refOf(it)?.connectionId == id }
        if (refs.isNotEmpty()) return refs
        saveConns(connections().filterNot { it.id == id })
        // ★ Q9：连接没了 ⇒ 它那把 key 也别留在保险柜里
        top.nephari.security.SecretStore.remove(top.nephari.security.SecretStore.connKey(id))
        return emptyList()
    }

    /**
     * 谁在引用这条连接（含具体哪个模型）—— 删除保护/提示文案用。
     * ★ 与 [removeConnection] 的返回值同源，只是**读**版本（删之前先问一句「谁在用」）。
     */
    fun refsToConnection(connId: String): List<Pair<SlotRole, SlotRef>> =
        SlotRole.entries.mapNotNull { r -> refOf(r)?.takeIf { it.connectionId == connId }?.let { r to it } }

    fun addModel(connId: String, modelId: String, favorite: Boolean = false) {
        val c = connection(connId) ?: return
        if (c.models.any { it.modelId == modelId }) return
        upsertConnection(c.copy(models = c.models + ModelEntry(modelId, favorite)))
    }

    /**
     * ★ 三级③：**批量加入**（「从 /models 拉列表」勾选后一次写）
     *   跳过已在池中的 ⇒ 不重复加（返回**真加了几条**）
     */
    fun addModels(connId: String, modelIds: List<String>): Int {
        val c = connection(connId) ?: return 0
        val have = c.models.map { it.modelId }.toHashSet()
        val add = modelIds.map { it.trim() }.filter { it.isNotBlank() && have.add(it) }
        if (add.isEmpty()) return 0
        upsertConnection(c.copy(models = c.models + add.map { ModelEntry(it) }))
        return add.size
    }

    fun removeModel(connId: String, modelId: String): List<SlotRole> {
        val refs = SlotRole.entries.filter { it.let { r -> refOf(r)?.let { s -> s.connectionId == connId && s.modelId == modelId } == true } }
        if (refs.isNotEmpty()) return refs
        val c = connection(connId) ?: return emptyList()
        upsertConnection(c.copy(models = c.models.filterNot { it.modelId == modelId }))
        return emptyList()
    }

    fun toggleFavorite(connId: String, modelId: String) {
        val c = connection(connId) ?: return
        upsertConnection(c.copy(models = c.models.map { if (it.modelId == modelId) it.copy(favorite = !it.favorite) else it }))
    }

    /** ★★ 2026-12-05：视频接口规范（空 = 自动；见 `VideoApi`） */
    fun setVideoApi(connId: String, api: String) {
        val c = connection(connId) ?: return
        upsertConnection(c.copy(videoApi = api.trim()))
    }

    /** ★★ 2026-12-05：媒体附加查询参数（一行一个 k=v） */
    fun setMediaParams(connId: String, params: String) {
        val c = connection(connId) ?: return
        upsertConnection(c.copy(mediaParams = params.trim()))
    }

    /** ★ 三级①：改供应商（**留空 = 回到"按 URL 推"**） */
    fun setVendor(connId: String, vendor: String) {
        val c = connection(connId) ?: return
        upsertConnection(c.copy(vendor = vendor.trim()))
    }

    // ---------------- ★ r277（模型页改造）：连接级/模型级开关 + 复制 + 可用模型 + 余额 ----------------

    /** ★ 第一步 4：连接级启用/停用（停用 ⇒ 它的模型不进模型清单） */
    fun setConnectionEnabled(connId: String, enabled: Boolean) {
        val c = connection(connId) ?: return
        upsertConnection(c.copy(enabled = enabled))
    }

    /** ★ 第一步 3：复制这条连接（新 id、新名字带「副本」；模型清一色拷贝；✗ 不动原连接） */
    fun duplicateConnection(connId: String): Connection? {
        val c = connection(connId) ?: return null
        val copy = c.copy(
            id = newConnectionId(),
            name = c.name.trim().ifBlank { "未命名" } + " 副本",
        )
        upsertConnection(copy)
        return copy
    }

    /** ★ 第二步 11：停用/启用该模型（= 不进清单，✗ 不删） */
    fun setModelEnabled(connId: String, modelId: String, enabled: Boolean) {
        val c = connection(connId) ?: return
        upsertConnection(c.copy(models = c.models.map { if (it.modelId == modelId) it.copy(enabled = enabled) else it }))
    }

    /** ★ 第四步 6：改 API 路径（留空 = 默认 /chat/completions） */
    fun setApiPath(connId: String, path: String) {
        val c = connection(connId) ?: return
        upsertConnection(c.copy(apiPath = path.trim()))
    }

    /** ★ 第四步 7：回传历史思考过程开关 */
    fun setSendReasoning(connId: String, on: Boolean) {
        val c = connection(connId) ?: return
        upsertConnection(c.copy(sendReasoning = on))
    }

    /** ★ 第四步 8：获取账户余额开关 */
    fun setFetchBalance(connId: String, on: Boolean) {
        val c = connection(connId) ?: return
        upsertConnection(c.copy(fetchBalance = on))
    }

    /**
     * ★ 第三步：上次拉到的「可用模型」缓存（**纯本机存储**）——
     *   · 底部大按钮的**角标**（可添加数）取它
     *   · 选择页先显缓存、点「重新拉取」才联网
     */
    fun availableModels(connId: String): List<FetchedModel> {
        if (!::sp.isInitialized) return emptyList()
        val raw = sp.getString("avail_" + connId, null) ?: return emptyList()
        return runCatching {
            val a = org.json.JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                FetchedModel(o.optString("id"), o.optString("ownedBy", ""))
            }.filter { it.id.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    fun setAvailableModels(connId: String, list: List<FetchedModel>) {
        if (!::sp.isInitialized || connId.isBlank()) return
        val a = org.json.JSONArray()
        list.forEach { m ->
            a.put(org.json.JSONObject().apply { put("id", m.id); put("ownedBy", m.ownedBy) })
        }
        sp.edit().putString("avail_" + connId, a.toString()).apply()
    }

    /** ★ 第二步 11：可添加数（角标）= 上次拉到的模型里，还不在本连接（含已停用的都算“已在本连接”）里的个数 */
    fun addableCount(connId: String): Int {
        val c = connection(connId) ?: return 0
        val have = c.models.map { it.modelId }.toHashSet()
        return availableModels(connId).count { it.id !in have }
    }

    /**
     * ★★ 追加（作者 18:59）：把一次拉取到的 `owned_by` 汇成**连接级供应商**。
     *   · **众数**（并列取先出现的）作 `vendorApi`
     *   · 全部不同来源存 `vendorApiSources` ⇒ UI `size > 1` 时提示「来自 N 个来源」（别静默挑一个）
     *   · **纯本机存储写入**（无网络）；一个 `owned_by` 都没拿到 ⇒ 不动（留着按 URL 推兜底）
     */
    fun recordVendorFromApi(connId: String, ownedBys: List<String>) {
        val c = connection(connId) ?: return
        val names = ownedBys.map { vendorFromOwnedBy(it) }.filter { it.isNotBlank() }
        if (names.isEmpty()) return
        val distinct = names.distinct()
        val mode = distinct.maxByOrNull { n -> names.count { it == n } } ?: return
        upsertConnection(c.copy(vendorApi = mode, vendorApiSources = distinct))
    }

    /** ★ 三级①：**按供应商分组**（池页折叠分组的唯一数据源）。
     *   保留连接**首次出现的顺序**（LinkedHashMap）—— 别排序打乱用户「我刚加的在哪」的直觉。
     *   ★ r277：`onlyEnabled = true` ⇒ 只出**启用**的连接、且每个连接只留**启用的模型**
     *     （聊天页「切模型」等“模型清单”入口用；管理页保持 `false` 看全部）。
     */
    fun groupsByVendor(onlyEnabled: Boolean = false): List<Pair<String, List<Connection>>> {
        val m = LinkedHashMap<String, MutableList<Connection>>()
        connections().forEach { c ->
            if (onlyEnabled && !c.enabled) return@forEach
            val cc = if (onlyEnabled) c.copy(models = c.models.filter { it.enabled }) else c
            if (onlyEnabled && cc.models.isEmpty()) return@forEach
            m.getOrPut(cc.vendorDisplay) { mutableListOf() }.add(cc)
        }
        return m.map { (k, v) -> k to v.toList() }
    }

    /** ★ r277（引擎桥接）：按 baseUrl 找连接（同 baseUrl 多条时取首条） */
    fun connectionByBase(baseUrl: String): Connection? {
        val b = baseUrl.trim().trimEnd('/')
        if (b.isBlank()) return null
        return connections().firstOrNull { it.baseUrl.trim().trimEnd('/') == b }
    }

    /** ★ r277：该 baseUrl 对应的生效路径（没对上连接 / 未初始化 ⇒ 默认 `/chat/completions`） */
    fun pathForBase(baseUrl: String): String =
        connectionByBase(baseUrl)?.effectivePath ?: "/chat/completions"

    /**
     * ★ r277（第四步 7）：该 baseUrl 是否**回传历史思考**。
     *   满足「连接开了 sendReasoning」＋「该家的字段名认得」两个条件才 true；认不出的家 ⇒ false（一个都不发）。
     */
    fun sendReasoningForBase(baseUrl: String): Boolean =
        connectionByBase(baseUrl)?.sendReasoning == true && reasoningFieldFor(baseUrl) != null

    /**
     * ★★ r318（2026-10-17）：**一条连接的 Key 处于哪种状态** —— 三种不能混着说。
     *   · EMPTY  从来没设过（或刚建）
     *   · BROKEN 密文在、解不开（**卸载重装 / 换签名**会让 Keystore 密钥失效）⇒ 要重新填一次
     *   · OK     有可用 key
     */
    enum class KeyState { EMPTY, BROKEN, OK }

    fun keyState(connId: String): KeyState {
        val c = connection(connId) ?: return KeyState.EMPTY
        if (c.apiKey.isNotBlank()) return KeyState.OK
        return if (top.nephari.security.SecretStore.broken(top.nephari.security.SecretStore.connKey(connId)))
            KeyState.BROKEN else KeyState.EMPTY
    }

    /** ★ r318：主配置（Prefs.apiKey）那把 key 的状态 —— 同一套三态，别在 UI 里各写一份判断 */
    fun mainKeyState(): KeyState {
        if (runCatching { top.nephari.Prefs.apiKey }.getOrDefault("").isNotBlank()) return KeyState.OK
        return if (top.nephari.security.SecretStore.broken(top.nephari.security.SecretStore.K_API_KEY))
            KeyState.BROKEN else KeyState.EMPTY
    }

    /**
     * ★ r318：该 baseUrl 对应连接的 key（主配置没填时兜底用）。
     *   口径与 `ui/SettingsScreen` 那行**显示**一致（它一直写着 `conn.apiKey ?: Prefs.apiKey`）——
     *   以前只有显示会回落、引擎不会 ⇒ 会出现"界面说 Key 已设、发出去却没带 key"。
     */
    fun keyForBase(baseUrl: String): String =
        connectionByBase(baseUrl)?.apiKey?.takeIf { it.isNotBlank() }.orEmpty()

    /**
     * ★★ r318：这个 baseUrl 对应的连接是「ChatGPT 登录」吗？
     * @return 账号标签（非 null ⇒ 走 responses 线）；null ⇒ 普通 API Key 连接（老路径）
     *
     * ★ 一处判（`ChatApiFactory.of` 只调它）—— ✗ 别让各个调用点各自判断
     */
    /**
     * ★★ 2026-10-17（A5）：按 `baseUrl + model` 找这个模型的**自定义参数**。
     *   工厂内部调用 ⇒ 聊天/标题/压缩/看图所有调用点零改动。
     *   找不到连接/模型 ⇒ null（= 全默认，✗ 不瞎猜）。
     */
    fun paramsFor(baseUrl: String, model: String): top.nephari.Prefs.ModelParams? {
        val c = connections().firstOrNull { it.baseUrl.trimEnd('/') == baseUrl.trimEnd('/') } ?: return null
        if (c.models.none { it.modelId == model }) return null
        val p = top.nephari.Prefs.modelParams(c.id, model)
        return if (p.isDefault) null else p
    }

    /** ★★ 2026-12-05：这一发的**来源**（连接名 / 供应商；对不上连接就只报供应商）—— 用量记账用 */
    fun sourceLabelFor(baseUrl: String): String {
        val c = connectionByBase(baseUrl)
        return if (c == null) vendorFromUrl(baseUrl)
        else (c.name.ifBlank { "未命名连接" }) + "/" + c.vendorDisplay
    }

    /** ★★ 2026-12-05：某模型的**模型级提示词**（按 baseUrl+model 找连接；没配/没这模型 ⇒ 空串） */
    fun promptFor(baseUrl: String, model: String): String {
        val c = connections().firstOrNull { it.baseUrl.trimEnd('/') == baseUrl.trimEnd('/') } ?: return ""
        if (c.models.none { it.modelId == model }) return ""
        return top.nephari.Prefs.modelPrompt(c.id, model)
    }

    fun chatGptAccountFor(baseUrl: String): String? {
        val b = baseUrl.trim().trimEnd('/')
        if (b.isBlank()) return null
        val same = connections().filter { it.baseUrl.trim().trimEnd('/') == b }
        if (same.isEmpty()) return null
        // ★★ 同一个 baseUrl 可能既有「OpenAI 官方 key」又有「ChatGPT 登录」两条连接
        //   （都把 baseUrl 写成 api.openai.com/v1）⇒ 先认**绑在主模型岗位上**那条，再退回首条。
        //   ✗ 别只按 baseUrl 取首条：那会把"用 key 的那条"错当成"套餐登录那条"
        val mainId = refOf(SlotRole.MAIN)?.connectionId
        val c = same.firstOrNull { it.id == mainId } ?: same.first()
        if (c.authKind != top.nephari.auth.ChatGptAuth.KIND) return null
        return c.authAccount.trim().ifBlank { "default" }
    }

    /**
     * ★★ r318：这个 baseUrl 现在**有没有可用凭据**（key 或 ChatGPT 登录都算）。
     *   用途：`apiKey` 空 ≠ 没配模型 —— 「未配置」判据不能只看 key（见 AgentEngine 的 hasModel）。
     */
    fun hasLoginCredential(baseUrl: String): Boolean {
        val account = chatGptAccountFor(baseUrl) ?: return false
        return runCatching { top.nephari.auth.ChatGptAuth.available(account) }.getOrDefault(false)
    }

    /**
     * ★★ ①旧数据平滑：把主配置（Prefs 的 model/baseUrl/apiKey）**自动补成池里一条连接 + 模型 + 绑 MAIN**
     *   —— 别让用户重配。**幂等**：同 baseUrl + 同 model_id 已在池中 ⇒ 只补绑定（顺手补 key），不重复建。
     *   ⚠️ 纯本机存储写入，**无网络**（不需要用户点按钮；只有 `/models` 才是网络调用）。
     * @return 池里那条连接的 id（没得补 —— model/baseUrl 有一项空 —— 则 null，界面走「当前主模型」卡）
     */
    fun adoptMainIntoPool(model: String, baseUrl: String, apiKey: String, name: String = ""): String? {
        val m = model.trim()
        val b = baseUrl.trim().trimEnd('/')
        if (m.isBlank() || b.isBlank()) return null
        val hit = connections().firstOrNull {
            it.baseUrl.trim().trimEnd('/') == b && it.models.any { mm -> mm.modelId == m }
        }
        if (hit != null) {
            // 池里已有 ⇒ 只补绑定；key 缺了顺手补上（老数据可能只在 Prefs 里有 key）
            if (hit.apiKey.isBlank() && apiKey.isNotBlank()) upsertConnection(hit.copy(apiKey = apiKey))
            bind(SlotRole.MAIN, SlotRef(hit.id, m))
            return hit.id
        }
        val c = Connection(
            id = newConnectionId(),
            name = name.trim().ifBlank { "我的模型" },
            baseUrl = b,
            apiKey = apiKey,
            models = listOf(ModelEntry(m)),
        )
        upsertConnection(c)
        bind(SlotRole.MAIN, SlotRef(c.id, m))
        return c.id
    }

    // ---------------- 岗位侧：引用 ----------------

    fun refOf(role: SlotRole): SlotRef? {
        if (!::sp.isInitialized) return null
        val raw = sp.getString("slot_" + role.name.lowercase(), null) ?: return null
        val p = raw.split('|')
        return if (p.size == 2 && p[0].isNotBlank() && p[1].isNotBlank()) SlotRef(p[0], p[1]) else null
    }

    fun bind(role: SlotRole, ref: SlotRef?) {
        sp.edit().apply {
            if (ref == null) remove("slot_" + role.name.lowercase())
            else putString("slot_" + role.name.lowercase(), ref.connectionId + "|" + ref.modelId)
        }.apply()
    }

    /** 显示名：一律 `连接名 / model_id`（防重名） */
    fun display(ref: SlotRef): String {
        val n = connection(ref.connectionId)?.name ?: ref.connectionId
        return "$n / ${ref.modelId}"
    }

    /** 该岗位的候选（★ 按能力过滤：看图只列能吃图的；没有能力结论的也列出来但标"未探测"）
     *  ★ r277：**停用的连接 / 停用的模型不进候选**（= 不进模型清单）。 */
    fun candidatesFor(role: SlotRole): List<Triple<Connection, ModelEntry, CapValue?>> {
        val need = role.needs
        return connections().filter { it.enabled }.flatMap { c ->
            c.models.filter { it.enabled }.map { m ->
                val cap = need?.let { CapabilityStore.get(c.provider, c.baseUrl, m.modelId, it) }
                Triple(c, m, cap)
            }
        }.filter { (c, m, cap) ->
            need == null || cap == null || cap.value     // 无结论 → 保留（让用户自己判断）；明确 false → 过滤掉
        }
    }

    // ---------------- ★★ 三级③：从 `${baseUrl}/models` 拉模型清单（网络） ----------------

    /**
     * ★★ `GET {baseUrl}/models` —— **只在用户点按钮时调**（本函数自己不会跑；UI 侧是 [TextButton]）。
     *
     *   纪律（作者钦定）：
     *     · Key **只进 Authorization 头**；**不写任何日志**；错误信息里**不含 key**
     *     · 拉回来**不自动全加** —— 交给 UI 勾选（不然池子塞满几十条用不着的）
     *     · 拉不到就**手填兜底**（有的网关没这端点 / 要额外参数）⇒ 失败只返回 Result，不卡死
     */
    /**
     * ★★ r318：`/models` 的**两种形状**都要认（一处解析，✗ 别在三个地方各解析一遍）：
     *   · OpenAI 兼容（绝大多数）：`{"data":[{"id":…,"owned_by":…}]}`
     *   · **ChatGPT 套餐**（官方 `models-and-inference`）：`{"models":[{"slug":…,"display_name":…,"visibility":"list"}]}`
     *     ⇒ 只留 `visibility == "list"` 的（官方口径：那是"给人挑的"）
     */
    internal fun parseModelList(body: String): List<FetchedModel> {
        val root = org.json.JSONObject(body)
        root.optJSONArray("data")?.let { arr ->
            return (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val id = o.optString("id").takeIf { it.isNotBlank() } ?: return@mapNotNull null
                // ★ 追加（18:59）：`owned_by` —— 不是家家都有 ⇒ 空串交给下一级兜底
                FetchedModel(id, o.optString("owned_by", ""))
            }.distinctBy { it.id }
        }
        val arr = root.optJSONArray("models") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            if (o.optString("visibility", "list") != "list") return@mapNotNull null
            val slug = (o.optString("slug").ifBlank { o.optString("id") }).takeIf { it.isNotBlank() }
                ?: return@mapNotNull null
            FetchedModel(slug, "")
        }.distinctBy { it.id }
    }

    suspend fun fetchModels(baseUrl: String, apiKey: String): Result<List<FetchedModel>> =
        withContext(Dispatchers.IO) {
            runCatching {
                if (baseUrl.isBlank()) throw IllegalStateException("没填 Base URL")
                val client = okhttp3.OkHttpClient.Builder()
                    .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                val b = okhttp3.Request.Builder().url(baseUrl.trimEnd('/') + "/models")
                if (apiKey.isNotBlank()) b.addHeader("Authorization", "Bearer $apiKey")
                client.newCall(b.get().build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    parseModelList(body)
                }
            }
        }

    /** 旧口径（只要 id）—— 包在 [fetchModels] 上，别处调用不用改 */
    suspend fun fetchModelIds(baseUrl: String, apiKey: String): Result<List<String>> =
        fetchModels(baseUrl, apiKey).map { list -> list.map { it.id } }

    /**
     * ★ r277（第三步）：一次 `/models` 拉取的**完整记录** —— 成功/失败都给**请求与响应原文**（✗ 不静默）。
     */
    data class FetchReport(
        val requestUrl: String,
        val status: String,        // "HTTP 200" / "连接失败：…"
        val rawBody: String,
        val models: List<FetchedModel>,
        val ok: Boolean,
    )

    /**
     * ★ r277（第三步 12）：拉可用模型，**连请求 URL 与响应原文一并带回**。
     *   ✗ 不写日志；✗ 不把 key 写进任何输出（key 只进 Authorization 头）。
     */
    suspend fun fetchAvailable(baseUrl: String, apiKey: String, apiPath: String = ""): FetchReport =
        withContext(Dispatchers.IO) {
            // ★ `/models` 挂在 baseUrl 下（与聊天 apiPath 无关）：例 `…/v1` ⇒ `…/v1/models`
            val url = joinUrlPath(baseUrl, "/models")
            runCatching {
                val client = okhttp3.OkHttpClient.Builder()
                    .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                val b = okhttp3.Request.Builder().url(url)
                if (apiKey.isNotBlank()) b.addHeader("Authorization", "Bearer $apiKey")
                client.newCall(b.get().build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) {
                        FetchReport(url, "HTTP ${resp.code}", body.take(2000), emptyList(), ok = false)
                    } else {
                        val list = parseModelList(body)
                        FetchReport(url, "HTTP ${resp.code}", body.take(2000), list, ok = true)
                    }
                }
            }.getOrElse { e ->
                FetchReport(url, "连接失败：" + (e.message ?: "未知错误"), "", emptyList(), ok = false)
            }
        }

    /**
     * ★ r277（第四步 8）：**获取账户余额** —— 按供应商适配。
     *   · DeepSeek `GET {base}/user/balance`（返回 balance_infos[].total_balance + currency）
     *   · Moonshot(Kimi) `GET {base}/users/me/balance`（data.available_balance）
     *   · ✗ 认不出的家 ⇒ 返回失败（如实：“这家没适配余额接口”）
     *   ✗ 不写日志；key 只进 Authorization 头。
     */
    /**
     * ★ r277（第四步 8）：**余额预置**（按 host）—— `路径 to 取值JSON路径`。
     *   只给默认值；用户填了就覆盖（✗ 不每次覆回去）。认不出的家 ⇒ null（如实：得手填）。
     */
    fun balancePreset(baseUrl: String): Pair<String, String>? {
        val host = runCatching { java.net.URI(baseUrl.trim()).host ?: "" }.getOrDefault("").lowercase()
        return when {
            host == "deepseek.com" || host.endsWith(".deepseek.com") ->
                "/user/balance" to "balance_infos[0].total_balance"
            host.endsWith("moonshot.cn") || host.endsWith("moonshot.ai") ->
                "/users/me/balance" to "data.available_balance"
            else -> null
        }
    }

    /** ★ r277：按 JSON 路径取值（支持 `a.b[0].c`）—— 取不到返 null（✗ 不编） */
    private fun resolveJsonPath(root: org.json.JSONObject, path: String): String? {
        val p = path.trim()
        if (p.isBlank()) return null
        var cur: Any? = root
        val toks = Regex("[^.\\[\\]]+|\\[(\\d+)\\]").findAll(p).map { it.value }.toList()
        for (t in toks) {
            cur = when {
                t.startsWith("[") -> {
                    val i = t.trim('[', ']').toIntOrNull() ?: return null
                    (cur as? org.json.JSONArray)?.opt(i)
                }
                else -> (cur as? org.json.JSONObject)?.opt(t)
            }
            if (cur == null || cur == org.json.JSONObject.NULL) return null
        }
        return when (val v = cur) {
            is String -> v
            is Number -> v.toString()
            is Boolean -> v.toString()
            else -> v?.toString()
        }
    }

    /**
     * ★ r277（第四步 8 · 作者 19:05 口径）：**获取账户余额** —— 走各家自己的接口，**可自定义**。
     *   · 路径：用户填的优先；空白 ⇒ 按供应商预置；还空 ⇒ 失败（如实：得手填）
     *   · 取值：用户填的 JSON 路径优先；空白 ⇒ 预置；还空 ⇒ 失败
     *   · 取不到 / 解析不出 ⇒ **失败**（✗ 绝不显示假数字）
     *   ✗ 不写日志；key 只进 Authorization 头；✗ 不进包。
     */
    suspend fun fetchBalance(
        baseUrl: String,
        apiKey: String,
        pathOverride: String = "",
        jsonPathOverride: String = "",
    ): Result<String> =
        withContext(Dispatchers.IO) {
            val preset = balancePreset(baseUrl)
            val path = pathOverride.trim().ifBlank { preset?.first ?: "" }
            val jsonPath = jsonPathOverride.trim().ifBlank { preset?.second ?: "" }
            if (path.isBlank()) return@withContext Result.failure(
                IllegalStateException("这家没预置余额接口 —— 请在「余额接口路径」里手填（相对 baseUrl）"),
            )
            if (jsonPath.isBlank()) return@withContext Result.failure(
                IllegalStateException("没给取值路径 —— 请在「取值路径（JSON）」里手填"),
            )
            runCatching {
                val client = okhttp3.OkHttpClient.Builder()
                    .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
                    .readTimeout(30, java.util.concurrent.TimeUnit.SECONDS)
                    .build()
                val b = okhttp3.Request.Builder().url(joinUrlPath(baseUrl.trim().trimEnd('/'), path))
                if (apiKey.isNotBlank()) b.addHeader("Authorization", "Bearer $apiKey")
                client.newCall(b.get().build()).execute().use { resp ->
                    val body = resp.body?.string().orEmpty()
                    if (!resp.isSuccessful) throw IllegalStateException("HTTP ${resp.code}")
                    val root = org.json.JSONObject(body)
                    resolveJsonPath(root, jsonPath)
                        ?: throw IllegalStateException("HTTP 200，但按取值路径「$jsonPath」没取到余额")
                }
            }
        }

    // ---------------- 编解码（极简，无嵌套 JSON 库依赖） ----------------

    private fun esc(s: String) = s.replace("\\", "\\\\").replace("\"", "\\\"")
    private fun unesc(s: String) = s.replace("\\\"", "\"").replace("\\\\", "\\")

    private fun saveConns(list: List<Connection>) {
        // ★★ 2026-10-17（A6 返工）：JSON 编码挪到 ConnJson（纯函数 + 单测钉住格式）。
        //   ★ 原来 keyCount 后面多打一个引号 ⇒ 串不合法 ⇒ 读的时候被 runCatching 吞成空列表。
        //   副作用（key 进保险柜）留在这里，编码本身不再有副作用。
        list.forEach { putConnKey(it.id, it.apiKey) }
        sp.edit().putString(K_CONNS, ConnJson.encode(list)).apply()
    }

    /** ★★ 2026-10-17（A6）：这条连接的**全部可用 key**（主 key + 备用，按顺序、去空） */
    fun keysOf(c: Connection): List<String> {
        val out = ArrayList<String>()
        if (c.apiKey.isNotBlank()) out.add(c.apiKey)
        for (i in 2..c.keyCount.coerceAtLeast(1)) {
            val v = runCatching {
                top.nephari.security.SecretStore.get(connKeyName(c.id, i))
            }.getOrDefault("")
            if (v.isNotBlank()) out.add(v)
        }
        return out
    }

    private fun connKeyName(connId: String, index: Int): String =
        top.nephari.security.SecretStore.connKey(connId) + "_k" + index

    /**
     * 写入备用密钥（主 key 走原来的 apiKey 字段）。
     * @return 实际生效的 keyCount（至少 1）
     */
    fun setExtraKeys(conn: Connection, extras: List<String>): Int {
        val clean = extras.map { it.trim() }.filter { it.isNotBlank() }
        for (i in 2..(conn.keyCount.coerceAtLeast(1)).coerceAtLeast(clean.size + 1)) {
            runCatching { top.nephari.security.SecretStore.remove(connKeyName(conn.id, i)) }
        }
        clean.forEachIndexed { idx, k ->
            runCatching { top.nephari.security.SecretStore.put(connKeyName(conn.id, idx + 2), k) }
        }
        return clean.size + 1
    }

    /** ★ Q9：把一把连接 key 放进保险柜（空 = 删）；值没变就不重写（别白重加密一遍） */
    private fun putConnKey(id: String, key: String) {
        if (id.isBlank()) return
        val name = top.nephari.security.SecretStore.connKey(id)
        if (key.isBlank()) {
            if (top.nephari.security.SecretStore.get(name).isNotBlank()) top.nephari.security.SecretStore.remove(name)
            return
        }
        if (top.nephari.security.SecretStore.get(name) != key) top.nephari.security.SecretStore.put(name, key)
    }

    /**
     * ★ Q9：取一条连接的 key —— **保险柜优先**。
     * **兜底**：保险柜里没有（= 迁移还没跑到这儿）⇒ 用 JSON 里那份**老明文**；
     *   但若那份已经是密文（老写法）则不当 key 用，交给迁移。
     */
    private fun decodeConnKey(id: String, storedField: String): String {
        val v = top.nephari.security.SecretStore.get(top.nephari.security.SecretStore.connKey(id))
        if (v.isNotBlank()) return v
        return if (top.nephari.security.SecretStore.isEncrypted(storedField)) "" else storedField
    }

    private fun decodeConns(raw: String): List<Connection> {
        // ★ A6 返工：老数据可能带着那版写坏的 keyCount 引号 ⇒ 先修再解析（幂等）
        val arr = org.json.JSONArray(ConnJson.repair(raw))
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            val ms = o.optJSONArray("models") ?: org.json.JSONArray()
            Connection(
                id = o.optString("id"),
                name = o.optString("name"),
                baseUrl = o.optString("baseUrl"),
                apiKey = decodeConnKey(o.optString("id"), o.optString("apiKey")),
                keyCount = o.optInt("keyCount", 1),
                proxy = o.optString("proxy", ""),
                headers = o.optString("headers", ""),
                models = (0 until ms.length()).map { j ->
                    val mo = ms.getJSONObject(j)
                    ModelEntry(
                        mo.optString("modelId"),
                        mo.optBoolean("favorite", false),
                        mo.optBoolean("enabled", true),   // ★ r277：旧数据无此字段 ⇒ true（语义不变）
                    )
                },
                vendor = o.optString("vendor", ""),   // ★ 旧数据没有这字段 ⇒ ""（= 自动，语义不变）
                vendorApi = o.optString("vendorApi", ""),
                vendorApiSources = o.optJSONArray("vendorSources")?.let { a ->
                    (0 until a.length()).mapNotNull { j -> a.optString(j).takeIf { it.isNotBlank() } }
                } ?: emptyList(),
                // ★ r277：旧数据无这些字段 ⇒ 走默认（启用 / 默认路径 / 开关关）—— 语义不变 ✓
                enabled = o.optBoolean("enabled", true),
                apiPath = o.optString("path", ""),
                // ★★ 2026-12-05：旧数据没这两个字段 ⇒ 空 = 自动推断 / 无附加参数（语义不变 ✓）
                videoApi = o.optString("videoApi", ""),
                mediaParams = o.optString("mediaParams", ""),
                sendReasoning = o.optBoolean("sendReasoning", false),
                fetchBalance = o.optBoolean("fetchBalance", false),
                balancePath = o.optString("balancePath", ""),
                balanceJsonPath = o.optString("balanceJsonPath", ""),
                // ★ r318：旧数据没这两个字段 ⇒ 空 = 传统 API Key（语义不变 ✓）
                authKind = o.optString("authKind", ""),
                authAccount = o.optString("authAccount", ""),
            )
        }
    }
}
