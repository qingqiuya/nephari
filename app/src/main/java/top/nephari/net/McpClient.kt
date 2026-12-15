package top.nephari.net

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * ★★ r236（乙-47）：**MCP 客户端**（HTTP/SSE 型远程 MCP 服务器）。
 *
 * 为什么只做 HTTP/SSE：手机 App 上 **stdio 型 MCP 不现实** ⇒ 本棒只做远程端。
 *
 * 协议（JSON-RPC 2.0 over HTTP）：
 *   · `initialize` ⇒ 取 `serverInfo` ＋ `Mcp-Session-Id`（streamable HTTP 用；后续请求带回）
 *   · `notifications/initialized`（通知，无 id、无响应体要收）
 *   · `tools/list` ⇒ 工具清单（名称/描述/inputSchema）—— ★ **分页**（cursor／nextCursor）
 *   · `tools/call` ⇒ 调一次工具，取回 content 文本
 *
 * 传输：
 *   · **streamable HTTP**（2025-03 起）：POST JSON-RPC；响应可能是 `application/json`，
 *     也可能是 `text/event-stream`（此时逐事件解析出那个带 `result`/`error` 的 JSON）
 *   · **HTTP+SSE**（2024-11-05 旧传输）：GET 打开 SSE 流，首个 `endpoint` 事件给出 POST 地址；
 *     之后再往那个地址 POST，响应从同一条 SSE 流里读回（[legacySseCall]）
 *
 * ★ 纪律：**任何失败都返回错误原文，不抛给上层**（上层要「把失败原因显示出来」✗ 不静默 ✗）。
 * ★ 本文件不 new 线程；调用方负责放后台线程（UI 用 coroutine，钩子用 Thread）。
 *
 * ────────────────────────────────────────────────────────────────
 * ★★ 2026-10-11 修订（作者「你去查一下咱的mcp有没有问题」→「你试着修一下吧」）
 *   口径：**「我们的 mcp 其实啥都没做 ⇒ 没历史包袱」** ⇒ **按最新协议来，不做旧版降级协商**。
 *   改了六处（问题清单见 内部设计文档）：
 *     1. `tools/list` **补上分页**（原来只取第一页 ⇒ 工具多的服务器静默丢工具）
 *     2. `protocolVersion` 由 `2024-11-05` 改为 **`2025-06-18`**，并**回读**服务器协商结果
 *     3. `result` 非 object 时**如实报错**（原来静默变空对象 ⇒ 拿空表还没错）
 *     4. `notifications/initialized` 失败**记账**（原来连日志都没有）
 *     5. `clientInfo.version` **跟 App 版本**（原来硬编码 `"236"`）
 *     6. 调工具前的握手**不再顺带做 `tools/list`**（原来每次调用 = 4 次往返）
 *   另：把「分页收全」与「SSE 解析」抽成 **internal 纯函数**，好在 JVM 单测里验（没有真机也能验逻辑）。
 * ────────────────────────────────────────────────────────────────
 */
class McpClient(
    private val url: String,
    private val token: String,
    private val authKind: String,
    private val authHeader: String,
    private val transport: String = "auto",
    /** ★ 2026-10-11：上报告的 clientInfo（默认跟 App 版本；便于单测/复用时覆盖） */
    private val clientName: String = "nephari",
    private val clientVersion: String = defaultClientVersion(),
    /**
     * ★★ 2026-10-17（MCP OAuth）：access token 过期（401）时向它要一把新的。
     *   返回非空 ⇒ 用新 token **重试一次**；返回 null/空 ⇒ 如实报 401（不装成功）。
     *   null = 没配 OAuth（老路径，行为一字不变）。
     */
    private val onRefreshToken: (() -> String?)? = null,
) {

    companion object {
        /**
         * ★ 2026-10-11：客户端标识版本 —— 原来硬编码 `"236"`（r236 时代写死的）。
         *   现在跟 App 的 `BuildConfig.VERSION_NAME`；拿不到（纯 JVM 单测等）就退 "unknown"。
         */
        fun defaultClientVersion(): String =
            runCatching { top.nephari.BuildConfig.VERSION_NAME }.getOrDefault("unknown")

        /**
         * ★ 2026-10-11：我们声明/期望的协议版本。
         *   作者口径「没历史包袱」⇒ 直接报**最新**，✗ 不做旧版降级协商。
         *   ★ 但服务器可能回它自己支持的那个 ⇒ **回读并存进 [negotiatedProtocol]**（如实记账，✗ 不硬撑）。
         */
        const val PROTOCOL_VERSION = "2025-06-18"

        /** 分页上限 —— 防服务器给个永远不空的 cursor 把我们吊死 */
        const val MAX_TOOL_PAGES = 50

        /** 旧传输用的协议版本（仅注释性，实际由服务器决定） */
        const val LEGACY_PROTOCOL_VERSION = "2024-11-05"
    }

    /** 一次调用的结果：ok=false 时 err 是**可读原文**（HTTP 码 / JSON-RPC error / 超时） */
    data class Resp(
        val ok: Boolean,
        val result: JSONObject? = null,
        val err: String = "",
        val sessionId: String = "",
    )

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .callTimeout(90, TimeUnit.SECONDS)
        .build()

    private val jsonType = "application/json; charset=utf-8".toMediaType()
    private var sessionId: String = ""

    /** ★ 2026-10-11：initialize 之后服务器实际回给我们的协议版本（协商结果；空 = 没回） */
    var negotiatedProtocol: String = ""
        private set

    /** ★ 2026-10-11：握手期的**记账**（notify 失败之类）——供 UI/日志显示，✗ 不静默 */
    var handshakeNote: String = ""
        private set

    /** 上次 serverInfo.name */
    private var serverName: String = ""

    /** 加认证头（★ token 只在内存；本文件不 Log、不拼进错误原文） */
    private fun Request.Builder.auth(): Request.Builder = apply {
        when (authKind) {
            "bearer" -> if (token.isNotBlank()) addHeader("Authorization", "Bearer $token")
            "header" -> if (token.isNotBlank() && authHeader.isNotBlank()) addHeader(authHeader, token)
            // ★ 2026-10-17（MCP OAuth）：token 由 McpOAuth 管；401 时走 onRefreshToken 换一把再试
            "oauth" -> {
                val t = oauthAccess ?: token
                if (t.isNotBlank()) addHeader("Authorization", "Bearer $t")
            }
        }
    }

    /** OAuth 当前 access token（外部可更新；空 = 还没授权） */
    @Volatile var oauthAccess: String? = null

    // ---------------- 高层：探测（initialize + tools/list） ----------------

    /** 探测结果：成功带工具清单（**收全所有页之后的 tools 数组 JSON 串**），失败带原因 */
    data class Probe(val ok: Boolean, val toolsJson: String = "", val serverName: String = "", val err: String = "")

    /**
     * 连一次：`initialize` → `notifications/initialized` → `tools/list`（**分页收全**）。
     * ★ 成功 ⇒ toolsJson = tools 数组原文（可直接缓存进库）；失败 ⇒ err = 原因。
     */
    fun probe(): Probe {
        if (url.isBlank()) return Probe(false, err = "地址为空")
        // ① initialize
        val initParams = JSONObject().apply {
            put("protocolVersion", PROTOCOL_VERSION)
            put("capabilities", JSONObject())
            put("clientInfo", JSONObject().apply { put("name", clientName); put("version", clientVersion) })
        }
        val init = rpc("initialize", initParams)
        if (!init.ok) return Probe(false, err = "initialize 失败：${init.err}")
        // ★ 回读协商结果（服务器可能回它自己支持的版本 ⇒ 记账，不假装谈成了我们发的那个）
        val agreed = init.result?.optString("protocolVersion").orEmpty()
        negotiatedProtocol = agreed
        if (agreed.isNotBlank() && agreed != PROTOCOL_VERSION) {
            handshakeNote = "协议协商：我们发 $PROTOCOL_VERSION，服务器回 $agreed（按它执行）"
        }
        serverName = init.result?.optJSONObject("serverInfo")?.optString("name").orEmpty()
        // ② notifications/initialized（通知：带了就不收响应）—— ★ 失败要记账，✗ 不静默
        val nerr = notify("notifications/initialized")
        if (nerr.isNotBlank() && handshakeNote.isBlank()) {
            handshakeNote = "notifications/initialized 失败（${nerr.take(120)}）—— 部分服务器会拒绝后续请求"
        }
        // ③ tools/list —— ★ 分页收全（原来只取第一页）
        val tl = collectToolsPaged { params -> rpc("tools/list", params) }
        if (!tl.ok) return Probe(false, err = "tools/list 失败：${tl.err}")
        val tools = tl.result?.optJSONArray("tools") ?: JSONArray()
        return Probe(true, toolsJson = tools.toString(), serverName = serverName)
    }

    /**
     * ★ 2026-10-11 抽出的**可测纯逻辑**：把 `tools/list` 的所有页收全。
     *   MCP 的 `tools/list` 是**分页**的（`nextCursor`）；原来只发一次 ⇒ 工具多的服务器静默丢工具。
     *   [rpcCall] 注入进来（真跑是 `rpc("tools/list", …)`，单测里喂假响应）⇒ 不需要网络/真机也能验。
     *   · 某页失败 ⇒ **整次判失败**（带上那一页的错误原文，✗ 不吞）
     *   · 页数超 [MAX_TOOL_PAGES] ⇒ 停下并把已收的交出去（记进 err 尾部，✗ 不无限打转）
     */
    internal fun collectToolsPaged(rpcCall: (JSONObject) -> Resp): Resp {
        val all = JSONArray()
        var cursor: String? = null
        var pages = 0
        while (true) {
            val params = JSONObject().apply { if (!cursor.isNullOrBlank()) put("cursor", cursor) }
            val r = rpcCall(params)
            if (!r.ok) return Resp(false, err = r.err.ifBlank { "tools/list 第 ${pages + 1} 页失败" })
            val page = r.result?.optJSONArray("tools") ?: JSONArray()
            for (i in 0 until page.length()) all.put(page.opt(i))
            pages++
            val next = r.result?.optString("nextCursor").orEmpty()
            if (next.isBlank()) break
            if (pages >= MAX_TOOL_PAGES) {
                // 到底了还是给 cursor ⇒ 保命停手，但**如实说**
                return Resp(
                    true,
                    result = JSONObject().put("tools", all),
                    err = "已达分页上限 $MAX_TOOL_PAGES（服务器仍在给 nextCursor）⇒ 只收前 $pages 页",
                )
            }
            cursor = next
        }
        return Resp(true, result = JSONObject().put("tools", all))
    }

    /** 调一次工具。★ 返回文本（成功=内容；失败=**可读错误原文**，上层直接展示） */
    fun callTool(toolName: String, argsJson: String?): String {
        val args = runCatching { JSONObject(argsJson ?: "{}") }.getOrElse { JSONObject() }
        val params = JSONObject().apply {
            put("name", toolName)
            put("arguments", args)
        }
        // 工具调用前先确保握手过（callTool 可能被直接调 —— 例如重启后直接点「调一次」）
        // ★ 2026-10-11：这里**只做 initialize ＋ notify**，✗ 不再顺带 tools/list
        //   （原来每次调用 = initialize+notify+tools/list+tools/call = **4 次往返**）
        if (sessionId.isEmpty() && !handshaken) {
            val h = ensureHandshake()
            if (!h.isBlank()) return "MCP 调用失败（握手不通过）：$h"
        }
        val r = rpc("tools/call", params)
        if (!r.ok) return "MCP 工具调用失败：${r.err}"
        val res = r.result ?: return "MCP 返回空（无 result）"
        if (res.optBoolean("isError", false)) {
            return "MCP 工具报错：" + contentText(res)
        }
        return contentText(res)
    }

    /** ★ 2026-10-11：只做 `initialize` ＋ `notifications/initialized`（不拉工具表）。成功返回 ""，失败返回原因。 */
    private fun ensureHandshake(): String {
        val initParams = JSONObject().apply {
            put("protocolVersion", PROTOCOL_VERSION)
            put("capabilities", JSONObject())
            put("clientInfo", JSONObject().apply { put("name", clientName); put("version", clientVersion) })
        }
        val init = rpc("initialize", initParams)
        if (!init.ok) return init.err
        val agreed = init.result?.optString("protocolVersion").orEmpty()
        negotiatedProtocol = agreed
        serverName = init.result?.optJSONObject("serverInfo")?.optString("name").orEmpty()
        val nerr = notify("notifications/initialized")
        if (nerr.isNotBlank()) handshakeNote = "notifications/initialized 失败（${nerr.take(120)}）"
        return ""
    }

    private var handshaken = false

    /** 把 tools/call 的 content 数组抻成纯文本 */
    private fun contentText(res: JSONObject): String {
        val arr = res.optJSONArray("content") ?: return res.toString()
        val sb = StringBuilder()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            when (c.optString("type")) {
                "text" -> sb.append(c.optString("text"))
                else -> sb.append("[").append(c.optString("type", "?")).append("]")
            }
            if (i < arr.length() - 1) sb.append('\n')
        }
        return sb.toString().ifBlank { res.toString() }
    }

    // ---------------- JSON-RPC 单次往返 ----------------

    private var idSeq = 0

    private fun rpc(method: String, params: JSONObject): Resp {
        idSeq++
        val body = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("id", idSeq)
            put("method", method)
            put("params", params)
        }.toString()

        fun buildReq(): Request = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "application/json, text/event-stream")
            .apply { if (sessionId.isNotBlank()) addHeader("Mcp-Session-Id", sessionId) }
            .auth()
            .post(body.toRequestBody(jsonType))
            .build()

        // ★ 2026-10-17（MCP OAuth）：401 ⇒ 换一把 token **重试一次**（再失败就如实报，不循环）
        val cb = onRefreshToken
        var attempt = 0
        while (true) {
            val resp = try {
                http.newCall(buildReq()).execute()
            } catch (e: Exception) {
                return Resp(false, err = "${e.javaClass.simpleName}：${e.message}")
            }
            if (resp.code == 401 && attempt == 0 && cb != null) {
                val fresh = runCatching { cb() }.getOrNull()
                runCatching { resp.close() }
                if (!fresh.isNullOrBlank()) {
                    oauthAccess = fresh
                    attempt++
                    continue
                }
                return Resp(false, err = "HTTP 401：未授权（刷新也没拿到新 token）")
            }
            return handle(resp, method)
        }
    }

    /** 处理一次响应（抽出来是为了 401 重试能复用同一套解析） */
    private fun handle(resp: okhttp3.Response, method: String): Resp =
        resp.use { r ->
            val ctype = r.header("Content-Type").orEmpty().lowercase()
            r.header("Mcp-Session-Id")?.let { if (it.isNotBlank()) sessionId = it }
            val raw = r.body?.string().orEmpty()
            if (!r.isSuccessful) {
                return Resp(false, err = "HTTP ${r.code}：${raw.take(300).replace('\n', ' ')}")
            }
            val json = if (ctype.contains("text/event-stream")) parseSseForResponse(raw) else runCatching { JSONObject(raw) }.getOrNull()
            if (json == null) return Resp(false, err = "响应不是合法 JSON-RPC：${raw.take(300).replace('\n', ' ')}")
            if (json.has("error")) {
                val e = json.optJSONObject("error")
                return Resp(false, err = "JSON-RPC error ${e?.optInt("code") ?: ""}：${e?.optString("message") ?: json.opt("error")}")
            }
            val resEl = json.opt("result")
            if (resEl != null && resEl !is JSONObject) {
                return Resp(false, err = "JSON-RPC result 不是 object（${resEl.javaClass.simpleName}）：${resEl.toString().take(200)}")
            }
            handshaken = method == "initialize" || handshaken
            Resp(true, result = (resEl as? JSONObject) ?: JSONObject(), sessionId = sessionId)
        }

    /**
     * 通知（无 id、不等响应）。
     * ★ 2026-10-11：**返回错误原文**（原来 `runCatching{…}` 完全吞掉 ⇒ notify 失败连日志都没有）。
     *   调用方按需记账（[handshakeNote]）。空串 = 没出错。
     */
    private fun notify(method: String): String {
        val body = JSONObject().apply {
            put("jsonrpc", "2.0")
            put("method", method)
        }.toString()
        val req = Request.Builder()
            .url(url)
            .addHeader("Content-Type", "application/json")
            .addHeader("Accept", "application/json, text/event-stream")
            .apply { if (sessionId.isNotBlank()) addHeader("Mcp-Session-Id", sessionId) }
            .auth()
            .post(body.toRequestBody(jsonType))
            .build()
        return runCatching {
            http.newCall(req).execute().use { r ->
                val b = r.body?.string().orEmpty()
                if (!r.isSuccessful) "HTTP ${r.code}：${b.take(200).replace('\n', ' ')}" else ""
            }
        }.getOrElse { "${it.javaClass.simpleName}：${it.message}" }
    }

    /**
     * 从 SSE 正文里解析出**带 result / error 的那条 JSON**（streamable HTTP 的 SSE 响应）。
     * 事件格式：`event: message\ndata: {...}\n\n`
     * ★ 2026-10-11：改 `internal` ⇒ JVM 单测可直接验（不用网络）。
     */
    internal fun parseSseForResponse(raw: String): JSONObject? {
        var found: JSONObject? = null
        for (line in raw.split('\n')) {
            val t = line.trim()
            if (!t.startsWith("data:")) continue
            val payload = t.removePrefix("data:").trim()
            if (payload.isEmpty() || payload == "[DONE]") continue
            val o = runCatching { JSONObject(payload) }.getOrNull() ?: continue
            if (o.has("result") || o.has("error")) found = o
        }
        return found
    }

    // ---------------- 旧传输（HTTP+SSE，2024-11-05）：best-effort ----------------

    /**
     * 旧式 HTTP+SSE：GET 打开 SSE 流 ⇒ 首个 `endpoint` 事件给出 POST 路径
     * ⇒ 往该路径 POST 一条 JSON-RPC ⇒ 从**同一条流**里读回响应。
     * ★ best-effort：读失败就返回错误原文（✗ 不静默）——现代 streamable HTTP 走不到这里。
     * ★ 分流在 `McpTools`：`server.transport != "streamable"` 时走这里。
     */
    fun legacySseCall(method: String, params: JSONObject): Resp {
        return try {
            idSeq++
            val getReq = Request.Builder()
                .url(url)
                .addHeader("Accept", "text/event-stream")
                .auth()
                .get()
                .build()
            http.newCall(getReq).execute().use { resp ->
                if (!resp.isSuccessful) return Resp(false, err = "SSE GET HTTP ${resp.code}")
                val src = resp.body?.source() ?: return Resp(false, err = "SSE 无响应体")
                var postUrl = ""
                // 读事件直到拿到 endpoint 与本次响应
                var guard = 0
                while (guard++ < 200 && postUrl.isBlank()) {
                    val line = src.readUtf8Line() ?: break
                    val t = line.trim()
                    if (t.startsWith("data:")) {
                        val p = t.removePrefix("data:").trim()
                        val o = runCatching { JSONObject(p) }.getOrNull()
                        if (o != null && o.has("endpoint")) {
                            val ep = o.optString("endpoint")
                            postUrl = if (ep.startsWith("http")) ep else url.substringBefore("/sse").trimEnd('/') + "/" + ep.trimStart('/')
                        }
                    }
                }
                if (postUrl.isBlank()) return Resp(false, err = "旧 SSE 流里没有 endpoint 事件")
                // 往 endpoint POST
                val body = JSONObject().apply {
                    put("jsonrpc", "2.0"); put("id", idSeq); put("method", method); put("params", params)
                }.toString()
                val post = Request.Builder().url(postUrl)
                    .addHeader("Content-Type", "application/json").auth()
                    .post(body.toRequestBody(jsonType)).build()
                runCatching { http.newCall(post).execute().use { it.body?.string() } }
                // 从流里读回 id 匹配的那条
                var g2 = 0
                while (g2++ < 200) {
                    val line = src.readUtf8Line() ?: break
                    val t = line.trim()
                    if (!t.startsWith("data:")) continue
                    val o = runCatching { JSONObject(t.removePrefix("data:").trim()) }.getOrNull() ?: continue
                    if (o.optInt("id", -1) == idSeq) {
                        if (o.has("error")) return Resp(false, err = "JSON-RPC error：${o.opt("error")}")
                        // ★ 2026-10-11：与 rpc() 同口径 —— result 非 object 如实报错（✗ 不静默变空）
                        val resEl = o.opt("result")
                        if (resEl != null && resEl !is JSONObject) {
                            return Resp(false, err = "JSON-RPC result 不是 object（${resEl.javaClass.simpleName}）：${resEl.toString().take(200)}")
                        }
                        return Resp(true, result = (resEl as? JSONObject) ?: JSONObject())
                    }
                }
                Resp(false, err = "旧 SSE 流里没等到响应")
            }
        } catch (e: Exception) {
            Resp(false, err = "${e.javaClass.simpleName}：${e.message}")
        }
    }
}
