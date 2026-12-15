package top.nephari.data

/**
 * ★★ 2026-12-05：**会话级检索的索引层**（纯逻辑，不碰库）。
 *
 * 为什么要单拎出来：
 *   · 库里的 SQL 只能"把候选捞出来"，真正的合并/排序/截片段全在这里 ——
 *     而单测环境没有 Android/SQLite（本仓库只有 JUnit + org.json），
 *     逻辑放这儿才测得到；放 Repo 里就只能靠真机试。
 *
 * 口径（与记忆那套「索引留着、全文按需拉」一致）：
 *   · 一条会话**只出一条命中**（同一会话的三十条正文命中没用，还占上下文）；
 *   · 标题命中与正文命中同时存在 ⇒ 合成一条，来源标 `title+body`，片段用正文的（更具体）；
 *   · 排序按会话的 `updatedAt` 降序 —— 最近聊过的先看。
 */
data class SessionHit(
    val convId: Long,
    val title: String,
    val updatedAt: Long,
    /** `title` / `body` / `title+body` */
    val source: String,
    val snippet: String,
    /**
     * ★★ 2026-12-05：这条会话属于哪个人格（**只在跨人格搜索时才有值**）。
     *   默认隔离搜索时留空 —— 都是自己的，标了反而噪音。
     */
    val persona: String = "",
)

object HistoryIndex {

    /**
     * ★★ 2026-12-05：FTS5 查询的两个纯函数（单测直接打）。
     *
     * · [ftsEligible]：trigram 至少要 **3 个非空白字符**（中文按字符算）；短词走 LIKE。
     * · [ftsPhrase]：把用户输入包成 FTS 短语（内部双引号加倍）—— ✗ 不拼裸输入，
     *   否则 `-` / `:` / `OR` 这类词法会被当成语法。
     */
    fun ftsEligible(q: String): Boolean = q.filterNot { it.isWhitespace() }.length >= 3

    fun ftsPhrase(q: String): String = "\"" + q.replace("\"", "\"\"") + "\""

    /** 片段优先级（数字大 = 更该当片段展示）：小结 > 正文 > 标签 > 标题 */
    private val RANK = mapOf("title" to 1, "tag" to 2, "body" to 3, "summary" to 4)

    /** `source` 的拼接顺序（固定，不跟命中先后跑） */
    private val ORDER = listOf("title", "tag", "summary", "body")

    /**
     * 标签命中：**按词**比，双向包含。
     *   · 标签是短词（"key,排障"），用户搜的是一句（"key 回落"）⇒ 要求整串相等永远不命中；
     *   · 所以只要某个标签词（≥2 字）出现在 query 里、或 query 出现在它里，就算命中。
     *   ✗ 不做单字匹配（"a" 会被任何含 a 的 query 拉出来）。
     */
    fun tagMatches(tags: String, query: String): Boolean {
        val q = query.trim()
        if (q.isEmpty()) return false
        return tags.split(',', '，').map { it.trim() }.any { t ->
            t.length >= 2 && (t.contains(q, ignoreCase = true) || q.contains(t, ignoreCase = true))
        }
    }

    /** 片段：关键词前后各 [around] 字；找不到关键词就截前 [plain] 字（✗ 不编内容） */
    fun snippet(text: String, query: String, around: Int = 40, plain: Int = 80): String {
        val t = text.replace('\n', ' ').replace('\r', ' ').trim()
        if (t.isEmpty()) return ""
        val i = t.indexOf(query, ignoreCase = true)
        if (i < 0 || query.isEmpty()) return t.take(plain)
        val s = (i - around).coerceAtLeast(0)
        val e = (i + query.length + around).coerceAtMost(t.length)
        return (if (s > 0) "…" else "") + t.substring(s, e) + (if (e < t.length) "…" else "")
    }

    /**
     * 合并「标题 / 标签 / 小结 / 正文」四路命中 → 扁平、去重、按时间降序。
     *
     * 片段优先级：**小结 > 正文 > 标签 > 标题**（越靠前越“概括”，模型先看的应该是它）；
     * `source` 记下全部命中种类（按 `title`/`tag`/`summary`/`body` 固定顺序拼）。
     *
     * @param convs       **已按权限过滤好**的会话（Repo 负责，这里不再判权限）——标签直接从它的 `tags` 看
     * @param bodyHits    convId → 命中的正文（SQL 已按 id DESC ⇒ 传入顺序即“最近的在前”）
     * @param summaryHits convId → 命中的小结正文
     * @param personaName convId → 人格名（**跨人格搜索时**才需要；默认隔离搜索传空 lambda 即可）
     */
    fun compose(
        query: String,
        convs: List<Conversation>,
        bodyHits: List<Pair<Long, String>>,
        limit: Int = 5,
        personaName: (Long) -> String = { "" },
        summaryHits: List<Pair<Long, String>> = emptyList(),
    ): List<SessionHit> {
        val q = query.trim()
        if (q.isEmpty() || limit <= 0) return emptyList()
        val byId = convs.associateBy { it.id }
        // 每个会话：命中了哪几种 + 当前最佳片段
        val kinds = LinkedHashMap<Long, MutableSet<String>>()
        val best = HashMap<Long, Pair<String, String>>()   // kind → snippet

        fun hit(convId: Long, kind: String, text: String) {
            if (byId[convId] == null) return
            val snip = snippet(text, q)
            if (snip.isEmpty()) return
            kinds.getOrPut(convId) { LinkedHashSet() } += kind
            val cur = best[convId]
            // 片段优先级：小结 > 正文 > 标签 > 标题
            if (cur == null || RANK.getValue(kind) > RANK.getValue(cur.first)) {
                best[convId] = kind to snip
            }
        }

        convs.filter { it.title.contains(q, ignoreCase = true) }.distinctBy { it.id }
            .forEach { c -> hit(c.id, "title", c.title) }
        convs.filter { tagMatches(it.tags, q) }.distinctBy { it.id }
            .forEach { c -> hit(c.id, "tag", c.tags) }
        summaryHits.forEach { (id, text) -> hit(id, "summary", text) }
        // 同一会话的正文命中只取**第一条**（SQL 已按 id DESC ⇒ 最近那次），后面的不再覆盖
        bodyHits.forEach { (id, text) -> if (kinds[id]?.contains("body") != true) hit(id, "body", text) }

        return kinds.keys.mapNotNull { id ->
            val c = byId[id] ?: return@mapNotNull null
            val snip = best[id] ?: return@mapNotNull null
            SessionHit(
                convId = id,
                title = c.title,
                updatedAt = c.updatedAt,
                source = ORDER.filter { it in kinds.getValue(id) }.joinToString("+"),
                snippet = snip.second,
                persona = personaName(id),
            )
        }.sortedByDescending { it.updatedAt }.take(limit)
    }

    /** 模型看的索引行（紧凑、可扫读）—— 时间按本地时区，只到分钟 */
    fun line(hit: SessionHit, now: Long = System.currentTimeMillis()): String {
        val whenText = runCatching {
            val f = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
            f.format(java.util.Date(hit.updatedAt))
        }.getOrDefault("")
        val src = hit.source.split("+").joinToString("+") { k ->
            when (k) {
                "title" -> "标题"
                "tag" -> "标签"
                "summary" -> "小结"
                "body" -> "正文"
                else -> k
            }
        }
        // ★ 跨人格搜索才标「来自谁」——默认隔离搜索时 persona 为空，不添噪音
        val who = if (hit.persona.isNotBlank()) " · 来自「${hit.persona}」" else ""
        return "- [会话 ${hit.convId}] 「${hit.title}」· $whenText · 命中：$src$who\n  ${hit.snippet}"
    }
}
