package top.nephari.engine

import top.nephari.Endpoint
import top.nephari.ModelRole
import top.nephari.Prefs
import java.util.Locale
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * ★ G1 · 压缩岗位（2026-09-25 作者）
 *
 * 依据 `10-模型岗位设计` 三条硬约束：① **便宜** ② **快** ③ ★ **有超时**（超时/失败 ⇒ 回落截断 ✓）
 * 对照实现（`ChatService.kt:920-990` · commit `4391d5a`）：
 *   · 抄它三条好主意：**分块** / **每条先截 2000 字** / **prompt 模板可配** ✓
 *   · 改它两条不好的：它**按条数**留（工具调用一灌 ⇒ 最近一轮都留不住 ✗）⇒ 我们**按轮** ✓
 *     它没配模型就**抛异常** ✗ ⇒ 我们**静默回落、绝不阻塞** ✓
 *
 * ★ 缓存纪律（配 `39`）：摘要**算一次、用一段时间** —— 记 `upTo`，轮次往前走才重算 ✓
 * ★ 超时靠自己压：客户端是固定 120s readTimeout ✗ ⇒ 有界线程池 + `Future.get(20s)` ✓
 */
object HistoryCompressor {

    /** 分块大小（maxMessagesPerChunk = 256 ✓） */
    const val CHUNK = 256

    /** 单块压缩的硬超时（约束③） */
    const val TIMEOUT_MS = 20_000L

    /** 最多压几块 —— 防止病态长的历史把后台拖死 ✗（超过就只压最近 MAX_CHUNKS 块 ✓） */
    const val MAX_CHUNKS = 8

    /** 每条压进去前先截断（`summaryAsText(maxLength = 2000)` ✓） */
    const val PER_MSG_CHARS = 2000

    /**
     * ★★ 压缩块单次请求的 max_tokens（2026-09-25 实锤修）
     *   · 旧值写死在客户端 = 300 ✗ ⇒ 推理型模型（deepseek-v4-flash）把 300 全花在思考上
     *     ⇒ `content` 空、`finish_reason=length` ⇒ 真机「空响应内容」✗
     *   · 实测（api.deepseek.com · 同模板同历史）：300 ⇒ content 长 0、推理占 300；
     *     1024 ⇒ 推理 844 + content 240 字摘要 ✓
     *   · 所以 **按块大小算**：推理量随输入涨（≈输入的 3 token/字 余量）+ 正文 1024 底 → 夹在 [2048, 8192]
     *     （8192 上限是为防病态大块烧钱 ✗ · 真实块 ~400 字 ⇒ ~2200 ✓）
     */
    const val CHUNK_MIN_TOKENS = 2048
    const val CHUNK_MAX_TOKENS = 8192

    private fun maxTokensFor(msgs: List<ChatMsg>): Int {
        val chars = msgs.sumOf { it.content.length.coerceAtMost(PER_MSG_CHARS) }
        return (chars * 3 + 1024).coerceIn(CHUNK_MIN_TOKENS, CHUNK_MAX_TOKENS)
    }

    private val io = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "nephari-compress").apply { isDaemon = true }
    }

    private data class Cached(val upTo: Int, val text: String)
    private val cache = HashMap<Long, Cached>()

    /** ★ ② 失败冷却（会话级）：压失败后这段时间**不再重试** HTTP（免得每轮都白卡一截 ✗） */
    private const val FAIL_COOLDOWN_MS = 120_000L
    private val failUntil = HashMap<Long, Long>()

    /** ★ ⑫（2026-09-25）：上次判定时该会话用的模型 ⇒ 判定行能看出「模型变没变」✓（★ 只记不判 ✗） */
    private val lastModelFor = HashMap<Long, String>()

    /** 压缩岗配了没有（没配 ⇒ 回落主模型 ✓ 但贵 ⇒ UI 该提示 ✓）
     *  ★ 修③（2026-09-25）：走**不写 last_used** 的解析 —— “看一眼配没配”不该算“用上了” ✗ */
    fun configured(): Boolean = compressEndpoint() != null

    fun describe(): String =
        if (configured()) "压缩：已单独配 ✓" else "压缩：回落主模型（⚠️ 贵，建议单独配个便宜的）"

    /** 数【轮】：一条 user 起算一轮（其后所有条 —— 含工具调用 —— 都归这一轮 ✓） */
    fun turns(all: List<ChatMsg>): Int = all.count { it.role == "user" }

    /** ★ 上一轮的输入 token（引擎收到 usage 后写入 ✓）—— token 三条线 + 进度条靠它 ✓ */
    @Volatile var lastPromptTokens: Int = 0

    /**
     * 该不该压 —— ★ 照 OpenClaw：**按 token**（used > 窗口 − reserve ✓）
     *   · 没有 usage 数据（刚开局）⇒ 轮数兜底 ✓
     *   · 开关关着 ⇒ 永不自动 ✓
     */
    fun shouldCompress(all: List<ChatMsg>, model: String): Boolean {
        if (!Prefs.compressAuto) return false
        val win = ContextWindow.forModel(model)
        val used = lastPromptTokens
        if (used > 0) return used > win - Prefs.compressReserveTokens
        return turns(all) > Prefs.compressTriggerTurns
    }

    // ──────── ★ 手动压缩（2026-09-25 11:35 作者要的）────────

    /** 被手动点了的会话（下次组视图时就折 ✓ —— 不删原文 ✓ 但模型从此看到摘要 ✓） */
    private val forced = HashSet<Long>()

    fun isForced(convId: Long): Boolean = convId in forced

    /**
     * ★ 手动压缩（= 工具 `compress_history` / 未来的 UI 按钮都走它）
     *   · **不管自动线**（低于自动线也能压 ✓ 就是人要的 ✓）
     *   · 但得真有的压（超过保留轮数才行 ✓，否则如实回“还不够” ✗）
     *   · 不是“删历史”：只是从此**不再随轮发送**（原文还在 ✓ 翻得到 ✓）
     */
    fun force(convId: Long): String {
        if (convId <= 0) return "手动压缩需要在会话里用（拿不到会话 id）✗"
        forced += convId
        cache.remove(convId)          // 清缓存 ⇒ 下次组视图时真的重算一次 ✓
        return "已标记：下一次发言起改用摘要（保留最近 ${Prefs.compressKeepTurns} 轮原文）。" +
            "★ 原文不会删 —— 界面上照样翻得到 ✓"
    }

    /** 撤销手动压缩（想恢复成“全原文随轮发”就调它 ✓） */
    fun unforce(convId: Long): Boolean = forced.remove(convId)

    /**
     * ★★ 提醒行（作者 11:12 两段式之① + 11:21 定稿文案）—— **轻提醒** ✓
     *   · 文案就用他给的那句：“请及时压缩，对话积累到 xx 会触发自动压缩” ✓
     *   · **不花钱、不改模型看到的东西** ✓（只是给人看的一行小字 ✓）
     *   · 受【提醒开关】管（关了就完全不提 ✓）
     */
    fun warnLine(all: List<ChatMsg>, model: String): String? {
        if (!Prefs.compressWarnEnabled) return null
        val win = ContextWindow.forModel(model)
        val used = lastPromptTokens
        if (used > 0) {                       // ★ token 线（照 OpenClaw ✓）
            val autoAt = win - Prefs.compressReserveTokens
            val warnAt = autoAt - Prefs.compressSoftTokens
            return when {
                !Prefs.compressAuto ->
                    "💡 请及时压缩：已用 ${ContextWindow.human(used)}/${ContextWindow.human(win)}（自动压缩已关，需要你手动压）"
                used < warnAt -> null
                used >= autoAt -> null        // 已进入自动压区间，不必再提 ✓
                else -> "💡 请及时压缩：已用 ${ContextWindow.human(used)}/${ContextWindow.human(win)}，" +
                    "到 ${ContextWindow.human(autoAt)} 会触发自动压缩"
            }
        }
        val t = turns(all)                    // 没数据 ⇒ 轮数兜底 ✓
        val warn = Prefs.compressWarnTurns
        val auto = Prefs.compressTriggerTurns
        return when {
            t < warn -> null
            !Prefs.compressAuto -> "💡 请及时压缩：对话已积累 $t 轮（自动压缩已关，需要你手动压）"
            t >= auto -> null
            else -> "💡 请及时压缩：对话积累到 $auto 轮会触发自动压缩（现 $t 轮）"
        }
    }

    /**
     * ★ 文字进度条（作者 11:44 要的 A 方案）—— 同样搭在 usage 行里，一行灰字 ✓
     *   ★ 来源可见：会标出窗口是从哪来的（人工/内置表/兜底）✓ —— 不可信的来源得看得见 ✓
     */
    fun progressLine(model: String): String? {
        val used = lastPromptTokens
        if (used <= 0) return null
        val win = ContextWindow.forModel(model)
        if (win <= 0) return null
        val pct = (used * 100.0 / win).toInt().coerceIn(0, 100)
        val filled = (pct / 10).coerceIn(0, 10)
        // ★ 回执 §五① 精度：窗口 <10k 时按【原数】显示（如 1906/2000），不上 k 缩写 ✓
        val small = win < 10_000
        fun fmt(n: Int): String = if (small) "$n" else ContextWindow.human(n)
        return "[" + "█".repeat(filled) + "░".repeat(10 - filled) + "] $pct% · " +
            "输入 ${fmt(used)}/${fmt(win)}" +
            "（窗口：${ContextWindow.sourceOf(model)}）"
    }

    /** ★ 轻提醒：自动压缩【刚发生过】（引擎取一次就清掉 ✓ —— 不重复唠叨 ✓） */
    @Volatile var lastAutoNote: String? = null
    private fun takeAutoNote(): String? = lastAutoNote.also { lastAutoNote = null }

    /**
     * ★ 按【token】找分界（2026-09-25 改，照 OpenClaw 的 keepRecentTokens = 20k ✓）
     *   · 从最新往旧累加，累到 ≥ keepTokens ⇒ 从“那一轮的 user”起全留（整轮 ✓）
     *   ★ 按 token 不按轮：一轮里塞了长文档时，也不会“刚聊两句就留不住” ✓
     *
     * ★★ 2026-09-25 修（回执《v0.1》疑点 A）：**越过线必压**
     *   · 旧行为：保留预算 ≥ 历史总量 ⇒ token 那趟到不了线 ⇒ 返回 0 ✗
     *     ⇒ summaryFor 早退、什么都不干、且**无日志**（真机表现：进度条 100% 却毫无动静 ✗）
     *   · 新行为：token 到不了线就**退一档按【轮】**保留（先 keepTurns 轮，再退到保最近 1 轮）✓
     *     ⇒ 只要真越了线（≥2 轮）就必有 cut > 0 ⇒ 必有产出 ✓
     *   · ⚠️ 本函数只在【已决定要压】时被调用（summaryFor 先过 shouldCompress / force；
     *     AgentEngine 只在拿到摘要后调它取丢弃点）⇒ 短会话零影响 ✓ 这条不变 ✓
     *   · cut 仍为 0 = 真没东西可压（只有 1 轮 / 无 user）✓
     */
    fun keepFrom(all: List<ChatMsg>, keepTokens: Int = Prefs.compressKeepTokens): Int {
        var acc = 0
        var lastUser = 0
        for (i in all.indices.reversed()) {
            if (all[i].role == "user") lastUser = i
            acc += runCatching { top.nephari.memory.MemoryStore.estimateTokens(all[i].content) }
                .getOrDefault(0)
            if (acc >= keepTokens) return lastUser
        }
        keepFromTurns(all, Prefs.compressKeepTurns).takeIf { it > 0 }?.let { return it }
        return keepFromTurns(all, 1)
    }

    /** 按【轮】找分界：保留最近 n 轮，返回“更早那部分”的下标；不够 n+1 轮 ⇒ 0 ✓ */
    fun keepFromTurns(all: List<ChatMsg>, n: Int): Int {
        val users = all.indices.filter { all[it].role == "user" }
        if (users.size <= n) return 0
        return users[users.size - n]
    }

    /** 内置默认模板（`Prefs.compressPrompt` 非空则以它为准 ✓ —— 可配模板 ✓） */
    private fun template(): String {
        val custom = Prefs.compressPrompt.trim()
        if (custom.isNotEmpty()) return custom
        return "把下面这段「早前对话」压成要点，供后续对话参考。\n" +
            "要求：只保留【事实 / 决定 / 偏好 / 未完成事项】；去掉寒暄与重复；\n" +
            "不超过 300 字；不要编造；用中文；直接输出要点，不要客套。\n" +
            "（语言偏好：{locale}）\n\n{content}"
    }

    private fun render(tpl: String, content: String): String = tpl
        .replace("{content}", content)
        .replace("{locale}", Locale.getDefault().displayName)

    private fun chunkText(msgs: List<ChatMsg>): String =
        // ★★ 2026-12-06：失败痕迹（role=error / 老数据的 `⚠ ` 助手条）不进压缩输入 ——
        //   它不是对话，压出来的摘要里多一句“她说自己断网了”就是脏上下文。
        msgs.filterNot { top.nephari.data.isErrorLike(it.role, it.content) }
            .joinToString("\n") { m ->
                m.role + ": " + m.content.replace('\n', ' ').take(PER_MSG_CHARS)
            }

    /**
     * ★ ① 块执行结果（2026-09-25 修）—— **失败必须带原因**，不再是光秃秃的 null ✗
     *   · `text` 非空 = 成功；`error` 非空 = 失败原因（异常类名 + message / 空响应 / 超时）
     *   · `httpSent` = 这一块到底有没有真发出 HTTP（供“2.0 秒 + 无 HTTP”这类现象断案）
     */
    private class ChunkResult(
        val text: String?,
        val error: String,
        val httpSent: Boolean,
        val ms: Long,
        val finishReason: String = "",
        val usage: String = "",
    )

    /** ★ usage 一行（失败日志与成功日志都带 ✓）—— 没它就只能猜“是不是被 max_tokens 顶了”✗ */
    private fun usageLine(r: RawReply): String =
        "prompt=${r.promptTokens} + completion=${r.completionTokens}" +
            (if (r.reasoningTokens > 0) "（其中推理 ${r.reasoningTokens}）" else "")

    /**
     * ★ 空响应的「一行判据」：直接告诉你下一步动哪个旋钮 ✓
     *   （真机那行 `原因=空响应内容` 只说了是什么，没说为什么 ✗）
     */
    private fun emptyReason(r: RawReply, maxTok: Int): String {
        val head = "空响应内容（HTTP 已通 · choices[0].message.content 为空）"
        return when {
            r.finishReason == "length" ->
                "$head ⇒ finish_reason=length：max_tokens($maxTok) 被推理吃光" +
                    "（completion=${r.completionTokens}，其中推理=${r.reasoningTokens}）" +
                    "⇒ 再调大 max_tokens，或换**非推理型**模型"
            r.reasoningTokens > 0 ->
                "$head ⇒ 推理占了 ${r.reasoningTokens}/${r.completionTokens} token，但 reasoning_content" +
                    "也洗不出可用摘要 ⇒ 这个模型出不了摘要，换非推理型模型"
            else ->
                "$head ⇒ finish_reason=${r.finishReason.ifEmpty { "（无）" }}、无推理 token" +
                    " ⇒ 查模型名 / 提示词 / 该模型是否就是不出摘要"
        }
    }

    /** reasoning 里的“思考套话”开头（这类行不能当摘要正文 ✗） */
    private val THINK_LEAD = Regex(
        "^(我们需要|我们要|用户要求|用户希望|用户想要|用户想|让我|首先|分析一下|思考|嗯[，,]|好[，,]|注意[:：])",
    )

    /**
     * ★ 兼容 `reasoning_content`（2026-09-25）：有的推理模型把正文全放在思考字段里 ⇒ content 空 ✗
     *   · 只认“结论段”：从尾部往回找第一条像正文的行（跳过思考套话 ✓）
     *   · 被 `length` 截断的思考**不算数** ✗（半截推理塞进上下文只会污染 ✓）
     *   · 洗不出正经内容 ⇒ 返回空 ⇒ 走失败路径（宁缺勿滥 ✓）
     */
    private fun salvageFromReasoning(r: RawReply): String {
        if (r.finishReason == "length") return ""
        val raw = r.reasoningContent.trim()
        if (raw.isEmpty()) return ""
        val lines = raw.lines().map { it.trim() }
            .filter { it.isNotEmpty() }
            .map { it.trimStart('-', '*', '·', ' ', '1', '2', '3', '4', '5', '6', '7', '8', '9', '.', '、').trim() }
        for (line in lines.reversed()) {
            if (line.length < 12) continue
            if (THINK_LEAD.containsMatchIn(line)) continue
            return line.take(PER_MSG_CHARS)
        }
        return ""
    }

    /**
     * 压一块（带硬超时 ✓）
     * ★★ 2026-09-25 修①：**不再 `runCatching{…}.getOrNull()` 吞异常** ✗
     *   旧行为：任何 抛异常 / 空响应 / 超时 ⇒ 一律 null ⇒ 外面只知道“块失败”、不知道为什么 ✗
     *   新行为：异常**原样带回去**（类名 + message），空的 content 也当一种“有名有姓”的失败 ✓
     */
    private fun compressChunk(
        ep: Endpoint,
        msgs: List<ChatMsg>,
    ): ChunkResult {
        val prompt = render(template(), chunkText(msgs))
        val maxTok = maxTokensFor(msgs)
        val t0 = System.currentTimeMillis()
        fun ms() = System.currentTimeMillis() - t0
        val fut = io.submit(Callable {
            try {
                // ★★ 2026-09-25 实锤修：max_tokens 必须**显式放大** —— 客户端默认的 300 会被推理全吃光 ✗
                // ★★ r318：走 ChatApiFactory —— 这条连接要是「ChatGPT 登录」，自动换成 responses 线
                // ★★ 2026-12-05：传 Endpoint（不拆字段）—— key 已经由唯一解析口算好
                val r = ChatApiFactory.of(ep).chatTextOnce(prompt, maxTok)
                val u = usageLine(r)
                val t = r.content.trim()
                val salvaged = if (t.isEmpty()) salvageFromReasoning(r) else ""
                when {
                    t.isNotEmpty() -> ChunkResult(t, "", true, ms(), r.finishReason, u)
                    salvaged.isNotEmpty() -> ChunkResult(salvaged, "", true, ms(), r.finishReason, u)
                    else -> ChunkResult(null, emptyReason(r, maxTok), true, ms(), r.finishReason, u)
                }
            } catch (e: Throwable) {
                ChunkResult(
                    null,
                    e.javaClass.simpleName + ": " + (e.message ?: "（无 message）"),
                    isHttpSent(e),
                    ms(),
                )
            }
        })
        return runCatching { fut.get(TIMEOUT_MS, TimeUnit.MILLISECONDS) }.getOrElse {
            fut.cancel(true)
            ChunkResult(
                null,
                "硬超时 > ${TIMEOUT_MS}ms（${it.javaClass.simpleName}）",
                true,
                ms(),
            )
        }
    }

    /**
     * 这块到底有没有真发出 HTTP —— 按**异常类型**判，不靠猜 ✓
     *   · `IOException` 系（UnknownHost / Connect / SocketTimeout / SSL…）⇒ 已发出 ✓
     *   · message 以 `HTTP ` 开头 ⇒ 已拿到状态码 ✓
     *   · 其余（IllegalArgumentException / NPE / IllegalState…）⇒ 多在 Request 构造阶段就断了 ⇒ no
     */
    private fun isHttpSent(e: Throwable): Boolean {
        var t: Throwable? = e
        var guard = 0
        while (t != null && guard++ < 8) {
            if (t is java.io.IOException) return true
            if (t.message.orEmpty().startsWith("HTTP ")) return true
            t = t.cause?.takeIf { it !== t }
        }
        return false
    }

    /** baseUrl → host（日志用；空/非法 ⇒ 如实说 ✓） */
    private fun hostOf(baseUrl: String?): String {
        if (baseUrl.isNullOrBlank()) return "（空）"
        return runCatching { java.net.URI(baseUrl).host ?: "（无法解析）" }
            .getOrDefault("（解析异常）")
    }

    /**
     * ★ 解析压缩岗端点 —— ★★ **不写 last_used**（修③：解析 ≠ 成功 ✓）
     *   语义与 `Prefs.endpointFor(COMPRESS)` 一致：岗位留空 ⇒ 回落主配置 ✓
     *   （为什么不直接调 `Prefs.endpointFor`：它一解析就 `markUsed`
     *    ⇒ 压缩**失败**时也会记成“压缩岗用上了”✗ —— 分不清“选中过”和“成功过”✗）
     */
    private fun compressEndpoint(): Endpoint? {
        // ★★ 2026-12-05：拼 endpoint 的事交给 `Prefs.resolveEndpoint`（唯一解析口，含 key 回落链）
        //   —— 之前这里自己拼 `keyOverride.ifBlank { Prefs.apiKey }`，漏了「回落连接池」那一跳。
        return Prefs.resolveEndpoint(ModelRole.COMPRESS)
    }

    /** 块失败那行日志（★ 助手点名要的格式：原因 / 模型 / host / 输入规模 / 有没有发 HTTP / 耗时） */
    private fun logChunkFail(
        idx: Int,
        total: Int,
        model: String,
        host: String,
        msgs: List<ChatMsg>,
        res: ChunkResult,
    ) {
        android.util.Log.w(
            "NephosCompress",
            "块#$idx 失败 ⇒ 原因=${res.error}" +
                // ★ 2026-09-25：把 finish_reason 与 usage 带上 ⇒ 这行自己就能断案（不用再往返要原始 JSON）✓
                " · finish_reason=${res.finishReason.ifEmpty { "（无）" }}" +
                " · usage=${res.usage.ifEmpty { "（无）" }}" +
                " · 块用模型=$model · host=$host" +
                " · 块输入: 条数=${msgs.size} 字数=${msgs.sumOf { it.content.length }}" +
                " · 是否已发出 HTTP=${if (res.httpSent) "yes" else "no"} · 耗时=${res.ms}ms" +
                "（本消息共 $total 块）",
        )
    }

    /**
     * ★★ ② 回落截断（2026-09-25 修）—— **压不出来也必须真截断** ✓
     *   旧行为：失败/不可用 ⇒ 返回 null ⇒ 调用方（AgentEngine.apiView）只在**非空**时才截断
     *     ⇒ 于是“什么都不做”= 把全部历史照发 ✗（真机：2998 > 窗口 2000 ✗）
     *   新行为：返回一段**非空替身文本**（占“摘要”那个位置）⇒ 调用方照常走「标记 + drop(cut)」✓
     *     ⇒ 丢掉最早的 cut 条、保住最近 keep 预算的原文 ✓（cut 与成功时**同一条线** ✓）
     *   · 结算行给轻提醒 ✓（lastAutoNote 由引擎取一次就清 ✓）
     *   · 原文不删 ✓ —— 只是不再随轮发送 ✓
     */
    private fun fallbackCut(all: List<ChatMsg>, cut: Int, why: String): String {
        lastAutoNote = "🗜 压缩失败，已回退为截断（丢掉最早 $cut 条）"
        android.util.Log.w(
            "NephosCompress",
            "$lastAutoNote · 原因=$why · 本轮请求条数 ${all.size} → ${all.size - cut} ✓",
        )
        return "【压缩失败 · 已回落截断】最早的 $cut 条历史已从本轮请求中丢弃（原因：$why）。" +
            "原文仍在界面里，可随时翻看。"
    }

    /**
     * 需要压就给【摘要】；不需要 / 失败 / 超时 ⇒ **null**（调用方回落原样 ✓ —— 别让功能变成"卡住" ✗）
     */
    fun summaryFor(convId: Long, all: List<ChatMsg>, force: Boolean = false, model: String = ""): String? {
        // ★ 短会话零影响（没越线且非手动 ⇒ 绝不压 ✓）—— 这条不变 ✗ 不改
        if (!force && !shouldCompress(all, model)) return null

        val cut = keepFrom(all)
        // ★★ 判定过程可见（助手回执点名要的；tag 固定 NephosCompress）
        //    窗口值 + 来源 + 本轮 used + 自动线 + 保留预算 + cut ⇒ “越线却什么都没发生”一眼可判 ✓
        val win = ContextWindow.forModel(model)
        val autoAt = win - Prefs.compressReserveTokens
        // ★ ⑫（2026-09-25）：判定行补「模型变没变」（★ 只加字段 ✗ 不碰判定逻辑 ✓）
        val prevModel = lastModelFor[convId]
        val modelChanged = prevModel != null && prevModel != model
        lastModelFor[convId] = model
        android.util.Log.i(
            "NephosCompress",
            "判定：force=$force · 窗口=$win（来源：${ContextWindow.sourceOf(model)}） · " +
                "模型：上轮 ${prevModel ?: "（无）"} → 本轮 ${model.ifEmpty { "（无）" }}" +
                (if (modelChanged) "（★ 变了）" else "") + " · " +
                "本轮 used=${lastPromptTokens} · 自动线=$autoAt（=窗口 $win − 预留 ${Prefs.compressReserveTokens}） · " +
                "保留预算=${Prefs.compressKeepTokens} token / ${Prefs.compressKeepTurns} 轮 · " +
                "轮数=${turns(all)}（自动轮线 ${Prefs.compressTriggerTurns}） · cut=$cut",
        )
        if (cut <= 0) {
            android.util.Log.w(
                "NephosCompress",
                "已越线/手动压但 cut=0（只有 1 轮 / 无 user）⇒ 真没东西可压，回落原样 ✓",
            )
            return null
        }
        cache[convId]?.let {
            if (it.upTo >= cut) {
                android.util.Log.i("NephosCompress", "命中缓存（upTo=${it.upTo} ≥ cut=$cut）⇒ 不重算 ✓")
                return it.text
            }
        }

        // ★ ② 失败冷却（2026-09-25 修）：刚压失败过 ⇒ 本次不重试，直接截断回落 ✓
        //   （不这么做的话：每越线一次就同步等一次 2~20s ✗ —— 功能反而变成“卡住”✗）
        //   ★ 手动压（force）不受冷却限制 ✓ —— 人要试就真试 ✓
        if (!force) {
            val until = failUntil[convId] ?: 0L
            if (until > System.currentTimeMillis()) {
                android.util.Log.w(
                    "NephosCompress",
                    "压缩失败冷却中（还剩 ${(until - System.currentTimeMillis()) / 1000}s）⇒ 不重试，直接回落截断 ✓",
                )
                return fallbackCut(all, cut, "压缩服务近期失败，冷却中")
            }
        }

        // ★★ 修③（2026-09-25）：端点解析**不再顺手写 last_used_<compress>** ✗
        //   旧行为：`Prefs.endpointFor(COMPRESS)` 一解析就 markUsed ⇒ 失败也记“用过”✗
        //   新行为：只有**摘要真生成成功**才 markUsed ✓
        val ep = compressEndpoint()
        val host = hostOf(ep?.baseUrl)
        if (ep == null) {
            android.util.Log.w(
                "NephosCompress",
                "压缩端点解析失败：压缩岗与主配置的 model 全空 ⇒ 压缩不可用，回落截断 ✓",
            )
            return fallbackCut(all, cut, "压缩不可用：model 全空（连主模型都没配）")
        }
        // ★ ① 顺手排查“2.0 秒 + 无 HTTP”：请求发出**之前**的几个空值，先摆进日志 ✓
        android.util.Log.i(
            "NephosCompress",
            "压缩端点：model=${ep.model} · host=$host" +
                " · base=${if (ep.baseUrl.isBlank()) "✗空" else "已配"}" +
                " · key=${if (ep.apiKey.isBlank()) "✗空" else "已配"}" +
                "（岗位=${if (Prefs.modelOverride(ModelRole.COMPRESS).isNotBlank()) "压缩" else "回落主模型"}）",
        )

        val old = all.take(cut)
        val chunks = old.chunked(CHUNK).takeLast(MAX_CHUNKS)   // ★ 病态长也只压最近这几块 ✓
        val t0 = System.currentTimeMillis()
        if (ep.baseUrl.isBlank()) {
            val res = ChunkResult(
                null,
                "baseUrl 为空（请求未发出：压缩岗与主配置的 base 都没配）",
                false,
                0L,
            )
            logChunkFail(1, chunks.size, ep.model, host, chunks.firstOrNull().orEmpty(), res)
            failUntil[convId] = System.currentTimeMillis() + FAIL_COOLDOWN_MS
            return fallbackCut(all, cut, "第 1 块失败：" + res.error)
        }
        val parts = ArrayList<String>()
        var lastMeta = ""
        for ((i, ch) in chunks.withIndex()) {
            val res = compressChunk(ep, ch)
            val got = res.text
            if (got == null) {
                logChunkFail(i + 1, chunks.size, ep.model, host, ch, res)
                failUntil[convId] = System.currentTimeMillis() + FAIL_COOLDOWN_MS
                return fallbackCut(all, cut, "第 ${i + 1} 块失败：" + res.error)
            }
            parts += got
            lastMeta = "末块 finish_reason=${res.finishReason.ifEmpty { "（无）" }} · usage=${res.usage}"
        }
        val text = (if (parts.size == 1) parts[0] else parts.joinToString("\n\n---\n\n"))
        cache[convId] = Cached(cut, text)
        failUntil.remove(convId)
        // ★★ 修③：只有**真压出摘要**了，才算“压缩岗用上了” ✓（旧：解析即写 ✗）
        Prefs.markUsed(ModelRole.COMPRESS, ep.model)
        // ★★ r278（P1）：记一笔**只读台账**（压缩历史页用）—— 成功才记（✗ 失败不记）
        runCatching { top.nephari.data.CompressLedger.record(convId, turns(all), text.length, ep.model, force) }
        // ★ 轻提醒之②：自动压缩发生了，得告诉人一声（不然又是“静默改变模型看到的东西” ✗）
        lastAutoNote = "🗜 已自动压缩长历史：更早的已折叠成摘要，保留最近 ${Prefs.compressKeepTurns} 轮原文"
        android.util.Log.i(
            "NephosCompress",
            "压缩 ✓ ${old.size} 条 / ${chunks.size} 块 → ${text.length} 字" +
                "（${System.currentTimeMillis() - t0}ms，用 ${ep.model}）" +
                (if (lastMeta.isEmpty()) "" else " · $lastMeta"),
        )
        return text
    }

    /** 会话删了/换了 ⇒ 别让缓存攒着 ✓ */
    fun forget(convId: Long) { cache.remove(convId); failUntil.remove(convId); lastModelFor.remove(convId) }
}
