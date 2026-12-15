package top.nephari.engine

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * OpenAI 兼容客户端（第一版只有一个 provider —— 依据开工单 §三：先不做多 provider 抽象）
 * 流式先不做（第一版只要跑通「工具调用闭环」）
 */
class OpenAiCompatClient(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    /** ★ r277（第四步 6）：API 路径 —— 默认空 = `/chat/completions`（老调用点零改动 ✓） */
    private val apiPath: String = "",
    /**
     * ★ r277（第四步 7）：回传历史思考过程 —— 默认关。
     *   开 + 该家字段名认得（`reasoningFieldFor`）⇒ 历史 assistant 的 reasoning 随轮发送；
     *   ✗ 认不出的家一个字段都不发（如实）。
     */
    private val sendReasoning: Boolean = false,
    /**
     * ★★ 2026-10-17（A5）：**每个模型自己的请求参数**（temperature / top_p / max_tokens）。
     *   null 或全空 ⇒ 一个字段都不发（走服务端默认，老行为零改动）。
     */
    private val params: top.nephari.Prefs.ModelParams? = null,
    /** ★★ 2026-10-17（A6）：401/403 时回调 ⇒ 让 KeyPool 把这把 key 冷却掉（null = 单 key，不用管） */
    private val onAuthError: (() -> Unit)? = null,
    /** ★★ 2026-10-17（B12）：这条连接的代理（`host:port`；空 = 直连） */
    private val proxy: String = "",
    /** ★★ 2026-10-17（B12）：自定义请求头（一行一个 `Key: Value`） */
    private val extraHeaders: String = "",
) : ChatApi {

    /** 解析 `host:port`（不合法 ⇒ null = 直连；✗ 不抛异常把聊天炸掉） */
    private fun proxyOf(raw: String): java.net.Proxy? {
        val t = raw.trim()
        if (t.isEmpty()) return null
        return runCatching {
            val host = t.substringBeforeLast(':').trim()
            val port = t.substringAfterLast(':').trim().toInt()
            if (host.isEmpty() || port !in 1..65535) null
            else java.net.Proxy(java.net.Proxy.Type.HTTP, java.net.InetSocketAddress(host, port))
        }.getOrNull()
    }

    /** 解析自定义头（忽略 Authorization/Content-Type/空行/不合法行） */
    private fun headerPairs(raw: String): List<Pair<String, String>> = raw.lineSequence()
        .map { it.trim() }
        .filter { it.isNotEmpty() && it.contains(':') }
        .map { it.substringBefore(':').trim() to it.substringAfter(':').trim() }
        .filter { (k, v) ->
            v.isNotEmpty() && k.isNotEmpty() &&
                !k.equals("Authorization", true) && !k.equals("Content-Type", true)
        }
        .toList()
    /** 把自定义参数写进请求体（只写设了的） */
    private fun org.json.JSONObject.applyParams(maxTokensOverride: Int? = null): org.json.JSONObject {
        val p = params ?: return this
        p.temperature?.let { put("temperature", it) }
        p.topP?.let { put("top_p", it) }
        (maxTokensOverride ?: p.maxTokens)?.let { put("max_tokens", it) }
        return this
    }
    /** ★ r277：本客户端所有请求的 URL（去重斜杠；空路径 = 默认 /chat/completions） */
    private val endpointUrl: String = top.nephari.data.joinUrlPath(baseUrl, apiPath)

    /** ★ r277：回传思考用的字段名（null = 不发） */
    private val reasoningField: String? =
        if (sendReasoning) top.nephari.data.reasoningFieldFor(baseUrl) else null

    /**
     * ★ r277（验收可观测）：每建一个客户端（≈每轮请求）打一行**请求 URL**（不含 key）。
     *   用途：证明「API 路径改掉后，请求真走新路径」—— 日志 tag=`NephosHttp`。
     */
    init { android.util.Log.i("NephosHttp", "POST $endpointUrl（sendReasoning=${reasoningField ?: "不发"}）") }

    companion object {
        /**
         * ★★ r262：已实测「这个端点不吃推理参数」的 baseUrl —— 之后**不再发**
         *   （✗ 不反复撞 400、✗ 不每轮刷提示；一个进程生命周期内记住就够）
         */
        private val reasoningUnsupported = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(120, TimeUnit.SECONDS)
        .apply { proxyOf(proxy)?.let { proxy(it) } }   // ★ B12：连接级代理
        .build()

    /**
     * ★★ 2026-12-04：**正在跑的那一次请求**（[abort] 就掐它）。
     *   `@Volatile`：停止按钮在 UI 线程 / 引擎在 IO 线程，两边看见的是同一个引用。
     *   登记时机：[execute] 建好 Call 之后；清空时机：读流/读完的 finally（✗ 不清的话
     *   一次旧请求会一直挂着，下一次 abort 就掐错对象）。
     */
    @Volatile private var inflight: okhttp3.Call? = null

    /** ★★ 2026-12-04：真断本次请求（无在跑的请求 ⇒ 什么都不做） */
    override fun abort() {
        runCatching { inflight?.cancel() }
    }

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    /**
     * ★★ 2026-10-11：**Key 空时就不发 `Authorization` 头**（与 `data/ModelStore.kt` 同口径）。
     *
     *   来历（作者装机试玩时暴露）：原来这里（4 处）无条件写
     *     `.authIfPresent()`
     *   于是**没配 key** 时发出去的是 `Authorization: Bearer `（后面空的）⇒ 服务器回
     *     `401 Authentication Fails (auth header format should be Bearer sk-...)`
     *   ⇒ **听起来像"格式写错了"，其实是"压根没给 key"**，把排查带偏；
     *   而且**不需要认证的端点**（本地 Ollama / 自建网关 / 内网代理）也会因为这个空 Bearer 被拒。
     *
     *   ★ 同项目 `ModelStore` 那几处一直是判空的 ⇒ 本次只是**把口径统一**。
     *   ⚠️ 仍**不会**替用户报"没配 key" —— 那种提示应由上游（AgentEngine 的 hasModel 那类判据）给，
     *     这里只保证**不发出误导性的头**。
     */
    private fun Request.Builder.authIfPresent(): Request.Builder = apply {
        if (apiKey.isNotBlank()) addHeader("Authorization", "Bearer $apiKey")
        // ★★ B12：连接上配的自定义头（Authorization/Content-Type 已被过滤掉，不会覆盖）
        headerPairs(extraHeaders).forEach { (k, v) -> addHeader(k, v) }
    }

    /** 非 2xx（带状态码与正文，供上层判断"是不是不认推理参数"） */
    private class HttpError(val code: Int, val body: String) : RuntimeException("HTTP $code: ${body.take(300)}")

    /**
     * ★★ r318：**发请求 + 有界重试**（这是"网络重试"那条缺失的落点）。
     *
     * 重试判据在 [NetRetry]（纯函数，单测覆盖）：连不上/超时、5xx、429 才重；
     * 其余 4xx 直接抛（重试没意义）。每次重试**如实提示**（onNotice），✗ 不悄悄吞。
     * ⚠️ **只重试"还没开始读流"的失败**；流到一半断了不重试（会把半截内容重复一遍）。
     *
     * ★★ 2026-12-04：**取消不算网络故障** ——
     *   · `abort()` 调 `call.cancel()` 后，`execute()` 会抛 `IOException("Canceled")`；
     *     这种（`isCancelled()` 为真）⇒ 直接抛 [StreamCancelled]，**✗ 不进重试、✗ 不报“连不上”**
     *   · 每轮重试前也先问一次：取消后不必再打一发
     */
    private fun execute(
        req: Request,
        onNotice: (String) -> Unit,
        isCancelled: () -> Boolean = { false },
    ): okhttp3.Response {
        var last: Exception? = null
        try {
            for (i in 0 until NetRetry.ATTEMPTS) {
                if (isCancelled()) throw StreamCancelled()
                if (i > 0) runCatching { Thread.sleep(NetRetry.backoffMs(i - 1)) }
                try {
                    val call = http.newCall(req)
                    inflight = call                    // ★ 登记：abort() 掐的就是它
                    val resp = call.execute()
                    if (resp.isSuccessful) return resp
                    val code = resp.code
                    val text = runCatching { resp.body?.string().orEmpty() }.getOrDefault("")
                    runCatching { resp.close() }
                    inflight = null                    // ★ 这一发已经收尾（重试会再登记新的）
                    val err = HttpError(code, text)
                    if (code == 401 || code == 403) runCatching { onAuthError?.invoke() }
                    if (NetRetry.retryable(code) && i < NetRetry.ATTEMPTS - 1) {
                        last = err
                        onNotice("服务端抖动（HTTP $code）—— 重试第 ${i + 1} 次…")
                        continue
                    }
                    throw err
                } catch (e: HttpError) {
                    throw e
                } catch (e: java.io.IOException) {
                    // ★★ 取消（call.cancel()）也是 IOException ⇒ 必须**先判取消**，别当成网络故障重试
                    if (isCancelled()) throw StreamCancelled()
                    last = e
                    inflight = null
                    if (i >= NetRetry.ATTEMPTS - 1) break
                    onNotice("连不上（${e.javaClass.simpleName}）—— 重试第 ${i + 1} 次…")
                }
            }
        } catch (e: Throwable) {
            inflight = null          // ★ 失败路径一律清空（✗ 留个死 Call 给下一次 abort）
            throw e
        }
        inflight = null
        throw RuntimeException(
            "网络请求失败（已重试 ${NetRetry.ATTEMPTS - 1} 次）：" +
                (last?.javaClass?.simpleName ?: "未知") +
                (last?.message?.take(80)?.let { " · $it" } ?: ""),
        )
    }

    /**
     * ★★ 2026-12-04：**一次请求 + 收尾**（三项单次请求共用）——
     *   "结束就把 inflight 清掉、连接关掉"只写在这一个地方（✗ 别在四处各写一份）。
     */
    private inline fun <T> calling(
        req: Request,
        // ★ 这两个 lambda 会被传给非 inline 的 execute() ⇒ 必须 noinline
        noinline onNotice: (String) -> Unit = {},
        noinline isCancelled: () -> Boolean = { false },
        block: (okhttp3.Response) -> T,
    ): T {
        val resp = execute(req, onNotice, isCancelled)
        try {
            return block(resp)
        } finally {
            inflight = null
            runCatching { resp.close() }
        }
    }

    override fun chat(messages: List<ChatMsg>, tools: JSONArray?): AssistantReply {
        val body = JSONObject().apply {
            put("model", model)
            put("messages", JSONArray().apply { messages.forEach { put(it.toJson()) } })
            put("stream", false)
            if (tools != null && tools.length() > 0) put("tools", tools)
            applyParams()
        }

        val req = Request.Builder()
            .url(endpointUrl)
            .authIfPresent()
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody(jsonType))
            .build()

        // ★★ 2026-12-04：单次请求也走 [calling] —— 结束就清 inflight、关连接
        return calling(req) { resp ->
            val text = resp.body?.string().orEmpty()
            val msg = JSONObject(text).getJSONArray("choices")
                .getJSONObject(0).getJSONObject("message")

            val content = if (msg.isNull("content")) "" else msg.optString("content", "")
            val calls = mutableListOf<ToolCall>()
            val tc = msg.optJSONArray("tool_calls")
            if (tc != null) {
                for (i in 0 until tc.length()) {
                    val c = tc.getJSONObject(i)
                    val fn = c.optJSONObject("function") ?: continue
                    calls += ToolCall(
                        id = if (c.isNull("id")) "call_$i" else c.optString("id", "call_$i"),
                        name = if (fn.isNull("name")) "" else fn.optString("name", ""),
                        argsJson = if (fn.isNull("arguments")) "{}" else fn.optString("arguments", "{}"),
                    )
                }
            }
            AssistantReply(content, calls)
        }
    }

    /**
     * ★ 流式（2026-09-23 · Step 2 后半）：SSE 逐块回，逐块往外抛 delta。
     *   · 文本：choices[0].delta.content
     *   · 工具：choices[0].delta.tool_calls[]（按 index 分片拼，arguments 是字符串碎片）
     * ★★ r240（乙-51 · A12）：多了个可选回调 `onReasoning` —— 推理型模型把思考段放在
     *   `choices[0].delta.reasoning_content`（DeepSeek / 智谱 等）⇒ 逐块抛出去让 UI **跟着出**。
     *   ✗ 不带该回调（默认空 lambda）⇒ 行为与旧版**完全一致**（老调用点零改动 ✓）；
     *   ★ 思考段 **✗ 不拼进 content**、✗ 不回传下一轮 —— 只作展示/落库。
     *   收尾（data: [DONE] 或流断）返回完整 AssistantReply（含 reasoning），调用方拿它落库/继续跑工具。
     */
    override fun chatStream(
        messages: List<ChatMsg>,
        tools: JSONArray?,
        onDelta: (String) -> Unit,
        onReasoning: (String) -> Unit,
        /** ★★ r262（乙-69）：本轮推理档；null = ✗ 不带推理参数（老调用点零改动 ⇒ 行为不变 ✓） */
        reasoningLevel: ReasoningLevel?,
        /** ★★ r262：如实提示（如「端点不吃推理参数 ⇒ 已自动退回」）—— ✗ 不许静默 */
        onNotice: (String) -> Unit,
        /**
         * ★★ 2026-12-04：**取消闸** —— 每读一行先问一次；true ⇒ **就断**（异常由 finally 里的
         *   `resp.close()` 收尾连接），抛 [StreamCancelled]。✗ 不写 usage、✗ 不被重试。
         *   ★ 默认值在接口上（实现类不许再写）：老调用点零改动 ✓
         */
        isCancelled: () -> Boolean,
        /** ★★ 2026-12-04：断流重连前通知上层「这一轮输出作废、从头来」（默认空 = 老行为） */
        onStreamReset: () -> Unit,
        /** ★★ 2026-12-04：断流重连次数（0 = 老行为：断了直接失败，✗ 不重发） */
        streamRetries: Int,
    ): AssistantReply {
        val wire = ReasoningWire.of(baseUrl)
        // ★★ r262：本轮实际塞进请求体的推理参数（日志/验收用）；null = 该端点在线上不发
        var sentDesc: String? = null

        fun buildBody(withReasoning: Boolean): JSONObject = JSONObject().apply {
            put("model", model)
            put("messages", JSONArray().apply { messages.forEach { put(it.toJson()) } })
            put("stream", true)
            // ★ P3：让服务端在流尾把 usage 一并回（含 prompt_cache_hit_tokens / miss）
            put("stream_options", JSONObject().put("include_usage", true))
            if (tools != null && tools.length() > 0) put("tools", tools)
            // ★★ r262：请求侧接上推理档（病根就在这 —— 以前一个参数都没发）
            if (withReasoning && reasoningLevel != null && !reasoningUnsupported.contains(baseUrl)) {
                sentDesc = putReasoning(this, reasoningLevel, wire)
            }
        }

        val content = StringBuilder()
        val reasoningBuf = StringBuilder()
        val calls = LinkedHashMap<Int, MutableToolCall>()
        var usage: Usage? = null

        var attempt = 0
        /** ★★ 2026-12-04：已经重连过一次 = 1（用来拼「1/3」提示与退避） */
        var retried = 0
        /** ★★ 2026-12-04：这一发读到 `data: [DONE]` 了么 —— 没读到就是**提前断流** */
        var sawDone = false
        /**
         * ★★ 2026-12-04：这一发读到过 `finish_reason` 么。
         *   为什么要有它（✗ 只看 [DONE] 会误伤）：流式协议里**结束标记**有两类 ——
         *   官方的 `data: [DONE]`，以及 `choices[0].finish_reason`（stop / length / tool_calls）。
         *   有些中转/自建端点**不吐 [DONE] 就直接关流**（本身是完整回复）⇒ 只看 [DONE] 会
         *   把好好的回复当断流、重发三次再报错。
         *   ⇒ 判据改成：`IOException` **一定**是断流；正常 EOF 时只有**两种结束标记都没见到**才算断流。
         */
        var sawFinish = false
        while (true) {
            val withReasoning = attempt == 0
            sentDesc = null
            val body = buildBody(withReasoning)
            // ★ 客观证据（验收①）：这一轮到底发了什么
            if (withReasoning && reasoningLevel != null) {
                android.util.Log.i(
                    "NephosReason",
                    "推理档=${reasoningLevel.id}(${reasoningLevel.label}) · 线=${wire.label} · 实发=${sentDesc ?: "无（该端点/该档不发参数）"}",
                )
            }
            val req = Request.Builder()
                .url(endpointUrl)
                .authIfPresent()
                .addHeader("Content-Type", "application/json")
                .addHeader("Accept", "text/event-stream")
                .post(body.toString().toRequestBody(jsonType))
                .build()

            // ★★ r318：这里交给 execute()（带 5xx/429/连接失败的有界重试）
            // ★★ 2026-12-04：取消闸一并传进去 ⇒ 取消不会被当成 IOException 去重试
            val resp = try {
                execute(req, onNotice, isCancelled)
            } catch (e: HttpError) {
                // ★★ r262：端点不认推理参数（400/422）⇒ **自动退回**去参数重试一次 + 如实提示（✗ 不崩）
                if (withReasoning && sentDesc != null && (e.code == 400 || e.code == 422)) {
                    android.util.Log.w("NephosReason", "端点拒了推理参数 HTTP ${e.code} ⇒ 去参数重试：${e.body.take(160)}")
                    // ★ 记住：这个端点以后不再发（✗ 不反复撞）
                    reasoningUnsupported += baseUrl
                    onNotice("该端点不吃推理参数（HTTP ${e.code}）⇒ 这一轮已自动退回不带参数（换档见「⋯ → 推理」）")
                    attempt = 1
                    continue
                }
                throw RuntimeException(e.message)
            }
            var broke: java.io.IOException? = null
            sawDone = false
            sawFinish = false
            try {
            val src = resp.body!!.source()
            while (true) {
                // ★★ 2026-12-04：**取消闸**（按了停止就真的断这次请求）
                //   · 抛 [StreamCancelled] 而不是 break：break 会走到下面「拼出完整回复」
                //     ⇒ 半截内容被当正常答案（✗ 恰恰是这次要修的东西）
                //   · 异常穿出 try/finally ⇒ `resp.close()` 执行 ⇒ socket 真断开（不再计费）
                //   · 它是 RuntimeException、且抛在读流阶段 ⇒ `execute()` 的重试栅碰不到它 ✓
                if (isCancelled()) throw StreamCancelled()
                val line = src.readUtf8Line() ?: break
                if (line.isEmpty() || !line.startsWith("data:")) continue
                val payload = line.removePrefix("data:").trim()
                if (payload == "[DONE]") { sawDone = true; break }
                val obj = runCatching { JSONObject(payload) }.getOrNull() ?: continue
                // ★ P3：usage 通常出现在最后一块，而且那一块 choices 是空数组
                //   ⇒ 必须在“取 choices”之前读，否则永远读不到
                obj.optJSONObject("usage")?.let { u ->
                    usage = Usage(
                        prompt = u.optInt("prompt_tokens", 0),
                        cached = u.optInt("prompt_cache_hit_tokens", 0),
                        miss = u.optInt("prompt_cache_miss_tokens", 0),
                        completion = u.optInt("completion_tokens", 0),
                    )
                }
                val ch = obj.optJSONArray("choices")?.optJSONObject(0) ?: continue
                // ★★ 2026-12-04：结束标记之一（与 [DONE] 同级）—— 有它就不算断流（见 sawFinish 注释）
                if (!ch.isNull("finish_reason") && ch.optString("finish_reason", "").isNotEmpty()) {
                    sawFinish = true
                }
                val delta = ch.optJSONObject("delta") ?: continue

                // ⚠️ org.json 坑：键存在但值为 JSON null 时，optString(..., "") 会返回字符串 "null"（不是空串）
                //    → 必须先 isNull() 判断（2026-09-23 实测：库里存了一串 "nullnullnull…"）
                // ★★ r240：思考段（reasoning_content）—— 与 content 同一坑，同样先 isNull
                // ★★ r262：多认一个键 —— 除 `reasoning_content` 外，有些家给 `reasoning`
                val think = deltaText(delta, "reasoning_content", "reasoning")
                if (think.isNotEmpty()) {
                    reasoningBuf.append(think)
                    onReasoning(think)
                }

                val piece = if (delta.isNull("content")) "" else delta.optString("content", "")
                if (piece.isNotEmpty()) {
                    content.append(piece)
                    onDelta(piece)
                }

                val tcs = delta.optJSONArray("tool_calls")
                if (tcs != null) {
                    for (i in 0 until tcs.length()) {
                        val c = tcs.optJSONObject(i) ?: continue
                        val idx = c.optInt("index", i)
                        val acc = calls.getOrPut(idx) { MutableToolCall() }
                        val id = if (c.isNull("id")) "" else c.optString("id", "")
                        if (id.isNotEmpty()) acc.id = id
                        val fn = c.optJSONObject("function")
                        if (fn != null) {
                            val nm = if (fn.isNull("name")) "" else fn.optString("name", "")
                            if (nm.isNotEmpty()) acc.name = nm
                            if (!fn.isNull("arguments")) acc.args.append(fn.optString("arguments", ""))
                        }
                    }
                }
            }
            } catch (e: java.io.IOException) {
                // ★★ 2026-12-04：`abort()` 调 `call.cancel()` 后 `readUtf8Line()` 会抛 IOException
                //   ⇒ **先判是不是取消**：是就抛 [StreamCancelled]（✗ 不当网络故障、✗ 不重试、✗ 不报错）
                if (isCancelled()) throw StreamCancelled()
                // ★★ 2026-12-04：不是取消 ⇒ 这是**断流**（连接被掐/读超时/对端 RST）—— 先记下原因，
                //   交给下面统一判「重连还是如实失败」（✗ 不在这里直接抛，否则没机会重连）
                broke = e
            } finally {
                inflight = null
                resp.close()
            }

            // ═══ ★★ 2026-12-04：**断流判定与重连**（这是本次改造的落点）═══
            //   断流 = 没读到 [DONE] 就结束（提前 EOF / IOException）。它**不是致命错误**：
            //   家里网络抖一下 / 中转站掐连接，重发通常就好 —— 但要先「清场」再重发：
            //     ① 已累积的正文/思考/工具分片**全清**（不清 ⇒ 两截内容叠加）
            //     ② 通知上层把已上屏的那条气泡也清空（`onStreamReset`）—— UI 与客户端同口径
            //     ③ 如实说一句「断了，正在重连（n/3）」（✗ 不许静默）
            //   ✗ 不重连的两种情况：① 用户取消了（取消优先级最高）
            //                        ② 这一发已经收到过工具调用分片（重发会重复执行工具）
            //   ★ 正常 EOF 且见到过结束标记（[DONE] 或 finish_reason）⇒ 不算断流（完整回复）
            if ((!sawDone && !sawFinish) || broke != null) {
                val why = broke?.let {
                    it.javaClass.simpleName + (it.message?.take(80)?.let { m -> " · $m" } ?: "")
                } ?: "连接提前断开（没收到 [DONE]）"
                if (isCancelled()) throw StreamCancelled()
                if (calls.isEmpty() && retried < streamRetries) {
                    retried++
                    content.setLength(0)
                    reasoningBuf.setLength(0)
                    calls.clear()
                    usage = null
                    onStreamReset()
                    onNotice("连接断了，正在重连（$retried/$streamRetries）")
                    android.util.Log.w("NephosStream", "断流（$why）⇒ 重连 $retried/$streamRetries")
                    runCatching { Thread.sleep(NetRetry.streamBackoffMs(retried)) }
                    if (isCancelled()) throw StreamCancelled()
                    continue
                }
                throw RuntimeException(
                    when {
                        calls.isNotEmpty() ->
                            "流式中途断开（$why）—— 本轮已收到工具调用分片，不重发（重发会重复执行工具）"
                        retried > 0 ->
                            "连接连续 $retried 次重连都断流（共 ${retried + 1} 次断开），最后一次：$why"
                        else -> "流式中途断开（$why）—— 本轮不算成功"
                    },
                )
            }
            break
        }

        val toolCalls = calls.entries.sortedBy { it.key }.map { (i, a) ->
            ToolCall(a.id.ifEmpty { "call_$i" }, a.name, a.args.toString().ifBlank { "{}" })
        }
        return AssistantReply(content.toString(), toolCalls, usage, reasoningBuf.toString())
    }

    /**
     * ★★ r262：把推理档写进请求体（唯一落点）。
     *   · Gemini 线 ⇒ `thinkingBudget`（int；0 = 显式关 ⇒ **OFF 也发**）
     *   · OpenAI 线 ⇒ `reasoning_effort`（只发 low/medium/high；OFF/AUTO 的 effort=null ⇒ ✗ 不发）
     *   · 认不出的家 ⇒ NONE ⇒ ✗ 一个都不发（如实）
     * @return 描述（日志/验收用）；null = 这个档在这条线上不发
     */
    private fun putReasoning(body: JSONObject, level: ReasoningLevel, wire: ReasoningWire): String? =
        when (wire) {
            ReasoningWire.NONE -> null
            ReasoningWire.GEMINI_BUDGET -> {
                body.put("thinkingBudget", level.budget); "thinkingBudget=${level.budget}"
            }
            ReasoningWire.OPENAI_EFFORT -> level.effort?.let {
                body.put("reasoning_effort", it); "reasoning_effort=$it"
            }
        }

    /**
     * ★ org.json 坑（与 content 同）：键存在但值为 JSON null 时，optString 会返回字符串 "null"（不是空串）
     *   ⇒ 先 isNull 判断；★ r262：支持多键名（`reasoning_content` 与 `reasoning` 都认）
     */
    private fun deltaText(o: JSONObject, vararg keys: String): String {
        for (k in keys) {
            if (o.has(k) && !o.isNull(k)) {
                val s = o.optString(k, "")
                if (s.isNotEmpty()) return s
            }
        }
        return ""
    }

    private class MutableToolCall {
        var id = ""
        var name = ""
        val args = StringBuilder()
    }

    /**
     * ★ 能力位探测专用：一次非流式的「文字 + 图」请求，带回 prompt_tokens。
     *   HTTP 出错时抛 RuntimeException（带 code + 前 300 字），供调用方区分"不支持"与"网络/key 错"。
     */
    override fun chatVisionOnce(prompt: String, imageB64: String, mime: String): RawReply {
        val body = JSONObject().apply {
            put("model", model)
            put("messages", JSONArray().apply {
                put(JSONObject().apply {
                    put("role", "user")
                    put("content", JSONArray().apply {
                        put(JSONObject().apply { put("type", "text"); put("text", prompt) })
                        put(JSONObject().apply {
                            put("type", "image_url")
                            put("image_url", JSONObject().apply { put("url", "data:$mime;base64,$imageB64") })
                        })
                    })
                })
            })
            put("max_tokens", 300)
        }

        val req = Request.Builder()
            .url(endpointUrl)
            .authIfPresent()
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody(jsonType))
            .build()

        return calling(req) { resp ->
            val text = resp.body?.string().orEmpty()
            val root = JSONObject(text)
            val msg = root.getJSONArray("choices").getJSONObject(0).getJSONObject("message")
            val content = if (msg.isNull("content")) "" else msg.optString("content", "")
            val pt = root.optJSONObject("usage")?.optInt("prompt_tokens", 0) ?: 0
            RawReply(content, pt)
        }
    }

    /**
     * 纯文本单次请求。
     *   · 探测基线：`maxTokens` 留默认 300（只比 prompt_tokens，够用且便宜 ✓）
     *   · 压缩块：调用方**显式传大值** —— ★★ 2026-09-25 实锤：`deepseek-v4-flash` 是**推理型**，
     *     300 个 token 会被 reasoning 全吃光 ⇒ `content` 空、`finish_reason=length` ✗
     *     （对 api.deepseek.com 实测：max_tokens=300 ⇒ completion=300 全是推理、content 长度 0、
     *       reasoning_content 510 字；max_tokens=1024 ⇒ 推理 844 + content 240 字摘要 ✓）
     */
    override fun chatTextOnce(prompt: String, maxTokens: Int): RawReply {
        val body = JSONObject().apply {
            put("model", model)
            put("messages", JSONArray().apply {
                put(JSONObject().apply { put("role", "user"); put("content", prompt) })
            })
            put("max_tokens", maxTokens)
        }
        val req = Request.Builder()
            .url(endpointUrl)
            .authIfPresent()
            .addHeader("Content-Type", "application/json")
            .post(body.toString().toRequestBody(jsonType))
            .build()
        return calling(req) { resp ->
            val text = resp.body?.string().orEmpty()
            val root = JSONObject(text)
            val choice = root.getJSONArray("choices").getJSONObject(0)
            val msg = choice.getJSONObject("message")
            // ⚠️ org.json 坑（与 chatStream 同）：键在但值为 null 时 optString 会返回字符串 "null" ⇒ 先 isNull ✓
            val content = if (msg.isNull("content")) "" else msg.optString("content", "")
            // ★ 推理型模型的正文可能被放在 reasoning_content（有些模型 content 直接空 ✗）
            val reasoning = if (msg.isNull("reasoning_content")) "" else msg.optString("reasoning_content", "")
            val usage = root.optJSONObject("usage")
            val details = usage?.optJSONObject("completion_tokens_details")
            RawReply(
                content = content,
                promptTokens = usage?.optInt("prompt_tokens", 0) ?: 0,
                finishReason = if (choice.isNull("finish_reason")) "" else choice.optString("finish_reason", ""),
                completionTokens = usage?.optInt("completion_tokens", 0) ?: 0,
                reasoningTokens = details?.optInt("reasoning_tokens", 0) ?: 0,
                reasoningContent = reasoning,
            )
        }
    }

    /** 历史 → API 形状（tool 消息要带 tool_call_id；assistant 带 tool_calls） */
    private fun ChatMsg.toJson(): JSONObject = JSONObject().apply {
        put("role", role)
        if (role == "tool") {
            put("content", content)
            put("tool_call_id", toolCallId ?: "")
        } else {
            // ★ G3：带图 ⇒ content 用**数组形式**（text + image_url 若干）；不带图仍用字符串（老路径不变）
            if (images.isNotEmpty()) {
                put("content", JSONArray().apply {
                    if (content.isNotEmpty()) put(JSONObject().apply {
                        put("type", "text"); put("text", content)
                    })
                    images.forEach { b64 ->
                        put(JSONObject().apply {
                            put("type", "image_url")
                            put("image_url", JSONObject().apply {
                                put("url", "data:image/png;base64,$b64")
                            })
                        })
                    }
                })
            } else if (content.isNotEmpty()) put("content", content)
            // ★ r277（第四步 7）：回传历史思考 —— 仅 assistant、仅字段名认得、仅真有思考段时
            if (reasoningField != null && role == "assistant" && reasoning.isNotBlank()) {
                put(reasoningField, reasoning)
            }
            if (toolCalls.isNotEmpty()) {
                put("tool_calls", JSONArray().apply {
                    toolCalls.forEach { c ->
                        put(JSONObject().apply {
                            put("id", c.id)
                            put("type", "function")
                            put("function", JSONObject().apply {
                                put("name", c.name)
                                put("arguments", c.argsJson)
                            })
                        })
                    }
                })
            }
        }
    }
}
