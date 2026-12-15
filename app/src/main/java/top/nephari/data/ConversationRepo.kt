package top.nephari.data

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import top.nephari.engine.ChatMsg
import top.nephari.engine.ToolCall
import org.json.JSONArray
import org.json.JSONObject

/**
 * ★★ 2026-12-06：**失败痕迹**（这一轮没跑成）在库里的 role。
 *
 * 为什么单开一个 role：以前失败写的是 `role="assistant"` ＋ 正文 `⚠ …` ⇒ 它被当成
 * 「模型自己说过的话」重新发回给模型（模型先去解释那条报错），可它根本不是对话、
 * 只是这一轮没跑成的记录。它只该被**人**看见，不该进模型上下文。
 */
const val ROLE_ERROR = "error"

/** 老数据（改之前）失败痕迹的正文前缀；新写的 error 条**不带**它，前缀只在界面渲染时加 */
const val ERROR_PREFIX = "⚠ "

/**
 * ★★ 2026-12-06：这条消息是不是**失败痕迹**？
 *   · 新数据：`role == "error"`
 *   · 老数据：`role == "assistant"` 且正文以 `⚠ ` 开头（改之前就是这么写进库的）
 *
 * 判据只放这一处、全仓共用：喂模型前要滤掉、界面要按错误条渲染、占用统计不该算它。
 */
internal fun isErrorLike(role: String, content: String): Boolean =
    role == ROLE_ERROR || (role == "assistant" && content.startsWith(ERROR_PREFIX))

/** 界面上显示这条痕迹的正文 —— 剥掉老数据的 `⚠ ` 前缀（前缀由渲染层自己加，✗ 不重复） */
internal fun errorTraceText(content: String): String = content.removePrefix(ERROR_PREFIX)

/**
 * ★★ 2026-12-06：**喂模型前的过滤**（纯函数，单测直接打）。
 *
 * 失败痕迹一条都不留 —— 它不是对话，模型看到只会去解释一条报错。
 * user / assistant / tool 原样保留（顺序、条数都不动）。
 */
internal fun forModel(msgs: List<StoredMsg>): List<StoredMsg> =
    msgs.filterNot { isErrorLike(it.role, it.content) }

/** 会话列表用 */
data class Conversation(
    val id: Long,
    val title: String,
    val updatedAt: Long,
    val count: Int = 0,
    // ★★ r232（乙-43）：会话级组织 —— 置顶 / 归档 / 所在文件夹（0 = 未分组）
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val folderId: Long = 0L,
    /** ★★ r274（P2 · 标未读）：true = 未读（刚被标过、还没进会话看） */
    val unread: Boolean = false,
    /**
     * ★★ 2026-12-05：**会话标签**（逗号分隔）—— 会话检索的一个入口。
     *   与人格的 `tags` 同形（同样逗号分隔、同样不做结构）；空串 = 没打标签。
     */
    val tags: String = "",
)

/** ★★ r229（乙-40）：导出归档用 —— 会话元数据（含创建时间/人格） */
data class ConvMeta(
    val id: Long,
    val title: String,
    val personaId: Long,
    val createdAt: Long,
    val updatedAt: Long,
)

/** ★★ r229（乙-40）：导出用全量消息 —— 比 [StoredMsg] 多带 reasoning / attachments（★ 如实导出，✗ 不丢附件占位） */
data class StoredMsgFull(
    val id: Long,
    val seq: Long,
    val role: String,
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    val cmd: String? = null,
    val status: String? = null,
    val reasoning: String? = null,
    /** 附件文件名列表(JSON)；空 = 无 */
    val attachments: String? = null,
    val at: Long = 0L,
    /** ★★ r233（乙-44 · A2）：有效父消息 id ＋ 分支号（同 [StoredMsg]） */
    val parentId: Long = 0L,
    val branch: Int = 0,
)

object Defaults {
    /** 新会话的占位标题：标题还是它（= 外部的 title.isBlank()）才去自动生成 */
    const val TITLE = "新会话"
}

/** 库里读出的一条消息（比 ChatMsg 多带 id/seq/status，供 UI 还原） */
data class StoredMsg(
    val id: Long,
    val seq: Long,
    val role: String,
    val content: String,
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    val toolName: String? = null,
    val cmd: String? = null,
    val status: String? = null,
    /** ★★ r216：落库时间（记忆卡/结果卡「出处标注 · 时间」用；0 = 未知/老库无此列） */
    val at: Long = 0L,
    /**
     * ★★ r240（乙-51 · A12）：模型的**思考段**（`reasoning_content`）。
     *   来源有二：① 普通对话流式时引擎上报（新） ② 外部包导入（r207 已存）
     */
    val reasoning: String? = null,
    /**
     * ★★ r240（乙-51 · A12）：**附件文件名列表**（JSON 数组）；空 = 无。
     *   文件体在 `files/rikka/upload/`（导入）或 `files/att/conv<id>/`（用户附图）—— 见 SessionExport.resolveAttachment
     */
    val attachments: String? = null,
    /** ★★ r318：ChatGPT 套餐线的原始 response items（JSON 数组文本；其它连接为 null） */
    val responseItems: String? = null,
    /** ★★ r233（乙-44 · A2）：**有效**父消息 id（回应消息 ⇒ 回答的那条 user；user/无父 ⇒ 0）—— 用于分支归属 */
    val parentId: Long = 0L,
    /** ★★ r233（乙-44 · A2）：该 parent 下的分支号（0 = 原始回答；重发/编辑重跑 ⇒ 1,2,…） */
    val branch: Int = 0,
) {
    /**
     * ★★ 2026-12-06：转成模型的 [ChatMsg]。
     *   ⚠ 失败痕迹（[isErrorLike]）**别**用它 —— 先过 [forModel] 滤掉。
     *   ✗ 这里**不**把 error 静默改写成 assistant：那是把脏话术换个马甲。
     */
    fun toChatMsg() = ChatMsg(
        role = role, content = content, toolCalls = toolCalls, toolCallId = toolCallId,
        reasoning = reasoning ?: "",
        responseItems = parseItems(responseItems),
    )

    private fun parseItems(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val a = org.json.JSONArray(json)
            (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } }
        }.getOrDefault(emptyList())
    }
}

/** ★★ r233（乙-44 · A2）：一条 user 消息的分支情况（UI 画「◀ 1/2 ▶」用） */
data class BranchInfo(val count: Int, val active: Int)

/**
 * 会话 / 消息落库（Step 2）
 *   · 关掉 App 不丢：所有消息即时落库，重开按 conv_id 读回
 *   · 列表 / 切换 / 改名 / 删除
 *   · tool_call / tool_result 一并落库（第 3 步「那道缝」的地基）
 */
object ConversationRepo {

    private var helper: NephariDb? = null

    fun init(ctx: Context) {
        if (helper == null) helper = NephariDb(ctx)
    }

    private fun db() = helper!!.writableDatabase

    // ---------------- 会话 ----------------

    fun newConversation(title: String = Defaults.TITLE): Long {
        val now = System.currentTimeMillis()
        val cv = ContentValues().apply {
            put("title", title); put("created_at", now); put("updated_at", now)
            // ★★ r202：会话绑人格（切人格 ⇒ 各聊各的，不混）
            put("persona_id", runCatching { top.nephari.data.PersonaStore.activeId() }.getOrDefault(0L))
        }
        return db().insert("conversations", null, cv)
    }

    /** ★★ r202：当前人格的会话（UI 列表用；老调用点无参 ⇒ 默认当前人格） */
    fun list(): List<Conversation> = listFor(runCatching { top.nephari.data.PersonaStore.activeId() }.getOrDefault(0L))

    fun listFor(personaId: Long): List<Conversation> {
        val out = mutableListOf<Conversation>()
        // ★★ r232（乙-43）：带出 pinned/archived/folder_id；★ 排序 = 置顶在前，再按最近更新
        // ★★ r274（P2）：带出 unread（列表标记用）
        db().rawQuery(
            """
            SELECT c.id, c.title, c.updated_at,
                   (SELECT COUNT(*) FROM messages m WHERE m.conv_id = c.id) AS n,
                   c.pinned, c.archived, c.folder_id, c.unread, c.tags
            FROM conversations c WHERE c.persona_id = ?
            ORDER BY c.pinned DESC, c.updated_at DESC
            """.trimIndent(), arrayOf(personaId.toString())
        ).use { r ->
            while (r.moveToNext()) {
                out += Conversation(
                    r.getLong(0), r.getString(1), r.getLong(2), r.getInt(3),
                    pinned = r.getInt(4) == 1, archived = r.getInt(5) == 1, folderId = r.getLong(6),
                    unread = r.getInt(7) == 1, tags = r.getString(8) ?: "",
                )
            }
        }
        return out
    }

    // ★★ r274（P2 · 标未读）：标未读 / 标已读（立即落库，✗ 不掉；幂等）
    fun setUnread(convId: Long, yes: Boolean) = db().update(
        "conversations", ContentValues().apply { put("unread", if (yes) 1 else 0) },
        "id=?", arrayOf(convId.toString()),
    )

    /** 进会话自动清：把这条标为已读（等价 setUnread(false)；名清一点给调用点读） */
    fun markRead(convId: Long) = setUnread(convId, false)

    /** ★★ r232（乙-43）：置顶 / 归档 / 移入文件夹 —— 三个会话级组织开关（立即落库，✗ 不掉） */
    fun setPinned(convId: Long, yes: Boolean) = db().update(
        "conversations", ContentValues().apply { put("pinned", if (yes) 1 else 0) },
        "id=?", arrayOf(convId.toString()),
    )

    fun setArchived(convId: Long, yes: Boolean) = db().update(
        "conversations", ContentValues().apply { put("archived", if (yes) 1 else 0) },
        "id=?", arrayOf(convId.toString()),
    )

    /** folderId = 0 表示「未分组」 */
    fun setFolder(convId: Long, folderId: Long) = db().update(
        "conversations", ContentValues().apply { put("folder_id", folderId) },
        "id=?", arrayOf(convId.toString()),
    )

    /** ★★ r202：全部会话（不按人格过滤；钩子/迁移核对用） */
    /**
     * ★★ r318（2026-10-17）：**会话搜索**（标题 ＋ 消息正文，大小写不敏感的 LIKE）。
     *
     * 为什么搜正文而不只搜标题：用户记得的是"那句话"，不是当时起的标题。
     * ★ 只搜 `user` / `assistant` 的正文 —— `tool` 输出又长又吵（一条可能几万字），搜它只会拖慢并淹没结果。
     * @return convId → 第一条命中片段（±40 字，列表里显示"为什么命中"）；空查询 ⇒ 空表
     */
    /**
     * ★★ 2026-10-17：搜索命中的**那条消息**（供"点了直接跳到它"）。
     *   `msgId == 0` = 只有标题命中（跳不过去，落在会话开头）。
     */
    data class SearchHit(val convId: Long, val msgId: Long, val snippet: String)

    /** 搜索（带消息 id 的完整版）—— `search()` 只是它的 map 视图 */
    fun searchHits(query: String, limit: Int = 300): List<SearchHit> {
        val q = query.trim()
        if (q.isBlank()) return emptyList()
        val esc = q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val like = "%$esc%"
        val ids = arrayOf(like, limit.toString())
        val out = LinkedHashMap<Long, SearchHit>()
        // ① 正文命中（同一会话只留最近一条）
        db().rawQuery(
            "SELECT msg.conv_id, msg.id, msg.content FROM messages msg WHERE msg.role IN ('user','assistant') " +
                "AND msg.content LIKE ? ESCAPE '\\' ORDER BY msg.id DESC LIMIT ?",
            ids,
        ).use { r ->
            while (r.moveToNext()) {
                val convId = r.getLong(0)
                if (!out.containsKey(convId)) {
                    out[convId] = SearchHit(convId, r.getLong(1), snippetOf(r.getString(2) ?: "", q))
                }
            }
        }
        // ② 标题命中
        db().rawQuery(
            "SELECT id, title FROM conversations WHERE title LIKE ? ESCAPE '\\' LIMIT ?",
            ids,
        ).use { r ->
            while (r.moveToNext()) {
                val id = r.getLong(0)
                if (!out.containsKey(id)) out[id] = SearchHit(id, 0L, "标题：" + (r.getString(1) ?: ""))
            }
        }
        return out.values.toList()
    }

    /** 兼容视图（只有片段，没消息 id）—— 新代码请用 [searchHits] */
    fun search(query: String, limit: Int = 300): Map<Long, String> =
        searchHits(query, limit).associate { it.convId to it.snippet }

    /**
     * ★★ 2026-12-05：会话检索（模型工具 `history_search` 的底座）。
     *
     * @param allPersonas true = **跨人格搜索**（作者 2026-12-05 定的 1+2：默认隔离，显式要时才跨）。
     *   跨人格时每一条都带 `persona`（人格名）—— 模型必须知道“这不是本会话的上下文”。
     *
     * 与 UI 那个 [searchHits] 的区别：默认**只看本人物格的会话**（`conversations.persona_id`）；
     * 合并标题 / 正文命中，每会话只留一条（逻辑在 [HistoryIndex.compose]，可单测）。
     *
     * 规模注记：仍然是 `LIKE` 扫描（没有 FTS，与 [searchHits] 同）。会话 id 是自己拼的 Long，
     * ✗ 不拼用户输入 ⇒ 无注入面。将来会话多了再上 FTS，调用点不用变。
     */
    fun searchSessions(
        query: String,
        personaId: Long,
        limit: Int = 5,
        allPersonas: Boolean = false,
    ): List<SessionHit> {
        val q = query.trim()
        if (q.isEmpty() || limit <= 0) return emptyList()
        val convs = runCatching { if (allPersonas) listAll() else listFor(personaId) }
            .getOrDefault(emptyList())
        if (convs.isEmpty()) return emptyList()
        val esc = q.replace("\\", "\\\\").replace("%", "\\%").replace("_", "\\_")
        val like = "%$esc%"
        val ids = convs.joinToString(",") { it.id.toString() }
        val body = ArrayList<Pair<Long, String>>()
        // ★★ 2026-12-05：先试 FTS5（`message_fts`）；不可用 / 短词 / 0 命中 ⇒ 退回原来的 LIKE。
        //   ★ 0 命中也要退回：老设备上 FTS 可能退成 unicode61，中文子串不一定搜得到。
        val fts = ftsBody(ids, q, limit)
        if (fts != null && fts.isNotEmpty()) {
            body.addAll(fts)
        } else {
            runCatching {
                db().rawQuery(
                    "SELECT conv_id, content FROM messages WHERE conv_id IN ($ids) " +
                        "AND role IN ('user','assistant') AND content LIKE ? ESCAPE '\\' " +
                        "ORDER BY id DESC LIMIT ?",
                    arrayOf(like, (limit * 40).toString()),
                ).use { r ->
                    while (r.moveToNext()) body += r.getLong(0) to (r.getString(1) ?: "")
                }
            }
        }
        // 只有跨人格才需要“这条属于谁”（默认隔离搜索不该多查一次库）
        val owners = if (allPersonas) ownersOf(convs.map { it.id }) else emptyMap()
        // ★★ 2026-12-05：小结路 —— “整理”过的会话靠它命中（关键词也算）
        val notes = ArrayList<Pair<Long, String>>()
        runCatching {
            db().rawQuery(
                "SELECT conv_id, summary FROM conv_notes WHERE conv_id IN ($ids) " +
                    "AND (summary LIKE ? ESCAPE '\\' OR keywords LIKE ? ESCAPE '\\')",
                arrayOf(like, like),
            ).use { r -> while (r.moveToNext()) notes += r.getLong(0) to (r.getString(1) ?: "") }
        }
        return HistoryIndex.compose(q, convs, body, limit, { convId ->
            if (!allPersonas) "" else personaNameOf(owners[convId] ?: 0L)
        }, notes)
    }

    /**
     * ★★ 2026-12-05：FTS5 正文候选（**null = 这条路径用不了，调用方退回 LIKE**）。
     *   · FTS 没建起来 / 查询太短（<3 字）⇒ null
     *   · 查询抛错（老设备不支持 / 虚表缺了）⇒ null（并顺手把 ftsReady 关掉）
     *   · 正常 ⇒ 命中列表（可能为空，空也交给调用方决定要不要退 LIKE）
     */
    private fun ftsBody(ids: String, q: String, limit: Int): List<Pair<Long, String>>? {
        if (!NephariDb.ftsReady) return null
        if (!HistoryIndex.ftsEligible(q)) return null
        return runCatching {
            val expr = HistoryIndex.ftsPhrase(q)
            val out = ArrayList<Pair<Long, String>>()
            db().rawQuery(
                "SELECT m.conv_id, m.content FROM message_fts f JOIN messages m ON m.id = f.rowid " +
                    "WHERE f MATCH ? AND m.conv_id IN ($ids) AND m.role IN ('user','assistant') " +
                    "ORDER BY m.id DESC LIMIT ?",
                arrayOf(expr, (limit * 40).toString()),
            ).use { r -> while (r.moveToNext()) out += r.getLong(0) to (r.getString(1) ?: "") }
            out
        }.onFailure {
            // 一次坏掉就别每条都试：退回 LIKE 整套照旧能用
            NephariDb.markFtsBroken()
        }.getOrNull()
    }

    /** convId → persona_id（跨人格搜索时用来标“来自谁”） */
    private fun ownersOf(ids: List<Long>): Map<Long, Long> {
        if (ids.isEmpty()) return emptyMap()
        val out = HashMap<Long, Long>()
        runCatching {
            db().rawQuery(
                "SELECT id, persona_id FROM conversations WHERE id IN (${ids.joinToString(",")})",
                null,
            ).use { r -> while (r.moveToNext()) out[r.getLong(0)] = r.getLong(1) }
        }
        return out
    }

    private fun personaNameOf(id: Long): String =
        runCatching { top.nephari.data.PersonaStore.byId(id)?.name }.getOrNull().orEmpty()
            .ifBlank { if (id > 0) "#$id" else "无人格" }

    /** ★★ 2026-12-05：最近 N 条（只 user/assistant，✗ 不含工具噪音）—— `history_read` 的 last 模式
     *  ★★ 2026-12-06：**失败痕迹也剔掉**（这条结果是要喂给模型的） */
    fun recentTurns(convId: Long, limit: Int = 12): List<StoredMsg> =
        forModel(messages(convId))
            .filter { it.role == "user" || it.role == "assistant" }
            .takeLast(limit.coerceIn(1, 60))

    /** ★★ 2026-12-05：某条消息前后 [radius] 条 —— `history_read` 的 around 模式
     *  ★★ 2026-12-06：同样剔掉失败痕迹（不然模型读到一条「⚠ 断网」会当成自己说过的话） */
    fun aroundMessage(convId: Long, msgId: Long, radius: Int = 5): List<StoredMsg> {
        val all = forModel(messages(convId)).filter { it.role == "user" || it.role == "assistant" }
        val i = all.indexOfFirst { it.id == msgId }
        if (i < 0) return emptyList()
        val r = radius.coerceIn(0, 20)
        return all.subList((i - r).coerceAtLeast(0), (i + r + 1).coerceAtMost(all.size)).toList()
    }

    /** 命中片段：关键词前后各 40 字；找不到关键词就截前 80 字（✗ 不编） */
    private fun snippetOf(text: String, q: String): String = HistoryIndex.snippet(text, q)

    // ───────────────────── ★★ 2026-12-05：会话标签 / 会话小结 ─────────────────────

    /** 写会话标签（逗号分隔；去空白、压成规范串）。空串 = 清掉 */
    fun setTags(convId: Long, tags: String): Boolean = runCatching {
        val norm = tags.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }.distinct()
            .joinToString(",")
        db().update(
            "conversations", ContentValues().apply { put("tags", norm) },
            "id=?", arrayOf(convId.toString()),
        ) >= 0
    }.getOrDefault(false)

    fun tagsOf(convId: Long): String = runCatching {
        db().rawQuery("SELECT tags FROM conversations WHERE id=?", arrayOf(convId.toString())).use { r ->
            if (r.moveToNext()) r.getString(0) ?: "" else ""
        }
    }.getOrDefault("")

    /** 一条会话的小结（没写过 ⇒ null；✗ 不编空串让人以为“总结过但是空的”） */
    data class ConvNote(
        val convId: Long,
        val updatedAt: Long,
        val summary: String,
        val keywords: String,
        /** ★★ 2026-12-05：整理到哪条消息（`messages.seq`）；0 = 还没整理过 */
        val lastSeq: Long = 0L,
    )

    fun noteOf(convId: Long): ConvNote? = runCatching {
        db().rawQuery(
            "SELECT conv_id, updated_at, summary, keywords, last_seq FROM conv_notes WHERE conv_id=?",
            arrayOf(convId.toString()),
        ).use { r ->
            if (r.moveToNext()) {
                ConvNote(r.getLong(0), r.getLong(1), r.getString(2) ?: "", r.getString(3) ?: "", r.getLong(4))
            } else null
        }
    }.getOrNull()

    /** ★★ 2026-12-05：这条会话自己的 system 提示词（空 = 不覆盖，走人格/内置） */
    fun systemPromptOf(convId: Long): String = runCatching {
        db().rawQuery("SELECT system_prompt FROM conversations WHERE id=?", arrayOf(convId.toString())).use { r ->
            if (r.moveToNext()) r.getString(0) ?: "" else ""
        }
    }.getOrDefault("")

    /** 写/清会话级 system（空串 ⇒ 恢复成"跟人格走"） */
    fun setSystemPrompt(convId: Long, text: String): Boolean = runCatching {
        db().update(
            "conversations", ContentValues().apply { put("system_prompt", text) },
            "id=?", arrayOf(convId.toString()),
        ) >= 0
    }.getOrDefault(false)

    // ─────────── ★★ 2026-12-05：整理游标（「什么时候该整理」的判据全在这几条） ───────────

    /** 这个会话里 user/assistant 的**最大 seq**（0 = 一条都没有）。整理成功后拿它当新游标 */
    fun maxMsgSeq(convId: Long): Long = runCatching {
        db().rawQuery(
            "SELECT COALESCE(MAX(seq),0) FROM messages WHERE conv_id=? AND role IN ('user','assistant')",
            arrayOf(convId.toString()),
        ).use { r -> if (r.moveToNext()) r.getLong(0) else 0L }
    }.getOrDefault(0L)

    /** 整理到哪了（没记录 ⇒ 0） */
    fun lastConsolidatedSeq(convId: Long): Long = noteOf(convId)?.lastSeq ?: 0L

    /** **待整理的消息条数**（= maxSeq - 游标）。0 = 没有新东西 */
    fun pendingMessages(convId: Long): Int {
        if (convId <= 0L) return 0
        val d = maxMsgSeq(convId) - lastConsolidatedSeq(convId)
        return if (d <= 0L) 0 else d.toInt()
    }

    /**
     * 取「游标之后」的消息（整理要用）：只 user/assistant，最多 [maxMessages] 条，
     * 且**只看最近 [withinDays] 天**的——刚开功能或导了一堆旧对话时，不该把整段历史喂给模型。
     */
    fun messagesSince(
        convId: Long,
        lastSeq: Long,
        maxMessages: Int = 40,
        withinDays: Int = 7,
    ): List<StoredMsg> {
        val since = System.currentTimeMillis() - withinDays * 24L * 3600_000L
        // ★★ 2026-12-06：整理也是「把消息喂给模型」⇒ 失败痕迹不进小结、不进提炼
        return forModel(messages(convId))
            .filter { it.role == "user" || it.role == "assistant" }
            .filter { it.seq > lastSeq && it.at >= since }
            .takeLast(maxMessages.coerceIn(1, 200))
    }

    /** 有待整理内容的会话 id（按最近更新排；切后台 / 启动补跑时用） */
    fun conversationsWithPending(limit: Int = 20, minMessages: Int = 1): List<Long> {
        val out = ArrayList<Long>()
        runCatching {
            db().rawQuery(
                """
                SELECT c.id FROM conversations c
                LEFT JOIN conv_notes n ON n.conv_id = c.id
                WHERE (SELECT COALESCE(MAX(m.seq),0) FROM messages m
                       WHERE m.conv_id = c.id AND m.role IN ('user','assistant'))
                      - COALESCE(n.last_seq, 0) >= ?
                ORDER BY c.updated_at DESC LIMIT ?
                """.trimIndent(),
                arrayOf(minMessages.toString(), limit.toString()),
            ).use { r -> while (r.moveToNext()) out += r.getLong(0) }
        }
        return out
    }

    /**
     * 写/覆盖小结（幂等：同一会话只一行；空 summary = 删掉这一行）。
     *
     * ★★ 2026-12-05：`lastSeq >= 0` 时一并推进「整理游标」——**只在整理成功后传**，
     * 失败就别传（传 -1），否则那段对话下次不会被重试。
     */
    fun saveNote(convId: Long, summary: String, keywords: String, lastSeq: Long = -1L): Boolean = runCatching {
        val s = summary.trim()
        if (convId <= 0L) return@runCatching false
        if (s.isEmpty()) {
            db().delete("conv_notes", "conv_id=?", arrayOf(convId.toString()))
            return@runCatching true
        }
        db().insertWithOnConflict(
            "conv_notes", null,
            ContentValues().apply {
                put("conv_id", convId)
                put("updated_at", System.currentTimeMillis())
                put("summary", s)
                put("keywords", keywords.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() }
                    .distinct().joinToString(","))
                if (lastSeq >= 0L) put("last_seq", lastSeq)
            },
            SQLiteDatabase.CONFLICT_REPLACE,
        ) >= 0
    }.getOrDefault(false)

    fun listAll(): List<Conversation> {
        val out = mutableListOf<Conversation>()
        db().rawQuery(
            """
            SELECT c.id, c.title, c.updated_at,
                   (SELECT COUNT(*) FROM messages m WHERE m.conv_id = c.id) AS n,
                   c.pinned, c.archived, c.folder_id, c.unread, c.tags
            FROM conversations c ORDER BY c.pinned DESC, c.updated_at DESC
            """.trimIndent(), null
        ).use { r ->
            while (r.moveToNext()) {
                out += Conversation(
                    r.getLong(0), r.getString(1), r.getLong(2), r.getInt(3),
                    pinned = r.getInt(4) == 1, archived = r.getInt(5) == 1, folderId = r.getLong(6),
                    unread = r.getInt(7) == 1, tags = r.getString(8) ?: "",
                )
            }
        }
        return out
    }

    /** 只问「有没有消息」，别为了判空把整段历史读出来（开场白播种每进一次会话都要问）。 */
    fun hasMessages(convId: Long): Boolean =
        db().rawQuery("SELECT 1 FROM messages WHERE conv_id=? LIMIT 1", arrayOf(convId.toString()))
            .use { it.moveToFirst() }

    fun personaOf(convId: Long): Long =
        db().rawQuery("SELECT persona_id FROM conversations WHERE id=?", arrayOf(convId.toString()))
            .use { if (it.moveToFirst()) it.getLong(0) else -1L }

    fun title(convId: Long): String =
        db().rawQuery("SELECT title FROM conversations WHERE id=?", arrayOf(convId.toString())).use {
            if (it.moveToFirst()) it.getString(0) else ""
        }

    fun rename(convId: Long, title: String) {
        db().update("conversations", ContentValues().apply { put("title", title) }, "id=?", arrayOf(convId.toString()))
    }

    /**
     * ★★ 2026-12-06：**按会话删一条**（失败痕迹的「重试」用：先把这条错误记录删掉，再重跑这一轮）。
     *
     * 比单参版多一道**归属核对** —— 传错会话号不会删掉别的会话里的消息
     * （这个入口是按钮点出来的，一个 0 或串号都不该造成误删）。
     * @return true = 真删了一行；false = 没有这一行 / 不属于这个会话
     */
    internal fun deleteMessage(convId: Long, msgId: Long): Boolean {
        if (convId <= 0L || msgId <= 0L) return false
        val owner = runCatching {
            db().rawQuery("SELECT conv_id FROM messages WHERE id=?", arrayOf(msgId.toString()))
                .use { if (it.moveToFirst()) it.getLong(0) else -1L }
        }.getOrDefault(-1L)
        if (owner != convId) return false
        return deleteMessage(msgId) > 0
    }

    /**
     * ★★ r279（A1）：**删除单条消息**（位置卡片的「删除」用；也顺手清掉它的收藏行/分支选中态）。
     *   ✗ 不改 schema、✗ 不碰其它消息。
     */
    fun deleteMessage(id: Long): Int {
        if (id <= 0) return 0
        runCatching { db().delete("favorites", "msg_id=?", arrayOf(id.toString())) }
        runCatching { db().delete("branch_active", "parent_id=?", arrayOf(id.toString())) }
        return db().delete("messages", "id=?", arrayOf(id.toString()))
    }

    fun delete(convId: Long) {
        // ★★ r232（乙-43）：删会话 ⇒ 连带清掉它的收藏（✗ 不留悬空条目）
        runCatching { db().delete("favorites", "conv_id=?", arrayOf(convId.toString())) }
        // ★★ r233（乙-44 · A2）：连带清分支选中态（✗ 不留悬空）
        runCatching { db().delete("branch_active", "conv_id=?", arrayOf(convId.toString())) }
        db().delete("messages", "conv_id=?", arrayOf(convId.toString()))
        db().delete("conversations", "id=?", arrayOf(convId.toString()))
    }

    private fun touch(convId: Long) {
        db().update(
            "conversations",
            ContentValues().apply { put("updated_at", System.currentTimeMillis()) },
            "id=?", arrayOf(convId.toString())
        )
    }

    /**
     * 本地兜底标题：模型没给出标题时用（首条用户消息前 12 字 + …）。
     * ★ 我们的做法：不把命运交给模型 —— 生成失败就退回本地截断，不留空标题，
     *   所以**不在发送时就改名**，而是等模型结果；失败才退回这里。
     */
    fun fallbackTitle(convId: Long): String? {
        val first = messages(convId).firstOrNull { it.role == "user" }?.content?.trim() ?: return null
        if (first.isBlank()) return null
        val t = first.replace('\n', ' ')
        return if (t.length <= 12) t else t.substring(0, 12) + "…"
    }

    // ---------------- 消息 ----------------

    /** ★★ r233（乙-44 · A2）：分支计算的行（只读 id/seq/role/parent_id/branch） */
    private data class MsgRow(val id: Long, val seq: Long, val role: String, val rawParent: Long, val rawBranch: Int)

    private fun rowsOf(convId: Long): List<MsgRow> {
        val out = mutableListOf<MsgRow>()
        db().rawQuery(
            "SELECT id, seq, role, parent_id, branch FROM messages WHERE conv_id=? ORDER BY seq ASC",
            arrayOf(convId.toString()),
        ).use { r ->
            while (r.moveToNext()) out += MsgRow(r.getLong(0), r.getLong(1), r.getString(2) ?: "", r.getLong(3), r.getInt(4))
        }
        return out
    }

    /**
     * ★★ r233（乙-44 · A2）：**有效父/分支**。
     *   · user 行 ⇒ parent=0 / branch=0
     *   · 回应行（assistant/tool/…）⇒ 显式 parent_id 优先；parent_id=0（**老数据/导入**）⇒ 回推到
     *     「最近一条在它前面的 user」⇒ ✗ 不改老行、✗ 不丢消息（默认就是 0 号原始分支）。
     */
    private fun effective(rows: List<MsgRow>): Map<Long, Pair<Long, Int>> {
        val out = HashMap<Long, Pair<Long, Int>>()
        var lastUser = 0L
        for (row in rows) {
            if (row.role == "user") {
                lastUser = row.id
                out[row.id] = 0L to 0
            } else {
                val p = if (row.rawParent > 0L) row.rawParent else lastUser
                out[row.id] = p to row.rawBranch
            }
        }
        return out
    }

    /** ★ 可见集：parent=0 恒可见（user/系统）；否则只显该 parent **当前选中**分支的那几条 */
    private fun visibleIds(convId: Long, rows: List<MsgRow>, eff: Map<Long, Pair<Long, Int>>): Set<Long> {
        val active = runCatching { BranchRepo.activeMap(convId) }.getOrDefault(emptyMap())
        val out = HashSet<Long>()
        for (row in rows) {
            val (p, b) = eff[row.id] ?: (0L to 0)
            if (p == 0L || b == (active[p] ?: 0)) out += row.id
        }
        return out
    }

    /** ★★ r233：可见消息（**当前分支**）—— UI / 导出的读法 */
    fun messages(convId: Long): List<StoredMsg> {
        val rows = rowsOf(convId)
        val eff = effective(rows)
        val vis = visibleIds(convId, rows, eff)
        val out = mutableListOf<StoredMsg>()
        db().rawQuery(
            "SELECT id, seq, role, content, tool_calls, tool_call_id, tool_name, cmd, status, created_at, reasoning, attachments, response_items " +
                "FROM messages WHERE conv_id=? ORDER BY seq ASC",
            arrayOf(convId.toString())
        ).use { r ->
            while (r.moveToNext()) {
                val id = r.getLong(0)
                if (id !in vis) continue
                val e = eff[id]
                out += StoredMsg(
                    id = id,
                    seq = r.getLong(1),
                    role = r.getString(2),
                    content = r.getString(3) ?: "",
                    toolCalls = parseToolCalls(r.getString(4)),
                    toolCallId = r.getString(5),
                    toolName = r.getString(6),
                    cmd = r.getString(7),
                    status = r.getString(8),
                    at = r.getLong(9),
                    // ★★ r240（乙-51 · A12）：思考段 / 附件 —— UI 回放要用（以前只给导出用 ✗）
                    reasoning = r.getString(10),
                    attachments = r.getString(11),
                    responseItems = r.getString(12),
                    parentId = e?.first ?: 0L,
                    branch = e?.second ?: 0,
                )
            }
        }
        return out
    }

    /** ★★ r233：**全部**消息（含隐藏分支）—— 自检/钩子用；✗ UI 不走它 */
    fun messagesRaw(convId: Long): List<StoredMsg> {
        val out = mutableListOf<StoredMsg>()
        db().rawQuery(
            "SELECT id, seq, role, content, tool_calls, tool_call_id, tool_name, cmd, status, created_at, parent_id, branch " +
                "FROM messages WHERE conv_id=? ORDER BY seq ASC",
            arrayOf(convId.toString())
        ).use { r ->
            while (r.moveToNext()) {
                out += StoredMsg(
                    id = r.getLong(0), seq = r.getLong(1), role = r.getString(2) ?: "",
                    content = r.getString(3) ?: "", toolCalls = parseToolCalls(r.getString(4)),
                    toolCallId = r.getString(5), toolName = r.getString(6), cmd = r.getString(7),
                    status = r.getString(8), at = r.getLong(9),
                    parentId = r.getLong(10), branch = r.getInt(11),
                )
            }
        }
        return out
    }

    /** ★★ r233（乙-44 · A2）：每条 user 消息的分支情况（count = 有几个分支，active = 当前选中） */
    fun branchStates(convId: Long): Map<Long, BranchInfo> {
        val rows = rowsOf(convId)
        val eff = effective(rows)
        val active = runCatching { BranchRepo.activeMap(convId) }.getOrDefault(emptyMap())
        val byParent = HashMap<Long, MutableSet<Int>>()
        for (row in rows) {
            if (row.role == "user") continue
            val (p, b) = eff[row.id] ?: continue
            if (p == 0L) continue
            byParent.getOrPut(p) { HashSet() }.add(b)
        }
        return byParent.mapValues { (p, set) -> BranchInfo(set.size, active[p] ?: 0) }
    }

    /** ★★ r233：下一个分支号（≥1；0 恒为原始回答） */
    fun nextBranch(convId: Long, userMid: Long): Int {
        val rows = rowsOf(convId)
        val eff = effective(rows)
        var mx = 0
        for (row in rows) {
            val (p, b) = eff[row.id] ?: continue
            if (p == userMid) mx = maxOf(mx, b)
        }
        return mx + 1
    }

    /** ★★ r233：就地改一条消息的文本（编辑 user 消息用）—— ✗ 不动其他列、✗ 不丢行 */
    fun editMessage(msgId: Long, newContent: String): Int {
        val n = db().update(
            "messages", ContentValues().apply { put("content", newContent) },
            "id=?", arrayOf(msgId.toString()),
        )
        return n
    }

    /** ★ 追加一条消息（tool_call / tool_result 都走这里）—— 返回消息 id */
    fun append(
        convId: Long, msg: ChatMsg, status: String? = null, parentId: Long = 0L, branch: Int = 0,
        reasoning: String? = null, attachmentsJson: String? = null, responseItemsJson: String? = null,
    ): Long {
        val nextSeq = nextSeq(convId)
        val cv = ContentValues().apply {
            put("conv_id", convId)
            put("seq", nextSeq)
            put("role", msg.role)
            put("content", msg.content)
            put("tool_calls", if (msg.toolCalls.isEmpty()) null else toolCallsJson(msg.toolCalls))
            put("tool_call_id", msg.toolCallId)
            put("tool_name", null as String?)
            put("status", status)
            put("parent_id", parentId)
            put("branch", branch)
            // ★★ r240（乙-51 · A12）：思考段 / 附件也随普通对话落库（以前只有导入会写 ✗）
            put("reasoning", reasoning)
            put("attachments", attachmentsJson)
            put("response_items", responseItemsJson)
            put("created_at", System.currentTimeMillis())
        }
        val id = db().insert("messages", null, cv)
        touch(convId)
        return id
    }

    /** tool 结果专用（带命令原文，UI 才能还原成工具卡） */
    fun appendTool(convId: Long, toolName: String, cmd: String, output: String, status: String, callId: String? = null, parentId: Long = 0L, branch: Int = 0): Long {
        val nextSeq = nextSeq(convId)
        val cv = ContentValues().apply {
            put("conv_id", convId)
            put("seq", nextSeq)
            put("role", "tool")
            put("content", output)
            put("cmd", cmd)
            put("tool_name", toolName)
            put("tool_call_id", callId)
            put("status", status)          // ok / timeout / error（含 exit/ms 等回显信息）
            put("parent_id", parentId)
            put("branch", branch)
            put("created_at", System.currentTimeMillis())
        }
        val id = db().insert("messages", null, cv)
        touch(convId)
        return id
    }

    /**
     * ★★ r193（乙-2）：把某次工具调用的**输出回填**（内联 ASK 卡「答了 ⇒ 作为该工具输出回填」）。
     *   按 `tool_call_id` 找最近一条 tool 消息，改它的 content（并刷新 updated_at）。
     * @return 改了几行（0 = 没找着，不报错，只回 0）
     */
    fun updateToolResult(convId: Long, callId: String, output: String): Int {
        if (callId.isBlank()) return 0
        val id = db().rawQuery(
            "SELECT id FROM messages WHERE conv_id=? AND role='tool' AND tool_call_id=? ORDER BY seq DESC LIMIT 1",
            arrayOf(convId.toString(), callId),
        ).use { if (it.moveToFirst()) it.getLong(0) else -1L }
        if (id < 0) return 0
        val n = db().update(
            "messages", ContentValues().apply { put("content", output) },
            "id=?", arrayOf(id.toString()),
        )
        touch(convId)
        return n
    }

    private fun nextSeq(convId: Long): Long =
        db().rawQuery("SELECT IFNULL(MAX(seq),0)+1 FROM messages WHERE conv_id=?", arrayOf(convId.toString()))
            .use { if (it.moveToFirst()) it.getLong(0) else 1L }

    /**
     * ★★ 乙-16（r207）：批量导入包一层**事务**。
     *   教训（实测两次被杀）：1.3w 条 insert 逐条 autocommit ⇒ 慢（分钟级）+ CPU 狂吃
     *   ⇒ HyperOS 后台“过度占用 CPU”直接把 App 杀（`Killing … excessive cpu`）。
     *   同一连接包事务 ⇒ 数十秒降到**秒级**。
     */
    fun transaction(block: () -> Unit) {
        val db = db()
        db.beginTransaction()
        try { block(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    // ---------------- ★★ 乙-16（r207）：外部包导入专用写入口（★ 保真：自带 seq/时间/思考段/附件） ----------------

    /**
     * 导入一个会话（保留原字段：标题 / 人格 / 原创建与更新时间）。
     * ★ 不复用 [newConversation]（那个会写当前 `persona_id` 和 now()）。
     */
    fun importConversation(title: String, personaId: Long, createdAt: Long, updatedAt: Long): Long =
        db().insert("conversations", null, ContentValues().apply {
            put("title", title.ifBlank { Defaults.TITLE })
            put("persona_id", personaId)
            put("created_at", createdAt)
            put("updated_at", updatedAt)
        })

    /**
     * 导入一条消息 —— ★ 保留 seq / created_at / 思考段 / 附件列（✗ 不静默丢字段）。
     * @param toolCallsJson assistant 的 tool_call 数组(JSON)，无 ⇒ null
     */
    fun importMessage(
        convId: Long, seq: Long, role: String, content: String,
        toolCallsJson: String? = null, toolCallId: String? = null, toolName: String? = null,
        cmd: String? = null, status: String? = null,
        createdAt: Long = System.currentTimeMillis(), reasoning: String? = null, attachmentsJson: String? = null,
    ): Long = db().insert("messages", null, ContentValues().apply {
        put("conv_id", convId); put("seq", seq); put("role", role); put("content", content)
        put("tool_calls", toolCallsJson); put("tool_call_id", toolCallId); put("tool_name", toolName)
        put("cmd", cmd); put("status", status); put("created_at", createdAt)
        put("reasoning", reasoning); put("attachments", attachmentsJson)
    })

    // ---------------- ★★ r229（乙-40）：导出用读取 ----------------

    /** 会话元数据（导出归档头部用） */
    fun meta(convId: Long): ConvMeta? =
        db().rawQuery(
            "SELECT id, title, persona_id, created_at, updated_at FROM conversations WHERE id=?",
            arrayOf(convId.toString()),
        ).use { r ->
            if (r.moveToFirst()) ConvMeta(r.getLong(0), r.getString(1) ?: "", r.getLong(2), r.getLong(3), r.getLong(4))
            else null
        }

    /** 全量消息（带 reasoning / attachments；★ 分支口径：只出**当前分支**，与界面所见一致）—— 导出专用，✗ 不改 UI 的 [messages] */
    fun messagesFull(convId: Long): List<StoredMsgFull> {
        val rows = rowsOf(convId)
        val eff = effective(rows)
        val vis = visibleIds(convId, rows, eff)
        val out = mutableListOf<StoredMsgFull>()
        db().rawQuery(
            "SELECT id, seq, role, content, tool_calls, tool_call_id, tool_name, cmd, status, reasoning, attachments, created_at " +
                "FROM messages WHERE conv_id=? ORDER BY seq ASC",
            arrayOf(convId.toString()),
        ).use { r ->
            while (r.moveToNext()) {
                val id = r.getLong(0)
                if (id !in vis) continue
                val e = eff[id]
                out += StoredMsgFull(
                    id = id, seq = r.getLong(1), role = r.getString(2) ?: "",
                    content = r.getString(3) ?: "", toolCalls = parseToolCalls(r.getString(4)),
                    toolCallId = r.getString(5), toolName = r.getString(6), cmd = r.getString(7),
                    status = r.getString(8), reasoning = r.getString(9), attachments = r.getString(10),
                    at = r.getLong(11),
                    parentId = e?.first ?: 0L, branch = e?.second ?: 0,
                )
            }
        }
        return out
    }

    /** ★ 导出测试钩子：按标题前缀找会话 id（✗ 只用于自检，正常流程不用） */
    fun idsByTitlePrefix(prefix: String): List<Long> {
        val out = mutableListOf<Long>()
        db().rawQuery("SELECT id FROM conversations WHERE title LIKE ?", arrayOf(prefix + "%")).use { r ->
            while (r.moveToNext()) out += r.getLong(0)
        }
        return out
    }

    // ---------------- JSON ----------------

    private fun toolCallsJson(list: List<ToolCall>): String {
        val arr = JSONArray()
        list.forEach { tc ->
            arr.put(JSONObject().apply {
                put("id", tc.id); put("name", tc.name); put("args", tc.argsJson)
            })
        }
        return arr.toString()
    }

    private fun parseToolCalls(s: String?): List<ToolCall> {
        if (s.isNullOrBlank()) return emptyList()
        return runCatching {
            val arr = JSONArray(s)
            (0 until arr.length()).map { i ->
                val o = arr.getJSONObject(i)
                ToolCall(o.optString("id"), o.optString("name"), o.optString("args"))
            }
        }.getOrDefault(emptyList())
    }
}
