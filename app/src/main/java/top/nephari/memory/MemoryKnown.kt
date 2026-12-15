package top.nephari.memory

import org.json.JSONObject

/**
 * ★★ 2026-12-06：**「库里已有的相关记忆」** —— 提炼/整理**之前**先摆给模型看的那一段。
 *
 * 以前两条路（[MemoryDream] 夜间做梦、[SessionConsolidator] 及时整理）都是「闭着眼睛写」：
 * 同一件事换个说法就多出一条、措辞还互相打架。现在统一成同一个动作：
 *
 *   ① [pick] 用一段对话去库里捞相关条目（只读、不动访问计数）；
 *   ② [section] 把它们渲染成 prompt 里那一段（一条一行，只给 id/标题/正文开头）；
 *   ③ [promptRule] 把「怎么回填 merge_into_id」的要求写死成一段共用措辞；
 *   ④ 模型回填了 [mergeIntoId] 就 [writeOrMerge]：命中且是我 owner 的就**就地改**，否则回落新增。
 *
 * 三条纪律（两条路共用）：
 *   · **合并前必须过 owner/归档闸** —— [MemoryStore.update] 自己**不查 owner**，只按 id 改，
 *     裸调等于给了模型一把能改别人条目的钥匙；
 *   · **不改访问计数** —— 整理不是"用到"，[pick] 一律 `touchOnHit=false`；
 *   · **回落要如实报数** —— merge 目标不可用时悄悄新增、事后不吭声，等于把「我改了」写成「我又加了」。
 */
object MemoryKnown {

    /** ★ 库里已有的一条（**只留摆进 prompt 需要的三个字段**，整条塞进去 8 条就挤爆上下文） */
    data class Item(val id: Long, val title: String, val content: String)

    /** 库里一条都没有时的占位（写死在纯函数里，单测钉住） */
    const val NONE = "（库里还没有相关记忆）"

    /** 每条已知记忆在 prompt 里占的正文长度（60 字够认出"是不是同一件事"） */
    private const val CONTENT_PREVIEW = 60

    /** 已知记忆没设标题时的兜底长度 */
    private const val TITLE_FALLBACK = 24

    /** 捞几条老记忆给模型参考（8 条 × 约 100 字，别再往上加） */
    const val LIMIT = 8

    /** 去检索时用的 query 长度（对话前 2000 字足够定位主题） */
    private const val QUERY_CHARS = 2000

    /**
     * 用一段对话去库里捞相关条目。
     *
     * ★ `touchOnHit=false`：整理流程**不该改访问计数**（hits 是"被用到"的信号，不是"被整理过"）
     * ★ 捞不动（库没 init / 检索抛错）⇒ 返回空列表，调用方照 [NONE] 走 —— 不因为检索失败就不整理。
     */
    fun pick(text: String): List<Item> = runCatching {
        MemoryStore.search(
            query = text.take(QUERY_CHARS),
            limit = LIMIT,
            touchOnHit = false,
        ).map { Item(it.id, it.title, it.content) }
    }.getOrDefault(emptyList())

    /**
     * 把已有记忆排成 prompt 里那一段：一条一行，只给 id、标题、正文开头。
     * 例：`- id=12 标题：NAS 镜像路径 → 内容开头：ISO 统一放 /mnt/raid6/nas/mirrors/isos/…`
     * 一条都没有 ⇒ [NONE]（模型看到这句就知道"没有可合并的"）。
     */
    fun section(items: List<Item>): String {
        if (items.isEmpty()) return NONE
        return items.joinToString("\n") { m ->
            val title = m.title.trim()
                .ifBlank { m.content.trim().take(TITLE_FALLBACK) }
                .ifBlank { "（无标题）" }
            val body = m.content.trim()
            val preview = when {
                body.isEmpty() -> "（空）"
                body.length <= CONTENT_PREVIEW -> body
                else -> body.take(CONTENT_PREVIEW) + "…"
            }
            "- id=${m.id} 标题：$title → 内容开头：$preview"
        }
    }

    /**
     * prompt 里要求模型回填 `merge_into_id` 的那几行（两条路径**共用同一段措辞**）。
     *
     * ★ 为什么共用：措辞一变，模型在两条路上的表现就不一样了；同一件事在梦里合并、在整理里又拆两条，
     *   用户看到的是「记忆自己在打架」。
     */
    fun promptRule(): String = """
        · **同一件事不要拆成两条**：一台机器、一个路径、一条规则只留一条
        · 这条事实与「库里已有的相关记忆」里**某条讲的是同一件事**（更新、补充、纠正）⇒
          把那条的 id 填进 merge_into_id，并且 content 必须给**合并后的完整一句话**
          （不是「补充：xxx」这种补丁式写法，也别丢老条目里仍然成立的信息）
        · 是全新主题 ⇒ merge_into_id 不填（或填 0）
        · 只填「库里已有的相关记忆」里真实出现过的 id；没把握就填 0，宁可新增也别瞎猜
    """.trimIndent()

    /**
     * 解析一条候选里的 `merge_into_id`：缺字段/解析不了/≤0 一律当 0（＝不合并）。
     * ★ 模型偶尔会把数字写成字符串（`"3"`），也认 —— 但**不认负数**（负数不是合法 id）。
     */
    fun mergeIntoId(o: JSONObject): Long {
        val v = o.opt("merge_into_id") ?: return 0L
        val n = when (v) {
            is Number -> v.toLong()
            is String -> v.trim().toLongOrNull() ?: 0L
            else -> 0L
        }
        return if (n > 0L) n else 0L
    }

    /**
     * 有 merge 目标就合并、没有就新增。
     *
     * @return `"update"` = 就地改了那一条；`"add"` / `"update"` / `"reject"` = 没指定目标，
     *         原样是 [MemoryStore.write] 的判定；`"orphan"` = **点名要改的那条不可用**，
     *         已回落新增（调用方要**单独报数**，别让它悄悄混进新增里）。
     *
     * ★ 回落不是"算了"：目标可能不存在、是别人的、已归档、或改失败 —— 这几种都**不改别人条目**，
     *   而是把内容当新事实写一遍，让 [MemoryStore.write] 自己去重。
     */
    fun writeOrMerge(
        content: String,
        tags: String,
        title: String = "",
        main: Boolean = false,
        mergeInto: Long = 0L,
        source: String,
    ): String {
        val text = content.trim()
        if (text.isEmpty()) return "reject"          // 空正文不写（write 会 require 抛错，别让它炸到这里）
        val me = MemoryStore.viewerId()
        var orphan = false
        if (mergeInto > 0L) {
            // ★★ 合并前**必须**过 owner/归档闸（update 本身不查 owner，只按 id 改 —— 不能裸调）
            val hit = runCatching { MemoryStore.byIdForMerge(mergeInto, me) }.getOrNull()
            if (hit != null) {
                val ok = runCatching {
                    MemoryStore.update(
                        id = mergeInto,
                        content = text,
                        tags = tags.ifBlank { null },
                        actor = me,                 // ★ 留痕：这条正文被谁改的
                    )
                }.getOrDefault(false)
                if (ok) return "update"
            }
            orphan = true                            // 不存在 / 别人的 / 已归档 / 改失败 ⇒ 回落新增
        }
        val r = runCatching {
            MemoryStore.write(
                content = text,
                source = source,
                tags = tags,
                main = main,
                title = title,
            )
        }.getOrNull() ?: return "reject"        // 写库抛错 ⇒ 什么都没落地，别报成“已新增”
        return if (orphan) "orphan" else r.first
    }
}
