package top.nephari.tools

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import top.nephari.data.SearchStore
import java.util.concurrent.TimeUnit

/**
 * ★ G4 搜索执行体 —— ★ ③（作者 2026-09-25 19:09）：**只走设置里选中的那一家**（**单选**）。
 *   · **没选中 ⇒ 直接明说「搜索未启用」**（**不许猜一家** ✗、**不许静默失败** ✗）
 *   · 选中但调用失败 ⇒ 把 HTTP 码 / 原因**原样**带出来
 *
 * 各家返回形状不一样 ⇒ 两层解析：
 *   ① **博查（实测口径）**：`data.webPages.value[]{name,url,snippet,summary,siteName,datePublished}`
 *   ② 通用形状（兜底尝试）：`results[]` / `items[]` / `webPages.value[]`，
 *      字段 title|name · url|link · snippet|content|description
 *
 * ★ 输出带 **url** ⇒ 满足"一句话问 ⇒ **带引用**回来"这条判据。
 */
object WebSearch {

    private val jsonType = "application/json; charset=utf-8".toMediaType()

    private val http: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .build()

    data class Hit(val title: String, val url: String, val snippet: String)

    /** ★ 上一次调用失败的原因（给"不静默"用：把 HTTP 码 + 响应片段带出来，不然只知道"失败"） */
    private var lastErr: String = ""

    /** 单家搜一次：**失败/空 ⇒ null**（交给调用方**如实报失败**，不在这里抛、也不换别家） */
    private fun one(p: SearchStore.Provider, q: String, count: Int): List<Hit>? {
        // ★ key 解析：**自己的优先，否则借共用模型连接的 key**
        val k = SearchStore.effectiveKey(p)
        lastErr = ""
        // ★ 认证头：**自动判定**（无密码⇒不带；有密码⇒Basic；只有 token⇒Bearer）
        val authHdr: String? = when (SearchStore.resolveAuth(p)) {
            SearchStore.AUTH_BASIC -> "Basic " + android.util.Base64.encodeToString(
                (p.user + ":" + k).toByteArray(), android.util.Base64.NO_WRAP,
            )
            SearchStore.AUTH_BEARER -> if (k.isNotBlank()) "Bearer $k" else null
            else -> null
        }
        val req = when (p.kind) {
            // ★ 秘塔（**官方口径**）：POST + Bearer + {q, scope, size, includeSummary}
            SearchStore.KIND_METASO -> {
                val body = JSONObject().apply {
                    put("q", q)
                    put("scope", "webpage")
                    put("includeSummary", false)
                    put("size", count.toString())      // ★ 作者给的可用 curl 里 size 是**字符串**
                    put("includeRawContent", false)
                    put("conciseSnippet", false)
                }.toString().toRequestBody(jsonType)
                val b = Request.Builder()
                    .url(p.base)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("Accept", "application/json")
                    .post(body)
                if (authHdr != null) b.addHeader("Authorization", authHdr)
                b.build()
            }
            // ★ 智谱（官方 OpenAPI 口径）：POST + Bearer + {search_engine, search_query, search_intent}
            SearchStore.KIND_ZHIPU -> {
                val body = JSONObject().apply {
                    put("search_engine", "search_std")   // search_std / search_pro / search_pro_sogou / search_pro_quark
                    put("search_query", q)
                    put("search_intent", false)
                    put("count", count)
                }.toString().toRequestBody(jsonType)
                val b = Request.Builder()
                    .url(p.base)
                    .addHeader("Content-Type", "application/json")
                    .post(body)
                if (authHdr != null) b.addHeader("Authorization", authHdr)
                b.build()
            }
            // ★★ Tavily（pi-web-access/tavily.ts 口径）：POST /search + Bearer
            SearchStore.KIND_TAVILY -> {
                val body = JSONObject().apply {
                    put("query", q)
                    put("max_results", count)
                    put("include_answer", false)
                    put("search_depth", "basic")
                }.toString().toRequestBody(jsonType)
                val b = Request.Builder().url(p.base)
                    .addHeader("Content-Type", "application/json")
                    .post(body)
                if (k.isNotBlank()) b.addHeader("Authorization", "Bearer $k")
                b.build()
            }
            // ★★ Brave（brave.ts）：GET ?q=&count= ＋ X-Subscription-Token
            SearchStore.KIND_BRAVE -> {
                val enc = java.net.URLEncoder.encode(q, "UTF-8")
                val sep = if (p.base.contains('?')) "&" else "?"
                val b = Request.Builder().url(p.base.trimEnd('/') + sep + "q=$enc&count=$count").get()
                if (k.isNotBlank()) b.addHeader("X-Subscription-Token", k)
                b.build()
            }
            // ★★ Serper（serper.ts）：POST {q,num} ＋ X-API-KEY（走的是 Google 结果）
            SearchStore.KIND_SERPER -> {
                val body = JSONObject().apply { put("q", q); put("num", count) }
                    .toString().toRequestBody(jsonType)
                val b = Request.Builder().url(p.base)
                    .addHeader("Content-Type", "application/json")
                    .addHeader("Accept", "application/json")
                    .post(body)
                if (k.isNotBlank()) b.addHeader("X-API-KEY", k)
                b.build()
            }
            // ★★ Exa（exa.ts）：POST {query,numResults} ＋ x-api-key
            SearchStore.KIND_EXA -> {
                val body = JSONObject().apply {
                    put("query", q)
                    put("numResults", count)
                    put("contents", JSONObject().apply {
                        put("text", JSONObject().apply { put("maxCharacters", 1500) })
                    })
                }.toString().toRequestBody(jsonType)
                val b = Request.Builder().url(p.base)
                    .addHeader("Content-Type", "application/json")
                    .post(body)
                if (k.isNotBlank()) b.addHeader("x-api-key", k)
                b.build()
            }
            // ★★ Jina（jina-search.ts）：GET s.jina.ai/?q= ＋ Bearer
            SearchStore.KIND_JINA -> {
                val enc = java.net.URLEncoder.encode(q, "UTF-8")
                val root = p.base.trimEnd('/')
                val b = Request.Builder().url("$root/?q=$enc&count=$count").get()
                    .addHeader("Accept", "application/json")
                if (k.isNotBlank()) b.addHeader("Authorization", "Bearer $k")
                b.build()
            }
            // ★★ Perplexity（答案派）：POST /chat/completions，回的是成品答案
            SearchStore.KIND_PPLX -> {
                val body = JSONObject().apply {
                    put("model", "sonar")
                    put("messages", org.json.JSONArray().apply {
                        put(JSONObject().apply { put("role", "user"); put("content", q) })
                    })
                }.toString().toRequestBody(jsonType)
                val b = Request.Builder().url(p.base)
                    .addHeader("Content-Type", "application/json")
                    .post(body)
                if (k.isNotBlank()) b.addHeader("Authorization", "Bearer $k")
                b.build()
            }
            // ★ 自建 SearXNG / 自定义：GET，查询词在 URL 里
            SearchStore.KIND_SEARXNG -> {
                val root = if (p.base.contains("/search")) p.base else p.base.trimEnd('/') + "/search"
                val enc = java.net.URLEncoder.encode(q, "UTF-8")
                val b = Request.Builder().url("$root?q=$enc&format=json").get()
                if (authHdr != null) b.addHeader("Authorization", authHdr)
                b.build()
            }
            // ★ 博查式：POST + JSON 体
            else -> {
                val body = JSONObject().apply {
                    put("query", q)
                    put("count", count)
                    put("summary", true)       // 博查：带摘要
                    put("freshness", "noLimit")
                }.toString().toRequestBody(jsonType)
                val b = Request.Builder()
                    .url(p.base)
                    .addHeader("Content-Type", "application/json")
                    .post(body)
                if (authHdr != null) b.addHeader("Authorization", authHdr)
                b.build()
            }
        }

        return runCatching {
            http.newCall(req).execute().use { resp ->
                val text = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    lastErr = "HTTP ${resp.code}：" + text.take(160).replace("\n", " ")
                    null
                } else {
                    val hits = parse(text)
                    // ★ 2xx 但**看不懂返回体**也要说清楚（不然只报"失败"，查都查不出）
                    if (hits == null) lastErr = "返回体看不懂：" + text.take(160).replace("\n", " ")
                    hits
                }
            }
        }
            // ★ 回执 58 §二③：连不上/超时这类**异常**也要把原因原样带出来
            //   （旧写法只报"调用失败/被拒"⇒ 用户以为网上真没有）
            .onFailure { lastErr = "异常：" + (it.message ?: it.javaClass.simpleName) }
            .getOrNull()?.takeIf { it.isNotEmpty() }
    }

    /** 解析：博查口径优先，再通用形状 */
    private fun parse(text: String): List<Hit>? {
        val root = runCatching { JSONObject(text) }.getOrNull() ?: return null
        val arr = root.optJSONObject("data")?.optJSONObject("webPages")?.optJSONArray("value")
            ?: root.optJSONArray("search_result")   // ★ 智谱
            ?: root.optJSONArray("webpages")        // ★ 秘塔（小写 w，平铺数组）
            ?: root.optJSONArray("results")
            ?: root.optJSONArray("items")
            ?: root.optJSONObject("web")?.optJSONArray("results")   // ★ Brave
            ?: root.optJSONArray("organic")                          // ★ Serper
            ?: root.optJSONArray("data")                             // ★ Jina
            ?: root.optJSONObject("webPages")?.optJSONArray("value")
            ?: run {
                // ★ 答案派：没有结果列表，只有一段**成品答案** ⇒ 包成单条（不可溯源，明确标出）
                val a = root.optString("answer").ifBlank { root.optJSONObject("data")?.optString("answer").orEmpty() }
                    .ifBlank { root.optString("summary") }
                    .ifBlank {
                        // ★ Perplexity：OpenAI 形状 ⇒ choices[0].message.content
                        root.optJSONArray("choices")?.optJSONObject(0)
                            ?.optJSONObject("message")?.optString("content").orEmpty()
                    }
                if (a.isBlank()) return null
                return listOf(Hit("（成品答案）", "", a))
            }
        val out = mutableListOf<Hit>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val title = o.optString("name").ifBlank { o.optString("title") }
            val url = o.optString("url").ifBlank { o.optString("link") }
            val snip = o.optString("snippet").ifBlank { o.optString("summary") }
                .ifBlank { o.optString("content") }.ifBlank { o.optString("description") }
                .ifBlank { o.optString("text") }
            if (url.isBlank() && title.isBlank()) continue
            out += Hit(title, url, snip)
        }
        return out
    }

    /**
     * ★★ **只测这一家**（不走回落链）—— 给设置页每行的【测试】按钮用。
     *   口径同"失败不静默"：失败要把 HTTP 码 / 原因**原样**带出来。
     */
    suspend fun testOne(p: SearchStore.Provider, q: String, count: Int = 3): TestOutcome =
        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            if (p.base.isBlank()) return@withContext TestOutcome(false, 0, "", "未配地址")
            runCatching {
                val hits = one(p, q, count)
                when {
                    hits == null -> TestOutcome(false, 0, "", lastErr.ifBlank { "调用失败/被拒" })
                    hits.isEmpty() -> TestOutcome(true, 0, "", "通了，但 0 条结果")
                    else -> TestOutcome(true, hits.size, hits.first().title, "OK")
                }
            }.getOrElse { TestOutcome(false, 0, "", it.message ?: it.javaClass.simpleName) }
        }

    /** ★ 单家测试的结果（设置页【测试】按钮显示用） */
    data class TestOutcome(val ok: Boolean, val count: Int, val first: String, val detail: String) {
        /** 一行给人看的结论 */
        fun line(): String = if (ok) {
            if (count == 0) "✅ 通了，但 0 条（$detail）" else "✅ $count 条 · 首条：$first"
        } else "❌ $detail"
    }

    /**
     * 工具入口：★ ③ **只走设置里选中的那一家**；**没选中 / 没配好都要说清楚**（不许静默）。
     * 结果数量取"通用选项"（默认 10）。
     */
    fun run(q: String): String {
        // ★ ③：**只认选中的那一家** —— 没选中就明说未启用（不猜、不轮着试）
        val sel = SearchStore.selected()
        if (sel == null) return SearchStore.disabledHint() + " —— 设置 → 搜索 → 选中一家"
        val usable = SearchStore.usable()
        if (usable.isEmpty()) {
            return "搜索已选中「${sel.label}」但还不可用：去设置 → 搜索 把地址 / 密钥配好，或点【测试】看原因"
        }
        val count = SearchStore.resultCount
        val errs = mutableListOf<String>()
        val skipped = mutableListOf<String>()   // ★ 评审：落回时要把"跳过了谁"标出来
        var anyOk = false                        // ★ 回执 58 §二③："没搜到"与"搜索坏了"**不许长得一样**
        var anyFail = false
        for (p in usable) {
            val hits = one(p, q, count)
            if (hits == null) {
                anyFail = true
                errs += "${p.label}：" + lastErr.ifBlank { "调用失败/被拒" }; skipped += p.label; continue
            }
            if (hits.isEmpty()) { anyOk = true; errs += "${p.label}：0 条"; skipped += p.label; continue }
            // ★ 评审 19:24：输出要**标明返回形态**（检索派=给料可溯源；答案派=成品但盲信）
            val tag = if (p.shape == SearchStore.SHAPE_ANSWER) "答案派·成品答案" else "检索派·原始结果"
            val sb = StringBuilder("（来源：${p.label}｜$tag）")
            if (skipped.isNotEmpty()) sb.append("（${skipped.joinToString("、")} 未成功，已跳过）")
            sb.append("\n")
            hits.take(count).forEachIndexed { i, h ->
                sb.append("${i + 1}. ${h.title}\n")
                if (h.url.isNotBlank()) sb.append("   ${h.url}\n")
                if (h.snippet.isNotBlank()) sb.append("   ${h.snippet.take(200)}\n")
            }
            if (p.shape == SearchStore.SHAPE_ANSWER) {
                sb.append("\n（⚠ 这是**现成答案**、未经交叉验证；要紧事请用检索派结果自行核对）")
            }
            return sb.toString().trimEnd()
        }
        // ★ 回执 58 §二③：**分开**说 ——
        //   全是"0 条" ⇒ 说"没找到相关结果"（别让用户以为工具坏了）；
        //   有"调用失败" ⇒ 说"搜索失败"+ 原因原样带出（别让用户以为网上真没有）。
        return if (anyFail && !anyOk) {
            "搜索失败（原因）：" + errs.joinToString("；")
        } else {
            "没找到相关结果（" + errs.joinToString("；") + "）"
        }
    }
}
