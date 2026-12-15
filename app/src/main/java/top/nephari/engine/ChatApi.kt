package top.nephari.engine

import org.json.JSONArray

/**
 * ★★ r318（2026-10-17）：**一份聊天客户端的公共面** —— 为了让「API Key（chat/completions）」
 * 和「ChatGPT 套餐（responses）」两种线**对引擎是同一个东西**。
 *
 * 为什么要有这层：
 *   `engine/AgentEngine` 原来到处直接 `OpenAiCompatClient(...)`；而 ChatGPT 套餐额度
 *   **只认 `POST /v1/responses`**（官方预览限制：`store:false` + `stream:true`，
 *   连 `temperature` / `max_output_tokens` 这类字段都不收）——
 *   ⇒ 得另写一个客户端，但**调用方不该知道用的是哪条线**。
 *
 * ★ 纪律：
 *   ① 认哪条线**只在一处判**（[ChatApiFactory.of]，看连接上的 `authKind`），✗ 别让调用点各判一份
 *   ② 两条线返回**同一套** [AssistantReply] / [RawReply]（工具调用 id/名字/参数形状一致）
 *   ③ 失败**如实抛**（`RuntimeException` 带人能看懂的句子）；✗ 不许静默退回到另一条线
 *      —— 那会悄悄花掉按量计费的钱，与「额度不足就明确失败」的原始设计相反
 */
interface ChatApi {

    /** 非流式一问一答（标题生成那类小活） */
    fun chat(messages: List<ChatMsg>, tools: JSONArray?): AssistantReply

    /**
     * 流式：逐块回调正文/思考段，收尾返回完整回复。
     * @param reasoningLevel null = 不带推理档（老调用点零改动）
     * @param onNotice 如实提示（如「该端点不吃推理参数 ⇒ 已自动退回」）
     * @param isCancelled ★★ 2026-12-04：**取消闸** —— 客户端在流循环里**每读一行先问一次**；
     *   为 true ⇒ 立刻断开连接并抛 [StreamCancelled]（✗ 不 break：break 会把半截内容当完整答案）。
     *   默认恒 false ⇒ 老调用点零改动、行为与以前完全一致 ✓
     */
    fun chatStream(
        messages: List<ChatMsg>,
        tools: JSONArray?,
        onDelta: (String) -> Unit,
        // ★ 默认值放在接口这边（实现类**不许**再写默认值 —— Kotlin 规定）
        onReasoning: (String) -> Unit = {},
        reasoningLevel: ReasoningLevel? = null,
        onNotice: (String) -> Unit = {},
        isCancelled: () -> Boolean = { false },
        /**
         * ★★ 2026-12-04：**这一轮的输出作废了、从头再来** —— 断流重连**之前**调一次。
         *
         * 为什么必须有它：重连 = 重发整条请求 ⇒ 客户端把累积的正文/思考/工具分片**全清**；
         * 但 UI 那边**已经上屏的字**还在 —— 不清就会「前半截 + 从头再说一遍」叠成重复文本。
         * ⇒ 上层收到它就 `AgentEvent.AssistantReset`，把**当前那条流式气泡**清空（✗ 不新建、✗ 不落库），
         * 后续 delta 继续往这条气泡追加。
         *
         * ★ 默认空 lambda ⇒ 老调用点零改动、行为不变 ✓
         */
        onStreamReset: () -> Unit = {},
        /**
         * ★★ 2026-12-04：**断流重连次数**（不含第一次请求）。
         *   · `0`（默认）⇒ 老行为：读流断了直接失败，一次都不重发 ✓
         *   · `>0` ⇒ 读流阶段断（提前 EOF / IOException）时重发整条请求，退避 500→1500→3000ms
         *
         * 什么时候**不传/传 0**：本轮**已经出现过工具调用**（分片已经收过）—— 重发会让模型
         * 再吐一遍 `tool_calls`、工具被**重复执行**。这条口径客户端内部也再判一次（见实现），
         * 双保险。
         * ★ 取消永远优先：[isCancelled] 为真时立刻抛 [StreamCancelled]，✗ 不重连。
         */
        streamRetries: Int = 0,
    ): AssistantReply

    /**
     * ★★ 2026-12-04：**真·即时断** —— 把「这一次正在跑的请求」掐掉（okhttp `Call.cancel()`）。
     *
     * 为什么需要它（[isCancelled] 那条不够）：读流时 `readUtf8Line()` 是**阻塞**的 ——
     * 模型卡住不吐字时按停止，取消闸只能等**下一行**才轮到（最长要等 `readTimeout` 120s）。
     * `call.cancel()` 会让这次读取立刻抛 `IOException` ⇒ 客户端把它**判成取消**（[StreamCancelled]），
     * 不再等下一行、也不再计费。
     *
     * 纪律：
     *   · **默认空实现** ⇒ 其它实现类/假客户端零改动、老行为不变 ✓（不实现的就是「只能等下一行」的老路子）
     *   · 只掐**已经在跑的**那一次请求；没有在跑的 ⇒ 什么都不做（✗ 不为了 abort 去新建连接）
     */
    fun abort() {}

    /** 纯文本单次请求（探测 / 压缩用；★ 上限是"希望值"，不参与判据） */
    fun chatTextOnce(prompt: String, maxTokens: Int = 300): RawReply

    /** 文字 + 图一次（能力位探测用） */
    fun chatVisionOnce(prompt: String, imageB64: String, mime: String = "image/png"): RawReply
}

/**
 * 单次请求的返回（探测用：要拿 prompt_tokens 做判据）
 *  ★ 2026-09-25：补上「为什么空」的全部线索 —— finish_reason / completion·reasoning token / reasoning_content
 *  ⚠️ 新字段全带默认值 ⇒ 老调用点（VisionProbe 只读 content/promptTokens）零改动 ✓
 *  ★ r318：从 `OpenAiCompatClient` 里挪到顶层（两条线共用同一个类型）
 */
data class RawReply(
    val content: String,
    val promptTokens: Int,
    val finishReason: String = "",
    val completionTokens: Int = 0,
    val reasoningTokens: Int = 0,
    val reasoningContent: String = "",
)

/**
 * ★★ r318：**按连接上的 authKind 选线**（唯一判口）。
 *
 *   · 这条连接是「ChatGPT 登录」（`authKind = chatgpt`）⇒ [ChatGptClient]（responses 线）
 *   · 其余 ⇒ [OpenAiCompatClient]（老的 chat/completions 线，行为一字不变）
 *
 * ★ 为什么按 baseUrl 反查连接：引擎手上只有 `Prefs.baseUrl`（主配置）与岗位解析出的
 *   `Endpoint.baseUrl`，沿用既有 `ModelStore.pathForBase()` 那套口径（同一处判、不各写一份）。
 */
object ChatApiFactory {

    /**
     * ★★ 2026-12-05：**主入口** —— 传解析好的 [Endpoint]（`Prefs.resolveEndpoint` 的产物）。
     *   调用点 ✗ 别再自己拆字段传下面那 5 个：每个调用点各算一次 key，就漏一处算一处——
     *   曾经就是这样丢掉了「连接池里的 key」，只在发请求时才变成
     *   `401 Authentication Fails (governor)`。
     */
    fun of(ep: top.nephari.Endpoint, paramsOverride: top.nephari.Prefs.ModelParams? = null): ChatApi =
        of(ep.baseUrl, ep.apiKey, ep.model, ep.apiPath, ep.sendReasoning, paramsOverride)

    /** 底层实现：裸参数版（只有「探测任意 base/key」这种真需要手拼的场景才直接用） */
    fun of(
        baseUrl: String,
        apiKey: String,
        model: String,
        apiPath: String = "",
        sendReasoning: Boolean = false,
        /** ★★ 2026-12-05：人格级参数覆盖（null = 走连接/模型级，老行为不变） */
        paramsOverride: top.nephari.Prefs.ModelParams? = null,
    ): ChatApi {
        val account = runCatching { top.nephari.data.ModelStore.chatGptAccountFor(baseUrl) }.getOrNull()
        if (account != null) return ChatGptClient(account, model)
        // ★★ 2026-10-17（A5）：这个模型有没有自定义参数（工厂内部查，调用点不用改）
        val params = paramsOverride
            ?: runCatching { top.nephari.data.ModelStore.paramsFor(baseUrl, model) }.getOrNull()
        // ★★ 2026-10-17（A6）：这条连接有多把 key ⇒ 轮换；401/403 时把那把冷却掉
        val conn = runCatching { top.nephari.data.ModelStore.connectionByBase(baseUrl) }.getOrNull()
        if (conn != null && conn.keyCount > 1) {
            val keys = runCatching { top.nephari.data.ModelStore.keysOf(conn) }.getOrDefault(emptyList())
            val picked = KeyPool.pick(conn.id, keys)
            if (picked.isNotBlank()) {
                return OpenAiCompatClient(
                    baseUrl, picked, model, apiPath, sendReasoning, params,
                    onAuthError = { KeyPool.markBad(conn.id, picked) },
                )
            }
        }
        val conn0 = runCatching { top.nephari.data.ModelStore.connectionByBase(baseUrl) }.getOrNull()
        // ★★ 2026-12-04 修（401 governor）：**兜底层** —— 调用方传进来的 key 空 ⇒ 用这条连接自己的 key。
        //   覆盖所有直读 `Prefs.apiKey` 的调用点（如 `MemoryDream.kt` 做梦那一轮）；
        //   ✗ 不在这里对空 key 抛错 —— 本地 Ollama / 自建网关本来就不需要认证，
        //     硬拦会误伤它们（空 key 时仍按老规矩不发 Authorization 头）。
        val key0 = apiKey.ifBlank { conn0?.apiKey.orEmpty() }
        return OpenAiCompatClient(
            baseUrl, key0, model, apiPath, sendReasoning, params,
            proxy = conn0?.proxy ?: "", extraHeaders = conn0?.headers ?: "",
        )
    }
}

/**
 * ★★ r318（2026-10-17）：**网络重试的判据** —— 纯函数，单测直接测（不打真网络）。
 *
 * 之前的情况：`OpenAiCompatClient` 一次请求失败就抛，只有"端点拒推理参数"那条会退回重试。
 * 家里网络抖一下 / 中转站 502 一下，整轮就废了 —— 而这类失败**重试一次通常就好**。
 *
 * 三条口径（跟 `providers/client.py` 那边一致，✗ 别两边判得不一样）：
 *   · **重试**：连不上 / 超时（IOException）· `5xx`（上游临时故障）· `429`（限流）
 *   · **不重试**：其余 `4xx`（key 错、模型名错、参数坏 —— 重试一百次一样）
 *   · **流到一半断了**：这一层（`execute()`）**不管** —— 它只管「还没开始读流」的失败。
 *     读流中途断开由 `chatStream` 自己按 [STREAM_RETRIES] 有界重连（并且**先清空已累积内容
 *     ＋ 通知 UI 重置**），`streamRetries = 0` 时照老规矩如实失败、✗ 不静默留半截
 */
internal object NetRetry {
    /** 总尝试次数（含第一次） */
    const val ATTEMPTS = 3

    /**
     * ★★ 2026-12-04：**断流重连**的总次数（不含第一次）—— 最多重发 3 次。
     *   与 [ATTEMPTS]（建连阶段的重试）是两回事，别混：
     *   · 建连失败 ⇒ 请求根本没发出去，重发无副作用（[ATTEMPTS]）
     *   · 读流中途断 ⇒ 已经上屏半截，重发**必须先清场**（本常量 + `onStreamReset`）
     */
    const val STREAM_RETRIES = 3

    /** 第 retry 次断流重连前等多久（ms）：500 → 1500 → 3000 */
    fun streamBackoffMs(retry: Int): Long = when (retry) {
        1 -> 500L
        2 -> 1500L
        else -> 3000L
    }

    /** 第 attempt 次重试前等多久（ms）：500 → 1500 */
    fun backoffMs(attempt: Int): Long = when (attempt) {
        0 -> 500L
        else -> 1500L
    }

    fun retryable(code: Int): Boolean = code == 429 || code in 500..599
}
