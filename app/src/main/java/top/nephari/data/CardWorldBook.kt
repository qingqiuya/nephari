package top.nephari.data

import org.json.JSONArray
import org.json.JSONObject

/**
 * ★★ 2026-12-06：**角色卡自带的设定（`character_book`）⇒ 一本世界书**。
 *
 * 以前卡里的设定只是原样躺在人格 extras 里（保真，但永不生效），导入完还得手工再录一遍。
 * 这里把它接上：卡的 `character_book.entries` ⇒ 一本世界书 ⇒ **只挂在这一个人格上**。
 *
 * 口径（照酒馆卡的现实写法来，各家字段名不一）：
 *   · **不全局挂** —— `mountGlobal = false`，避免这张卡的设定污染所有助手
 *   · **幂等** —— 书名叫「【卡】<卡片名>」，同一张卡重导是**重建条目**，不是再建一本
 *   · **失败不吃人格** —— 出任何问题只回一条 Result，人格照常落库
 *   · 解析与落库分开：[parse] 是纯函数（不碰数据库，便于单测），[import] 才动库
 */
object CardWorldBook {

    /** 解析结果（纯数据，便于单测） */
    data class Parsed(val entries: List<ParsedEntry>)

    /** 一条设定：只留世界书真的用得上的字段 */
    data class ParsedEntry(
        val name: String,
        val keywords: List<String>,
        val secondaryKeywords: List<String>,
        val content: String,
        val enabled: Boolean,
        val caseSensitive: Boolean,
        val constantActive: Boolean,
        val order: Int,
    )

    /** 导入结果（`note` 是给人看的一句话） */
    data class Result(val ok: Boolean, val bookId: Long, val entryCount: Int, val note: String)

    /** 卡里没写插入顺序时的默认优先级（与世界书新建条目的默认值一致） */
    const val DEFAULT_ORDER = 100

    /** 条目没名字时取正文前多少字当名字 */
    const val NAME_HEAD = 20

    /** 书名的前缀（幂等判定也认它） */
    const val BOOK_PREFIX = "【卡】"

    // ─────────────────────── 解析（纯函数） ───────────────────────

    /**
     * SillyTavern 的 `character_book` JSON → 条目列表。**不碰数据库**。
     *
     * 缺字段一律走默认值；**空正文的条目直接丢**（没有正文的条目注进去只浪费 token）。
     * `selective` / `scan_depth` / `probability` 这几个先**不映射**，保持世界书默认。
     */
    internal fun parse(characterBook: JSONObject?): Parsed {
        if (characterBook == null) return Parsed(emptyList())
        val out = mutableListOf<ParsedEntry>()
        for (o in entryObjects(characterBook)) {
            val content = str(o, "content").ifBlank { str(o, "text") }.trim()
            if (content.isEmpty()) continue                    // ★ 空正文不要
            val keywords = splitList(o.opt("keys"))
                .ifEmpty { splitList(o.opt("key")) }
                .ifEmpty { splitList(o.opt("keys_array")) }
            val secondary = splitList(o.opt("secondary_keys"))
                .ifEmpty { splitList(o.opt("secondaryKeys")) }
            out += ParsedEntry(
                name = str(o, "name").trim()
                    .ifBlank { str(o, "comment").trim() }
                    .ifBlank { head(content) },
                keywords = keywords,
                secondaryKeywords = secondary,
                content = content,
                enabled = enabledOf(o),
                caseSensitive = o.optBoolean("case_sensitive", o.optBoolean("caseSensitive", false)),
                constantActive = o.optBoolean("constant", false),
                order = orderOf(o),
            )
        }
        // ★ 按插入顺序升序（同序保持原顺序 ⇒ 结果稳定，不抖）
        return Parsed(out.sortedBy { it.order })
    }

    /** 卡里到底带了几条设定（UI 那行「这张卡带了设定（N 条）」用它，✗ 不让界面自己解 JSON） */
    fun countEntries(characterBook: String?): Int = parse(bookOf(characterBook)).entries.size

    /** `entries` 是数组（常见）或对象 map（key 是序号）—— 两种都认 */
    private fun entryObjects(cb: JSONObject): List<JSONObject> {
        cb.optJSONArray("entries")?.let { arr ->
            return (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        }
        val map = cb.optJSONObject("entries") ?: return emptyList()
        // 对象形态：key 通常是序号 ⇒ 能转数字的按数字排，转不了的排后面按 key 字面排（稳定，✗ 不吃哈希顺序）
        val numeric = map.keys().asSequence()
            .mapNotNull { k -> k.toIntOrNull()?.let { n -> n to k } }
            .sortedBy { it.first }.map { it.second }.toList()
        val textual = map.keys().asSequence()
            .filter { it.toIntOrNull() == null }.sorted().toList()
        return (numeric + textual).mapNotNull { map.optJSONObject(it) }
    }

    /** 启用态：认 `enabled`；只有 `disable` 的导出也认（取反） */
    private fun enabledOf(o: JSONObject): Boolean = when {
        o.has("enabled") -> o.optBoolean("enabled", true)
        o.has("disable") -> !o.optBoolean("disable", false)
        else -> true
    }

    /** 插入顺序：`insertion_order` → `order` → `priority` → 默认 100 */
    private fun orderOf(o: JSONObject): Int = when {
        o.has("insertion_order") -> o.optInt("insertion_order", DEFAULT_ORDER)
        o.has("order") -> o.optInt("order", DEFAULT_ORDER)
        o.has("priority") -> o.optInt("priority", DEFAULT_ORDER)
        else -> DEFAULT_ORDER
    }

    /** 读一个字符串字段（数字也当字符串；`JSONObject.NULL` 当没有） */
    private fun str(o: JSONObject, key: String): String {
        val v = o.opt(key) ?: return ""
        if (v == JSONObject.NULL) return ""
        return when (v) {
            is String -> v
            is Number -> v.toString()
            else -> ""
        }
    }

    /**
     * 关键词字段 → 列表。**数组和逗号串两种都读**（有的卡写成 `"key": "渡船,夜船"`）。
     * 去空、去重、保序。
     */
    private fun splitList(v: Any?): List<String> = when (v) {
        null, JSONObject.NULL -> emptyList()
        is JSONArray -> (0 until v.length()).mapNotNull { i ->
            val x = v.opt(i) ?: return@mapNotNull null
            when (x) {
                is String -> x
                is Number -> x.toString()
                else -> null
            }
        }
        is String -> v.split(',', '，', '、', ';', '；', '\n')
        is Number -> listOf(v.toString())
        else -> emptyList()
    }.map { it.trim() }.filter { it.isNotEmpty() }.distinct()

    /** 没名字的条目：正文前 [NAME_HEAD] 字（换行压成空格，便于在列表里看） */
    private fun head(content: String): String =
        content.replace(Regex("\\s+"), " ").trim().take(NAME_HEAD)

    /** 书名的唯一口径（导入与幂等判定都走它，✗ 两处各写一遍会漂） */
    fun bookNameOf(cardName: String): String =
        BOOK_PREFIX + cardName.trim().ifBlank { "未命名卡" }

    // ─────────────────────── 导入（落库） ───────────────────────

    /** 卡内设定是一段 JSON 文本时用这个（人格 extras 里存的就是文本） */
    fun import(personaId: Long, cardName: String, characterBook: String?): Result {
        if (characterBook.isNullOrBlank()) return Result(false, 0, 0, "这张卡没带设定（跳过）")
        val o = bookOf(characterBook) ?: return Result(false, 0, 0, "卡内设定不是合法 JSON（跳过）")
        return import(personaId, cardName, o)
    }

    /**
     * 幂等导入：**同名书（挂在这个人格上的）存在就重建条目，不存在就新建**。
     *
     * @return `ok=false` 只表示「没导」（卡没设定 / 解析不出 / 库出错），**不影响人格导入**。
     */
    fun import(personaId: Long, cardName: String, characterBook: JSONObject?): Result {
        if (personaId <= 0) return Result(false, 0, 0, "没有人格 id，跳过")
        val parsed = parse(characterBook)
        if (parsed.entries.isEmpty()) return Result(false, 0, 0, "这张卡没带设定（跳过，不建空书）")
        val bookName = bookNameOf(cardName)
        val desc = "由角色卡 character_book 导入，条目 ${parsed.entries.size} 条"
        // ★ 每条的落库形态：位置固定「系统提示后」、扫深用默认、优先级取卡的插入顺序
        val seeds = parsed.entries.map {
            WorldInfoRepo.EntrySeed(
                name = it.name,
                keywords = it.keywords,
                secondaryKeywords = it.secondaryKeywords,
                content = it.content,
                position = WorldInfoRepo.POS_AFTER,
                priority = it.order,
                enabled = it.enabled,
                caseSensitive = it.caseSensitive,
                constantActive = it.constantActive,
            )
        }
        // ★ 幂等判定：同名 ∧ 挂在这个人格上（同名的全局书不算，那是别人手工建的）
        val old = WorldInfoRepo.books()
            .firstOrNull { it.name == bookName && it.mountPersonas.contains(personaId) }
        return runCatching {
            if (old != null) {
                // 书保留（id / 挂载 / 名字都不动），只把描述里的条目数刷新，再整本重建条目
                WorldInfoRepo.updateBook(
                    old.id, old.name, desc, old.enabled, old.mountGlobal, old.mountPersonas, old.mountConvs,
                )
                val n = WorldInfoRepo.replaceEntries(old.id, seeds)
                Result(true, old.id, n, "更新：世界书《$bookName》重建 $n 条（仍只挂这个人格）")
            } else {
                val id = WorldInfoRepo.createBook(
                    name = bookName,
                    description = desc,
                    enabled = true,
                    mountGlobal = false,
                    mountPersonas = listOf(personaId),
                )
                val n = runCatching { WorldInfoRepo.replaceEntries(id, seeds) }.getOrElse { e ->
                    // 建了书却写不进条目 ⇒ 把空书删掉，别留一本空壳
                    WorldInfoRepo.deleteBook(id)
                    throw e
                }
                Result(true, id, n, "新建：世界书《$bookName》$n 条，挂在这一个人格上")
            }
        }.getOrElse { e ->
            Result(false, 0, 0, "世界书导入失败（人格不受影响）：${e.message ?: e::class.simpleName}")
        }
    }

    private fun bookOf(text: String?): JSONObject? {
        if (text.isNullOrBlank()) return null
        return runCatching { JSONObject(text) }.getOrNull()
    }
}
