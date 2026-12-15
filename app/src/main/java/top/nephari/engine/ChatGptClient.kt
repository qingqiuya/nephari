package top.nephari.engine

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.auth.ChatGptAuth
import java.util.concurrent.TimeUnit

/**
 * ★★ r318（2026-10-17）：**ChatGPT 套餐线**（Sign in with ChatGPT → `POST /v1/responses`）。
 *
 * 从 home-agent 的 `providers/chatgpt.py` + `models/chatgpt.py` 搬来的那套，按 Nephari 的口径重写。
 *
 * ## 为什么不能复用 chat/completions 客户端
 * 官方预览限制（`siwc/token-sharing-open-source/preview-limitations`）写得死：
 *   · **只支持 Responses API**（`POST https://api.openai.com/v1/responses`）
 *   · 每次请求 **`store:false` + `stream:true`**（必须流式；非流式那条路不通）
 *   · **不收**的字段：`temperature` / `top_p` / `max_output_tokens` / `max_tool_calls` /
 *     `metadata` / `truncation` / `previous_response_id` …… ⇒ 老的请求体搬过来会直接 400
 *   · 工具要**包进 namespace**（`{"type":"namespace","tools":[…function…]}`）
 *   · system 消息**不能**作为 `{"role":"system"}` 的 input item（会拒）⇒ 只能走 `instructions`
 *
 * ## 判据（跟 home-agent 一致，一处不放松）
 *   · 只有收到 **`response.completed`（且 `status=completed`）** 才算这轮成功；
 *     流断了 / `response.failed` / `response.incomplete` ⇒ **明确失败**，✗ 不当成功
 *   · 额度用完（`subscription_sharing_usage_limit_exceeded`）⇒ **明说额度用完**，
 *     ✗ **绝不**偷偷改用按量计费的 API Key 顶上
 *   · token 只在 `Authorization` 头里出现；✗ 不写日志、✗ 不进异常文案
 */
class ChatGptClient(
    /** 保险柜里的账号标签（不是邮箱；见 `ChatGptAuth`） */
    private val account: String,
    private val model: String,
    /** 读超时（秒）—— 推理型模型出得慢，跟老客户端一样给 180s */
    private val readTimeoutSec: Long = 180,
) : ChatApi {

    companion object {
        const val RESOURCE = "https://api.openai.com/v1"
        const val ENDPOINT = RESOURCE + "/responses"

        /** 工具都包进这个 namespace（字符串本身不上屏，只作协议字段） */
        internal const val NAMESPACE = "nephari"

        /**
         * ★★ r318：官方 errors-and-recovery 那张表的**逐条落地**。
         *   以前只认两个额度码，其余全落到"请求失败：<code>"——能自己救的也看不出来。
         *   这里每条都带"该做什么"，✗ 不重试那些重试没用的（额度/资格/路由）。
         */
        internal val CODE_HINTS = mapOf(
            "subscription_sharing_usage_limit_exceeded" to
                "ChatGPT 套餐额度已用尽 —— 去 chatgpt.com/settings/usage 看用量（本轮没发出去；五小时限额是所有 App 共享的）",
            "subscription_sharing_usage_unavailable" to
                "暂时查不到额度（不是没额度）—— 保留凭据，稍后重试即可",
            "subscription_sharing_user_not_eligible" to
                "这个 ChatGPT 账号 / 工作区**不符合套餐使用资格** —— 换账号或换套餐，重试没用",
            "subscription_sharing_unsupported_capability" to
                "这次请求带了这条线不支持的输入/工具/参数 —— 去掉那条再试（看下面的 param）",
            "subscription_sharing_route_not_supported" to
                "这条路由不被允许（套餐线只认 POST /v1/responses）—— 别换路由重试",
            "subscription_sharing_invalid_user" to
                "订阅身份没通过校验 —— 请重新登录（凭据可能已失效）",
            "subscription_sharing_user_unavailable" to
                "账号信息暂时取不到 —— 保留凭据，稍后重试",
            "chatpass_v2_scope_not_authorized" to
                "授权范围不包含这个操作 —— 检查授权（重试没用）",
            "chatpass_v2_invalid_authorization_context" to
                "授权上下文无效 —— 请重新登录（重试没用）",
        )

        /** ★ 这些码**重试没意义**（额度/资格/路由/参数）—— 直接如实报，别浪费一次调用 */
        internal val NO_RETRY = setOf(
            "subscription_sharing_usage_limit_exceeded",
            "subscription_sharing_user_not_eligible",
            "subscription_sharing_unsupported_capability",
            "subscription_sharing_route_not_supported",
            "chatpass_v2_scope_not_authorized",
            "chatpass_v2_invalid_authorization_context",
        )

        /**
         * ★ 把 nephari 的 `ChatMsg` 列表翻成 Responses 的 `input` 项 + `instructions`。
         *
         * 对照表（一处定义，✗ 别在别处再翻一遍）：
         *   system    → `instructions`（逗号般的多段用空行拼）—— **不能**作为 role=system 的 item
         *   user      → `{type:message, role:user, content:[input_text, input_image…]}`
         *   assistant → `{type:message, role:assistant, content:[output_text]}` ＋ 每个工具调用一条 `function_call`
         *   tool      → `{type:function_call_output, call_id, output}`
         *
         * @return instructions（可能空串）＋ input 数组
         */
        internal fun toResponsesInput(messages: List<ChatMsg>, mime: String = "image/png"): Pair<String, JSONArray> {
            val instructions = StringBuilder()
            val input = JSONArray()

            fun textPart(type: String, text: String) = JSONObject().apply {
                put("type", type); put("text", text)
            }

            messages.forEach { m ->
                when (m.role) {
                    "system" -> {
                        if (m.content.isNotBlank()) {
                            if (instructions.isNotEmpty()) instructions.append("\n\n")
                            instructions.append(m.content)
                        }
                    }
                    "tool" -> input.put(
                        JSONObject().apply {
                            put("type", "function_call_output")
                            put("call_id", m.toolCallId ?: "")
                            put("output", m.content)
                        },
                    )
                    "assistant" -> {
                        // ★★ r318：这条 assistant 带着**上一轮的原始 output items**（套餐线才会）
                        //   ⇒ 原样塞回去。再自己拼一遍 message/function_call 会重复，且丢掉 reasoning 项
                        //   （reasoning 项丢了，推理模型的工具轮可能 400）。
                        if (m.responseItems.isNotEmpty()) {
                            m.responseItems.forEach { raw ->
                                runCatching { input.put(JSONObject(raw)) }
                            }
                            return@forEach
                        }
                        if (m.content.isNotBlank()) {
                            input.put(
                                JSONObject().apply {
                                    put("type", "message")
                                    put("role", "assistant")
                                    put("content", JSONArray().put(textPart("output_text", m.content)))
                                },
                            )
                        }
                        m.toolCalls.forEach { tc ->
                            input.put(
                                JSONObject().apply {
                                    put("type", "function_call")
                                    put("call_id", tc.id)
                                    put("name", tc.name)
                                    put("arguments", tc.argsJson.ifBlank { "{}" })
                                },
                            )
                        }
                    }
                    else -> {   // user（含图片）
                        val content = JSONArray()
                        if (m.content.isNotBlank()) content.put(textPart("input_text", m.content))
                        m.images.forEach { b64 ->
                            content.put(
                                JSONObject().apply {
                                    put("type", "input_image")
                                    put("image_url", "data:$mime;base64,$b64")
                                },
                            )
                        }
                        if (content.length() > 0) {
                            input.put(
                                JSONObject().apply {
                                    put("type", "message")
                                    put("role", "user")
                                    put("content", content)
                                },
                            )
                        }
                    }
                }
            }
            return instructions.toString() to input
        }

        /**
         * ★ 工具声明：OpenAI `{type:function, function:{…}}` → Responses 的 namespace 包法。
         *   官方原文：「Group function/custom tools in namespaces」（顶层 `tools` 不认散装函数）
         */
        internal fun toResponsesTools(tools: JSONArray?): JSONArray? {
            if (tools == null || tools.length() == 0) return null
            val inner = JSONArray()
            for (i in 0 until tools.length()) {
                val o = tools.optJSONObject(i) ?: continue
                val fn = o.optJSONObject("function") ?: continue
                val name = fn.optString("name").takeIf { it.isNotBlank() } ?: continue
                inner.put(
                    JSONObject().apply {
                        put("type", "function")
                        put("name", name)
                        put("description", fn.optString("description", ""))
                        put("parameters", fn.optJSONObject("parameters") ?: JSONObject().apply {
                            put("type", "object"); put("properties", JSONObject())
                        })
                        put("strict", false)
                    },
                )
            }
            if (inner.length() == 0) return null
            return JSONArray().put(
                JSONObject().apply {
                    put("type", "namespace")
                    put("name", NAMESPACE)
                    put("description", "Nephari 本机工具")
                    put("tools", inner)
                },
            )
        }

        /**
         * ★ 请求体（**纯函数**，单测直接测）。
         *
         * @param effort 只发 OpenAI 认的三档（low/medium/high）；null = 这一轮不带推理参数
         */
        internal fun buildBody(
            model: String,
            messages: List<ChatMsg>,
            tools: JSONArray?,
            effort: String?,
            mime: String = "image/png",
            /** ★ false = 连 `reasoning` 块都不发（端点拒了它之后的退回路线） */
            includeReasoning: Boolean = true,
        ): JSONObject {
            val (instructions, input) = toResponsesInput(messages, mime)
            val body = JSONObject().apply {
                put("model", model)
                put("input", input)
                put("store", false)       // ★ 官方硬要求
                put("stream", true)       // ★ 官方硬要求
                // ★ 要回 reasoning 的**加密内容** ⇒ 下一轮能原样带回（不请求就只有摘要、带不回去）
                put("include", org.json.JSONArray().put("reasoning.encrypted_content"))
            }
            if (instructions.isNotBlank()) body.put("instructions", instructions)
            toResponsesTools(tools)?.let { body.put("tools", it) }
            // ★★ r318：`summary="auto"` —— 不请求的话，`response.reasoning_summary_text.delta`
            //   根本不会来（UI 那个折叠区在这条线上永远是空的）。
            if (includeReasoning) {
                body.put("reasoning", JSONObject().apply {
                    put("summary", "auto")
                    if (effort != null) put("effort", effort)
                })
            }
            return body
        }

    /**
     * ★★ r318：把一次失败翻成**能照着做**的句子。
     *
     *   ① 认识的错误码 ⇒ 官方表里那句"该做什么"
     *   ② 不认识的 ⇒ 状态码 + 安全错误码（✗ 不吐响应体原文）
     *   ③ 进流之前的直连拒绝会返回 `{"detail":"…"}`（**不是标准 error 对象**）⇒ 当诊断文本带上（截断）
     *   ④ 有 request id 就带上（便于对账；它是**不透明 ID**，不是凭据）
     */
        internal fun explain(status: Int, body: String, code: String = ""): String {
            val hint = CODE_HINTS[code] ?: ChatGptAuth.httpError(status, body)
            val sb = StringBuilder(hint)
            val param = runCatching {
                JSONObject(body).optJSONObject("error")?.optString("param").orEmpty()
            }.getOrDefault("")
            if (param.isNotBlank()) sb.append("（参数：").append(param.take(60)).append("）")
            // 非标准体：只有 detail 没有 error（进流之前的直连拒绝就是这样）
            val detail = runCatching { JSONObject(body).optString("detail").orEmpty() }.getOrDefault("")
            if (code.isBlank() && detail.isNotBlank()) {
                sb.append("\n服务端说明：").append(detail.take(200))
            }
            return sb.toString()
        }

        /** 推理档 → `reasoning.effort`（只认三档；OFF/AUTO 不发 —— 官方不收 "none"） */
        internal fun effortOf(level: ReasoningLevel?): String? = when (level) {
            null, ReasoningLevel.OFF, ReasoningLevel.AUTO -> null
            else -> level.effort?.takeIf { it in setOf("low", "medium", "high") }
        }
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(readTimeoutSec, TimeUnit.SECONDS)
        .build()

    /**
     * ★★ 2026-12-04：**正在跑的那一次请求**（[abort] 就掐它）—— 与 [OpenAiCompatClient] 同口径。
     *   登记：[runOnce] 建好 Call 之后；清空：读流/读完的 finally。
     */
    @Volatile private var inflight: okhttp3.Call? = null

    /** ★★ 2026-12-04：真断本次请求（没有任何在跑的请求 ⇒ 什么都不做，✗ 不新建连接） */
    override fun abort() {
        runCatching { inflight?.cancel() }
    }

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    // ═══════════════════════ ChatApi ═══════════════════════

    override fun chat(messages: List<ChatMsg>, tools: JSONArray?): AssistantReply =
        runOnce(messages, tools, null, {}, {}, {})

    override fun chatStream(
        messages: List<ChatMsg>,
        tools: JSONArray?,
        onDelta: (String) -> Unit,
        onReasoning: (String) -> Unit,
        reasoningLevel: ReasoningLevel?,
        onNotice: (String) -> Unit,
        /** ★★ 2026-12-04：取消闸（与 OpenAI 兼容线同口径）—— 默认值在接口上，这里不许再写 */
        isCancelled: () -> Boolean,
        /** ★★ 2026-12-04：断流重连前通知上层「这一轮输出作废」（默认空 = 老行为） */
        onStreamReset: () -> Unit,
        /** ★★ 2026-12-04：断流重连次数（0 = 老行为：断了直接失败） */
        streamRetries: Int,
    ): AssistantReply = runOnce(
        messages, tools, reasoningLevel, onDelta, onReasoning, onNotice,
        isCancelled = isCancelled, onStreamReset = onStreamReset, streamRetries = streamRetries,
    )

    override fun chatTextOnce(prompt: String, maxTokens: Int): RawReply {
        // ⚠️ `max_output_tokens` 在套餐线上是**拒收字段** ⇒ 这个上限只能"当作希望"，不参与请求
        val r = runOnce(listOf(ChatMsg("user", prompt)), null, null, {}, {}, {})
        val u = r.usage
        return RawReply(
            content = r.content,
            promptTokens = u?.prompt ?: 0,
            finishReason = if (r.content.isNotBlank()) "stop" else "",
            completionTokens = u?.completion ?: 0,
            reasoningContent = r.reasoning,
        )
    }

    override fun chatVisionOnce(prompt: String, imageB64: String, mime: String): RawReply {
        val r = runOnce(
            listOf(ChatMsg("user", prompt, images = listOf(imageB64))), null, null, {}, {}, {}, mime,
        )
        val u = r.usage
        return RawReply(
            content = r.content,
            promptTokens = u?.prompt ?: 0,
            completionTokens = u?.completion ?: 0,
            reasoningContent = r.reasoning,
        )
    }

    // ═══════════════════════ 一轮请求（含"推理参数被拒就退回"的一次重试） ═══════════════════════

    private fun runOnce(
        messages: List<ChatMsg>,
        tools: JSONArray?,
        level: ReasoningLevel?,
        onDelta: (String) -> Unit,
        onReasoning: (String) -> Unit,
        onNotice: (String) -> Unit,
        mime: String = "image/png",
        /** ★★ 2026-12-04：取消闸；只有 chatStream 会传，其余单次请求恒 false */
        isCancelled: () -> Boolean = { false },
        /** ★★ 2026-12-04：断流重连前通知上层「作废、从头来」；只有 chatStream 会传 */
        onStreamReset: () -> Unit = {},
        /** ★★ 2026-12-04：断流重连次数（0 = 老行为） */
        streamRetries: Int = 0,
    ): AssistantReply {
        var effort = effortOf(level)
        var includeReasoning = true
        var attempt = 0
        /** ★★ 2026-12-04：已重连次数——用来拼「n/3」提示与退避（断开次数 = retried + 1） */
        var retried = 0
        while (true) {
            val body = buildBody(model, messages, tools, effort, mime, includeReasoning)
            android.util.Log.i(
                "NephosHttp",
                "POST $ENDPOINT（ChatGPT 套餐线 · 模型=$model · 推理=" + (effort ?: "不发") +
                    " · 账号=$account）",
            )
            val token = ChatGptAuth.accessToken(account)   // 过期会在这里续（阻塞，调用方在 IO 线程）
            val req = Request.Builder()
                .url(ENDPOINT)
                .addHeader("Authorization", "Bearer $token")
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "text/event-stream")
                .post(body.toString().toRequestBody(jsonType))
                .build()

            val resp = try {
                val call = http.newCall(req)
                inflight = call          // ★ 登记：abort() 掐的就是它
                call.execute()
            } catch (e: java.io.IOException) {
                // ★★ 取消也是 IOException（"Canceled"）⇒ 先判取消，✗ 不报成网络故障
                inflight = null
                if (isCancelled()) throw StreamCancelled()
                throw e
            }
            // ★★ 2026-12-04：**断流重连** —— 每次尝试都换一个全新的解析器（不清就会两截叠加）
            var parser = SseParser()
            var broke: java.io.IOException? = null
            try {
                if (!resp.isSuccessful) {
                    val text = resp.body?.string().orEmpty()
                    // ★ 推理参数不被接受 ⇒ 去参数重试一次 + 如实提示（与老客户端同一条规矩）
                    if (includeReasoning && attempt == 0 && (resp.code == 400 || resp.code == 422)) {
                        android.util.Log.w("NephosHttp", "套餐线拒了 reasoning 块 HTTP ${resp.code} ⇒ 去掉再试一次")
                        onNotice("这条线不收推理参数（HTTP ${resp.code}）⇒ 这一轮已退回不带参数")
                        effort = null
                        includeReasoning = false
                        attempt = 1
                        continue
                    }
                    val code = ChatGptAuth.errorCode(text)
                    // ★ 503（额度查不到 / 用户信息暂时不可用）⇒ 有界退避重试一次
                    if (resp.code == 503 && code !in NO_RETRY && attempt == 0) {
                        onNotice("ChatGPT 暂时不可用（HTTP 503）—— 3 秒后重试一次")
                        attempt = 1
                        Thread.sleep(3000)
                        continue
                    }
                    val rid = runCatching {
                        resp.header("x-request-id") ?: resp.header("x-oai-request-id") ?: ""
                    }.getOrDefault("")
                    if (rid.isNotBlank()) android.util.Log.w("NephosHttp", "套餐线错误 request-id=$rid")
                    throw RuntimeException(
                        explain(resp.code, text, code) + loginHint(resp.code) +
                            if (rid.isNotBlank()) "（请求 ID " + rid.take(40) + "）" else "",
                    )
                }
                val src = resp.body!!.source()
                while (true) {
                    // ★★ 2026-12-04：取消闸 —— 同 OpenAI 兼容线（抛异常 ⇒ finally 关连接，✗ 不重试、✗ 不记账）
                    if (isCancelled()) throw StreamCancelled()
                    val line = src.readUtf8Line() ?: break
                    if (line.isEmpty() || !line.startsWith("data:")) continue
                    val payload = line.removePrefix("data:").trim()
                    if (payload.isEmpty() || payload == "[DONE]") continue
                    val obj = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                    parser.feed(obj, onDelta, onReasoning)
                    if (parser.done) break
                }
            } catch (e: java.io.IOException) {
                // ★★ 2026-12-04：`abort()` ⇒ readUtf8Line 抛 IOException ⇒ 判成取消（✗ 不当网络故障）
                if (isCancelled()) throw StreamCancelled()
                // ★ 不是取消 ⇒ 断流（先记下原因，交给下面统一判重连）
                broke = e
            } finally {
                inflight = null
                runCatching { resp.close() }
            }

            // ═══ ★★ 2026-12-04：**断流判定与重连**（与 OpenAI 兼容线同口径）═══
            //   断流 = 没等到 `response.completed` 就结束 ⇒ 不是致命错误：清场后重发（最多 3 次）。
            //   ✗ 不重连：① 用户取消了（取消优先级最高）② 这一发已收到工具调用（会重复执行工具）
            if (!parser.done) {
                val why = broke?.let {
                    it.javaClass.simpleName + (it.message?.take(80)?.let { m -> " · $m" } ?: "")
                } ?: "连接提前断开（没收到 response.completed）"
                if (isCancelled()) throw StreamCancelled()
                // ★ 先取「这一发是否已收到工具调用」—— 下面要把 parser 换掉（✗ 换完再查就是新解析器的空状态）
                val toolTaken = parser.sawToolCalls
                if (!toolTaken && retried < streamRetries) {
                    retried++
                    parser = SseParser()
                    onStreamReset()
                    onNotice("连接断了，正在重连（$retried/$streamRetries）")
                    android.util.Log.w("NephosStream", "套餐线断流（$why）⇒ 重连 $retried/$streamRetries")
                    runCatching { Thread.sleep(NetRetry.streamBackoffMs(retried)) }
                    if (isCancelled()) throw StreamCancelled()
                    continue
                }
                throw RuntimeException(
                    when {
                        toolTaken ->
                            "流式中途断开（$why）—— 本轮已收到工具调用，不重发（重发会重复执行工具）"
                        retried > 0 ->
                            "连接连续 $retried 次重连都断流（共 ${retried + 1} 次断开），最后一次：$why"
                        else -> "流式中途断开（$why）—— 本轮不算成功"
                    },
                )
            }
            return parser.finish()
        }
    }

    private fun loginHint(code: Int): String =
        if (code == 401 || code == 403) "；请重新登录 ChatGPT（提供商 → 该连接 → 重新登录）" else ""

    // ═══════════════════════ SSE 解析（纯逻辑，单测直接喂事件） ═══════════════════════

    /**
     * `responses` 的流式事件 → 我们这边的 [AssistantReply]。
     *
     * 认的事件（其余一律忽略，✗ 不猜）：
     *   · `response.output_text.delta` → 正文增量
     *   · `response.reasoning_summary_text.delta` / `response.reasoning_text.delta` → 思考段增量
     *   · `response.output_item.done` → 工具调用（`function_call`）/ 完整消息项（兜底正文）
     *   · `response.completed` → 成功收尾（**唯一成功判据**）
     *   · `response.failed` / `response.incomplete` / `error` → 明确失败（额度问题单独说清）
     */
    internal class SseParser {
        private val text = StringBuilder()
        private val reasoning = StringBuilder()
        private val calls = ArrayList<ToolCall>()
        private val itemDone = LinkedHashMap<Int, JSONObject>()
        private var completedOutput: JSONArray? = null
        var usage: Usage? = null
            private set
        var done = false
            private set
        /** ★★ 2026-12-04：这一发是否**已经收到工具调用**（断流时用它判「能不能重发」——重发会重复执行工具） */
        val sawToolCalls: Boolean get() = calls.isNotEmpty()
        //: ★ 本轮所有 output items（原样，下一轮要回放）—— 按 output_index 排
        private val rawItems = LinkedHashMap<Int, JSONObject>()

        fun feed(obj: JSONObject, onDelta: (String) -> Unit, onReasoning: (String) -> Unit) {
            when (val kind = obj.optString("type")) {
                "response.output_text.delta" -> {
                    val d = obj.optString("delta")
                    if (d.isNotEmpty()) { text.append(d); onDelta(d) }
                }
                "response.reasoning_summary_text.delta", "response.reasoning_text.delta" -> {
                    val d = obj.optString("delta")
                    if (d.isNotEmpty()) { reasoning.append(d); onReasoning(d) }
                }
                "response.output_item.done" -> {
                    val item = obj.optJSONObject("item") ?: return
                    val idx = obj.optInt("output_index", itemDone.size)
                    itemDone[idx] = item
                    rawItems[idx] = item
                    if (item.optString("type") == "function_call") addCall(item)
                }
                "response.completed" -> {
                    val r = obj.optJSONObject("response") ?: JSONObject()
                    if (r.optString("status") != "completed") {
                        throw RuntimeException("ChatGPT 说完成了，但状态是「${r.optString("status")}」—— 本轮不算成功")
                    }
                    completedOutput = r.optJSONArray("output")
                    // ★ 终态事件里也可能带完整 output（有的部署不发逐条 done）⇒ 补进原始 items
                    completedOutput?.let { arr ->
                        for (i in 0 until arr.length()) {
                            val it = arr.optJSONObject(i) ?: continue
                            if (!rawItems.containsKey(i)) rawItems[i] = it
                        }
                    }
                    r.optJSONObject("usage")?.let { u ->
                        val prompt = u.optInt("input_tokens", 0)
                        val cached = u.optJSONObject("input_tokens_details")?.optInt("cached_tokens", 0) ?: 0
                        usage = Usage(
                            prompt = prompt,
                            cached = cached,
                            miss = (prompt - cached).coerceAtLeast(0),
                            completion = u.optInt("output_tokens", 0),
                        )
                    }
                    done = true
                }
                "response.failed", "response.incomplete", "error" -> {
                    val r = obj.optJSONObject("response") ?: JSONObject()
                    val e = r.optJSONObject("error") ?: obj.optJSONObject("error")
                    val code = e?.optString("code").orEmpty().ifBlank { kind }
                    throw RuntimeException(explain(0, "", code))
                }
                else -> Unit   // created / in_progress / content_part.* 等：不认识就不管
            }
        }

        private fun addCall(item: JSONObject) {
            val id = item.optString("call_id").ifBlank { item.optString("id") }
            val name = item.optString("name")
            if (id.isBlank() || name.isBlank()) return
            if (calls.any { it.id == id }) return
            calls += ToolCall(id, name, item.optString("arguments").ifBlank { "{}" })
        }

        /** 收尾：流断了（没等到 completed）⇒ **明确失败**，✗ 不当成功 */
        fun finish(): AssistantReply {
            if (!done) {
                throw RuntimeException("ChatGPT 流中断，没收到 response.completed（本轮不算成功）")
            }
            // 兜底①：正文增量一个都没收到 ⇒ 从完整 output 项里取
            if (text.isEmpty()) {
                val src = completedOutput ?: JSONArray().apply {
                    itemDone.toSortedMap().values.forEach { put(it) }
                }
                for (i in 0 until src.length()) {
                    val item = src.optJSONObject(i) ?: continue
                    if (item.optString("type") == "message") {
                        val parts = item.optJSONArray("content") ?: continue
                        for (j in 0 until parts.length()) {
                            val p = parts.optJSONObject(j) ?: continue
                            when (p.optString("type")) {
                                "output_text" -> text.append(p.optString("text"))
                                "refusal" -> text.append(p.optString("refusal"))
                            }
                        }
                    }
                }
            }
            // 兜底②：工具调用一个都没收到 ⇒ 从完整 output 项里取
            if (calls.isEmpty()) {
                val src = completedOutput ?: JSONArray()
                for (i in 0 until src.length()) {
                    val item = src.optJSONObject(i) ?: continue
                    if (item.optString("type") == "function_call") addCall(item)
                }
            }
            if (text.isBlank() && calls.isEmpty()) {
                throw RuntimeException("ChatGPT 回了空结果（既没正文也没工具调用）")
            }
            return AssistantReply(
                text.toString(), calls.toList(), usage, reasoning.toString(),
                items = rawItems.toSortedMap().values.map { it.toString() },
            )
        }
    }
}
