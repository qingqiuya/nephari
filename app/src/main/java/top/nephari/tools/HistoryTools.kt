package top.nephari.tools

import org.json.JSONObject
import top.nephari.data.ConversationRepo
import top.nephari.data.HistoryIndex
import top.nephari.data.StoredMsg

/**
 * ★★ 2026-12-05：**会话检索工具**（`history_search` / `history_read`）。
 *
 * 为什么要有它（作者 2026-12-05）：
 *   「会话能不能搜关键词 模型能不能调用搜索会话关键词来确定东西」
 *   —— 之前会话搜索只有会话列表页在用（`ConversationListScreen`），模型只能查长期记忆库
 *   `memory_search`，**搜不到"哪次会话里说过"**。
 *
 * 纪律（与记忆那套一致）：
 *   · **索引留着、全文按需拉** —— search 只回会话 id / 标题 / 时间 / 80 字片段；
 *     read 才拉正文，且默认只取最近 12 条、每条有字数上限。
 *   · **只看当前人格的会话**（`conversations.persona_id`）—— 跨人格不搜、不读；
 *     不是自己的会话**明说不能读**，不是假装空结果。
 *   · 失败如实说（检索异常 / id 不对 / 没有内容），✗ 不编。
 */
object HistoryTools {

    private const val MAX_TURNS = 60
    private const val TURN_CHARS = 400          // 单条正文给模型的字数上限（防一口气吃光上下文）
    private const val DEFAULT_LAST = 12

    /** @param convId 当前会话（`history_note` 不传 conv 时默认写它；0 = 拿不到当前会话） */
    fun run(name: String, argsJson: String, convId: Long = 0L): String = when (name) {
        "history_search" -> search(argsJson)
        "history_read" -> read(argsJson)
        "history_note" -> note(argsJson, convId)
        else -> "未知工具：$name"
    }

    /** 当前人格（记忆那套同口径：`PersonaStore.activeId()`） */
    private fun viewer(): Long = runCatching { top.nephari.data.PersonaStore.activeId() }.getOrDefault(0L)

    private fun search(argsJson: String): String {
        val o = runCatching { JSONObject(argsJson) }.getOrNull() ?: return "参数不是合法 JSON。"
        val q = o.optString("query").trim()
        if (q.isBlank()) return "要给一个查询词（query）。"
        val limit = o.optInt("limit", 5).coerceIn(1, 10)
        val all = isCrossScope(o.optString("scope", "mine"))
        val hits = runCatching { ConversationRepo.searchSessions(q, viewer(), limit, all) }
            .getOrElse { return "检索失败：${it.javaClass.simpleName}（${it.message ?: "无 message"}）" }
        if (hits.isEmpty()) {
            return if (all) {
                "所有人物格的会话里都没有命中「$q」。"
            } else {
                "没有会话命中「$q」（只搜当前人格的会话）。可换关键词；要跨人格找就加 scope=all；长期事实请用 memory_search。"
            }
        }
        return buildString {
            if (all) {
                appendLine("★ 跨人格搜索（含其他人物格的会话）—— 这些**不是本会话的上下文**，引用时把“来自谁”说清楚。")
            }
            appendLine("会话命中 ${hits.size} 条${if (all) "（全部人格）" else "（当前人格）"}，按最近更新排序：")
            hits.forEach { appendLine(HistoryIndex.line(it)) }
            append("要看内容：history_read(conv=<id>, mode=last:$DEFAULT_LAST)${if (all) "（跨人格读要加 scope=all）" else ""}；只想看命中附近：mode=around:<消息id>")
        }.trim()
    }

    /** `scope` 只认两个值：mine（默认，隔离）/ all（显式跨人格） */
    private fun isCrossScope(raw: String): Boolean {
        val s = raw.trim().lowercase()
        return s == "all" || s == "全局" || s == "跨人格"
    }

    private fun personaName(id: Long): String =
        runCatching { top.nephari.data.PersonaStore.byId(id)?.name }.getOrNull().orEmpty()
            .ifBlank { if (id > 0) "#$id" else "无人格" }

    private fun read(argsJson: String): String {
        val o = runCatching { JSONObject(argsJson) }.getOrNull() ?: return "参数不是合法 JSON。"
        val conv = o.optLong("conv", 0L)
        if (conv <= 0L) return "要给会话 id（conv，从 history_search 的结果里拿）。"
        val me = viewer()
        val all = isCrossScope(o.optString("scope", "mine"))
        val owner = runCatching { ConversationRepo.personaOf(conv) }.getOrDefault(-1L)
        if (owner != me && !all) {
            // ★ 如实说不能读，✗ 不返回空内容让人以为“这条会话是空的”
            return "会话 $conv 不属于当前人格（owner=${personaName(owner)}）⇒ 不能读。" +
                "只能读自己人格的会话；确实要看其他人物格的，显式加 scope=all。"
        }
        val mode = o.optString("mode", "last:$DEFAULT_LAST").trim()
        // ★★ 2026-12-05：「整理」层的读法 —— 先看小结，再决定要不要翻正文
        if (mode == "summary" || mode == "note") return readNote(conv, owner, me)
        val msgs: List<StoredMsg> = if (mode.startsWith("around:")) {
            val mid = mode.removePrefix("around:").trim().toLongOrNull()
                ?: return "around: 后面要给消息 id（整数）。"
            runCatching { ConversationRepo.aroundMessage(conv, mid) }.getOrDefault(emptyList())
        } else {
            val n = when {
                mode == "last" || mode.isBlank() -> DEFAULT_LAST
                mode.startsWith("last:") -> mode.removePrefix("last:").trim().toIntOrNull() ?: DEFAULT_LAST
                else -> return "mode 只支持 last:N（默认 last:$DEFAULT_LAST）或 around:<消息id>。"
            }
            runCatching { ConversationRepo.recentTurns(conv, n.coerceIn(1, MAX_TURNS)) }.getOrDefault(emptyList())
        }
        if (msgs.isEmpty()) return "会话 $conv 里没有可读的对话内容（id 不对，或这段确实是空的）。"

        val title = runCatching { ConversationRepo.title(conv) }.getOrDefault("")
        val from = if (owner != me) " · 来自「${personaName(owner)}」（跨人格）" else ""
        return buildString {
            appendLine("会话 $conv「$title」$from· ${msgs.size} 条（$mode）")
            msgs.forEach { m ->
                val who = if (m.role == "user") "用户" else "助手"
                val body = if (m.content.length > TURN_CHARS) {
                    m.content.take(TURN_CHARS) + "…（截断，原 ${m.content.length} 字）"
                } else {
                    m.content
                }
                appendLine("$who: ${body.replace("\n", " ")}")
            }
            append("（只给了对话正文；工具调用/思考段没带）")
        }.trim()
    }

    /** 读会话小结（没整理过就明说，✗ 不返回空串让人以为“整理过但是空的”） */
    private fun readNote(conv: Long, owner: Long, me: Long): String {
        val note = runCatching { ConversationRepo.noteOf(conv) }.getOrNull()
            ?: return "会话 $conv 还没整理过（没有小结）。" +
                "可以让模型用 history_note 写一条，或在会话里说「整理一下这个会话」。"
        val tags = runCatching { ConversationRepo.tagsOf(conv) }.getOrDefault("")
        val from = if (owner != me) " · 来自「${personaName(owner)}」（跨人格）" else ""
        return buildString {
            appendLine("会话 $conv 小结${from}（更新于 ${fmt(note.updatedAt)}）")
            appendLine(note.summary)
            if (note.keywords.isNotBlank()) appendLine("关键词：${note.keywords}")
            if (tags.isNotBlank()) append("标签：$tags")
        }.trim()
    }

    /**
     * 写/覆盖会话小结与标签（「整理」这一步的写入口）。
     *
     * 参数：conv（可选，默认当前会话）/ summary / keywords / tags，至少给一个。
     * 只能写自己人格的会话；跨人格写一律拒绝（✗ 不开 scope=all —— 小结是“我的整理”）。
     */
    private fun note(argsJson: String, currentConv: Long): String {
        val o = runCatching { JSONObject(argsJson) }.getOrNull() ?: return "参数不是合法 JSON。"
        val conv = o.optLong("conv", 0L).takeIf { it > 0L } ?: currentConv
        if (conv <= 0L) {
            return "不知道是哪条会话：显式给 conv（从 history_search 拿），或在会话里调用它。"
        }
        val me = viewer()
        val owner = runCatching { ConversationRepo.personaOf(conv) }.getOrDefault(-1L)
        if (owner != me) return "会话 $conv 不属于当前人格（owner=${personaName(owner)}）⇒ 不能写它的整理。"
        val summary = o.optString("summary").trim()
        val keywords = o.optString("keywords").trim()
        val tags = o.optString("tags").trim()
        if (summary.isEmpty() && keywords.isEmpty() && tags.isEmpty()) {
            return "至少要给一个：summary（小结正文）/ keywords（检索词）/ tags（标签）。"
        }
        val done = ArrayList<String>()
        if (summary.isNotEmpty() || keywords.isNotEmpty()) {
            val old = runCatching { ConversationRepo.noteOf(conv) }.getOrNull()
            // 只改关键词时保留原小结，✗ 不许把正文写空
            val s = summary.ifEmpty { old?.summary.orEmpty() }
            if (s.isEmpty()) return "还没有小结正文；第一次写要把 summary 一起给上。"
            val k = keywords.ifEmpty { old?.keywords.orEmpty() }
            if (runCatching { ConversationRepo.saveNote(conv, s, k) }.getOrDefault(false)) {
                done += "小结（${s.length} 字${if (k.isNotBlank()) " · 关键词 $k" else ""}）"
            } else {
                return "写小结失败（数据库没接受）。"
            }
        }
        if (tags.isNotEmpty()) {
            if (runCatching { ConversationRepo.setTags(conv, tags) }.getOrDefault(false)) {
                done += "标签（${runCatching { ConversationRepo.tagsOf(conv) }.getOrDefault(tags)}）"
            } else {
                return "写标签失败（数据库没接受）。"
            }
        }
        return "已更新会话 $conv：" + done.joinToString("；") + "。之后 history_search 能按它命中。"
    }

    private fun fmt(ms: Long): String = runCatching {
        java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault()).format(java.util.Date(ms))
    }.getOrDefault("")
}
