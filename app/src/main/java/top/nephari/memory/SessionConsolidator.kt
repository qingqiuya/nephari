package top.nephari.memory

import android.content.Context
import org.json.JSONObject
import top.nephari.ModelRole
import top.nephari.Prefs
import top.nephari.data.ConversationRepo
import top.nephari.data.StoredMsg
import top.nephari.engine.ChatApiFactory

/**
 * ★★ 2026-12-05：**会话整理**（“整理”这一步真正干活的地方）。
 *
 * 一次整理做两件事（作者 2026-12-05 定的口径）：
 *   ① **会话小结** —— 谈了什么 → 结论 → 还没完的，写进 `conv_notes`（下次进会话先看它）；
 *   ② **兜底拾漏** —— 这段对话里“跨会话仍然成立”的事实/偏好/决定，走 [MemoryKnown.writeOrMerge]
 *      （库里已有同一条 ⇒ 就地改；没有 ⇒ 新增，[MemoryStore] 自带去重，不会多出一条矛盾的）。
 *
 * 三条纪律：
 *   · **失败不推进游标** —— `last_seq` 只在写成功后才动，否则那段对话就永远没人管了；
 *   · **不喂整段历史** —— 只取游标之后、最近 7 天、最多 40 条；
 *   · **用压缩岗的端点**（`ModelRole.COMPRESS`）—— 别拿最贵的模型干最费钱的活；
 *     它没配就回落主模型（`endpointFor` 本来就这么回落）。
 *
 * ★★ 2026-12-06（作者）：**写记忆前先看库里已有什么**。
 *   以前这里和前一阵子的 [MemoryDream] 一样是「闭着眼睛写」：同一件事换个说法就多出一条。
 *   现在整理前先拿这段对话去库里捞 8 条相关老记忆摆进 prompt，模型可回填 `merge_into_id`，
 *   由 [MemoryKnown.writeOrMerge] **就地合并**（owner 闸、回落、留痕都和做梦一个口子）。
 *
 * 触发由 [ConsolidateScheduler] 决定，跑在 `BackgroundAgentService`（前台服务）里。
 */
object SessionConsolidator {

    /** 模型给的一条长期记忆（★ mergeInto > 0 = 模型点名要改库里那一条，0 = 当新事实写） */
    data class MemoryItem(val content: String, val tags: String, val mergeInto: Long = 0L)

    /** 解析出来的草稿（纯数据，便于单测） */
    data class Draft(
        val summary: String,
        val keywords: String,
        val tags: String,
        val memory: List<MemoryItem>,
    )

    data class Outcome(val ok: Boolean, val note: String)

    private const val MAX_MESSAGES = 40

    fun run(ctx: Context, convId: Long): Outcome {
        if (convId <= 0L) return Outcome(false, "会话 id 无效")
        runCatching { Prefs.init(ctx) }
        runCatching { MemoryStore.init(ctx) }
        runCatching { ConversationRepo.init(ctx) }

        val lastSeq = runCatching { ConversationRepo.lastConsolidatedSeq(convId) }.getOrDefault(0L)
        val msgs = runCatching { ConversationRepo.messagesSince(convId, lastSeq, MAX_MESSAGES) }
            .getOrDefault(emptyList())
        if (msgs.isEmpty()) return Outcome(true, "没有新内容（游标已是最新）")

        val existing = runCatching { ConversationRepo.noteOf(convId) }.getOrNull()
        val transcript = renderTranscript(msgs)
        // ★★ 2026-12-06：先看库里已有什么 —— 不捞到就照占位走（检索失败不能成为不整理的理由）
        val knownSection = MemoryKnown.section(MemoryKnown.pick(transcript))
        val prompt = buildPrompt(existing?.summary.orEmpty(), knownSection, transcript)

        // ★ 压缩岗端点（没配就回落主模型）；拿不到端点就如实失败，✗ 不硬发
        val ep = runCatching { Prefs.endpointFor(ModelRole.COMPRESS) }.getOrNull()
            ?: return Outcome(false, "没有可用的模型端点（压缩岗与主模型都没配）")
        val raw = runCatching { ChatApiFactory.of(ep).chatTextOnce(prompt, maxTokens = 1200).content }
            .getOrElse { return Outcome(false, "调用模型失败：${it.javaClass.simpleName} ${it.message}") }

        val draft = parseDraft(raw)
            ?: return Outcome(false, "模型输出不是预期 JSON（前 120 字：${raw.take(120)}）")
        if (draft.summary.isBlank() && draft.memory.isEmpty()) {
            return Outcome(false, "模型没给出小结也没给记忆 ⇒ 不推进游标，下次重试")
        }

        // ① 会话小结（成功才推进游标）
        val newSeq = runCatching { ConversationRepo.maxMsgSeq(convId) }.getOrDefault(0L)
        val saved = draft.summary.isNotBlank() &&
            runCatching { ConversationRepo.saveNote(convId, draft.summary, draft.keywords, newSeq) }
                .getOrDefault(false)
        if (!saved && draft.memory.isEmpty()) {
            return Outcome(false, "写小结失败（数据库没接受）")
        }

        // ② 标签：**合并**到已有的，不覆盖用户/模型以前打的
        if (draft.tags.isNotBlank()) {
            runCatching {
                val old = ConversationRepo.tagsOf(convId)
                val merged = (old.split(',', '，') + draft.tags.split(',', '，'))
                    .map { it.trim() }.filter { it.isNotEmpty() }.distinct().joinToString(",")
                ConversationRepo.setTags(convId, merged)
            }
        }

        // ③ 兜底拾漏：逐条走 writeOrMerge（有 merge 目标就地合并；自带去重；失败单条不致命）
        var added = 0
        var merged = 0
        var orphan = 0              // 点名要改的那条不可用 ⇒ 已回落新增的条数
        draft.memory.forEach { m ->
            if (m.content.length < 4) return@forEach
            val action = runCatching {
                MemoryKnown.writeOrMerge(
                    content = m.content,
                    tags = m.tags,
                    mergeInto = m.mergeInto,
                    source = "consolidate",
                )
            }.getOrNull() ?: return@forEach
            when (action) {
                "add" -> added++
                "update" -> merged++
                // ★ 回落新增：内容写进去了（算新增），但「模型想改的那条改了」是假话 —— 两头都要报
                "orphan" -> { added++; orphan++ }
                else -> Unit       // reject：共享只读，没写进去
            }
        }
        // ★ 小结写成功才推进游标（记忆条目失败不影响游标 —— 那段对话的“印象”已经留下了）
        if (!saved && draft.summary.isNotBlank()) {
            return Outcome(false, "小结没写进去 ⇒ 游标不动")
        }
        return Outcome(
            true,
            "已整理：小结 ${draft.summary.length} 字 · 记忆 +$added / 合并 $merged" +
                (if (orphan > 0) " · $orphan 条的 merge 目标不可用，已改走新增" else ""),
        )
    }

    // ───────────────────────── 纯逻辑（可单测） ─────────────────────────

    /** 把对话渲染成「用户：… / 助手：…」的文本（每条截 400 字，与做梦同口径）
     *  ★★ 2026-12-06：跳过**失败痕迹**（role=error / 老数据的 `⚠ ` 助手条）——
     *    它不是对话，写进小结只会让模型以为“她说自己断网了” */
    internal fun renderTranscript(msgs: List<StoredMsg>): String = buildString {
        msgs.forEach { m ->
            if (m.role != "user" && m.role != "assistant") return@forEach
            if (top.nephari.data.isErrorLike(m.role, m.content)) return@forEach
            val body = m.content.trim()
            if (body.length < 2) return@forEach
            append(if (m.role == "user") "用户：" else "助手：")
            appendLine(body.take(400))
        }
    }.trim()

    /**
     * 整理用的 prompt。
     * ★ 段序固定为「已有小结 → 库里已有的相关记忆 → 新增的对话」：先看旧账，再看新话，
     *   模型才能对着老条目决定「改那条」还是「另开一条」。
     */
    internal fun buildPrompt(existingSummary: String, knownSection: String, transcript: String): String = listOf(
        // ★ 逐段 trimIndent 再拼：「怎么回填 merge_into_id」那段和做梦共用（[MemoryKnown.promptRule]），
        //   它自带缩进，摆进模板中间会被外层 trimIndent 拉偏
        """
            你在给一段对话写「会话小结」，并顺手判断有没有值得写进长期记忆的东西。

            【会话小结】120～300 字，写清三件事：谈了什么 → 结论是什么 → 还有什么没完。
            【长期记忆】只在**跨会话仍然成立**时才写（换一个会话、换一个角色照样对的事实 / 偏好 / 决定）。
              · 只对这一场成立的过程、进展、临时状态 —— 不写，小结里本来就有；
              · 没有就给空数组，不要为了有产出硬凑。
        """.trimIndent(),
        MemoryKnown.promptRule(),
        "",
        "只输出 JSON，不要解释、不要代码块：",
        "{\"summary\":\"…\",\"keywords\":\"k1,k2,k3\",\"tags\":\"短词,短词\"," +
            "\"memory\":[{\"content\":\"一句独立可读的事实\",\"tags\":\"可选\",\"merge_into_id\":0}]}",
        "",
        "【已有小结】（可能为空；改写时把仍然成立的部分保留下来）",
        existingSummary.ifBlank { "（无）" },
        "",
        "【库里已有的相关记忆（供合并参考）】",
        knownSection,
        "",
        "【新增的对话】",
        transcript,
    ).joinToString("\n")

    /**
     * 解析模型输出：容忍 ``` 围栏与前后废话，取第一个 `{` 到最后一个 `}`。
     * 解析不出来 ⇒ null（调用方据此**不推进游标**）。
     */
    internal fun parseDraft(raw: String): Draft? {
        val start = raw.indexOf('{')
        val end = raw.lastIndexOf('}')
        if (start < 0 || end <= start) return null
        val json = runCatching { JSONObject(raw.substring(start, end + 1)) }.getOrNull() ?: return null
        val summary = json.optString("summary").trim()
        val memory = ArrayList<MemoryItem>()
        json.optJSONArray("memory")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val c = o.optString("content").trim()
                // ★ 缺字段 / null / 非数字 / 负数 ⇒ 0（＝不合并），与做梦同一口径
                if (c.isNotEmpty()) memory += MemoryItem(c, o.optString("tags").trim(), MemoryKnown.mergeIntoId(o))
            }
        }
        if (summary.isEmpty() && memory.isEmpty()) return null
        return Draft(
            summary = summary,
            keywords = json.optString("keywords").trim(),
            tags = json.optString("tags").trim(),
            memory = memory,
        )
    }
}
