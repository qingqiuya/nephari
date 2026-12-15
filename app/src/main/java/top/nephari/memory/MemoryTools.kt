package top.nephari.memory

import org.json.JSONObject

/**
 * 记忆工具（结构化参数版）—— 给模型调的几个动作。
 *
 * ★ 与 `ToolRegistry` 里那批"单字符串参数"的工具不同，记忆工具需要 **id + content** 这类结构化参数，
 *   所以走 `ToolRegistry.runTool()` 的分支，直接吃原始 `argsJson`。
 *
 * ★★ r202（乙-11）：接上**单条级 scope**（设计 §3 / §4）：
 *   · `memory_write` **默认私有**（不声明 scope ⇒ 私有）✓
 *   · `memory_update` / `memory_delete` 只能改**自己 owner** 的（别人的 ⇒ 让走 `memory_edit_source`）
 *   · `memory_share(id, targets[] | global)` / `memory_unshare(id)` ✓
 *   · `memory_edit_source(id, content)` ⇒ ★ 改的就是那一份（A、B 同时变），**留痕** ✓
 *   · ★ 共享 = 可见 ≠ 可改：被别人共享来的条目默认**只读**
 */
object MemoryTools {

    /** 把 "2,3" / "默认人格,测试A" / "global" 解析成 (global, ids) */
    private fun resolveTargets(raw: String?): Pair<Boolean, List<Long>> {
        val s = (raw ?: "").trim()
        if (s.isEmpty()) return false to emptyList()
        if (s.equals("global", true) || s == "全局") return true to emptyList()
        val clean = s.removePrefix("share:").removePrefix("共享:")
        val personas = runCatching { top.nephari.data.PersonaStore.list() }.getOrDefault(emptyList())
        val ids = clean.split(',', '，').mapNotNull { tok ->
            val t = tok.trim()
            if (t.isEmpty()) null
            else t.toLongOrNull() ?: personas.firstOrNull { it.name == t }?.id
        }.distinct().sorted()
        return false to ids
    }

    fun run(name: String, argsJson: String?): String {
        val o = try { JSONObject(argsJson ?: "{}") } catch (_: Exception) { JSONObject() }
        val me = MemoryStore.viewerId()
        return try {
            when (name) {
                "memory_write" -> {
                    // ★ 2026-10-17：title 可选（留空 = 取正文首句）

                    val content = o.optString("content").trim()
                    if (content.isEmpty()) return "memory_write 需要 content"
                    val tags = o.optString("tags", "")
                    val main = o.optBoolean("main", false)
                    // ★★ r202：默认私有；可显式声明 scope（private / global / share:2,3 / 人名逗号）
                    val (gl, ids) = resolveTargets(o.optString("scope", ""))
                    val scope = if (gl) "global" else if (ids.isNotEmpty()) "share:" + ids.joinToString(",") else "private"
                    val title = o.optString("title", "").trim()
                    val (action, id) = MemoryStore.write(
                        content, source = "model", tags = tags, main = main, owner = me, scope = scope,
                        title = title,
                    )
                    val s = MemoryStore.stats()
                    val budget = "当前 ${s.count} 条（核心 ${s.mainCount} / 按需 ${s.externalCount}）；常驻注入 ${s.mainCountInjected} 条 / ${s.mainTokens} token（预算 ${MemoryStore.MAIN_MAX_ITEMS} 条 / ${MemoryStore.MAIN_MAX_TOKENS} token）"
                    val sc = MemoryStore.scopeLabel(MemoryStore.rawById(id)!!)
                    // ★ r206：超长输入的「处理方式」如实报（判据⑤）
                    val capNote = if (MemoryStore.overCap(content))
                        "\n★ 本条约 ${MemoryStore.estimateTokens(content)} token > 单条上限 ${MemoryStore.PER_MEMORY_TOKENS} ⇒ 注入时按上限截断（**全文一字未删**，id=$id 可查）"
                    else ""
                    when (action) {
                        "reject" ->
                            "★ **不改也不新增**：id=$id 这条事实来自「${MemoryStore.rawById(id)?.let { MemoryStore.ownerLabel(it) }}」（共享来的，**只读**）⇒ 写入已拒。\n要改请用 memory_edit_source id + content（★ 改的是那一份、会留痕）。$budget"
                        "update" ->
                            "已存在同类事实 ⇒ **更新**了 id=$id 的正文（没有新增，避免重复）。可见=${sc}。$budget$capNote"
                        else ->
                            "已记下 id=$id${if (main) "（核心层，会常驻）" else ""}；可见=${sc}（★ 默认私有）。$budget$capNote\n（★ 一条记忆请尽量短而独立：注入时每条按 ${MemoryStore.PER_MEMORY_TOKENS} token 定长截断 —— 写太长不会报错，但会把后半段截掉）"
                    }
                }

                // ★★ 2026-10-17（作者）：**按 id 取全文** —— 索引里只有短标题/摘要，需要细节时模型自己拉
                "memory_read" -> {
                    val ids = o.optString("ids").trim().split(',', '，')
                        .mapNotNull { it.trim().toLongOrNull() }
                        .ifEmpty { listOfNotNull(o.optLong("id", 0L).takeIf { it > 0 }) }
                    if (ids.isEmpty()) return "memory_read 需要 id（或 ids=1,2,3）"
                    buildString {
                        ids.take(8).forEach { id ->
                            val m = MemoryStore.readVisible(id)
                            if (m == null) {
                                // ★ 2026-10-17（作者）：越权 = **当作不存在**，一个字都不多给
                                //   （原来写"或无权查看"会漏出"这条存在、只是你看不见"）
                                append("- id=$id：没有这条记忆\n")
                            } else {
                                append("- [${m.id}] ${m.title.ifBlank { MemoryStore.defaultTitle(m.content) }}\n")
                                append(m.content.trim()).append('\n')
                                append("  〔${MemoryStore.scopeLabel(m)} · ${if (m.isMain) "核心" else "一般"} · ${m.tags}〕\n")
                            }
                        }
                        append("（全文已给出；要改：memory_update id + content）")
                    }
                }

                "memory_search" -> {
                    val q = o.optString("query").trim()
                    if (q.isEmpty()) return "memory_search 需要 query"
                    val hits = MemoryStore.search(q, limit = top.nephari.Prefs.searchLimit)   // ★ 走设置项（默认 10）
                    if (hits.isEmpty()) "没有找到相关记忆。★ 不沾边的提问**不硬凑** —— 返回 0 条 = 库里确实没有够格的（换个说法再问，或先 memory_write 记下来）。"
                    else buildString {
                        // ★ r88：条数也当口径报出来（免得“找到 8 条”看着像记忆不够）
                        append("找到 ${hits.size} 条（本次上限 ${top.nephari.Prefs.searchLimit}；每条至多 ${MemoryStore.PER_MEMORY_TOKENS} token，长条已截断；全文可用 id 定位）：\n")
                        hits.forEach { append("- [${it.id}]${if (it.isMain) " ★" else ""} ${MemoryStore.brief(it.content)}  〔${MemoryStore.scopeLabel(it)}〕\n") }
                        append("（要全文：memory_read id 或 ids=1,2；要改自己的：memory_update id + content；别人的只读 ⇒ 用 memory_edit_source（留痕）；要共享：memory_share id + targets）")
                    }
                }

                "memory_update" -> {
                    val id = o.optLong("id", -1)
                    val content = o.optString("content").trim()
                    if (id <= 0 || content.isEmpty()) return "memory_update 需要 id 和 content"
                    val owner = MemoryStore.ownerOf(id)
                    if (owner < 0) return "没有 id=$id 这条记忆（先 memory_search 找 id）。"
                    // ★★ r202：只改自己 owner 的；别人的走「编辑源」＋留痕
                    if (owner != me)
                        return "id=$id 不是你 owner 的条目（只读）⇒ 要改请用 memory_edit_source id + content（★ 改的是那一份，会留痕）"
                    val ok = MemoryStore.update(id, content)
                    if (!ok) return "没有 id=$id 这条记忆（先 memory_search 找 id）。"
                    // ★★ 2026-10-17（作者）：允许改"重要程度" —— 升核心=常驻上下文，降=靠检索
                    val mainNote = if (o.has("main")) {
                        val wantMain = o.optBoolean("main", false)
                        MemoryStore.setMain(id, wantMain)
                        if (wantMain) "；已设为核心（常驻，每轮都在上下文里）" else "；已降为按需（靠检索，不进常驻）"
                    } else ""
                    "已就地更新 id=$id 的正文（旧内容已被替换，没有留双份）$mainNote。"
                }

                // ★★ r206：DELETE 决策 —— 支持 `id`（先 memory_search 拿 id）；
                //   也支持「忘掉 x」这种自然说法：给 `query` ⇒ 只在**自己 owner** 的条目里找最佳命中并删
                "memory_delete" -> {
                    var id = o.optLong("id", -1)
                    val query = o.optString("query", "").trim()
                    if (id <= 0 && query.isNotEmpty()) {
                        // 只在自己 owner 的条目里找（共享来的不删）
                        val mine = MemoryStore.listAll(5000, includeArchived = false, viewer = me).filter { it.owner == me }
                        val best = MemoryStore.bestMatch(query, mine)
                        if (best == null) return "没在自己名下的记忆里找到与「${query.take(20)}」匹配的条目（要删共享条目：只读，删不了）"
                        id = best.id
                    }
                    if (id <= 0) return "memory_delete 需要 id（先 memory_search 拿 id）或 query"
                    val owner = MemoryStore.ownerOf(id)
                    if (owner < 0) return "没有 id=$id 这条记忆。"
                    if (owner != me) return "id=$id 不是你 owner 的条目（只读）⇒ 删不了（要改源用 memory_edit_source）"
                    if (MemoryStore.delete(id, actor = me)) "已删除 id=$id（★ 已留痕）；现在检索不到了。"
                    else "没有 id=$id 这条记忆。"
                }

                // ★★ r202：共享 / 取消共享 / 编辑源
                "memory_share" -> {
                    val id = o.optLong("id", -1)
                    if (id <= 0) return "memory_share 需要 id"
                    val (gl, ids) = resolveTargets(
                        if (o.has("targets")) o.optString("targets") else o.optString("scope", "")
                    )
                    MemoryStore.share(id, ids, gl, me)
                }

                "memory_unshare" -> {
                    val id = o.optLong("id", -1)
                    if (id <= 0) return "memory_unshare 需要 id"
                    val (gl, ids) = resolveTargets(o.optString("targets", ""))
                    if (gl) "memory_unshare 的 targets 不能是 global（收回就填要撤的人，留空=直接回私有）"
                    else MemoryStore.unshare(id, ids, me)
                }

                "memory_edit_source" -> {
                    val id = o.optLong("id", -1)
                    val content = o.optString("content").trim()
                    if (id <= 0 || content.isEmpty()) return "memory_edit_source 需要 id 和 content"
                    if (MemoryStore.ownerOf(id) == me)
                        "id=$id 本来就是你 owner 的 ⇒ 直接用 memory_update（也改那一份，无需留痕）"
                    else MemoryStore.editSource(id, content, me)
                }

                // ★ 不在模型工具表里暴露（管理动作留给 UI/定时任务，免得模型乱归档）
                "memory_cleanup" -> {
                    val n = MemoryStore.cleanup()
                    val m = MemoryStore.dedupeMerge()
                    "清理完成：归档 $n 条（长期未用）；合并重复并归档 $m 条。当前 ${MemoryStore.stats()}"
                }

                else -> "未知记忆工具：$name"
            }
        } catch (e: Exception) {
            "记忆操作失败：${e.message}"
        }
    }
}
