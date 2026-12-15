package top.nephari.memory

import android.content.ContentValues
import android.content.Context
import android.database.Cursor
import android.util.Log
import top.nephari.data.NephariDb

/**
 * 记忆层（对应未完成总览 B 组 · P0.1）
 *
 * 口径来自 内部设计文档 的 v9.2 评审要点（评审）：
 *   ① **记忆有预算** —— 成本 = 单条体积 × 条数 × 轮数 ⇒ 注入有上限、可观测
 *   ② **更新必须能局部改**（按 id 定位）—— 否则大家都"往上贴补丁" ⇒ 记忆腐烂
 *   ③ **分区**：Main（小、常驻、进提示词）/ External（大、不进，模型自己查）
 *   ④ **P0 用关键词（中文 bigram），向量留接口**（Operit 自己 vectorWeight 都是 0）
 *   ⑤ **去重**：同一事实只留一条；新事实覆盖旧的（且改正文，不贴补丁）
 *   ⑥ **健康检查**：条数自检 + 已知记忆召回自测 —— 不许静默变成"没记忆"
 *   ⑦ **遗忘/清理是必需功能**（不是可选项）：本版把「归档」做成了自动 + 可见
 *
 * ★ 成本口径：估算 token 用"字符数"（CJK 近似 1 字 1 token），宁可高估。
 */
object MemoryStore {

    private const val TAG = "NephariMem"

    /** 预算：Main 层最多进几条 / 多少 token（超了按分数截断） */
    const val MAIN_MAX_ITEMS = 8
    const val MAIN_MAX_TOKENS = 1200

    /**
     * ★ r206（乙-15）：**线上检索条数**（唯一出处）—— 按需检索一次拿几条。
     *   · r87 时 8 → 10（当轮**只看召回**）；r206 拨回 **5**（top-k 降）。
     *   · 依据（未完成总览 `B 组` · `39` §四）：真机注入 **8~10k token/次**、
     *     精确率只 **9.5~14.5%**（85%+ 是噪音）⇒ 主矛盾是**「量」不是「算法」**。
     *   · 取舍（2026-09-24 top-k 补测）：k=3 召回掉太多；k=10 又太贵 ⇒ 取 **5**
     *     （top-5 召回 65%、注入 -43%）。★ 配合 [PER_MEMORY_TOKENS] 定长 + [ELBOW_RATIO] 资格线。
     *   · ★ 仍可配（`Prefs.searchLimit`）⇒ 将来调它不用改代码/重发版。
     */
    const val SEARCH_LIMIT = 5

    /**
     * ★ r206：**注入资格线（相对肘点）** —— `score < ratio × topScore` ⇒ 丢弃，**不凑数**。
     *   治的是「不管分高分低一律凑满 k 条」（未完成总览 B 组「入队 3」那条）。
     *   ⚠️ 如实：RRF 路的分是 `1/(k+rank)`（名次型、衰减慢）⇒ 肘点**基本不触发**；
     *     它真正管用的是**纯关键词兜底路**（分数有绝对量纲）。hybrid 路的减量靠 **k↓ + 定长**。
     */
    const val ELBOW_RATIO = 0.5

    /**
     * ★★ r218（乙-28）：**触发口径 —— 绝对资格线（关键词「命中比」）**
     *   治的是 r217 实测的病根：引擎**对任何提问都填满 k 条、从不弃答** ⇒ 噪音 90.5%。
     *   一条候选要进 RRF，**必须**满足其一：
     *     ① 词面沾边：`hit / |q_grams| >= KW_ABS_MIN`（纯比值，**不含** hits/新近/main 加成）
     *     ② 语义够近：`余弦 >= COS_ABS_MIN`（内置 bge / 云端向量；没向量时这路不参与）
     *   ⇒ 两条都不满足 ⇒ **不进 RRF**；一个都不进 ⇒ `search()` **返回空**（如实说「没找到」）✓
     *
     * ★ 为什么用「比值」而不是带加成的 score：加成是**排序**信号（谁更该排前面），
     *   不是**沾不沾边**的信号 —— 拿它当资格线会让「刚写入的条目」天然过线，口径就漂了。
     *
     * ★ 为什么不让「相对肘点」独扛：RRF 的分是 `1/(k+rank)`（名次型、衰减慢），
     *   `score >= ratio × topScore` 这种相对线在它上面**基本不触发**（r206 注释已承认；
     *   r217 真机 44 条**全部填满 k、肘点一条没剔**）⇒ 相对线只留作**二次收窄**（[ELBOW_RATIO]），
     *   真正干活的是这里的**绝对线**。
     *
     * ★★ 阈值怎么定的（证据 · 同一套语料 `notes/r217-评测`，40 条语料 / 44 提问，设备向量本地复算）：
     *   · 负样本（22 条「该不命中」）关键词命中比**最高 0.143**、余弦**最高 0.541**；
     *   · 正样本里靠余弦救的两条：`我家狗叫什么名字` 0.637、`家里的备份是什么时候跑的` 0.633
     *     （它们词面命中比 < 0.15 ⇒ 只能靠余弦）；
     *   ⇒ KW_ABS_MIN 取 **0.15**（> 0.143 挡掉负样本、≤ 0.167 保住 `我住在哪个城市`）；
     *     COS_ABS_MIN 取 **0.58**（> 0.541 挡掉负样本、< 0.633 保住那两条余弦救的）。
     *
     * ★★ 怎么调（只改这两个常量，不用动结构）：
     *   · 觉得**答不上来的还在硬塞**（噪音偏高）⇒ 两条**一起调大**（如 0.20 / 0.62）；
     *   · 觉得**该答的答不上了**（该命中却空返回）⇒ 两条**一起调小**（如 0.12 / 0.52）；
     *   · 只有**关键词命中比**能挡住「库里根本没有」的提问（余弦对无关短句也常有 0.4~0.55）⇒
     *     调小 COS 要特别当心：余弦线一松，负样本马上就回来。
     *   · 改完**必须**用同一套语料复跑（钩子 `TEST_BENCH`）核对：命中率**不许掉**（基线 95.5%）、
     *     噪音比例下降、负样本多数空返回。
     */
    const val KW_ABS_MIN = 0.15

    /** ★★ r218：绝对资格线 —— **余弦**那一半（语义够近）；取值依据与调法见 [KW_ABS_MIN] 同段注释 */
    const val COS_ABS_MIN = 0.58

    /**
     * ★★ r271（C 组 · 记忆检索调优）：**相对边距** —— 绝对线之上再加一条「不得离本次最佳太远」。
     *   治的是 r218 剩余的噪音：一个候选**光过绝对线还不够**，还得跟**本题最强的那条**比。
     *   一条候选要进 RRF，仍须满足 [KW_ABS_MIN]/[COS_ABS_MIN] **之一**，且同一支路还要过：
     *     · 关键词支路：`hitRatio >= KW_REL_MIN * 本题最大 hitRatio`
     *     · 余弦支路：  `cos      >= COS_REL_MIN * 本题最大 cos`
     *   ⇒ 只压「勉强沾边、明显弱于最佳」的尾巴，**不动**本题真正最强的那些候选。
     *
     * ★ 证据（同一套语料 `notes/r217-评测`，40 条语料 / 44 提问，设备向量本地复算 ⇒ `notes/r271-评测/`）：
     *   r218 基线噪音 **58.0%**；本题多余项多来自「余弦 0.49~0.68 而最佳 0.76~0.85」或
     *   「泛词（家里/的）刚过 0.15、远弱于最佳」—— 相对边距正是冲这两种来的。
     *   扫描（k=5，`sweep3/scan`）：
     *     · `KW_REL_MIN=0.50 COS_REL_MIN=0.90` ⇒ 噪音 **44.7%**，top-1 一条不掉（=90.9%）；
     *     · `KW_REL_MIN=0.65 COS_REL_MIN=0.90` ⇒ 噪音 **30.0%**，top-1 −1 条（`语音合成的脚本` 相关项 1→2 位，**仍在召回内**）。
     *   ⇒ 取 **KW_REL_MIN=0.65 / COS_REL_MIN=0.90**（命中 95.45%、负样本 22/22 空，两条硬线**都不掉**）。
     *
     * ★ 怎么调：这两个只**收紧尾巴**、不改绝对门槛，所以
     *   · 噪音仍高 ⇒ 把 `KW_REL_MIN` 往 0.7~0.8 抬（越抬越只留「跟最佳同级」的）；`COS_REL_MIN` 往 0.95 抬；
     *   · 该答的答不上 ⇒ 两条往 0.4/0.85 放松；
     *   ⚠️ 相对边距会把「相关但词面/语义明显弱于最佳」的**次要相关条目**也压掉 ——
     *      本语料只有单条相关故不体现为命中率下降，**真库上要多条相关时留意**（这正是它的已知代价）。
     *   改完**必须**同一套语料复跑（钩子 `TEST_BENCH` / `--es noabsgate true` 做同构建对照）。
     */
    const val KW_REL_MIN = 0.65

    /** ★★ r271：相对资格线 —— **余弦**那一半（取值依据 / 调法见 [KW_REL_MIN] 同段注释） */
    const val COS_REL_MIN = 0.90

    /**
     * ★★ 单条记忆的「注入定长」—— 2026-09-24 补测得出：
     *   真实记忆 **约 1000 token/条** ⇒ 每次注入 8~10k token，而精确率只 9.5~14.5%
     *   （85%+ 是噪音 ✗）。而 **「降 top-k」会掉召回**（top-3 召回 87.5%→52.5% ✗），
     *   **「单条定长」不掉召回** ✓ ⇒ 定长是纯赚那一刀。
     *
     * ★ 原则：**库里的全文一个字不删**，只在「注入 / 返回给模型」时截断
     *   （跟“归档不删”同一个道理：省上下文，不丢数据）。
     */
    // ★★ 2026-10-17 对照实验（tools/mem-exp，227 条真实语料 · 60 查询）：
    //   · k=3/5/8 的 hit@5 分别是 92%/93%/93% ⇒ k=8 纯浪费，k=5 合理；
    //   · 混合检索（RRF）hit@5=95% > 纯向量 93% > 纯关键词 72% ⇒ 融合这条不能省（现状就是混合）；
    //   · 单条上限 200→400 token：召回不变（同 93%），但每条不再被腰斩 ——
    //     作者口径「不用太节省，这手机带得动」⇒ 取 **400**（约 600 字/条，k=5 时仍 ~1.2k token）
    const val PER_MEMORY_TOKENS = 400

    /** ★ B2 动态层：一个话题预取几条（多了既费 token 又容易抖） */
    const val TOPIC_PREFETCH_K = 5

    /** ★ r206：上次检索的记账（供诊断 / 自检钩子报口径） */
    @Volatile var lastInjectedItems: Int = 0
    @Volatile var lastDroppedByElbow: Int = 0
    /** ★★ r218：本次**过了绝对资格线**的候选数（0 ⇒ 弃答；供日志 / 自检钩子报口径） */
    @Volatile var lastQualified: Int = 0

    /**
     * 把一条记忆压到上限内。★ 2026-10-17（作者）：**从中间截** —— 保头也保尾。
     *
     * 为什么不能只切头：记忆的"结论/数字/名字"常在末尾（"…⇒ 所以用 Hcy 那个方案"），
     *   切尾等于把最该看的那半句扔了。头 60% + 尾 40%（各自按标点收边），中间标省略。
     * 全文仍在库里（`id` 可查），这里只是注入视图。
     */
    fun brief(content: String, maxTokens: Int = PER_MEMORY_TOKENS): String {
        if (estimateTokens(content) <= maxTokens) return content
        val headN = (maxTokens * 6) / 10
        val tailN = maxTokens - headN
        val headCut = content.take(headN)
        val sp = headCut.lastIndexOfAny(charArrayOf('。', '；', '，', '.', ';', ',', '\n'))
        val head = (if (sp > headN / 2) headCut.substring(0, sp + 1) else headCut).trimEnd()
        val tailCut = content.takeLast(tailN)
        val sp2 = tailCut.indexOfAny(charArrayOf('。', '；', '，', '.', ';', ',', '\n'))
        val tail = (if (sp2 in 1 until tailN / 2) tailCut.substring(sp2 + 1) else tailCut).trimStart()
        return head + "…（中略 " + (content.length - head.length - tail.length).coerceAtLeast(0) +
            " 字，全文 " + content.length + " 字）…" + tail
    }

    /** ★★ 2026-10-17（作者）：没给标题时的兜底 —— 正文首句，掐到 24 字 */
    fun defaultTitle(content: String): String {
        val first = content.trim()
            .split('。', '\n', '！', '？', '.', '；', ';').firstOrNull()?.trim().orEmpty()
        val base = first.ifBlank { content.trim() }
        return if (base.length <= 24) base else base.take(24) + "…"
    }

    /** ★ 写入侧：这条超没超单条上限？（给 `memory_write` 报「处理方式」用 —— 判据⑤） */
    fun overCap(content: String): Boolean = estimateTokens(content) > PER_MEMORY_TOKENS

    /**
     * ★★ r206：**注入 token 记账**（判据④ before/after 对比）——
     *   同一批候选，`capped=false` ⇒ 全文注入（before）；`capped=true` ⇒ 走 [brief] 定长（after）。
     *   ★ 用 estimateTokens（CJK≈1 字 1 token，宁可高估）⇒ 与真实账单同口径。
     */
    fun injectTokens(items: List<Mem>, capped: Boolean): Int =
        items.sumOf { estimateTokens(if (capped) brief(it.content) else it.content) }

    /** 注入块的 token（含标题行）—— 与线上 `mainBlock/semiBlock/dynamicBlock` 同口径 */
    fun blockTokens(block: String): Int = estimateTokens(block)

    /**
     * ★★ 2026-10-17：**记忆库指纹**（一条 SQL，走 `updated_at` 索引）——
     *   用来判断"库是不是在外面被改过"（UI 记忆管理、别的会话、后台写入）。
     *
     *   为什么需要：`AgentEngine.refreshMem()` 的记忆块**算一次用 10 分钟**（为了压住 prompt 前缀抖动）；
     *   本会话里通过 `memory_write/update/delete` 改的记忆会调 `invalidateMemory()`，
     *   但**别处**改的（界面、另一个会话）在旧实现下最长 10 分钟看不见 ——
     *   就是"用户刚说记住某件事，它却答不上来"的那种最阴的失败。
     *   指纹一变就作废缓存 ⇒ 最多慢一轮，不再有 10 分钟盲区。
     *
     *   口径：`条数:最大id:最大updated_at`（任何增/删/改都会变；只读不算）。
     */
    fun fingerprint(): String = runCatching {
        d().readableDatabase.rawQuery(
            "SELECT COUNT(*), IFNULL(MAX(id),0), IFNULL(MAX(updated_at),0) FROM memories",
            null,
        ).use { c -> if (c.moveToFirst()) "${c.getLong(0)}:${c.getLong(1)}:${c.getLong(2)}" else "" }
    }.getOrDefault("")

    /** RRF 融合常数（两路排名 → 1/(RRF_K+rank) 相加；60 是惯例）。★ 公开出来供口径自证 */
    const val RRF_K = 60.0

    /** ★ P1（r80）：RRF k 的下限 —— 池子再小也别低于它 */
    const val MIN_RRF_K = 10.0

    /** ★ P1（r80）：本次实际生效的 RRF k（供 bench / 口径自证；旧版固定 60） */
    @Volatile
    var lastRrfK: Double = RRF_K

    /**
     * ★ P1（r80）：RRF k **随候选池缩放** —— k=60 是给「大候选池」定的惯例。
     *   池子只有 20 条时：1/(60+1)=0.01639 vs 1/(60+10)=0.01429 **只差 13%**，
     *   名次被压平 ⇒ 噪声/单路偏好随便翻过。改成 `max(10, n/2)`：n=20 ⇒ k=10。
     */
    fun effectiveRrfK(n: Int): Double = maxOf(MIN_RRF_K, n / 2.0)

    /** 清理阈值：没人命中 + 太久没更新 ⇒ 归档（不删，留档可查） */
    private const val ARCHIVE_AFTER_DAYS = 45.0

    data class Mem(
        val id: Long,
        val content: String,
        /** ★★ 2026-10-17：一行短标题（≤24 字；空 = 没设，注入时按正文首句兜底） */
        val title: String = "",
        val source: String,
        val tags: String,
        val hits: Int,
        val importance: Double,
        val layer: String,          // main / external
        val archived: Boolean,
        val createdAt: Long,
        val updatedAt: Long,
        // ★★ r202（乙-11）：单条级 scope
        val owner: Long = 0L,       // 归属人格
        val scope: String = "private", // private / share:<ids> / global
    ) {
        val isMain: Boolean get() = layer == "main"
        /** ★ 不共享（只有 owner 看得见） */
        val isPrivate: Boolean get() = scope != "global" && !scope.startsWith("share:")
    }

    // ── 向量留接口（④）：装上 Embedder 就能走混合检索；没装 ⇒ 纯关键词，功能不降级 ──
    //
    // ★★ 45 号：给接口补上「身份」—— `modelId` 写进每条记忆的 embedding_model。
    //    因为「内置 / 云端」一拨开关，库里必然同时存在**两种模型算的向量**；
    //    没有身份就不知道哪条能用、哪条该重算（而且混着比余弦**不报错**，只给个假分数）。
    interface Embedder {
        val modelId: String                 // 身份：内置=本地模型 id；云端=云端模型 id
        val dim: Int                        // 维度
        fun isReady(): Boolean              // 就绪才算「有向量通道」
        fun embed(text: String): FloatArray?
    }

    @Volatile private var embedder: Embedder? = null
    fun setEmbedder(e: Embedder?) {
        embedder = e
        Log.i(TAG, "embedder=" + (e?.let { "${it.modelId}（dim=${it.dim}${if (it.isReady()) "" else "，未就绪"}）" } ?: "无（纯关键词）"))
    }
    fun hasEmbedder(): Boolean = embedder?.isReady() == true
    fun currentEmbedder(): Embedder? = embedder

    /** 当前身份（modelId + dim）；null = 没有可用向量通道 ⇒ 只用关键词 */
    private fun identity(): Pair<String, Int>? =
        embedder?.takeIf { it.isReady() }?.let { it.modelId to it.dim }

    /** 来源标签（日志/诊断）：内置 / 云端 / 无 */
    fun sourceLabel(): String = when (embedder) {
        null -> "无"
        is HttpEmbedder -> "云端"
        else -> "内置"
    }

    private var db: NephariDb? = null
    private var appCtx: Context? = null
    fun init(ctx: Context) { db = NephariDb(ctx.applicationContext); appCtx = ctx.applicationContext }
    private fun d() = db ?: error("MemoryStore 未 init")

    // ───────────────────────── 写入 / 更新 / 删除 / 分区 ─────────────────────────

    /**
     * 写入。**先查重**：命中近似重复 ⇒ 走「更新」（改正文），不新增。
     * @param main true = 核心事实（进 Main 层，常驻注入）；默认 external（按需检索）
     * @param owner 归属人格（0 = 当前人格）
     * @param scope 可见范围：private（默认）/ share:<ids> / global
     * @return Pair(动作, id)：动作 = **"add" / "update" / "reject"**
     *
     * ★★ r206（乙-15）**B1 三决策**：
     *   · 新事实 ⇒ **ADD**（新增）✓
     *   · 与已有够近/冲突 ⇒ **UPDATE 那一条**（就地改正文；**保留 owner/scope**；✗ 不新增重复）✓
     *   · 失效 / 明确「忘掉」⇒ **DELETE**（显式 `memory_delete`，本函数不自动判矛盾 —— 那要 LLM）✓
     *   · ★★ **只能动自己 owner 的**：命中的那条若**不是我 owner**（＝别人共享来的）⇒
     *     **拒绝**（不改、不新增），如实报「只读 ⇒ 要改请用 memory_edit_source」✓（判据⑥）
     */
    fun write(
        content: String, source: String = "model", tags: String = "", main: Boolean = false,
        owner: Long = 0L, scope: String = "private",
        /** ★★ 2026-10-17（作者）：一行短标题；空 = 取正文首句（≤24 字） */
        title: String = "",
    ): Pair<String, Long> {
        val text = content.trim()
        require(text.isNotEmpty()) { "记忆内容不能为空" }
        val own = if (owner > 0) owner else viewerId()
        val sc = normalizeScope(scope)

        // ★ 去重（判据⑤）：先按归一化全等找；再按向量找；最后 bigram 兜底
        val verdict = findDuplicate(text)
        // ★★ ✗4（2026-09-25）：判定结果**四字段**真打进日志（路径 / 相似度 / 门槛 / 结论 ✓）
        Log.i(
            TAG,
            "去重判定：路径=${verdict.path} · 相似度=${f4(verdict.sim)} · " +
                "门槛=${f2(verdict.gate)} · 结论=${verdict.action}" + verdict.suffix(),
        )
        val dup = verdict.dup
        if (dup != null) {
            // ★★ r206 判据⑥：共享条目**不被误改** —— 命中别人 owner 的 ⇒ 拒（不改 / 不新增）
            if (dup.owner != own) {
                Log.i(TAG, "拒改：id=${dup.id} 属 owner=${dup.owner}（共享来的，只读）⇒ 不改不新增")
                audit(own, "reject", dup.id, "owner=${dup.owner}", "由 ${personaName(own)} 写入命中共享条目，已拒（只读）")
                return "reject" to dup.id
            }
            update(dup.id, text, tags = if (tags.isNotEmpty()) tags else dup.tags, actor = own)
            if (main && !dup.isMain) setMain(dup.id, true)      // 若这次明确是核心事实 ⇒ 顺便升区
            return "update" to dup.id
        }

        val now = System.currentTimeMillis()
        val ttl = title.trim().ifBlank { defaultTitle(text) }
        val cv = ContentValues().apply {
            put("content", text)
            runCatching { put("title", ttl) }   // 老库没这列也不会炸（ensureColumns 会补）
            put("source", source)
            put("tags", tags)
            put("hits", 0)
            put("importance", 0.5)                       // ★ 不信任模型自评：一律 0.5，靠命中次数自然升
            put("layer", if (main) "main" else "external")
            put("archived", 0)
            put("owner", own)                            // ★★ r202：归属人格
            put("scope", sc)                             // ★★ r202：可见范围（默认 private）
            put("created_at", now)
            put("updated_at", now)
        }
        val id = d().writableDatabase.insert("memories", null, cv)
        storeVector(id, text)                        // ★ 向量与内容同一行 ⇒ 天然一致
        audit(own, "add", id, "owner=$own", "由 ${personaName(own)} 新增（${if (main) "main" else "external"}）")
        Log.i(TAG, "新增记忆 id=$id（${text.length} 字，${if (main) "main" else "external"}）")
        return "add" to id
    }

    /** ★★ 乙-16（r207）：导入批量写包一层事务（否则逐条 autocommit ⇒ 又慢又费 CPU） */
    fun transaction(block: () -> Unit) {
        val db = d().writableDatabase
        db.beginTransaction()
        try { block(); db.setTransactionSuccessful() } finally { db.endTransaction() }
    }

    /**
     * ★★ 乙-16（r207）：导入专用写入 —— **不走去重、不改归属、不抬区**，原样落库
     *   （导入要**保真 + 对得上数**，不能用普通 [write] 的去重/拒改逻辑）。
     * @return 新记忆 id
     */
    fun importRaw(
        content: String, source: String = "rikka", owner: Long = 0L,
        scope: String = "private", layer: String = "external", tags: String = "",
        createdAt: Long = System.currentTimeMillis(),
    ): Long {
        val text = content.trim()
        val cv = ContentValues().apply {
            put("content", text)
            put("source", source)
            put("tags", tags)
            put("hits", 0)
            put("importance", 0.5)
            put("layer", if (layer == "main") "main" else "external")
            put("archived", 0)
            put("owner", owner)
            put("scope", normalizeScope(scope))
            put("created_at", createdAt)
            put("updated_at", createdAt)
        }
        val id = d().writableDatabase.insert("memories", null, cv)
        // ★ 向量：有 embedder 才算（算了就能被检索命中）；没有就跳过（不装作算过）
        runCatching { storeVector(id, text) }
        return id
    }

    /**
     * ★ 按 id 局部改（判据②）：只动正文/标签，**不新开一条、不往上贴补丁**。
     * ★★ r206：`actor >= 0` ⇒ **留痕**（判据⑦「改也进留痕」）；`-1`（默认）＝ 内部调用不留痕（如 dedupeMerge）。
     */
    fun update(id: Long, content: String, tags: String? = null, actor: Long = -1L): Boolean {
        val cv = ContentValues().apply {
            put("content", content.trim())
            put("updated_at", System.currentTimeMillis())
            if (tags != null) put("tags", tags)
        }
        val n = d().writableDatabase.update("memories", cv, "id=?", arrayOf(id.toString()))
        if (n > 0) {
            storeVector(id, content.trim())   // ★ 改内容必改向量（否则不一致）
            if (actor >= 0) audit(actor, "update", id, "owner=${ownerOf(id)}", "由 ${personaName(actor)} 就地更新（旧值已替换）")
        }
        Log.i(TAG, "更新记忆 id=$id → 影响 $n 行")
        return n > 0
    }

    /** 分区开关（策展）：升/降 Main 层 */
    fun setMain(id: Long, main: Boolean): Boolean {
        val cv = ContentValues().apply {
            put("layer", if (main) "main" else "external")
            put("updated_at", System.currentTimeMillis())
        }
        return d().writableDatabase.update("memories", cv, "id=?", arrayOf(id.toString())) > 0
    }

    /**
     * ★★ r206：删除（DELETE 决策）—— `actor >= 0` ⇒ **留痕**（判据⑦「删也进留痕」）。
     *   ★ 调用方（`memory_delete`）已经先过一遍 owner 闸（只能删自己 owner 的）。
     */
    fun delete(id: Long, actor: Long = -1L): Boolean {
        val ownerAt = ownerOf(id)
        val ok = d().writableDatabase.delete("memories", "id=?", arrayOf(id.toString())) > 0
        // ★★ r211（乙-20）：源删了 ⇒ 顺手清掉它的 hide 行（不留孤儿）
        if (ok) runCatching { d().writableDatabase.delete("memory_hidden", "mem_id=?", arrayOf(id.toString())) }
        if (ok && actor >= 0) audit(actor, "delete", id, "owner=$ownerAt", "由 ${personaName(actor)} 删除")
        return ok
    }

    fun archive(id: Long, yes: Boolean = true): Boolean {
        val cv = ContentValues().apply { put("archived", if (yes) 1 else 0) }
        return d().writableDatabase.update("memories", cv, "id=?", arrayOf(id.toString())) > 0
    }

    /**
     * 命中时记一次 —— ★ r81：**只记使用统计**（`hits` + 新近度）。
     * ★ 评审 48 §二 / 49 §三：`importance` 是「判定为重要」（人 / 模型显式给），
     *   **不再被检索频率自动推高** —— 统计归统计，判断归判断。
     *   （旧行为 `importance = MIN(1.0, importance + 0.05)` 会让“常被检索”等价于“更重要”。）
     */
    fun touch(id: Long) {
        d().writableDatabase.execSQL(
            "UPDATE memories SET hits = hits + 1, updated_at = ? WHERE id = ?",
            arrayOf(System.currentTimeMillis(), id)
        )
    }

    // ───────────────────────── 遗忘 / 清理（判据⑦）─────────────────────────

    /**
     * 清理：**归档**"没人用过 + 太久没更新 + 非核心"的条目（默认 45 天）。
     * ★ 是归档不是删除 —— 留档可查，但不再进检索/注入（既不花钱，也不丢信息）。
     * @return 归档了几条
     */
    fun cleanup(archiveAfterDays: Double = ARCHIVE_AFTER_DAYS): Int {
        val cutoff = System.currentTimeMillis() - (archiveAfterDays * 86_400_000).toLong()
        val n = d().writableDatabase.compileStatement(
            "UPDATE memories SET archived=1 WHERE archived=0 AND layer<>'main' AND hits=0 AND updated_at < ?"
        ).use { st -> st.bindLong(1, cutoff); st.executeUpdateDelete() }
        Log.i(TAG, "清理：归档 $n 条（阈值 ${archiveAfterDays.toInt()} 天未用且未命中）")
        return n
    }

    /** 合并重复（同一事实被写成多条时，只留最新的那条正文，其余归档） */
    fun dedupeMerge(): Int {
        var merged = 0
        val all = listAll(1000, includeArchived = false)
        val seen = mutableListOf<Mem>()
        for (m in all) {
            val hit = seen.firstOrNull { jaccard(grams(it.content), grams(m.content)) > 0.85 }
            if (hit == null) { seen += m; continue }
            // 保留更新的一条：把较新的正文写进较老那条（就地改），旧的归档
            val keep = if (m.updatedAt >= hit.updatedAt) m else hit
            val drop = if (keep.id == m.id) hit else m
            update(keep.id, keep.content)
            archive(drop.id, true)
            merged++
        }
        if (merged > 0) Log.i(TAG, "合并重复：$merged 条已归档")
        return merged
    }

    // ───────────────────────── 检索（关键词 / bigram）─────────────────────────

    /**
     * 检索：**关键词 + 向量混合**（RRF 融合）。
     *
     * ★ 降级写死（判据⑦）：**embedder 没装 / 模型没下好 / 推理报错 ⇒ 退回纯关键词**，
     *   而不是“没有记忆”。
     *
     * ★ P0（r80）`touchOnHit`：默认 true = 线上行为不变。
     *   **bench 必须传 false** —— `touch()` 会写 hits/importance/updated_at，
     *   一次 bench 里 20 条查询按序跑会把库越改越「热」，后面的查询看到的是被前面污染过的库
     *   ⇒ 结果依赖查询顺序、不可复现（“两台一致”只证明污染是确定的，没证明没有污染）。
     *
     * ★ 仅供 bench 消融（默认 = 新逻辑 P1/P2）：
     *   `rrfKOverride` 非空 ⇒ 强制用那个 k（传 RRF_K 即复现旧行为）；`kwGate=false` ⇒ 关掉 P2 的资格线。
     */
    /**
     * ★ r81/r82 消融结论 → **默认值已拨回实测更好的那一套**（r83）：
     *   - `kwGate=false`：r81 实测「资格线」单独就要 **@5 −20 个点**（83.3→63.3）⇒ 默认关
     *   - `rrfKOverride=RRF_K(60)`：r81 实测 k=10 比 k=60 还差（@5 再 −3.3）⇒ 默认走 60；`null` = 用自适应 `effectiveRrfK(n)`
     *   ⇒ **默认 = 旧算法 + P0（冻 touch）+ 稳定键**；这四组开关只为做消融/回放，不改变线上默认。
     *   三个加成项（hits / recency / main）在**冷 bench 里根本不参与**（r81 实测四档逐位相同）
     *   ⇒ 它们的消融**测不出来**，要测得造“热库”（hits>0 / main=true / 旧时间戳）。
     */
    data class RankOpts(
        val kwGate: Boolean = false,         // P2：进 RRF 的必须词面沾边（hit>0）—— ★ 默认关，见上
        val hitsBonus: Boolean = true,       // 0.02*min(hits,10) —— ★ 正反馈环的那一端
        val recencyBonus: Boolean = true,    // 0.05/(1+days/30)
        val mainBonus: Boolean = true,       // isMain ? 0.03 : 0
        val rrfKOverride: Double? = MemoryStore.RRF_K,  // null = 自适应 effectiveRrfK(候选数)
        // ★★ r218：绝对资格线（词面命中比 [KW_ABS_MIN] 或 余弦 [COS_ABS_MIN]）——
        //   默认**开**（产品口径）；`false` 只为 bench 做「同一次构建内的 before/after」对照（复现 r217 前的填满行为）。
        val absGate: Boolean = true,
        // ★★ r271（C 组）：**相对边距**（[KW_REL_MIN]/[COS_REL_MIN]）—— 默认**开**（产品口径）；
        //   `false` = 只留 r218 的绝对线（做「同构建、只关相对边距」的单变量对照）。
        val relGate: Boolean = true,
        // ★★ r272（C 组续）：**纯关键词兜底路**（没向量时）复现 r271 旧阈值（`score > 0.15`）——
        //   默认 `false` = 与混合路**同一组资格线**（[KW_ABS_MIN] ＋ 相对边距 [KW_REL_MIN]）；
        //   `true` 仅供 bench 做「同构建、兜底路单变量对照」。
        val kwFallbackLegacy: Boolean = false,
    )

    /**
     * ★★ 2026-10-17（作者回执四③）：**最近引用** —— 纯指代（「那张卡」「它到底为什么行」）的唯一出路。
     *
     * 做法：拿**本会话最近几句话**的原文，去找"哪条记忆的标题/首句被提到了"；
     *   命中就直接返回那几条（不走向量、不走关键词打分 ⇒ 不受措辞影响）。
     * ★ 顺序按"在最近文本里最后出现的位置"（越近越靠前）⇒ 稳定、不会每轮抖。
     * ★ 本会话没提过任何记忆实体 ⇒ 返回空（如实，不硬凑）。
     */
    fun recentRefs(recentText: String, exclude: Set<Long> = emptySet(), limit: Int = 3): List<Mem> {
        if (recentText.isBlank()) return emptyList()
        val pool = runCatching { listAll(800, includeArchived = false) }.getOrDefault(emptyList())
        data class Hit(val m: Mem, val at: Int)
        val hits = ArrayList<Hit>()
        pool.forEach { m ->
            if (m.id in exclude) return@forEach
            val t = (m.title.ifBlank { defaultTitle(m.content) }).trim()
            if (t.length < 2) return@forEach
            val at = recentText.lastIndexOf(t)
            if (at >= 0) hits.add(Hit(m, at))
        }
        return hits.sortedByDescending { it.at }.take(limit).map { it.m }
    }

    /**
     * 别名展开：查询里出现某一组的任何词 ⇒ 把**整组**并进来（并集，不是替换）。
     * 例：查「Hcy」⇒ 展开成「Hcy 指标 ALT CA724」；查「罚款」⇒「罚款 罚钱 违章」。
     */
    internal fun expandAliases(q: String): String {
        val groups = runCatching { top.nephari.Prefs.aliasMap() }.getOrDefault(emptyMap())
        if (groups.isEmpty()) return q
        val extra = ArrayList<String>()
        groups.values.forEach { all ->
            if (all.any { it.isNotBlank() && q.contains(it, ignoreCase = true) }) {
                all.filter { !q.contains(it, ignoreCase = true) }.forEach { extra.add(it) }
            }
        }
        return if (extra.isEmpty()) q else q + " " + extra.distinct().joinToString(" ")
    }

    fun search(query: String, limit: Int = SEARCH_LIMIT, includeArchived: Boolean = false,
               touchOnHit: Boolean = true, opts: RankOpts = RankOpts(), viewer: Long = viewerId()): List<Mem> {
        // ★★ 2026-10-17（作者）：**别名展开只喂关键词那一路**（向量仍用原话，语义别被别名污染）
        val q = grams(expandAliases(query))
        if (q.isEmpty()) return emptyList()
        val all = listAll(500, includeArchived, viewer = viewer)
        if (all.isEmpty()) return emptyList()

        // ① 关键词打分（永远有）：命中词面数 hit 与排序分 score 分两列留
        val kwAll = all.map { m ->
            val hit = q.count { it in grams(m.content) }
            var score = hit.toDouble() / q.size
            if (opts.hitsBonus) score += 0.02 * minOf(m.hits, 10)
            if (opts.recencyBonus) score += recencyBonus(m.updatedAt)
            if (opts.mainBonus && m.isMain) score += 0.03
            Triple(m, hit, score)
        }.sortedByDescending { it.third }

        // ★ r218：**词面命中比**（hit / |q_grams|，**不含**加成）—— 绝对资格线里「关键词」那一半。
        //   用比值而不是带加成的 score：加成是**排序**信号，不该参与「沾不沾边」的判定。
        val hitOf = kwAll.associate { it.first.id to it.second }
        val qn = q.size.toDouble()
        // ★★ r272（C 组续）：**纯关键词兜底路（没向量时）复用混合路同一组资格线** ——
        //   `KW_ABS_MIN`（词面命中比绝对线）＋ `KW_REL_MIN`（相对边距）——✗ 不再用
        //   「带加成的 score > 0.15」那一套（那是**另一套阈值**，等于兜底时把噪音又放回来）。
        //   `kwFallbackLegacy` 仅供 bench 复现 r271 旧行为（单变量对照）。
        val maxHitRatioKw = kwAll.maxOf { it.second.toDouble() / qn }
        fun kwOut(): List<Pair<Mem, Double>> = kwAll.filter { t ->
            if (opts.kwFallbackLegacy) t.third > 0.15   // ★ r271 旧口径（仅 bench 对照）
            else {
                val hr = t.second.toDouble() / qn
                hr >= KW_ABS_MIN && (!opts.relGate || hr >= KW_REL_MIN * maxHitRatioKw)
            }
        }.map { it.first to it.third }

        // ② 向量排序（有才用）—— ★ 只有「当前身份」的向量参与（换来源/模型后旧向量自动出局，不混比）
        val emb = embedder?.takeIf { it.isReady() }
        val qv = emb?.embed(query)
        val fused: List<Pair<Mem, Double>> = if (qv != null) {
            val cosOf = HashMap<Long, Double>()
            val vs = all.mapNotNull { m ->
                val v = loadVector(m.id) ?: return@mapNotNull null
                val c = cosine(qv, v)
                cosOf[m.id] = c
                m to c
            }.sortedByDescending { it.second }
            if (vs.isEmpty()) kwOut()
            else {
                // ★★ r218：**绝对资格线**（要么词面沾边、要么语义够近）—— 不沾边的**不进 RRF** ⇒
                //   「一个都不沾边」时 RRF 拿不到候选 ⇒ **返回空**（不再硬凑 k 条）✓ 见 [KW_ABS_MIN] 注释。
                // ★★ r271（C 组）：在绝对线之上再加**相对边距** —— 过线了还得跟**本题最强的那条**比，
                //   只压「勉强沾边、明显弱于最佳」的尾巴（见 [KW_REL_MIN] 注释）。
                val qualified = if (!opts.absGate) all else {
                    val maxHitRatio = all.maxOf { (hitOf[it.id] ?: 0).toDouble() / qn }
                    val maxCos = all.maxOf { cosOf[it.id] ?: -1.0 }
                    val kwRel = if (opts.relGate) KW_REL_MIN * maxHitRatio else 0.0
                    val cosRel = if (opts.relGate) COS_REL_MIN * maxCos else 0.0
                    all.filter { m ->
                        val hr = (hitOf[m.id] ?: 0).toDouble() / qn
                        val c = cosOf[m.id] ?: -1.0
                        (hr >= KW_ABS_MIN && hr >= kwRel) || (c >= COS_ABS_MIN && c >= cosRel)
                    }
                }
                if (qualified.isEmpty()) {
                    lastInjectedItems = 0; lastDroppedByElbow = 0; lastQualified = 0
                    Log.i(TAG, "检索「${query.take(20)}」→ **弃答**（候选 ${all.size} 条全部低于资格线：词面比 < $KW_ABS_MIN 或 余弦 < $COS_ABS_MIN，或距本题最佳过远）")
                    return emptyList()
                }
                val qset = qualified.map { it.id }.toHashSet()
                // ★ 只有**真的词面沾边**（hit>0）的名次才投关键词票 —— hit==0 的「名次」是
                //   updated_at DESC 平局乱排出来的，没有信息量（r217 的 P04 就是被这种名次压出 top-5）✓
                val kwVote = kwAll.filter { it.second > 0 && it.first.id in qset }
                val vecVote = vs.filter { it.first.id in qset }
                lastQualified = qset.size
                Log.i(TAG, "混合检索（来源=${sourceLabel()} 模型=${emb.modelId} dim=${emb.dim}）：候选 ${all.size} → 过绝对+相对线 ${qset.size}（关键词票 ${kwVote.size} ＋ 向量票 ${vecVote.size}）→ RRF")
                rrfFuse(kwVote.map { it.first.id }, vecVote.map { it.first.id }, all, opts.rrfKOverride)
            }
        } else {
            // 纯关键词兜底路：仍用原阈值（★ r218 未动它 —— 免得改到没有设备复跑的路径）
            val o = kwOut(); lastQualified = o.size; o
        }

        // ★★ r206：**资格线（相对肘点）** —— score < ratio × topScore ⇒ 丢弃，**不凑数** ✓
        //   （治「不管分高分低一律凑满 k 条」；纯关键词路有绝对量纲、管用；RRF 路衰减慢、基本不触发）
        val gated = if (ELBOW_RATIO > 0.0 && fused.isNotEmpty()) {
            val top = fused.first().second
            val floor = top * ELBOW_RATIO
            fused.filter { it.second >= floor }
        } else fused
        val out = gated.take(limit)
        lastInjectedItems = out.size
        lastDroppedByElbow = fused.size - gated.size
        if (touchOnHit) out.forEach { touch(it.first.id) }
        Log.i(TAG, "检索「${query.take(20)}」→ 命中 ${out.size} 条（融合 ${fused.size}，肘点剔 ${lastDroppedByElbow}；候选 ${all.size}，过绝对线 ${lastQualified}，来源=${sourceLabel()}，${if (qv != null) "混合" else "关键词"}，touch=$touchOnHit）")
        return out.map { it.first }
    }

    /**
     * RRF 融合：两路排名 → 1/(k+rank) 相加。
     * ★ P1（r80）：k 由 `effectiveRrfK(候选数)` 给（旧版写死 60）；`override` 仅供 bench 消融。
     */
    private fun rrfFuse(kwIds: List<Long>, vecIds: List<Long>, all: List<Mem>,
                        override: Double? = null): List<Pair<Mem, Double>> {
        val k = override ?: effectiveRrfK(all.size)
        lastRrfK = k
        val sc = HashMap<Long, Double>()
        kwIds.forEachIndexed { i, id -> sc[id] = (sc[id] ?: 0.0) + 1.0 / (k + i + 1) }
        vecIds.forEachIndexed { i, id -> sc[id] = (sc[id] ?: 0.0) + 1.0 / (k + i + 1) }
        val byId = all.associateBy { it.id }
        // ★ r82：**平局要有稳定键** —— 只用 sortedByDescending 时，分数相同的两条按“出现顺序”排，
        //   而那个顺序来自 HashMap 遍历序（随自增 id 变）⇒ 名次会漂（实测：15/18 在第1/2位对调）。
        //   约定：**同分 ⇒ id 小者在前**（与 listAll 的第二键一致）。
        return sc.entries.sortedWith(compareByDescending<Map.Entry<Long, Double>> { it.value }.thenBy { it.key })
            .mapNotNull { e -> byId[e.key]?.let { it to e.value } }
    }

    // ───────── 向量存取（★ 与内容同一行 ⇒ 「索引与内容不一致」那个坑天然不存在）─────────

    private fun vecToBlob(v: FloatArray): ByteArray {
        val bb = java.nio.ByteBuffer.allocate(v.size * 4).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        v.forEach { bb.putFloat(it) }
        return bb.array()
    }

    private fun blobToVec(b: ByteArray): FloatArray {
        val bb = java.nio.ByteBuffer.wrap(b).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        return FloatArray(b.size / 4) { bb.getFloat() }
    }

    private fun cosine(a: FloatArray, b: FloatArray): Double {
        var s = 0.0; var na = 0.0; var nb = 0.0
        val n = minOf(a.size, b.size)
        for (i in 0 until n) { s += a[i] * b[i]; na += a[i] * a[i]; nb += b[i] * b[i] }
        return s / (Math.sqrt(na) * Math.sqrt(nb) + 1e-9)
    }

    /** 算并写入某条的向量（失败静默 —— 降级成关键词，不影响写入） */
    private fun storeVector(id: Long, text: String) {
        val e = embedder?.takeIf { it.isReady() } ?: return
        runCatching {
            val v = e.embed(text) ?: return@runCatching
            // ★ 连模型身份/维度一起写（43 §三）：身份 = **当前 embedder 自己的 id**
            //   （内置=bge-small-zh-v1.5-int8；云端=云端模型 id —— 不能用本地常量）
            d().writableDatabase.execSQL(
                "UPDATE memories SET embedding=?, embedding_model=?, embedding_dim=? WHERE id=?",
                arrayOf<Any>(vecToBlob(v), e.modelId, v.size, id)
            )
        }
    }

    /** ★ 只认可**当前身份**（来源+模型）算的向量：不匹配就当作没向量（不静默参与相似度） */
    private fun loadVector(id: Long): FloatArray? = runCatching {
        val (mid, mdim) = identity() ?: return@runCatching null
        d().readableDatabase.rawQuery(
            "SELECT embedding, embedding_model, embedding_dim FROM memories WHERE id=?",
            arrayOf(id.toString())
        ).use { c ->
            if (!c.moveToFirst()) return@use null
            val b = c.getBlob(0) ?: return@use null
            val model = c.getString(1)
            val dim = c.getInt(2)
            if (model != mid || dim != mdim || b.isEmpty()) null
            else blobToVec(b)
        }
    }.getOrNull()

    /**
     * ★ 回执 58 §二②：`list` 是**探针**，它不能说谎 ——
     *   全列（含“旧身份”的），每条标 `[当前]` / `[旧身份]` / `[无向量]`。
     *   ✗ 旧写法用的是 `mainLayer()`（= “注入块里有什么”）⇒ 块只装钉住的 ⇒ 会显示"（空）"，
     *     而检索却能选 21 条 —— **两个事实对不上**，这就是最坏的一种撒谎。
     *   （口径：记忆**跨模型共享** ⇒ 旧身份的记忆**该被算作候选**，那 list 就必须列出来。）
     */
    fun listTagged(limit: Int = 200): List<String> {
        val id = identity()
        val mid = id?.first ?: ""
        val mdim = id?.second ?: 0
        return listAll(limit, includeArchived = true).map { m ->
            val row = runCatching {
                d().readableDatabase.rawQuery(
                    "SELECT embedding_model, embedding_dim, length(embedding) FROM memories WHERE id=?",
                    arrayOf(m.id.toString()),
                ).use { c ->
                    if (c.moveToFirst()) Triple(c.getString(0), c.getInt(1), c.getInt(2)) else Triple("", 0, 0)
                }
            }.getOrElse { Triple("", 0, 0) }
            val hasVec = row.third > 0
            val tag = when {
                !hasVec -> "[无向量]"
                mid.isNotEmpty() && row.first == mid && row.second == mdim -> "[当前]"
                else -> "[旧身份]"
            }
            val flags = buildString {
                if (m.isMain) append(" main")
                if (m.archived) append(" 已归档")
            }
            "[${m.id}] $tag" + (if (flags.isNotEmpty()) " ($flags)" else "") + " " + m.content.take(60)
        }
    }

    /**
     * 补算缺失的向量（写入时模型还没就绪、或换过模型的情况）
     * @return 本次补了几条
     */
    fun ensureVectors(limit: Int = 100): Int {
        val e = embedder?.takeIf { it.isReady() } ?: return 0
        var n = 0
        // ★ 缺失的、或**旧身份算的**都要重算（不匹配就不参与检索）
        d().readableDatabase.rawQuery(
            "SELECT id,content FROM memories WHERE archived=0 AND (embedding IS NULL OR embedding_model IS NULL OR embedding_model<>? OR embedding_dim<>?) LIMIT ?",
            arrayOf(e.modelId, e.dim.toString(), limit.toString())
        ).use { c ->
            while (c.moveToNext()) {
                val id = c.getLong(0); val txt = c.getString(1) ?: continue
                val v = runCatching { e.embed(txt) }.getOrNull() ?: continue
                d().writableDatabase.execSQL(
                    "UPDATE memories SET embedding=?, embedding_model=?, embedding_dim=? WHERE id=?",
                    arrayOf<Any>(vecToBlob(v), e.modelId, v.size, id)
                )
                n++
            }
        }
        if (n > 0) Log.i(TAG, "补算向量 $n 条（身份=${e.modelId}/dim=${e.dim}）")
        return n
    }

    /** 测试用：清空全部记忆（仅测试机，bench 专用） */
    fun clearAllForBench(): Int {
        val n = runCatching { d().writableDatabase.delete("memories", null, null) }.getOrDefault(0)
        Log.i(TAG, "bench：清空 $n 条记忆")
        return n
    }

    /**
     * ★ 仅测试用：把某一行的 `embedding_model/dim` 改成另一个模型（**不改向量本身**）——
     *   用来在没有真云端 key 的情况下，实测「库里存在另一模型算的向量」时：
     *   ① 检索不采用它（`loadVector` 身份不匹配） ② `ensureVectors` 重算它。
     * @param id <=0 时取 archived=0 里 id 最小的一条
     */
    fun stampVectorForTest(model: String, dim: Int, id: Long = -1L): Int {
        val where = if (id > 0) "id=$id" else "id=(SELECT MIN(id) FROM memories WHERE archived=0)"
        return runCatching {
            d().writableDatabase.compileStatement("UPDATE memories SET embedding_model=?, embedding_dim=? WHERE $where")
                .use { st -> st.bindString(1, model); st.bindLong(2, dim.toLong()); st.executeUpdateDelete() }
                .also { Log.i(TAG, "测试：已把 $it 条的向量身份改为 $model/$dim") }
        }.getOrDefault(0)
    }

    /** 有向量的条数（且是**当前身份**）的条数（诊断用） */
    fun vectorCount(): Int = runCatching {
        val (mid, mdim) = identity() ?: return 0
        d().readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM memories WHERE embedding IS NOT NULL AND embedding_model=? AND embedding_dim=?",
            arrayOf(mid, mdim.toString())
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }.getOrDefault(0)

    /**
     * ★ 与当前身份**不匹配**的向量条数 —— 「旧向量不参与」的实证（45 号）。
     * 换来源/换模型后：这个数 = 有多少条暂时搜不到（但不会静默混进相似度）。
     */
    fun staleVectorCount(): Int = runCatching {
        val (mid, mdim) = identity() ?: return 0
        d().readableDatabase.rawQuery(
            "SELECT COUNT(*) FROM memories WHERE embedding IS NOT NULL AND (embedding_model IS NULL OR embedding_model<>? OR embedding_dim<>?)",
            arrayOf(mid, mdim.toString())
        ).use { c -> if (c.moveToFirst()) c.getInt(0) else 0 }
    }.getOrDefault(0)

    /**
     * Main 层（常驻、进提示词）——★ 策展规则：
     *   1) 显式标为 main 的**优先**（核心：身份/关系/红线）
     *   2) 还有预算 ⇒ 用"被命中过且命中多"的补位（说明它真有用）
     *   ⇒ 预算之内取最该常驻的，预算之外全留给按需检索
     */
    fun mainLayer(maxItems: Int = MAIN_MAX_ITEMS, maxTokens: Int = MAIN_MAX_TOKENS, viewer: Long = viewerId()): List<Mem> {
        val all = listAll(2000, includeArchived = false, viewer = viewer)
        // ★★ 缓存纪律（设计 39 §四）：注入块的**成员**必须稳定 ——
        //   所以这里**只看 isMain**，绝不掺 hits / 新近度。
        //   ✗ 旧写法（已删）：`all.filter { !it.isMain && it.hits > 0 }` 按 hits 排序捞"散客" ⇒
        //     每检索一次 hits++ ⇒ 候选集和排序就变 ⇒ 截断后谁进块也跟着变 ⇒ **前缀缓存全废**。
        //     （现象：同一库连续两次算出的块长度/指纹不一样。）
        //   hits 仍然用在**检索排序**（RRF）里 —— 那才是它该待的地方。
        //   ★ “按话题预读”的动态层是**下一步**的事（要配套"话题开始拍快照"机制），不在这里做。
        val pinned = all.filter { it.isMain }
            .sortedWith(compareByDescending<Mem> { it.importance }.thenByDescending { it.updatedAt })

        val out = mutableListOf<Mem>()
        var tokens = 0
        for (m in pinned) {
            val t = estimateTokens(m.content)
            if (out.size >= maxItems || tokens + t > maxTokens) continue
            out += m; tokens += t
        }
        return out
    }

    // ──────── 半静态层（B2 · 2026-09-26）────────

    const val SEMI_MAX_ITEMS = 4
    const val SEMI_MAX_TOKENS = 400

    /**
     * ★ 半静态层：「少动的」那几条 —— 非 main 里**重要度最高**的，按 id 稳定取。
     *   依据 `B1B2-方向` §三 / `39` §三：三层 = 静态（不动的）/ 半静态（少动的）/ 动态（每轮可能变的）。
     *   ★ 缓存纪律：**只看 importance / id，绝不掺 hits / 新近度** ——
     *     掺了 hits 就等于“每检索一次成员就变” ⇒ 前缀缓存全废（同 `mainLayer` 的教训）。
     *   ⇒ 它会话内**稳定** ⇒ 可放稳定前缀（挂会话首条 user 消息）✓
     */
    fun semiLayer(maxItems: Int = SEMI_MAX_ITEMS, maxTokens: Int = SEMI_MAX_TOKENS, viewer: Long = viewerId()): List<Mem> {
        val all = listAll(2000, includeArchived = false, viewer = viewer)
        val cand = all.filter { !it.isMain }
            .sortedWith(compareByDescending<Mem> { it.importance }.thenBy { it.id })
        val out = mutableListOf<Mem>()
        var tokens = 0
        for (m in cand) {
            val t = estimateTokens(m.content)
            if (out.size >= maxItems || tokens + t > maxTokens) continue
            out += m; tokens += t
        }
        return out
    }

    /** 半静态块的文本（★ 按 id 升序 = 稳定键；每条走「定长」压体量） */
    fun semiBlock(): String {
        val items = semiLayer()
        if (items.isEmpty()) return ""
        val sb = StringBuilder("【常备记忆】（半静态 ${items.size} 条，每条至多 ${PER_MEMORY_TOKENS} token；要改就 memory_update）\n")
        items.sortedBy { it.id }.forEach { m ->
            val t = m.title.ifBlank { defaultTitle(m.content) }
            sb.append("- [${m.id}] $t｜${brief(m.content)}\n")
        }
        return sb.toString()
    }

    // ──────── 动态层（B2 · 2026-09-25）────────

    /**
     * ★ ★ 动态层：「按话题预取」的那几条
     *
     * 依据 `39` §三②：动态层（检索出来的几条）⚠️ **它一变，缓存就重建** ⇒ 要“尽量少变”。
     * ⇒ 所以本函数**只在“话题开始”时被调一次**（触发条件在 `AgentEngine.memoryBlock()`，
     *   确定且不许抖 ✓）；调用方把它连同 `mainBlock()` 一起缓存、用一个 TTL
     *   —— 这就是“**算一次、用一段时间**”✓
     *
     * ★ 与静态层的分工：这里**只取非 main 的**（main 那些已经在 `mainBlock()` 里了 ⇒ 不重复 ✓）
     * ★ 输出**按 id 升序**（稳定键）—— 内容一样但顺序变了，照样废缓存 ✗
     * ★ 没向量/没搜索能力时 `search()` 自己会降级到纯关键词 ✓（不报错、不空手 ✓）
     */
    fun dynamicBlock(query: String, k: Int = TOPIC_PREFETCH_K, exclude: Set<Long> = emptySet()): String {
        if (query.isBlank()) return ""
        val hits = runCatching { search(query, limit = k * 3) }.getOrDefault(emptyList())
            .filter { !it.isMain && it.id !in exclude }
            .take(k)
        if (hits.isEmpty()) return ""
        val sb = StringBuilder("【按当前话题预取】（${hits.size} 条，可能不全；要更多用 memory_search）\n")
        hits.sortedBy { it.id }.forEach { m ->
            val t = m.title.ifBlank { defaultTitle(m.content) }
            sb.append("- [${m.id}] $t｜${brief(m.content)}\n")
        }
        return sb.toString()
    }

    /** 组装注入块（★ 位置要稳、内容要稳 —— 缓存友好；★ 每条走「定长」压体量） */
    fun mainBlock(): String {
        val items = mainLayer()
        if (items.isEmpty()) return ""
        val sb = StringBuilder("【长期记忆】（常驻 ${items.size} 条，每条至多 ${PER_MEMORY_TOKENS} token；要改就 memory_update，要删 memory_delete，要查更多 memory_search）\n")
        // ★★ 顺序**按 id 升序**（稳定键）—— 用 hits/新近度排序会让每次注入的顺序都可能变，
        //    而前缀缓存最怕“内容一样但顺序变了”（照样全量不命中）。
        items.sortedBy { it.id }.forEach { m ->
            val t = m.title.ifBlank { defaultTitle(m.content) }
            sb.append("- [${m.id}] $t｜${brief(m.content)}\n")
        }
        return sb.toString()
    }

    // ───────────────────────── 健康 / 统计 ─────────────────────────

    data class Stats(
        val count: Int, val mainCount: Int, val externalCount: Int, val archivedCount: Int,
        val mainCountInjected: Int, val mainTokens: Int, val totalTokens: Int,
    )

    fun stats(): Stats {
        val all = listAll(5000, includeArchived = false)
        val archived = countWhere("archived=1")
        val main = mainLayer()
        return Stats(
            count = all.size,
            mainCount = all.count { it.isMain },
            externalCount = all.count { !it.isMain },
            archivedCount = archived,
            mainCountInjected = main.size,
            mainTokens = main.sumOf { estimateTokens(it.content) },
            totalTokens = all.sumOf { estimateTokens(it.content) },
        )
    }

    private fun countWhere(where: String): Int =
        d().readableDatabase.rawQuery("SELECT COUNT(*) FROM memories WHERE $where", null).use { c ->
            if (c.moveToFirst()) c.getInt(0) else 0
        }

    /**
     * ★ 健康检查（判据⑥）：条数自检 + **已知记忆召回自测**。
     * 「最阴的失败模式是不报错，只是记不住」—— 所以主动自测。
     */
    fun health(): String {
        return try {
            val all = listAll(5, includeArchived = false)
            if (all.isEmpty()) return "OK(空库)"
            val probe = all.first().content.take(8)
            val hit = search(probe, 5)
            val ok = hit.any { it.id == all.first().id }
            if (ok) "OK(条数=${stats().count}，召回自测通过)" else "⚠️ 异常：召回自测失败（queries=$probe）"
        } catch (e: Exception) {
            Log.e(TAG, "健康检查异常", e); "⚠️ 异常：${e.message}"
        }
    }

    // ───────────────────────── 内部 ─────────────────────────

    fun listAll(limit: Int, includeArchived: Boolean = false, viewer: Long? = null): List<Mem> {
        val out = mutableListOf<Mem>()
        val where = if (includeArchived) "" else "WHERE archived=0"
        d().readableDatabase.rawQuery(
            "SELECT id,content,source,tags,hits,importance,layer,archived,created_at,updated_at,owner,scope,title FROM memories $where ORDER BY updated_at DESC, id ASC LIMIT ?",
            arrayOf(limit.toString())
        ).use { c: Cursor ->
            while (c.moveToNext()) {
                out += Mem(
                    // ★★ 2026-10-17：改成**命名传参** —— 以后再加列不会"静默错位"
                    id = c.getLong(0),
                    content = c.getString(1) ?: "",
                    source = c.getString(2) ?: "",
                    tags = c.getString(3) ?: "",
                    hits = c.getInt(4),
                    importance = c.getDouble(5),
                    layer = c.getString(6) ?: "external",
                    archived = c.getInt(7) == 1,
                    createdAt = c.getLong(8),
                    updatedAt = c.getLong(9),
                    owner = c.getLong(10),
                    scope = c.getString(11) ?: "private",
                    title = c.getString(12) ?: "",
                )
            }
        }
        // ★★ r202：检索口径——只看「owner==我 或 scope 含我 或 scope==global」
        // ★★ r211（乙-20）：再叠一层「从我这里移除」——被 viewer 藏起来的条目，对 viewer 不可见
        return if (viewer == null) out else {
            val hidden = hiddenIds(viewer)
            out.filter { canSee(it, viewer, hidden) }
        }
    }

    // ───────────────────────── ★★ r202：单条级 scope ─────────────────────────

    /** 当前人格 id（记忆检索/写入的默认视角） */
    fun viewerId(): Long = runCatching { top.nephari.data.PersonaStore.activeId() }.getOrDefault(0L)

    /** 归一化 scope 文本：private / global / share:1,2 */
    fun normalizeScope(raw: String?): String {
        val s = (raw ?: "").trim().lowercase()
        if (s.isBlank() || s == "private" || s == "私有") return "private"
        if (s == "global" || s == "全局") return "global"
        val ids = s.removePrefix("share:").removePrefix("共享:")
            .split(',').mapNotNull { it.trim().toLongOrNull() }.distinct().sorted()
        return if (ids.isEmpty()) "private" else "share:" + ids.joinToString(",")
    }

    /** ★★ 一条记忆对某人格可见吗：owner==我 或 scope 含我 或 scope==global */
    fun canSee(m: Mem, viewer: Long): Boolean = canSee(m, viewer, hiddenIds(viewer))

    /** ★★ r211（乙-20）：可见性 = 共享范围可见 **且** 没被 viewer 「从我这里移除」 */
    private fun canSee(m: Mem, viewer: Long, hidden: Set<Long>): Boolean =
        (m.id !in hidden) && scopeVisible(m, viewer)

    /** 只算「共享范围」那一层（不管 hide）—— hide 前置校验 / 自证用 */
    private fun scopeVisible(m: Mem, viewer: Long): Boolean {
        if (m.owner == viewer) return true
        val s = m.scope.trim().lowercase()
        if (s == "global") return true
        if (s.startsWith("share:")) {
            return viewer in s.removePrefix("share:").split(',').mapNotNull { it.trim().toLongOrNull() }
        }
        return false
    }

    /** 人话描述可见范围（给人看 / 钩子输出） */
    fun scopeLabel(m: Mem): String {
        val s = m.scope.trim().lowercase()
        return when {
            s == "global" -> "全局"
            s.startsWith("share:") -> "共享给[" + s.removePrefix("share:").split(',').mapNotNull { it.trim().toLongOrNull() }
                .joinToString(",") { pid -> runCatching { top.nephari.data.PersonaStore.byId(pid)?.name }.getOrNull() ?: "#$pid" } + "]"
            else -> "私有"
        }
    }

    fun ownerOf(id: Long): Long = rawById(id)?.owner ?: -1L
    fun scopeOf(id: Long): String = rawById(id)?.scope ?: ""

    /** ★ r206：「忘掉 x」报出处用 —— owner 的人名 */
    fun ownerLabel(m: Mem): String = personaName(m.owner)

    /**
     * ★ r206：在给定候选里找与 query **最像**的一条（归一化全等 > 向量余弦 > 关键词分）。
     *   用于「忘掉 x」：只在自己 owner 的候选里找 ⇒ **共享来的不会被删**（判据⑥口径）。
     * @return 命中（有任一路径超过下限）才返回；否则 null
     */
    fun bestMatch(query: String, candidates: List<Mem>): Mem? {
        val q = query.trim()
        if (q.isEmpty() || candidates.isEmpty()) return null
        val qn = normalize(q)
        candidates.firstOrNull { normalize(it.content) == qn }?.let { return it }
        // 向量
        val qv = runCatching { currentEmbedder()?.takeIf { it.isReady() }?.embed(q) }.getOrNull()
        if (qv != null) {
            var best: Mem? = null; var bs = 0.0
            for (m in candidates) {
                val v = loadVector(m.id) ?: continue
                val s = runCatching { cosine(qv, v) }.getOrDefault(0.0)
                if (s > bs) { bs = s; best = m }
            }
            if (best != null && bs >= VEC_SAME_FACT) return best
        }
        // 关键词兜底
        val g = grams(q)
        var kb: Mem? = null; var ks = 0.0
        for (m in candidates) {
            val s = jaccard(g, grams(m.content))
            if (s > ks) { ks = s; kb = m }
        }
        return if (kb != null && ks >= TEXT_SAME_FACT) kb else null
    }

    /** ★ r206：「忘掉 x」只在自己 owner 的条目里找 */
    fun bestMatchOwned(query: String, owner: Long): Mem? =
        bestMatch(query, listAll(5000, includeArchived = false, viewer = owner).filter { it.owner == owner })

    /** 不过滤地取一条（管理动作 / 权限判定用） */
    fun rawById(id: Long): Mem? =
        listAll(5000, includeArchived = true).firstOrNull { it.id == id }

    /**
     * ★★ 2026-12-06（作者「做梦」合并）：**整理流程专用** —— 按 id 取一条，供 merge 前校验。
     *
     * 条件三条，缺一不可：id 存在、owner == viewer（只能合并自己 owner 的）、archived == 0。
     * 不满足 ⇒ null ⇒ 调用方**回落新增**（见 [top.nephari.memory.MemoryDream.run]）。
     *
     * ★ 为什么不复用写路径的去重：这里不是「找相似」，是「模型点名要改这一条」，
     *   判定标准完全不同（去重看相似度，这里只看归属与状态）。
     * ★ 它**不改任何访问计数**，也不产生写入 —— 纯读。
     */
    internal fun byIdForMerge(id: Long, viewer: Long = viewerId()): Mem? {
        if (id <= 0L) return null
        val m = rawById(id) ?: return null
        if (m.owner != viewer) return null
        if (m.archived) return null
        return m
    }

    /**
     * ★★ 2026-10-17（作者：「索引留着，记忆让模型判断走索引还是注入上下文」）：
     *   **按 id 取全文**（给 `memory_read` 用）。★ 只返回**当前人格看得见**的条目
     *   （别人的私有 ⇒ null，别让"读全库"变成绕过权限的后门）。
     */
    fun readVisible(id: Long): Mem? {
        val m = rawById(id) ?: return null
        return if (canSee(m, viewerId())) m else null
    }

    /** ★★ 共享：只改**可见性**（scope），✗ 不复制条目（单份存储 —— A 改源 ⇒ B 看到的也变）*/
    fun share(id: Long, targets: List<Long>, global: Boolean, actor: Long): String {
        val m = rawById(id) ?: return "没有 id=$id 这条记忆"
        if (m.owner != actor) return "只能共享**自己 owner** 的条目（id=$id 的 owner=${personaName(m.owner)}）"
        val ns = if (global) "global" else "share:" + targets.distinct().sorted().joinToString(",")
        if (!global && targets.isEmpty()) return "没给目标人格（share 需要 targets 或 global）"
        val cv = ContentValues().apply { put("scope", ns); put("updated_at", System.currentTimeMillis()) }
        d().writableDatabase.update("memories", cv, "id=?", arrayOf(id.toString()))
        audit(actor, "share", id, if (global) "global" else targets.joinToString(","), "由 ${personaName(actor)}")
        val who = if (global) "全局" else targets.joinToString(",") { "${personaName(it)}(#$it)" }
        return "已共享 id=$id 给 $who（★ 单份存储：改源则对方看到的也变；对方只读）"
    }

    /** ★★ 取消共享：撤掉某些对象 ⇒ 回到私有；targets 为空 = 直接回私有 */
    fun unshare(id: Long, targets: List<Long>, actor: Long): String {
        val m = rawById(id) ?: return "没有 id=$id 这条记忆"
        if (m.owner != actor) return "只能收回**自己 owner** 的条目（id=$id）"
        val s = m.scope.trim().lowercase()
        val ns: String = when {
            s == "global" -> if (targets.isEmpty()) "private" else "share:" + targets.distinct().sorted().joinToString(",")
            s.startsWith("share:") -> {
                val cur = s.removePrefix("share:").split(',').mapNotNull { it.trim().toLongOrNull() }.toMutableSet()
                if (targets.isEmpty()) cur.clear() else cur.removeAll(targets.toSet())
                if (cur.isEmpty()) "private" else "share:" + cur.sorted().joinToString(",")
            }
            else -> "private"
        }
        d().writableDatabase.update(
            "memories", ContentValues().apply { put("scope", ns); put("updated_at", System.currentTimeMillis()) },
            "id=?", arrayOf(id.toString())
        )
        audit(actor, "unshare", id, if (targets.isEmpty()) "*" else targets.joinToString(","), "由 ${personaName(actor)}")
        return "已取消共享 id=$id（现范围：" + scopeLabel(rawById(id)!!) + "）"
    }

    /** ★★ 编辑源：改的就是**那一份**（A、B 同时变）—— 允许改**别人共享来的**；★ 留痕 */
    fun editSource(id: Long, content: String, actor: Long): String {
        val m = rawById(id) ?: return "没有 id=$id 这条记忆"
        if (content.trim().isEmpty()) return "content 不能为空"
        d().writableDatabase.update(
            "memories",
            ContentValues().apply { put("content", content.trim()); put("updated_at", System.currentTimeMillis()) },
            "id=?", arrayOf(id.toString())
        )
        storeVector(id, content.trim())
        audit(actor, "edit_source", id, "owner=${m.owner}", "由 ${personaName(actor)} 改源（原属 ${personaName(m.owner)}）")
        return "已编辑源 id=$id（★ 改的是那一份：所有共享对象看到的同步变）"
    }

    // ───────────────────────── ★★ r211（乙-20）：「从我这里移除」（只藏给自己） ─────────────────────────

    /**
     * ★★ 「从我这里移除」的语义（设计 §3.1）：**被共享方「只藏给自己看」** ——
     *   ✗ 不动源（`memories` 一个字不改）· ✗ 不改 owner · ✗ 不影响其他被共享的人。
     * ※ 所以落点不是 `memories.scope`（那是**共享范围**，改了会影响别人）⇒ 单开 `memory_hidden(mem_id, persona)`。
     * ※ 效果 = **只影响我自己**的可见性：该人格的**列表与检索**都不再出现它（[canSee] 过滤）。
     */

    /** viewer 藏起来的那些 mem_id（一次取完，供 listAll/search 过滤用 —— 避免逐行查库） */
    fun hiddenIds(viewer: Long): Set<Long> {
        val out = HashSet<Long>()
        runCatching {
            d().readableDatabase.rawQuery(
                "SELECT mem_id FROM memory_hidden WHERE persona=?", arrayOf(viewer.toString()),
            ).use { c -> while (c.moveToNext()) out.add(c.getLong(0)) }
        }
        return out
    }

    fun isHidden(id: Long, viewer: Long): Boolean = id in hiddenIds(viewer)

    /**
     * ★★ 「从我这里移除」：只藏给自己。仅对**别人共享来的**条目有意义（owner != actor）；
     *   自己的条目无需藏（要藏请用删除/归档）⇒ 直接拒（不静默成功）。
     */
    fun hide(id: Long, actor: Long): String {
        val m = rawById(id) ?: return "没有 id=$id 这条记忆"
        if (m.owner == actor) return "id=$id 是你自己的条目 ⇒ 不需要「从我这里移除」（要隐藏请用删除/归档）"
        if (!scopeVisible(m, actor)) return "id=$id 本来就看不到（没共享给你）⇒ 无需移除"
        runCatching {
            d().writableDatabase.insertWithOnConflict(
                "memory_hidden", null,
                ContentValues().apply {
                    put("mem_id", id); put("persona", actor); put("at", System.currentTimeMillis())
                },
                android.database.sqlite.SQLiteDatabase.CONFLICT_IGNORE,
            )
        }
        audit(actor, "hide", id, "owner=${m.owner}", "由 ${personaName(actor)} 从我这里移除（只藏给自己；源不动）")
        return "已从我这里移除 id=$id（★ 只影响 ${personaName(actor)} 自己：列表与检索都不再出现；源与 owner 侧不变，其他被共享者不受影响）"
    }

    /** 恢复可见（撤销 hide）—— ✗ 不动源，只是把自己那行 hide 删掉 */
    fun unhide(id: Long, actor: Long): String {
        val n = d().writableDatabase.delete(
            "memory_hidden", "mem_id=? AND persona=?", arrayOf(id.toString(), actor.toString()), 
        )
        if (n <= 0) return "id=$id 本来就没被你移除（无需恢复）"
        audit(actor, "unhide", id, "owner=${ownerOf(id)}", "由 ${personaName(actor)} 恢复可见")
        return "已恢复 id=$id 的可见性（${personaName(actor)} 又能看到它了；源一直是那一份）"
    }

    /** viewer 移除掉的条目（「已移除」区用）—— ★ 只看**仍存在**的条目；不去重可见性（本来就是给它恢复的） */
    fun hiddenFor(viewer: Long): List<Mem> {
        val ids = hiddenIds(viewer)
        if (ids.isEmpty()) return emptyList()
        return listAll(5000, includeArchived = false, viewer = null).filter { it.id in ids }
    }

    /** ★ r211：清测试数据时扫掉孤儿 hide 行（按记忆 id / 人格 id）；返回清理行数 */
    fun purgeHidden(memIds: Collection<Long> = emptyList(), personaIds: Collection<Long> = emptyList()): Int {
        var n = 0
        if (memIds.isNotEmpty()) n += runCatching {
            d().writableDatabase.delete("memory_hidden", "mem_id IN (" + memIds.joinToString(",") + ")", null)
        }.getOrDefault(0)
        if (personaIds.isNotEmpty()) n += runCatching {
            d().writableDatabase.delete("memory_hidden", "persona IN (" + personaIds.joinToString(",") + ")", null)
        }.getOrDefault(0)
        return n
    }

    private fun personaName(pid: Long): String =
        runCatching { top.nephari.data.PersonaStore.byId(pid)?.name }.getOrNull() ?: "#$pid"

    // ───────────────────────── 留痕 ─────────────────────────

    data class AuditRow(val id: Long, val at: Long, val actor: Long, val action: String, val memId: Long, val targets: String, val note: String)

    fun audit(actor: Long, action: String, memId: Long, targets: String, note: String) {
        runCatching {
            d().writableDatabase.insert("memory_audit", null, ContentValues().apply {
                put("at", System.currentTimeMillis()); put("actor", actor); put("action", action)
                put("mem_id", memId); put("targets", targets); put("note", note)
            })
        }
    }

    fun auditList(limit: Int = 50): List<AuditRow> {
        val out = mutableListOf<AuditRow>()
        runCatching {
            d().readableDatabase.rawQuery(
                "SELECT id,at,actor,action,mem_id,targets,note FROM memory_audit ORDER BY id DESC LIMIT ?",
                arrayOf(limit.toString()),
            ).use { c ->
                while (c.moveToNext()) out += AuditRow(c.getLong(0), c.getLong(1), c.getLong(2), c.getString(3) ?: "", c.getLong(4), c.getString(5) ?: "", c.getString(6) ?: "")
            }
        }
        return out
    }

    fun auditLine(limit: Int = 20): String {
        val rows = auditList(limit)
        if (rows.isEmpty()) return "（还没有留痕）"
        val tf = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.ROOT)
        return rows.joinToString("\n") { r ->
            "${tf.format(java.util.Date(r.at))} ｜ ${personaName(r.actor)}(#${r.actor}) ｜ ${r.action} ｜ mem=${r.memId} ｜ → ${r.targets} ｜ ${r.note}"
        }
    }

    /** ★★ B1 三决策（2026-09-25）：同事实判定的门限 —— 向量很接近就算"同一条" */
    const val VEC_SAME_FACT = 0.90

    /** ★ ✗4：文本兜底那条的门槛 —— 原来是把写死的 `> 0.85` 抽成常量，**值一字不改** ✓
     *  （抽出来只为把它**打进日志**的门槛字段 ✓） */
    const val TEXT_SAME_FACT = 0.85

    /**
     * ★★ ✗4（2026-09-25）：去重判定结果 —— **只把过程"带出来"，判定逻辑一行不改** ✓
     *
     *   依据：回执 v0.3 要的四字段（路径 / 相似度 / 门槛 / 结论）——
     *     `去重判定：路径=向量 · 相似度=0.8320 · 门槛=0.90 · 结论=add`
     *     `去重判定：路径=文本 · 相似度=… · ★ 向量路不可用（embedder=未就绪）`
     *   能力早就有了（她已验：embedder 能加载 ✓ 相似合并生效 ✓ 不误并 ✓）⇒ 只差**打出来** ✓
     *
     *   · [path] = 走到哪条路（归一化 / 向量 / 文本）✓
     *   · [sim]  = 这条路上的相似度 ✓　· [gate] = 对应门槛 ✓　· [action] = 结论（add / update）✓
     *   · [vectorNote] 非空 = 向量路不可用/没走到，附人话原因 ✓
     */
    private data class Verdict(
        val dup: Mem?,
        val path: String,
        val sim: Double,
        val gate: Double,
        val vectorNote: String? = null,
    ) {
        val action: String get() = if (dup != null) "update" else "add"

        /** 日志尾部：命中 id / 降级原因（只在有值时出现 ⇒ 四字段主干保持清爽 ✓） */
        fun suffix(): String =
            (dup?.let { " · 命中id=${it.id}" } ?: "") + (vectorNote?.let { " · $it" } ?: "")
    }

    /** 日志数值格式：相似度 4 位小数（`0.8320` ✓）、门槛 2 位小数（`0.90` ✓）；
     *  固定 Locale.US —— 别让小数点随系统语言变成逗号 ✗ */
    private fun f4(v: Double) = String.format(java.util.Locale.US, "%.4f", v)
    private fun f2(v: Double) = String.format(java.util.Locale.US, "%.2f", v)

    /** ★ ✗4：向量路为什么不可用（只用于日志，人话） */
    private fun vectorNote(): String {
        val e = currentEmbedder()
        return when {
            e == null -> "★ 向量路不可用（embedder=无 ⇒ 纯关键词）"
            !e.isReady() -> "★ 向量路不可用（embedder=${e.modelId}：未就绪）"
            else -> "★ 向量路不可用（embedder=${e.modelId}：推理失败）"
        }
    }

    /**
     * ★★ B1：同事实判定 —— **向量优先，文本兜底**
     *
     * 依据：
     *   · `35`：mem0 的 ADD/UPDATE/DELETE 决策 = B1 的**现成答案** ✓
     *   · `39`：判据用**现成的本地 embedder** 算相似度 —— **不用 LLM** ✓
     *
     * 语义（三决策）：
     *   · 归一化全等 / 向量很接近 → **UPDATE**（同一事实 ⇒ 就地改正文 ✓，不新增 ✓）
     *   · 否则                   → **ADD**（新事实 ✓）
     *   · **DELETE 只在显式 `memory_delete` 时发生** —— 不自动判"矛盾"（那要 LLM，先不做 ✓）
     *
     * ★ 没向量（embedder 没装 / 模型没下好 / 推理报错）⇒ **自动退回**原来的 bigram Jaccard 0.85 ✓
     *   不报错、不空手（就是 `judge ⑦` 那条降级纪律 ✓）
     */
    private fun findDuplicate(text: String): Verdict {
        val norm = normalize(text)
        val g = grams(text)
        val all = listAll(500, includeArchived = false, viewer = viewerId())

        // ① 归一化全等（最硬的一条）—— 相似度/门槛都记 1.00
        for (m in all) if (normalize(m.content) == norm) return Verdict(m, "归一化", 1.0, 1.0)

        // ② 向量（有就算 —— 这才是 B1 升级的本体）
        //   ★ `embed` 是 Embedder 接口的方法（不是本 object 的）⇒ 得从 currentEmbedder() 拿
        //   ★ 没装/未就绪 ⇒ qv=null ⇒ 直接跳到③文本兜底 ✓（降级纪律 ✓）
        val qv: FloatArray? = runCatching {
            currentEmbedder()?.takeIf { it.isReady() }?.embed(text)
        }.getOrNull()
        var vecSim = 0.0                      // ★ ✗4：向量路最优余弦（只用来打日志，不改判定）
        if (qv != null) {
            var best: Mem? = null
            var bestSim = 0.0
            for (m in all) {
                val v = loadVector(m.id) ?: continue
                val s = runCatching { cosine(qv, v) }.getOrDefault(0.0)
                if (s > bestSim) { bestSim = s; best = m }
            }
            vecSim = bestSim
            if (best != null && bestSim >= VEC_SAME_FACT) return Verdict(best, "向量", bestSim, VEC_SAME_FACT)
        }

        // ③ 文本兜底（原行为，一字不改 ✓：取**第一条**过门槛的）
        var textSim = 0.0                     // ★ ✗4：文本路最优 Jaccard（日志用）
        var textHit: Mem? = null
        var textHitSim = 0.0
        for (m in all) {
            val s = jaccard(g, grams(m.content))
            if (s > textSim) textSim = s
            if (textHit == null && s > TEXT_SAME_FACT) { textHit = m; textHitSim = s }
        }
        if (textHit != null) return Verdict(textHit, "文本", textHitSim, TEXT_SAME_FACT)

        // 都没命中 ⇒ 结论 = add；报哪条路取决于「向量路走没走到」（对齐指令单那两行样例 ✓）
        return if (qv != null) Verdict(null, "向量", vecSim, VEC_SAME_FACT)
        else Verdict(null, "文本", textSim, TEXT_SAME_FACT, vectorNote())
    }

    private fun jaccard(a: Set<String>, b: Set<String>): Double {
        if (a.isEmpty() || b.isEmpty()) return 0.0
        val inter = a.count { it in b }
        val union = (a + b).size
        return if (union == 0) 0.0 else inter.toDouble() / union
    }

    private fun normalize(s: String) = s.lowercase().replace(Regex("\\s+"), "")

    /** 中文用 bigram + 英文/数字按词切 */
    internal fun grams(s: String): Set<String> {
        val out = mutableSetOf<String>()
        val lower = s.lowercase()
        Regex("[a-z0-9_]+").findAll(lower).forEach { out += it.value }
        val cjk = lower.filter { it.code > 0x2E80 }
        for (i in 0 until cjk.length - 1) out += cjk.substring(i, i + 2)
        return out
    }

    private fun recencyBonus(updatedAt: Long): Double {
        val days = (System.currentTimeMillis() - updatedAt) / 86_400_000.0
        return 0.05 * (1.0 / (1.0 + days / 30.0))
    }

    /** token 估算：CJK ≈ 1 字 1 token；ASCII ≈ 4 字 1 token（宁可高估） */
    fun estimateTokens(s: String): Int {
        val cjk = s.count { it.code > 0x2E80 }
        val ascii = s.length - cjk
        return cjk + ascii / 4 + 1
    }

    /** 给 UI：一条记忆的展示文本 */
    fun describe(m: Mem): String =
        "[${m.id}] ${if (m.isMain) "★" else " "}${m.content}  （hits=${m.hits}${if (m.archived) " 已归档" else ""}）"
}
