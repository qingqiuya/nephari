package top.nephari.data

import android.content.Context
import top.nephari.engine.Usage
import java.util.concurrent.Executors

/**
 * usage 记账（B1/B2 第一步 · 2026-09-25 作者）
 *
 * ★ 为什么要有它（`00-先读我`）：它是**缓存指标的唯一度量工具**。
 * ★ 口径（`58` §三①）：看「**本轮新增(全价)**」的**绝对量**，不拿命中率百分比当指标 ✗
 *   （命中率会随会话变长自动变好 ⇒ 不能跨会话/跨版本比）
 * ⇒ 本表**逐条调用**落库；聚合（近 24h / 按会话）在读的这头做 ✓
 *
 * ★★ 修虫（2026-09-25 抓虫）：
 *   · 【虫 A】表只增不删 ⇒ 无限长 ✗ ⇒ **攒够 PRUNE_EVERY 条清一次 KEEP_DAYS 天前的** ✓（成本≈0）
 *   · 【虫 B】原来直接在调用线程（聊天线程）上写库 ✗ ⇒ 会卡一下 ⇒ **落到单线程 executor** ✓
 *     （记账是"观察"，不该让聊天等它 ✓；写失败也只记日志 ✓）
 */
object UsageStore {
    private var db: NephariDb? = null

    /** 记账专用 IO 线程（daemon ⇒ 不拖住进程退出 ✓） */
    private val io = Executors.newSingleThreadExecutor { r ->
        Thread(r, "nephari-usage-io").apply { isDaemon = true }
    }

    @Volatile private var writes = 0
    private const val PRUNE_EVERY = 200
    private const val KEEP_DAYS = 90L

    fun init(ctx: Context) {
        db = NephariDb(ctx.applicationContext)
    }

    /** 记一条调用（异步 ✓ 不占聊天线程；失败只记日志 —— 记账是"观察"，不是"功能" ✓） */
    fun log(convId: Long, callNo: Int, u: Usage, model: String? = null, source: String? = null) {
        val h = db ?: return
        io.execute {
            runCatching {
                h.writableDatabase.execSQL(
                    "INSERT INTO usage_log(conv_id,call_no,prompt,cached,miss,completion,model,source,created_at)" +
                        " VALUES(?,?,?,?,?,?,?,?,?)",
                    arrayOf<Any?>(
                        convId, callNo, u.prompt, u.cached, u.miss, u.completion, model,
                        source.orEmpty().trim(),
                        System.currentTimeMillis()
                    )
                )
                writes += 1
                if (writes % PRUNE_EVERY == 0) prune(h)
            }.onFailure { android.util.Log.w("NephosUsage", "落库失败：${it.message}") }
        }
    }

    /** ★ 虫 A 的修：表不许无限长（只删记账，不动别的表 ✓） */
    private fun prune(h: NephariDb) {
        val before = System.currentTimeMillis() - KEEP_DAYS * 24L * 3600 * 1000
        val n = runCatching {
            h.writableDatabase.compileStatement("DELETE FROM usage_log WHERE created_at < ?").use { st ->
                st.bindLong(1, before)
                st.executeUpdateDelete()
            }
        }.getOrDefault(0)
        if (n > 0) android.util.Log.i("NephosUsage", "清理 $KEEP_DAYS 天前的记账：$n 条")
    }

    /** 最近 N 条明细（倒序）—— 给 `usage` 工具用；只读、量小 ✓ */
    fun recent(limit: Int = 20): List<String> = runCatching {
        val out = ArrayList<String>()
        db?.readableDatabase?.rawQuery(
            "SELECT conv_id,call_no,prompt,cached,miss,completion FROM usage_log ORDER BY id DESC LIMIT ?",
            arrayOf(limit.toString())
        )?.use { c ->
            while (c.moveToNext()) {
                out.add(
                    "会话${c.getLong(0)} · 第${c.getInt(1)}次调用 · " +
                        "本轮新增(全价) ${c.getInt(4)} token · 输入 ${c.getInt(2)}" +
                        "（命中 ${c.getInt(3)} / 全价 ${c.getInt(4)}）· 输出 ${c.getInt(5)}"
                )
            }
        }
        out
    }.getOrDefault(emptyList())

    // ───────────────────────── ★★ 2026-10-17（A3）：给"用量页"用的结构化聚合 ─────────────────────────

    /** 一段时间的汇总（口径同 58 §三①：看**绝对量**） */
    data class Stats(
        val calls: Int = 0,
        val prompt: Long = 0,
        val cached: Long = 0,
        val miss: Long = 0,
        val completion: Long = 0,
    ) {
        /** 输入合计（命中 + 全价） */
        val input: Long get() = prompt
        /** 输出合计 */
        val output: Long get() = completion
        /** 缓存命中占比（0..1；只在有输入时有效） */
        val cacheRate: Double get() = if (prompt > 0) cached.toDouble() / prompt else 0.0
        val isEmpty: Boolean get() = calls == 0

        /** 区间差（daily() 用：当天 = stats(今天) - stats(明天)） */
        operator fun minus(o: Stats) = Stats(
            calls - o.calls, prompt - o.prompt, cached - o.cached, miss - o.miss, completion - o.completion,
        )
    }

    /** 自 `sinceMs` 起的汇总 */
    fun stats(sinceMs: Long): Stats = runCatching {
        db?.readableDatabase?.rawQuery(
            "SELECT COUNT(*), IFNULL(SUM(prompt),0), IFNULL(SUM(cached),0), IFNULL(SUM(miss),0), IFNULL(SUM(completion),0)" +
                " FROM usage_log WHERE created_at >= ?",
            arrayOf(sinceMs.toString()),
        )?.use { c ->
            if (c.moveToFirst()) Stats(
                c.getInt(0), c.getLong(1), c.getLong(2), c.getLong(3), c.getLong(4),
            ) else Stats()
        } ?: Stats()
    }.getOrDefault(Stats())

    /** 按模型汇总（用量最多的在前） */
    fun byModel(sinceMs: Long, limit: Int = 8): List<Pair<String, Stats>> = runCatching {
        val out = ArrayList<Pair<String, Stats>>()
        db?.readableDatabase?.rawQuery(
            "SELECT IFNULL(NULLIF(model,''),'（未记录型号）') m, COUNT(*), IFNULL(SUM(prompt),0)," +
                " IFNULL(SUM(cached),0), IFNULL(SUM(miss),0), IFNULL(SUM(completion),0)" +
                " FROM usage_log WHERE created_at >= ? GROUP BY m ORDER BY COUNT(*) DESC, SUM(prompt) DESC LIMIT ?",
            arrayOf(sinceMs.toString(), limit.toString()),
        )?.use { c ->
            while (c.moveToNext()) {
                out.add(
                    c.getString(0) to Stats(
                        c.getInt(1), c.getLong(2), c.getLong(3), c.getLong(4), c.getLong(5),
                    ),
                )
            }
        }
        out
    }.getOrDefault(emptyList())

    /**
     * ★★ 2026-12-05：**按来源（连接名 / 供应商）汇总** —— 回答"钱花在哪家"。
     *   老数据的 `source` 是空串（那一版还没记）⇒ 归到「（未记录来源）」，✗ 不猜。
     */
    fun bySource(sinceMs: Long, limit: Int = 8): List<Pair<String, Stats>> = runCatching {
        val out = ArrayList<Pair<String, Stats>>()
        db?.readableDatabase?.rawQuery(
            "SELECT IFNULL(NULLIF(source,''),'（未记录来源）') src, COUNT(*), IFNULL(SUM(prompt),0)," +
                " IFNULL(SUM(cached),0), IFNULL(SUM(miss),0), IFNULL(SUM(completion),0)" +
                " FROM usage_log WHERE created_at >= ? GROUP BY src" +
                " ORDER BY SUM(prompt) + SUM(completion) DESC LIMIT ?",
            arrayOf(sinceMs.toString(), limit.toString()),
        )?.use { c ->
            while (c.moveToNext()) {
                out.add(
                    c.getString(0) to Stats(
                        c.getInt(1), c.getLong(2), c.getLong(3), c.getLong(4), c.getLong(5),
                    ),
                )
            }
        }
        out
    }.getOrDefault(emptyList())

    /** 按天汇总（近 `days` 天，最旧在前）—— 给页面画小柱状 */
    fun daily(days: Int = 7): List<Pair<Long, Stats>> = runCatching {
        val cal = java.util.Calendar.getInstance()
        cal.set(java.util.Calendar.HOUR_OF_DAY, 0)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        val todayStart = cal.timeInMillis
        val dayMs = 24L * 3600 * 1000
        val out = ArrayList<Pair<Long, Stats>>()
        for (i in (days - 1) downTo 0) {
            val from = todayStart - i * dayMs
            out.add(from to stats(from) - stats(from + dayMs))
        }
        out
    }.getOrDefault(emptyList())

    /**
     * ★★ 2026-12-05：**按天汇总 token**（热力图用）—— 一条 SQL 出结果。
     *   ★ 不走 [daily]（那是 N 天 × 2 次聚合查询，180 天要 360 条 SQL）；
     *   ★ 日期按**本地时区**切（`localtime`），与热力图的"今天"对齐。
     */
    fun dailyTokens(days: Int = 182): Map<java.time.LocalDate, Long> = runCatching {
        val span = days.coerceIn(1, 730)
        val since = System.currentTimeMillis() - span.toLong() * 86_400_000L
        val out = HashMap<java.time.LocalDate, Long>()
        db?.readableDatabase?.rawQuery(
            "SELECT date(created_at/1000,'unixepoch','localtime') d," +
                " IFNULL(SUM(prompt + completion),0) v" +
                " FROM usage_log WHERE created_at >= ? GROUP BY d",
            arrayOf(since.toString()),
        )?.use { r ->
            while (r.moveToNext()) {
                runCatching { java.time.LocalDate.parse(r.getString(0)) }.getOrNull()
                    ?.let { out[it] = r.getLong(1) }
            }
        }
        out
    }.getOrDefault(emptyMap())

    /**
     * ★★ 2026-11-27（beta 0.5.0）：**按会话**汇总（最费 token 的对话在前）—— 带会话标题。
     * 为什么加：手机上"这个月 token 花哪了"最常问的就是"哪个对话在烧"，按模型看只能看到型号。
     */
    fun byConversation(sinceMs: Long, limit: Int = 5): List<Triple<Long, String, Stats>> = runCatching {
        val out = ArrayList<Triple<Long, String, Stats>>()
        db?.readableDatabase?.rawQuery(
            "SELECT u.conv_id, IFNULL(c.title,'') t, COUNT(*), IFNULL(SUM(u.prompt),0)," +
                " IFNULL(SUM(u.cached),0), IFNULL(SUM(u.miss),0), IFNULL(SUM(u.completion),0)" +
                " FROM usage_log u LEFT JOIN conversations c ON c.id = u.conv_id" +
                " WHERE u.created_at >= ? GROUP BY u.conv_id" +
                " ORDER BY SUM(u.prompt) + SUM(u.completion) DESC LIMIT ?",
            arrayOf(sinceMs.toString(), limit.toString()),
        )?.use { c ->
            while (c.moveToNext()) {
                out.add(
                    Triple(
                        c.getLong(0), c.getString(1).ifBlank { "（无标题会话）" },
                        Stats(c.getInt(2), c.getLong(3), c.getLong(4), c.getLong(5), c.getLong(6)),
                    )
                )
            }
        }
        out
    }.getOrDefault(emptyList())

    /**
     * ★★ 2026-11-27：**峰值日**（区间内哪天花得最多）—— 返回（当天 0 点毫秒, 汇总）；没记录返回 null。
     * 用 SQL 按天分组，比逐天调 [stats] 便宜。
     */
    fun busiestDay(sinceMs: Long): Pair<Long, Stats>? = runCatching {
        db?.readableDatabase?.rawQuery(
            "SELECT (created_at/86400000)*86400000 d, COUNT(*), IFNULL(SUM(prompt),0)," +
                " IFNULL(SUM(cached),0), IFNULL(SUM(miss),0), IFNULL(SUM(completion),0)" +
                " FROM usage_log WHERE created_at >= ? GROUP BY d ORDER BY SUM(prompt)+SUM(completion) DESC LIMIT 1",
            arrayOf(sinceMs.toString()),
        )?.use { c ->
            if (c.moveToFirst()) c.getLong(0) to Stats(
                c.getInt(1), c.getLong(2), c.getLong(3), c.getLong(4), c.getLong(5),
            ) else null
        }
    }.getOrNull()

    /**
     * 近 24h 聚合 —— 该看的是这几个**绝对量** ✓
     * 口径（`58` §三①）：次数 / 输入(命中+全价) / 输出 —— ★ 不看命中率百分比 ✗
     */
    fun last24h(): String = runCatching {
        val since = System.currentTimeMillis() - 24L * 3600 * 1000
        db?.readableDatabase?.rawQuery(
            "SELECT COUNT(*), IFNULL(SUM(miss),0), IFNULL(SUM(cached),0), IFNULL(SUM(completion),0), IFNULL(SUM(prompt),0)" +
                " FROM usage_log WHERE created_at >= ?",
            arrayOf(since.toString())
        )?.use { c ->
            if (c.moveToFirst())
                "近24h：${c.getInt(0)} 次调用 · 输入合计 ${c.getInt(4)} token" +
                    "（命中 ${c.getInt(2)} / 全价 ${c.getInt(1)}）· 输出合计 ${c.getInt(3)}"
            else "（无记录）"
        } ?: "（未初始化）"
    }.getOrDefault("（读取失败）")
}
