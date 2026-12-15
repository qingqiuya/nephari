package top.nephari.data

import android.content.ContentValues
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * ★★ r237（乙-48 · A6）：**世界书（World Info / 设定集）**。
 *
 * 设计口径（父会话定 · 现状核对后落地）：
 *   · **条目模型**：关键词（主 ＋ 可选次）· 内容 · ★ 注入位置（系统提示**前 / 后**）· 优先级 · 启用开关 · 备注
 *   · **触发**：聊天时按**最近消息**做关键词匹配 —— ★ **大小写不敏感为默认**；可选「正则」（★ UI 明示）；
 *       命中才注入 ✓。匹配范围/深度：每条的 `scan_depth`（默认 4 条），**只看 user + assistant**（✗ 不含 system）；
 *       主关键词任一命中 ∧（填了次关键词则）次关键词至少一个命中 ⇒ **AND**
 *   · **多本管理与挂载**：多本世界书；每本可挂【全局 / 指定人格 / 指定会话】—— ★ **组合**（三者可叠加），
 *       任一命中即在本会话生效
 *   · **导入导出**：★ 优先兼容 **SillyTavern World Info JSON**（✗ 不改旧的大包格式 ✗）
 *   · **可观测**：聊天里能看出"本次注入了哪几条 ＋ 每条多少字/token"（✗ 不许偷偷注入）
 *   · **与记忆（r218 口径）不冲突**：世界书 = **静态设定**（进/贴系统提示 = **稳定前缀**）·
 *       记忆 = **动态检索**（挂 user 消息）。注入顺序：**先世界书（system）后记忆（user）**；
 *       两边**各走各的预算**（世界书 ≤ [WORLD_MAX_TOKENS]，记忆见 MemoryStore 三层常量）⇒ 不打架、不超预算 ✓
 *
 * 持久化：全部落 `worldbooks` / `world_entries` 表（✗ 无内存态）⇒ 杀进程重启仍在 ✓；随备份走（`worldBooks` 键）。
 */
object WorldInfoRepo {

    private var helper: NephariDb? = null
    fun init(ctx: Context) { if (helper == null) helper = NephariDb(ctx) }
    private fun db() = helper!!.writableDatabase

    // ─────────────────────── 预算（★ 与记忆分离；单位 = estimateTokens 的近似 token） ───────────────────────

    /** ★ 世界书总预算：所有命中条目注入文本之和的上限（✗ 超了就按优先级截） */
    const val WORLD_MAX_TOKENS = 800

    /** ★ 单条注入定长（同记忆口径：库里全文一个字不删，只在注入时截断） */
    const val WORLD_PER_ENTRY_TOKENS = 200

    /** ★ 触发扫描默认深度（最近几条消息） */
    const val DEFAULT_SCAN_DEPTH = 4

    const val POS_BEFORE = "before"
    const val POS_AFTER = "after"
    /**
     * ★★ 2026-12-05：**对话中（按深度插入）** —— 不只放 system，也可以插进对话里。
     *   语义同 SillyTavern 的 at-depth：在第 N 条（从末尾数）之前插入一条 user 消息。
     *   ★ 深度只对这一种位置有意义；其余位置忽略它。
     */
    const val POS_DEPTH = "depth"
    /** 深度允许范围（1 = 紧贴当前这轮之前；太深没意义，也太费 token） */
    const val DEPTH_MIN = 1
    const val DEPTH_MAX = 50

    // ─────────────────────── 模型 ───────────────────────

    /** 世界书「本」 */
    data class Book(
        val id: Long,
        val name: String,
        val description: String,
        val enabled: Boolean,
        val mountGlobal: Boolean,
        val mountPersonas: List<Long>,
        val mountConvs: List<Long>,
        val sortIndex: Int,
        val createdAt: Long,
        val updatedAt: Long,
    ) {
        /** 挂载描述（UI / 台账用；如实） */
        fun mountLine(): String {
            val parts = mutableListOf<String>()
            if (mountGlobal) parts += "全局"
            if (mountPersonas.isNotEmpty()) parts += "人格 ${mountPersonas.size} 个"
            if (mountConvs.isNotEmpty()) parts += "会话 ${mountConvs.size} 个"
            return if (parts.isEmpty()) "未挂载" else parts.joinToString(" + ")
        }
    }

    /** 世界书「条目」 */
    data class Entry(
        val id: Long,
        val bookId: Long,
        val name: String,
        val keywords: List<String>,
        val secondaryKeywords: List<String>,
        val content: String,
        val position: String,
        val priority: Int,
        val enabled: Boolean,
        val useRegex: Boolean,
        val caseSensitive: Boolean,
        val scanDepth: Int,
        val constantActive: Boolean,
        val sortIndex: Int,
        val createdAt: Long,
        val updatedAt: Long,
        /** ★★ 2026-12-05：仅 [POS_DEPTH] 用；其余位置恒 0 */
        val injectDepth: Int = 0,
    ) {
        fun posLabel() = when (position) {
            POS_BEFORE -> "系统提示前"
            POS_DEPTH -> "对话中（第 ${injectDepth.coerceAtLeast(1)} 条之前）"
            else -> "系统提示后"
        }
    }

    /** 本次注入的命中条目（可观测用） */
    data class Hit(
        val bookId: Long,
        val bookName: String,
        val entryId: Long,
        val entryName: String,
        val position: String,
        val chars: Int,
        val tokens: Int,
        val truncated: Boolean,
    )

    /** 注入结果（系统提示前/后两段 ＋ 命中清单 ＋ 记账） */
    data class Injection(
        val before: String,
        val after: String,
        val hits: List<Hit>,
        val tokens: Int,
        /** ★★ 2026-12-05：对话中插入块（深度 → 文本）；按深度**从大到小**排好，调用方按顺序插 */
        val depthBlocks: List<Pair<Int, String>> = emptyList(),
    ) {
        val empty: Boolean get() = hits.isEmpty()

        /** ★ 可观测一行（聊天里显示"本次注入了哪几条 ＋ 每条多少字/token"） */
        fun line(): String {
            if (hits.isEmpty()) return "世界书：未命中（0 条）"
            val byBook = hits.groupBy { it.bookName }
            val detail = byBook.entries.joinToString(" · ") { (b, hs) ->
                "《$b》" + hs.joinToString("、") { "${it.entryName}(${it.chars}字/${it.tokens}t${if (it.truncated) "·截" else ""})" }
            }
            return "世界书：命中 ${hits.size} 条 · $tokens/$WORLD_MAX_TOKENS token ｜ $detail"
        }
    }

    // ─────────────────────── 本 CRUD ───────────────────────

    fun books(): List<Book> {
        val out = mutableListOf<Book>()
        db().rawQuery(
            "SELECT id,name,description,enabled,mount_global,mount_personas,mount_convs,sort_index," +
                "created_at,updated_at FROM worldbooks ORDER BY sort_index ASC, id ASC",
            null,
        ).use { r ->
            while (r.moveToNext()) {
                out += Book(
                    r.getLong(0), r.getString(1) ?: "", r.getString(2) ?: "", r.getInt(3) != 0,
                    r.getInt(4) != 0, idList(r.getString(5)), idList(r.getString(6)),
                    r.getInt(7), r.getLong(8), r.getLong(9),
                )
            }
        }
        return out
    }

    fun book(id: Long): Book? = books().firstOrNull { it.id == id }

    fun bookCount(): Int = db().rawQuery("SELECT COUNT(*) FROM worldbooks", null)
        .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun entryCount(bookId: Long): Int = db().rawQuery(
        "SELECT COUNT(*) FROM world_entries WHERE book_id=?", arrayOf(bookId.toString()),
    ).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    private fun nextSortBook(): Int = db().rawQuery("SELECT IFNULL(MAX(sort_index),0)+1 FROM worldbooks", null)
        .use { if (it.moveToFirst()) it.getInt(0) else 1 }

    fun createBook(
        name: String,
        description: String = "",
        enabled: Boolean = true,
        mountGlobal: Boolean = false,
        mountPersonas: List<Long> = emptyList(),
        mountConvs: List<Long> = emptyList(),
    ): Long {
        val now = System.currentTimeMillis()
        return db().insert("worldbooks", null, ContentValues().apply {
            put("name", name.trim().ifBlank { "未命名世界书" })
            put("description", description.trim())
            put("enabled", if (enabled) 1 else 0)
            put("mount_global", if (mountGlobal) 1 else 0)
            put("mount_personas", idListToString(mountPersonas))
            put("mount_convs", idListToString(mountConvs))
            put("sort_index", nextSortBook())
            put("created_at", now)
            put("updated_at", now)
        })
    }

    fun updateBook(
        id: Long,
        name: String,
        description: String,
        enabled: Boolean,
        mountGlobal: Boolean,
        mountPersonas: List<Long>,
        mountConvs: List<Long>,
    ): Int = db().update("worldbooks", ContentValues().apply {
        put("name", name.trim().ifBlank { "未命名世界书" })
        put("description", description.trim())
        put("enabled", if (enabled) 1 else 0)
        put("mount_global", if (mountGlobal) 1 else 0)
        put("mount_personas", idListToString(mountPersonas))
        put("mount_convs", idListToString(mountConvs))
        put("updated_at", System.currentTimeMillis())
    }, "id=?", arrayOf(id.toString()))

    fun setBookEnabled(id: Long, on: Boolean): Int = db().update(
        "worldbooks",
        ContentValues().apply { put("enabled", if (on) 1 else 0); put("updated_at", System.currentTimeMillis()) },
        "id=?", arrayOf(id.toString()),
    )

    /** 删除一本（连同它所有条目 ⇒ ✗ 不留孤儿） */
    fun deleteBook(id: Long): Int {
        db().delete("world_entries", "book_id=?", arrayOf(id.toString()))
        return db().delete("worldbooks", "id=?", arrayOf(id.toString()))
    }

    // ─────────────────────── 条目 CRUD ───────────────────────

    fun entries(bookId: Long): List<Entry> = entriesOf(listOf(bookId))

    private fun entriesOf(bookIds: List<Long>): List<Entry> {
        if (bookIds.isEmpty()) return emptyList()
        val out = mutableListOf<Entry>()
        val inClause = bookIds.joinToString(",") { "?" }
        db().rawQuery(
            "SELECT id,book_id,name,keywords,secondary_keywords,content,position,priority,enabled," +
                "use_regex,case_sensitive,scan_depth,constant_active,sort_index,created_at,updated_at," +
                "inject_depth " +
                "FROM world_entries WHERE book_id IN ($inClause) ORDER BY sort_index ASC, id ASC",
            bookIds.map { it.toString() }.toTypedArray(),
        ).use { r ->
            while (r.moveToNext()) {
                out += Entry(
                    r.getLong(0), r.getLong(1), r.getString(2) ?: "",
                    kwList(r.getString(3)), kwList(r.getString(4)), r.getString(5) ?: "",
                    r.getString(6) ?: POS_AFTER, r.getInt(7), r.getInt(8) != 0,
                    r.getInt(9) != 0, r.getInt(10) != 0, r.getInt(11), r.getInt(12) != 0,
                    r.getInt(13), r.getLong(14), r.getLong(15), r.getInt(16),
                )
            }
        }
        return out
    }

    private fun nextSortEntry(bookId: Long): Int = db().rawQuery(
        "SELECT IFNULL(MAX(sort_index),0)+1 FROM world_entries WHERE book_id=?", arrayOf(bookId.toString()),
    ).use { if (it.moveToFirst()) it.getInt(0) else 1 }

    /**
     * ★★ 2026-12-06：**条目种子** —— 只描述「这条该建成什么样」，id / 时间戳 / 排序由库自己定。
     *   给 [replaceEntries] 用（角色卡整本导入时一次交一批，✗ 不逐条 new Entry）。
     */
    data class EntrySeed(
        val name: String,
        val keywords: List<String>,
        val secondaryKeywords: List<String> = emptyList(),
        val content: String = "",
        val position: String = POS_AFTER,
        val priority: Int = 100,
        val enabled: Boolean = true,
        val useRegex: Boolean = false,
        val caseSensitive: Boolean = false,
        val scanDepth: Int = DEFAULT_SCAN_DEPTH,
        val constantActive: Boolean = false,
        val injectDepth: Int = 0,
    )

    fun createEntry(
        bookId: Long,
        name: String,
        keywords: List<String>,
        secondaryKeywords: List<String> = emptyList(),
        content: String = "",
        position: String = POS_AFTER,
        priority: Int = 100,
        enabled: Boolean = true,
        useRegex: Boolean = false,
        caseSensitive: Boolean = false,
        scanDepth: Int = DEFAULT_SCAN_DEPTH,
        constantActive: Boolean = false,
        injectDepth: Int = 0,
    ): Long {
        val now = System.currentTimeMillis()
        return db().insert("world_entries", null, ContentValues().apply {
            put("book_id", bookId)
            put("name", name.trim())
            put("keywords", kwListToString(keywords))
            put("secondary_keywords", kwListToString(secondaryKeywords))
            put("content", content)
            put("position", normPos(position))
            put("priority", priority)
            put("enabled", if (enabled) 1 else 0)
            put("use_regex", if (useRegex) 1 else 0)
            put("case_sensitive", if (caseSensitive) 1 else 0)
            put("scan_depth", scanDepth.coerceIn(1, 64))
            put("constant_active", if (constantActive) 1 else 0)
            put("inject_depth", if (normPos(position) == POS_DEPTH) injectDepth.coerceIn(DEPTH_MIN, DEPTH_MAX) else 0)
            put("sort_index", nextSortEntry(bookId))
            put("created_at", now)
            put("updated_at", now)
        })
    }

    fun updateEntry(
        id: Long,
        name: String,
        keywords: List<String>,
        secondaryKeywords: List<String>,
        content: String,
        position: String,
        priority: Int,
        enabled: Boolean,
        useRegex: Boolean,
        caseSensitive: Boolean,
        scanDepth: Int,
        constantActive: Boolean,
        injectDepth: Int = 0,
    ): Int = db().update("world_entries", ContentValues().apply {
        put("name", name.trim())
        put("keywords", kwListToString(keywords))
        put("secondary_keywords", kwListToString(secondaryKeywords))
        put("content", content)
        put("position", normPos(position))
        put("priority", priority)
        put("enabled", if (enabled) 1 else 0)
        put("use_regex", if (useRegex) 1 else 0)
        put("case_sensitive", if (caseSensitive) 1 else 0)
        put("scan_depth", scanDepth.coerceIn(1, 64))
        put("constant_active", if (constantActive) 1 else 0)
        put("inject_depth", if (normPos(position) == POS_DEPTH) injectDepth.coerceIn(DEPTH_MIN, DEPTH_MAX) else 0)
        put("updated_at", System.currentTimeMillis())
    }, "id=?", arrayOf(id.toString()))

    fun deleteEntry(id: Long): Int = db().delete("world_entries", "id=?", arrayOf(id.toString()))

    /**
     * ★★ 2026-12-06：**整本条目先清后重建**（书本身不动：id / 名字 / 挂载全保留）⇒ 返回建了几条。
     *   同一张角色卡重导时靠它保持幂等 —— ✗ 不会把条目叠成两份。
     *   全程一个事务：清到一半出错就整批回滚，不留半本书。
     */
    internal fun replaceEntries(bookId: Long, seeds: List<EntrySeed>): Int {
        val d = db()
        d.beginTransaction()
        try {
            d.delete("world_entries", "book_id=?", arrayOf(bookId.toString()))
            seeds.forEach { s ->
                createEntry(
                    bookId = bookId, name = s.name, keywords = s.keywords,
                    secondaryKeywords = s.secondaryKeywords, content = s.content,
                    position = s.position, priority = s.priority, enabled = s.enabled,
                    useRegex = s.useRegex, caseSensitive = s.caseSensitive,
                    scanDepth = s.scanDepth, constantActive = s.constantActive,
                    injectDepth = s.injectDepth,
                )
            }
            d.setTransactionSuccessful()
        } finally {
            d.endTransaction()
        }
        return seeds.size
    }

    /** 测试收尾：删掉名字里含 marker 的本（条目随本走） */
    fun clearByMarker(marker: String): Pair<Int, Int> {
        var books = 0
        var ents = 0
        books().filter { it.name.contains(marker) }.forEach {
            ents += entryCount(it.id); books += deleteBook(it.id)
        }
        return books to ents
    }

    // ─────────────────────── 挂载 ───────────────────────

    /** 本会话生效的本（启用 ∧（全局 ∨ 人格命中 ∨ 会话命中）） */
    fun activeBooks(personaId: Long, convId: Long): List<Book> =
        books().filter { b ->
            b.enabled && (b.mountGlobal || (personaId > 0 && b.mountPersonas.contains(personaId)) ||
                (convId > 0 && b.mountConvs.contains(convId)))
        }

    /** 一行状态（设置页副标题 / 钩子） */
    fun line(): String {
        val bs = books()
        if (bs.isEmpty()) return "未建（可导入 SillyTavern 世界书 JSON）"
        val on = bs.count { it.enabled }
        val mounted = bs.count { it.mountGlobal || it.mountPersonas.isNotEmpty() || it.mountConvs.isNotEmpty() }
        val ents = bs.sumOf { entryCount(it.id) }
        return "${bs.size} 本 · 启用 $on · 已挂载 $mounted · 条目 $ents"
    }

    // ─────────────────────── ★ 触发 + 注入 ───────────────────────

    /**
     * 按「最近消息」做关键词匹配 ⇒ 注入清单（★ 核心）。
     *
     * @param personaId 当前人格（挂载判定）
     * @param convId    当前会话（挂载判定）
     * @param recent    近期消息（role/content）；**只看 user + assistant**（✗ 不含 system）
     * @return 前/后两段注入文本 ＋ 命中清单 ＋ token 记账
     */
    fun buildInjection(personaId: Long, convId: Long, recent: List<Pair<String, String>>): Injection {
        val books = activeBooks(personaId, convId)
        if (books.isEmpty()) return Injection("", "", emptyList(), 0)
        val nonSystem = recent.filter { it.first == "user" || it.first == "assistant" }
        val hits = mutableListOf<Pair<Book, Entry>>()
        val seen = HashSet<Long>()
        for (b in books) {
            for (e in entries(b.id)) {
                if (!e.enabled || e.id in seen) continue
                if (!triggered(e, nonSystem)) continue
                seen += e.id
                hits += b to e
            }
        }
        if (hits.isEmpty()) return Injection("", "", emptyList(), 0)
        // ★ 优先级**大者先注入**；同优先级按 (bookId, entryId) 稳定（✗ 不用易变键 ⇒ 不抖）
        val ordered = hits.sortedWith(
            compareByDescending<Pair<Book, Entry>> { it.second.priority }
                .thenBy { it.first.id }.thenBy { it.second.id },
        )
        // ★ 预算：累计到 [WORLD_MAX_TOKENS] 为止；单条走定长截断
        val before = StringBuilder()
        val after = StringBuilder()
        val depthBlocks = LinkedHashMap<Int, StringBuilder>()
        val outHits = mutableListOf<Hit>()
        var tokens = 0
        for ((b, e) in ordered) {
            val full = e.content.trim()
            if (full.isEmpty()) continue
            val t = estimateTokens(full)
            val capped = t > WORLD_PER_ENTRY_TOKENS
            val text = if (capped) brief(full, WORLD_PER_ENTRY_TOKENS) else full
            val tk = estimateTokens(text)
            if (tokens + tk > WORLD_MAX_TOKENS) {
                // ★ 超预算：本条不注（✗ 不硬塞）；记账里也如实体现"未注"
                continue
            }
            val block = "【世界书·${b.name}】${if (e.name.isNotBlank()) e.name else "条目"}\n$text\n"
            when (e.position) {
                POS_BEFORE -> before.append(block)
                POS_DEPTH -> {
                    val d = e.injectDepth.coerceIn(DEPTH_MIN, DEPTH_MAX)
                    depthBlocks.getOrPut(d) { StringBuilder() }.append(block)
                }
                else -> after.append(block)
            }
            outHits += Hit(b.id, b.name, e.id, e.name.ifBlank { "条目" }, e.position, text.length, tk, capped)
            tokens += tk
        }
        // 深度插入顺序：**深的先插**（插进更靠前的位置，后面浅的不会把它的下标推走）
        val depthList = depthBlocks.entries.sortedByDescending { it.key }
            .map { it.key to it.value.toString() }
        return Injection(before.toString(), after.toString(), outHits, tokens, depthList)
    }

    /** 单条是否触发（口径见类注释） */
    fun triggered(e: Entry, nonSystem: List<Pair<String, String>>): Boolean {
        if (!e.enabled) return false
        if (e.constantActive) return true
        if (e.keywords.isEmpty()) return false
        val ctx = nonSystem.takeLast(e.scanDepth.coerceAtLeast(1)).joinToString("\n") { it.second }
        if (ctx.isBlank()) return false
        if (!e.keywords.any { matchOne(it, ctx, e.useRegex, e.caseSensitive) }) return false
        if (e.secondaryKeywords.isNotEmpty() &&
            !e.secondaryKeywords.any { matchOne(it, ctx, e.useRegex, e.caseSensitive) }
        ) return false
        return true
    }

    /**
     * 单关键词是否命中一段文本（★★ 2026-12-05：由 private 放开成本包可见 ⇒
     * 编辑页的「测试沙盒」直接用**这一套**判定，✗ 不另写一份对不上的匹配逻辑）。
     */
    fun matchOne(kw: String, ctx: String, useRegex: Boolean, caseSensitive: Boolean): Boolean {
        val k = kw.trim()
        if (k.isEmpty()) return false
        return if (useRegex) {
            runCatching {
                val opts = if (caseSensitive) emptySet() else setOf(RegexOption.IGNORE_CASE)
                Regex(k, opts).containsMatchIn(ctx)
            }.getOrDefault(false)
        } else {
            ctx.contains(k, ignoreCase = !caseSensitive)
        }
    }

    /** 触发诊断（给钩子 / 台账用：报每条的命中态，✗ 不参预算） */
    fun triggerReport(personaId: Long, convId: Long, recent: List<Pair<String, String>>): JSONArray {
        val arr = JSONArray()
        val nonSystem = recent.filter { it.first == "user" || it.first == "assistant" }
        for (b in activeBooks(personaId, convId)) {
            for (e in entries(b.id)) {
                arr.put(JSONObject().apply {
                    put("book", b.name); put("entry", e.name)
                    put("enabled", e.enabled); put("position", e.position)
                    put("priority", e.priority); put("keywords", JSONArray(e.keywords))
                    put("secondary", JSONArray(e.secondaryKeywords))
                    put("hit", enabledAndTriggered(e, nonSystem))
                })
            }
        }
        return arr
    }

    private fun enabledAndTriggered(e: Entry, nonSystem: List<Pair<String, String>>): Boolean =
        e.enabled && triggered(e, nonSystem)

    // ─────────────────────── ★ 导入 / 导出（SillyTavern World Info JSON） ───────────────────────

    /**
     * 导出为 **SillyTavern World Info JSON**（★ 兼容目标；额外带 `name`/`use_regex` ⇒ 往返不丢信息）。
     * 位置映射：before → `position=0`（Before System Prompt）· after → `position=1`（After System Prompt）。
     */
    fun exportSt(book: Book): String {
        val entries = JSONObject()
        entries(book.id).forEachIndexed { i, e ->
            entries.put(i.toString(), JSONObject().apply {
                put("uid", i)
                put("key", JSONArray(e.keywords))
                put("keysecondary", JSONArray(e.secondaryKeywords))
                put("comment", e.name)
                put("content", e.content)
                put("constant", e.constantActive)
                put("selective", e.secondaryKeywords.isNotEmpty())
                put("selectiveLogic", 0)                 // 0 = AND any（与我们的口径一致）
                put("position", if (e.position == POS_BEFORE) 0 else 1)
                put("order", e.priority)
                put("disable", !e.enabled)
                put("depth", e.scanDepth)
                put("scan_depth", e.scanDepth)
                put("case_sensitive", e.caseSensitive)
                put("use_regex", e.useRegex)
                put("addMemo", true)
                put("probability", 100)
            })
        }
        return JSONObject().apply {
            put("name", book.name)
            put("description", book.description)
            put("entries", entries)
        }.toString(2)
    }

    /**
     * 从 **SillyTavern World Info JSON** 导入 ⇒ 建一本新书（＋条目）⇒ 返回新书 id。
     * 兼容三种形态：① 有 `entries` 对象（ST 标准）② `entries` 是数组 ③ 根对象本身就是条目映射。
     * @throws IllegalArgumentException 解析不出来时（✗ 不静默吞）
     */
    fun importSt(json: String, nameHint: String = ""): Long {
        val root = runCatching { JSONObject(json) }.getOrNull()
            ?: throw IllegalArgumentException("不是合法 JSON（✗ 无法导入）")
        val entriesObj: JSONObject = root.optJSONObject("entries") ?: run {
            // ③ 根对象本身就是条目映射（有些导出没有外层 entries）
            if (root.keys().asSequence().all { it.toIntOrNull() != null }) root else JSONObject()
        }
        val entriesArr: JSONArray? = root.optJSONArray("entries")
        val name = root.optString("name").ifBlank { nameHint }.ifBlank { "导入的世界书" }
        val bookId = createBook(name = name, description = root.optString("description"), enabled = true)

        val list = mutableListOf<JSONObject>()
        if (entriesArr != null) {
            for (i in 0 until entriesArr.length()) entriesArr.optJSONObject(i)?.let { list += it }
        } else {
            entriesObj.keys().asSequence().forEach { k -> entriesObj.optJSONObject(k)?.let { list += it } }
        }
        if (list.isEmpty()) {
            // 一本空书也能接受，但如实：把空书删掉，明确报错更好
            deleteBook(bookId)
            throw IllegalArgumentException("没解析到任何条目（entries 为空）")
        }
        list.forEach { o ->
            val keys = strList(o.opt("key"))
            val sec = strList(o.opt("keysecondary"))
            val content = o.optString("content")
            // ST: disable=true 表示停用；兼容端也读这个字段
            val enabled = !o.optBoolean("disable", false)
            createEntry(
                bookId = bookId,
                name = o.optString("comment").ifBlank { keys.firstOrNull().orEmpty() },
                keywords = keys,
                secondaryKeywords = sec,
                content = content,
                position = mapStPosition(o.optInt("position", 1)),
                priority = o.optInt("order", 100),
                enabled = enabled,
                useRegex = o.optBoolean("use_regex", false),
                caseSensitive = o.optBoolean("case_sensitive", false),
                scanDepth = o.optInt("scan_depth", o.optInt("scanDepth", DEFAULT_SCAN_DEPTH)),
                constantActive = o.optBoolean("constant", false),
            )
        }
        return bookId
    }

    /** ST 位置码 → 我们的前/后（★ 只支持前后两档，其余按 after 兜底并如实） */
    private fun mapStPosition(p: Int): String = when (p) {
        0 -> POS_BEFORE
        else -> POS_AFTER
    }

    private fun strList(v: Any?): List<String> = when (v) {
        null, JSONObject.NULL -> emptyList()
        is JSONArray -> (0 until v.length()).mapNotNull { v.optString(it) }.filter { it.isNotBlank() }
        is String -> if (v.isBlank()) emptyList() else listOf(v)
        else -> emptyList()
    }

    // ─────────────────────── 备份（★ 加法式新键 worldBooks） ───────────────────────

    /** 备份导出：全部本 ＋ 各自条目（★ 含 id ⇒ 还原不漂移） */
    fun toJson(): JSONObject = JSONObject().apply {
        put("books", JSONArray().apply {
            books().forEach { b ->
                put(JSONObject().apply {
                    put("id", b.id); put("name", b.name); put("description", b.description)
                    put("enabled", b.enabled); put("mountGlobal", b.mountGlobal)
                    put("mountPersonas", JSONArray(b.mountPersonas)); put("mountConvs", JSONArray(b.mountConvs))
                    put("sortIndex", b.sortIndex); put("createdAt", b.createdAt); put("updatedAt", b.updatedAt)
                    put("entries", JSONArray().apply {
                        entries(b.id).forEach { e ->
                            put(JSONObject().apply {
                                put("id", e.id); put("name", e.name)
                                put("keywords", JSONArray(e.keywords)); put("secondaryKeywords", JSONArray(e.secondaryKeywords))
                                put("content", e.content); put("position", e.position); put("priority", e.priority)
                                put("enabled", e.enabled); put("useRegex", e.useRegex); put("caseSensitive", e.caseSensitive)
                                put("scanDepth", e.scanDepth); put("constantActive", e.constantActive)
                                put("sortIndex", e.sortIndex); put("createdAt", e.createdAt); put("updatedAt", e.updatedAt)
                            })
                        }
                    })
                })
            }
        })
    }

    /** 备份还原：整体替换（★ **显式写回原 id** —— 防 id 漂移，同 r236 教训） */
    fun replaceAll(o: JSONObject?) {
        db().delete("world_entries", null, null)
        db().delete("worldbooks", null, null)
        val arr = o?.optJSONArray("books") ?: return
        var maxBook = 0L
        var maxEntry = 0L
        for (i in 0 until arr.length()) {
            val b = arr.optJSONObject(i) ?: continue
            val bid = b.optLong("id", 0L)
            if (bid > maxBook) maxBook = bid
            db().insert("worldbooks", null, ContentValues().apply {
                if (bid > 0) put("id", bid)
                put("name", b.optString("name", "未命名世界书"))
                put("description", b.optString("description"))
                put("enabled", if (b.optBoolean("enabled", true)) 1 else 0)
                put("mount_global", if (b.optBoolean("mountGlobal", false)) 1 else 0)
                put("mount_personas", idListToString(longList(b.opt("mountPersonas"))))
                put("mount_convs", idListToString(longList(b.opt("mountConvs"))))
                put("sort_index", b.optInt("sortIndex", 0))
                put("created_at", b.optLong("createdAt", System.currentTimeMillis()))
                put("updated_at", b.optLong("updatedAt", System.currentTimeMillis()))
            })
            val es = b.optJSONArray("entries") ?: continue
            for (j in 0 until es.length()) {
                val e = es.optJSONObject(j) ?: continue
                val eid = e.optLong("id", 0L)
                if (eid > maxEntry) maxEntry = eid
                db().insert("world_entries", null, ContentValues().apply {
                    if (eid > 0) put("id", eid)
                    put("book_id", bid)
                    put("name", e.optString("name"))
                    put("keywords", kwListToString(strList(e.opt("keywords"))))
                    put("secondary_keywords", kwListToString(strList(e.opt("secondaryKeywords"))))
                    put("content", e.optString("content"))
                    put("position", normPos(e.optString("position", POS_AFTER)))
                    put("priority", e.optInt("priority", 100))
                    put("enabled", if (e.optBoolean("enabled", true)) 1 else 0)
                    put("use_regex", if (e.optBoolean("useRegex", false)) 1 else 0)
                    put("case_sensitive", if (e.optBoolean("caseSensitive", false)) 1 else 0)
                    put("scan_depth", e.optInt("scanDepth", DEFAULT_SCAN_DEPTH))
                    put("constant_active", if (e.optBoolean("constantActive", false)) 1 else 0)
                    put("sort_index", e.optInt("sortIndex", 0))
                    put("created_at", e.optLong("createdAt", System.currentTimeMillis()))
                    put("updated_at", e.optLong("updatedAt", System.currentTimeMillis()))
                })
            }
        }
        // ★ 自增计数器对齐到当前最大 id（✗ 不让下次新建跳到旧高位）
        runCatching {
            db().execSQL("DELETE FROM sqlite_sequence WHERE name IN ('worldbooks','world_entries')")
            if (maxBook > 0) db().execSQL("INSERT INTO sqlite_sequence(name,seq) VALUES('worldbooks',$maxBook)")
            if (maxEntry > 0) db().execSQL("INSERT INTO sqlite_sequence(name,seq) VALUES('world_entries',$maxEntry)")
        }
    }

    /** 备份还原前的清点（manifest 用） */
    fun describe(): String = line()

    // ─────────────────────── 内部小工具 ───────────────────────

    private fun normPos(p: String): String {
        val t = p.trim().lowercase()
        return when {
            t.startsWith("bef") -> POS_BEFORE
            t.startsWith("dep") || t == "chat" -> POS_DEPTH
            else -> POS_AFTER
        }
    }

    /** 关键词串（逗号 / 顿号 / 换行 / 分号分隔）→ 列表（去空、去重保序） */
    fun kwList(raw: String?): List<String> {
        if (raw.isNullOrBlank()) return emptyList()
        return raw.split(',', '，', '、', ';', '；', '\n').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
    }

    private fun kwListToString(list: List<String>): String =
        list.map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")

    private fun idList(raw: String?): List<Long> =
        if (raw.isNullOrBlank()) emptyList() else raw.split(',').mapNotNull { it.trim().toLongOrNull() }

    private fun idListToString(list: List<Long>): String =
        list.filter { it > 0 }.distinct().joinToString(",")

    private fun longList(v: Any?): List<Long> = when (v) {
        is JSONArray -> (0 until v.length()).mapNotNull { v.optLong(it).takeIf { x -> x > 0 } }
        else -> emptyList()
    }

    /** 近似 token（与 MemoryStore 同口径：CJK≈1 字 1 token，宁可高估） */
    fun estimateTokens(s: String): Int = runCatching { top.nephari.memory.MemoryStore.estimateTokens(s) }
        .getOrElse { s.length }

    /** 定长截断（同记忆 brief 口径） */
    fun brief(content: String, maxTokens: Int = WORLD_PER_ENTRY_TOKENS): String {
        if (estimateTokens(content) <= maxTokens) return content
        val cut = content.take(maxTokens)
        val sp = cut.lastIndexOfAny(charArrayOf('。', '；', '，', '.', ';', ',', '\n'))
        val head = if (sp > maxTokens / 2) cut.substring(0, sp + 1) else cut
        return head.trimEnd() + "…（全文 " + content.length + " 字，已截断）"
    }
}
