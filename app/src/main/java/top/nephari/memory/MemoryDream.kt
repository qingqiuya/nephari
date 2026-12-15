package top.nephari.memory

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.Prefs
import top.nephari.data.ConversationRepo
import top.nephari.engine.ChatApiFactory

/** 「最近对话」的一条候选（[MemoryDream.run] 内部按时间挑最近的几条用） */
private data class DreamHit(val at: Long, val role: String, val text: String)

/**
 * ★★ 2026-10-17（作者：「做梦」）：**手机端记忆整理**。
 *
 * 和电脑那边 `mem dream` 一个意思，但更小：只看**最近这段时间的对话**，
 * 让模型提炼「值得长期记住的东西」，然后**逐条落到 [MemoryStore]**（它自带去重/合并）。
 *
 * ★★ 2026-12-06（作者）：**先让模型看见库里已有什么**。
 *   以前模型是「闭着眼睛提炼」——同一件事换个说法就写成新条目、措辞也不统一。
 *   现在提炼前先用这段对话去 [MemoryStore.search] 捞 8 条相关的老记忆，
 *   连 id 一起摆进 prompt；模型判断「讲的是同一件事」就填 `merge_into_id`，
 *   由我们**就地合并**（不是旁边再挂一条补丁）。
 *
 * ★ 2026-12-06 晚：捞候选/渲染候选段/读 merge_into_id/合并写库这四件事抽进了 [MemoryKnown]
 *   —— 「及时整理」那条路（[SessionConsolidator]）也要一模一样的行为，不能各写一份、慢慢走偏。
 *
 * 四条纪律：
 *   · **不编**：没有新东西就写 0 条（模型要能输出空数组），绝不为了"有产出"硬凑
 *   · **不覆盖原文**：合并只改那一条的正文，**保留 owner / scope / 分区**
 *   · **不越权**：merge 目标必须**存在 + 是我 owner 的 + 未归档**；不满足就回落新增（并如实报数）
 *   · **可追**：每条写进来的都带 `source=dream`，事后能查是谁写的
 */
object MemoryDream {

    data class Result(
        val ok: Boolean,
        val candidates: Int = 0,
        val inserted: Int = 0,
        val merged: Int = 0,
        val rejected: Int = 0,
        val note: String = "",
    )

    /**
     * 跑一次做梦：读最近 [hours] 小时的对话 → 捞老记忆 → 提炼 → 写入/合并。
     *
     * @param onlyConvIds ★ 2026-12-06：只扫这些会话（为后续「及时整理」铺路；null 或空 = 扫全部）
     */
    fun run(
        ctx: Context,
        hours: Int = 24,
        maxMessages: Int = 120,
        onlyConvIds: List<Long>? = null,
    ): Result {
        runCatching { Prefs.init(ctx) }
        runCatching { MemoryStore.init(ctx) }
        runCatching { ConversationRepo.init(ctx) }
        // ① 收集最近的对话内容（★ 只扫指定会话时，先把 id 收成集合，避免每条都线性找）
        val since = System.currentTimeMillis() - hours * 3600_000L
        val only = if (onlyConvIds.isNullOrEmpty()) null else onlyConvIds.toHashSet()
        // ★★ 2026-12-06：这里以前是个**死变量** —— `since` 算了却从没用过，`hours` 形同虚设，
        //   结果是每次都把**全部会话的全量消息**扫一遍（只按 maxMessages 截断）。
        //   现在真按时间筛：先跨会话收齐候选，再按落库时间取最近 maxMessages 条。
        //   ★ `at <= 0`（老库没这列 / 导入的老数据）**不过滤** —— 不能因为时间未知就当它过期。
        val hits = ArrayList<DreamHit>()
        runCatching {
            val convs = ConversationRepo.list()
            for (c in convs) {
                if (only != null && c.id !in only) continue
                val msgs = runCatching { ConversationRepo.messages(c.id) }.getOrDefault(emptyList())
                for (m in msgs) {
                    if (m.role != "user" && m.role != "assistant") continue
                    // ★★ 2026-12-06：失败痕迹（role=error / 老数据的 `⚠ ` 助手条）**不进做梦输入**
                    //   —— 不然提炼出来的“事实”里会多出一条“她那次断网了”
                    if (top.nephari.data.isErrorLike(m.role, m.content)) continue
                    if (m.at > 0L && m.at < since) continue
                    val t = m.content.trim()
                    if (t.length < 4) continue
                    hits.add(DreamHit(m.at, m.role, t))
                }
            }
        }
        // ★ 时间未知的（at=0）排在最前 —— 它们是老数据，按「越新越优先」取尾时先被舍弃
        val window = hits.sortedBy { it.at }.takeLast(maxMessages)
        val sb = StringBuilder()
        for (h in window) {
            sb.append(if (h.role == "user") "用户：" else "助手：").append(h.text.take(400)).append('\n')
        }
        val count = window.size
        if (sb.length < 40) return Result(false, note = "最近没有足够对话（$count 条），这次不提炼")

        // ①.5 ★ 捞「库里已有且相关」的老记忆 —— 让模型看着已有条目做合并，而不是闭眼重写。
        //     ★ [MemoryKnown.pick] 内部已固定 touchOnHit=false（整理流程不改访问计数）
        val knownSection = MemoryKnown.section(MemoryKnown.pick(sb.toString()))

        // ② 让模型提炼（输出必须是 JSON 数组；空数组 = 这次没东西可记）
        val prompt = buildPrompt(knownSection, sb.toString())
        // ★★ 2026-12-05：走唯一解析口（以前直接传 `Prefs.apiKey` —— 主配置空、key 在连接池里 ⇒ 401）
        val ep = Prefs.resolveEndpoint(top.nephari.ModelRole.CHAT)
            ?: return Result(false, note = "没配模型：先去设置里挑一个")
        val client = runCatching {
            ChatApiFactory.of(ep)
        }.getOrElse { return Result(false, note = "模型不可用：${it.message}") }
        val raw = runCatching { client.chatTextOnce(prompt, maxTokens = 1200).content }
            .getOrElse { return Result(false, note = "调用模型失败：${it.message}") }
        val items = parseItems(raw)
        if (items.isEmpty()) return Result(true, note = "这次没有可记的（模型给空/解析为空）")

        // ③ 逐条落地：有 merge_into_id 且校验通过 ⇒ 就地合并；否则走 write（自带去重）
        var ins = 0
        var upd = 0
        var rej = 0
        var orphan = 0                      // merge 目标不可用 ⇒ 回落新增的条数
        for (o in items) {
            val content = o.optString("content").trim()
            if (content.isBlank()) continue
            // ★ 合并/新增走同一口（[MemoryKnown.writeOrMerge]）：owner 闸、回落、留痕都在那边
            val action = MemoryKnown.writeOrMerge(
                content = content,
                tags = o.optString("tags"),
                title = o.optString("title"),
                main = o.optBoolean("main", false),
                mergeInto = MemoryKnown.mergeIntoId(o),
                source = "dream",
            )
            when (action) {
                "add" -> ins++
                "update" -> upd++
                "reject" -> rej++
                // ★ 回落新增：点名要改的那条已经不可用，内容按新事实写进去了 —— 两头都要报
                "orphan" -> { ins++; orphan++ }
            }
        }
        return Result(
            ok = true, candidates = items.size, inserted = ins, merged = upd, rejected = rej,
            note = "候选 ${items.size} · 新增 $ins · 合并 $upd" +
                (if (orphan > 0) " · $orphan 条的 merge 目标不可用，已改走新增" else "") +
                (if (rej > 0) " · 拒改（共享只读）$rej" else ""),
        )
    }

    // ───────────────────────── 纯逻辑（可单测：不碰 Context / SQLite） ─────────────────────────

    /**
     * 提炼用的 prompt。候选段插在「对话」**之前**（模型先看库里有什么，再决定写/合并）。
     * ★ 长度控制：对话截 6000 字、候选最多 8 行 —— 别再往里塞全文。
     */
    internal fun buildPrompt(knownSection: String, dialog: String): String = listOf(
        // ★ 逐段 trimIndent 再拼：「怎么回填 merge_into_id」那段是两条路共用的（[MemoryKnown.promptRule]），
        //   直接摆在模板中间会被外层 trimIndent 按它自己的缩进拉偏
        """
            你在整理长期记忆。下面是一段最近的对话。请提炼出**值得长期记住**的内容：
            用户的偏好/习惯/决定、家里的设备与配置变更、踩过的坑、重要的事实。
            要求：
            · 只要**新的、以后还用得上**的；一次性的闲聊、临时状态不要
            · 最多 6 条；没有就给空数组 []
            · 每条：{"title": "≤24字短标题", "content": "完整可读的一句话（能独立看懂）", "tags": "逗号分隔关键词", "main": true/false, "merge_into_id": 0}
            · main=true 表示"核心事实/长期偏好"，false 表示一般事实
        """.trimIndent(),
        MemoryKnown.promptRule(),
        "只输出 JSON 数组，不要解释。",
        "",
        "库里已有的相关记忆（供合并参考）：",
        knownSection,
        "",
        "对话：",
        dialog.take(6000),
    ).joinToString("\n")

    /** 从模型输出里抠 JSON 数组（允许前后有废话/```json 包裹） */
    internal fun parseItems(raw: String): List<JSONObject> {
        val s = raw.trim()
        val a = s.indexOf('[')
        val b = s.lastIndexOf(']')
        if (a < 0 || b <= a) return emptyList()
        return runCatching {
            val arr = JSONArray(s.substring(a, b + 1))
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
        }.getOrDefault(emptyList())
    }
}
