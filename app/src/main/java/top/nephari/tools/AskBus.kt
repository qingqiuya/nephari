package top.nephari.tools

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/**
 * ★★ r193（乙-2）· 「ASK 卡」通道 —— **内联、非强制、不阻塞**
 *
 * 规格：内部设计文档（§1 两个东西别混 / §5 ASK 卡改造点 / §6 判据）
 * 实现路线：`ask_user` 不走普通工具执行，而是**专门分支**渲染成链内一步，
 *   由 `onToolAnswer(toolCallId, answer)` 回填后续跑。
 *
 * ── 与 r181（旧弹窗）的区别
 *   · 形态：弹窗（AlertDialog） ⇒ **内联卡**（消息流里，跟工具调用同一处、同一步）
 *   · 等待：`AskBus` 阻塞 120s ⇒ **不阻塞**：工具**立即返回 pending**，卡留着，用户可先继续聊
 *   · 强制：必须答/超时 ⇒ ★ r200 **整卡只有一个「提交」**（填了的=答、没填的=跳过）；**全没填 ⇒ 立即如实回「没拿到答案」**
 *   · 回填：阻塞返回 ⇒ 答了 ⇒ 把答案**作为该工具输出回填**（下一轮模型看到）
 *
 * ── 两种卡（同一个通道）
 *   ① `QUESTION`  = 模型问用户（`local_ask`）—— ★ r200：提交 ⇒ `{"answers":…,"unanswered":…}` 回填；全没填 ⇒ 如实「没拿到答案」
 *   ② `PERMISSION`= 许可「每次问」的确认卡（乙-1 判口的 `ASK_PENDING`）——
 *        允许 ⇒ `Perms.remember(...)` ＋ 执行；跳过 ⇒ `ASK_SKIPPED`（如实不执行）
 *   ★ 与**权限审批弹窗**分家：危险动作审批仍是**弹窗 ＋ 30 秒超时＝拒绝**（本棒不动它）
 *
 * ── 机制（不是「阻塞等」，是「中断 + 续跑」，break-重入）
 *   工具返回 [PENDING_PREFIX] 开头的**待确认标记** ⇒ 引擎识别后：
 *     · 本次调用**不阻塞**（把它作为该工具的输出先记下「等回答」）
 *     · 发一张**内联卡**（[Ask]）到消息流
 *     · 本轮**到此为止**（模型不会立刻看到「待回答」就瞎编）
 *   用户答了 / 跳过 ⇒ 引擎把**结果文本**回填成该工具的输出 ⇒ 续跑（模型下一轮看到）
 *
 * ★ 单一路径：只有 `LocalTools.ask()` 与 `TierRouter`（许可判口）会产 pending 标记；
 *   测试钩子也只走它们，不另开旁路。
 */
object AskBus {

    /** ★ 工具输出里的「待确认」标记前缀 —— 引擎靠它识别「要出一张内联卡、且本次不阻塞」 */
    const val PENDING_PREFIX = "__NEPHARI_ASK_PENDING__"

    /** `selection_type` 三态（枚举；不认/缺省 ⇒ text） */
    enum class SelectionType(val wire: String) {
        TEXT("text"), SINGLE("single"), MULTI("multi");

        companion object {
            fun of(s: String?): SelectionType =
                entries.firstOrNull { it.wire.equals(s?.trim(), true) } ?: TEXT
        }
    }

    /** 一个问题（对应 `questions[]` 的一项） */
    class Question(
        val id: String,
        val question: String,
        val options: List<String>,
        val selectionType: SelectionType,
    )

    /** 卡的种类：① 模型问用户 ② 许可确认 */
    enum class Kind { QUESTION, PERMISSION }

    /** 一张内联卡（引擎发、UI 收） */
    class Ask(
        /** ★ 与哪次工具调用对应（回填用；`onToolAnswer(toolCallId, answer)` 的那个 id） */
        val callId: String,
        /** 发到哪条会话 */
        val convId: Long,
        val kind: Kind,
        // ① QUESTION
        val questions: List<Question> = emptyList(),
        // ② PERMISSION
        val action: String = "",
        val payload: String = "",
        val slot: String = "",
        val target: String = "",
        val hash: String = "",
        val detail: String = "",
    )

    private val _asks = MutableSharedFlow<Ask>(extraBufferCapacity = 8)
    val asks: SharedFlow<Ask> = _asks.asSharedFlow()

    fun emit(a: Ask) { _asks.tryEmit(a) }

    // ==================== ★ 待确认注册表（引擎 / 钩子 共用；UI 按 callId 回填）====================
    /** 已发、未答的卡 */
    private val live = java.util.concurrent.CopyOnWriteArrayList<Ask>()
    /** callId → 待确认内容（回填时靠它认人） */
    private val pendings = java.util.concurrent.ConcurrentHashMap<String, Pending>()

    /** ★ 登记一张待确认卡（建档 + 发到 UI）—— 引擎与测试钩子共用这一条 */
    fun registerPending(callId: String, convId: Long, p: Pending): Ask {
        val a = toAsk(callId, convId, p)
        pendings[callId] = p
        live.removeAll { it.callId == callId }
        live.add(a)
        emit(a)
        return a
    }

    fun takePending(callId: String): Pending? = pendings.remove(callId)

    fun markResolved(callId: String) { live.removeAll { it.callId == callId } }

    /** 现场一览（钩子/验收用）—— 现在还有哪几张卡挂着 */
    fun liveAsks(): List<Ask> = live.toList()

    /** ★ 测试钩子用：直接在会话里出一张"模型问用户"卡（与引擎同一寄存器） */
    fun registerQuestion(callId: String, convId: Long, questions: List<Question>): Ask =
        registerPending(callId, convId, parse(pendingQuestion(questions))!!)

    // ★★ 兜底：问答卡 UI（ChatScreen）在订阅期登记一个「HITL 就绪」位；
    //   **没人登记 ⇒ 不当普通工具执行**，如实拒（这不是可被模型直接调用的普通工具）。
    private val uiSubscribers = AtomicInteger(0)
    val hitlReady: Boolean get() = uiSubscribers.get() > 0

    /** 问答卡 UI 订阅时登记；返回一个 `release()`（离开组合时调用） */
    fun retainUi(): () -> Unit {
        uiSubscribers.incrementAndGet()
        return { uiSubscribers.decrementAndGet() }
    }

    /**
     * ★★ 引擎跑工具时登记的「当前会话」。
     *   宿主域许可判口（[top.nephari.exec.TierRouter]）要发确认卡时，靠它知道「往哪条会话发」；
     *   **没有它 = 不在聊天路径上**（如测试钩子 by=hook）⇒ 不产卡、按老口径如实拒。
     */
    private val threadConv = ThreadLocal<Long?>()
    var currentConvId: Long?
        get() = threadConv.get()
        set(v) { if (v == null) threadConv.remove() else threadConv.set(v) }

    // ==================== 标记编解码 ====================

    /** ① 模型问用户 ⇒ 待确认标记 */
    fun pendingQuestion(questions: List<Question>): String {
        val a = JSONArray()
        questions.forEach { q ->
            a.put(JSONObject().apply {
                put("id", q.id); put("question", q.question)
                put("options", JSONArray(q.options)); put("selection_type", q.selectionType.wire)
            })
        }
        return PENDING_PREFIX + JSONObject().put("kind", "question").put("questions", a)
    }

    /** ② 许可确认 ⇒ 待确认标记 */
    fun pendingPermission(
        action: String, payload: String, slot: String, target: String, hash: String, detail: String,
    ): String = PENDING_PREFIX + JSONObject().apply {
        put("kind", "permission"); put("action", action); put("payload", payload)
        put("slot", slot); put("target", target); put("hash", hash); put("detail", detail)
    }

    /** 这段工具输出是不是「待确认」标记 */
    fun isPending(t: String?): Boolean = t != null && t.startsWith(PENDING_PREFIX)

    /** 解析出来的待确认内容（引擎用） */
    class Pending(
        val kind: Kind,
        val questions: List<Question>,
        val action: String,
        val payload: String,
        val slot: String,
        val target: String,
        val hash: String,
        val detail: String,
    )

    fun parse(t: String?): Pending? {
        if (!isPending(t)) return null
        val o = runCatching { JSONObject(t!!.substring(PENDING_PREFIX.length)) }.getOrNull() ?: return null
        val kind = if (o.optString("kind") == "permission") Kind.PERMISSION else Kind.QUESTION
        val qs = ArrayList<Question>()
        o.optJSONArray("questions")?.let { arr ->
            for (i in 0 until arr.length()) {
                val q = arr.optJSONObject(i) ?: continue
                val opts = q.optJSONArray("options")?.let { a -> (0 until a.length()).map { a.optString(it) } } ?: emptyList()
                qs += Question(
                    q.optString("id"), q.optString("question"), opts,
                    SelectionType.of(q.optString("selection_type")),
                )
            }
        }
        return Pending(
            kind, qs, o.optString("action"), o.optString("payload"),
            o.optString("slot"), o.optString("target"), o.optString("hash"), o.optString("detail"),
        )
    }

    /** 转成「发到 UI」的卡（引擎在知道 callId／convId 后调它） */
    fun toAsk(callId: String, convId: Long, p: Pending): Ask = Ask(
        callId = callId, convId = convId, kind = p.kind, questions = p.questions,
        action = p.action, payload = p.payload, slot = p.slot, target = p.target,
        hash = p.hash, detail = p.detail,
    )

    /**
     * ★ 卡片上的「待回答」占位文本 —— 当作该工具的**临时输出**记进消息流。
     *   口径（§5）：**未答前如实说「还没拿到答案」**（别让模型以为已经有答案了 ✗）。
     */
    fun pendingNote(p: Pending): String = when (p.kind) {
        Kind.QUESTION ->
            "（已出**内联问答卡**（${p.questions.size} 个问题），等你**提交** —— ★ 不阻塞：你可以先继续聊；" +
                "未提交前**如实：还没拿到答案**。★ 填了的=答、没填的=跳过；提交后答案回填到这里。）"
        Kind.PERMISSION ->
            "（已出**内联确认卡**：`${p.action}` 等你确认「允许 / 跳过」—— ★ 不阻塞；" +
                "未答前**如实：还没拿到答案**。允许 ⇒ 执行并把结果回填到这里，跳过 ⇒ 如实不执行。）"
    }

    /** 跳过 / 超时 的**如实**答复（✗ 绝不编一个答案） */
    const val NO_ANSWER =
        "用户**选择了「跳过」/ 没回答** —— **如实：没拿到答案**（没有编造的回答）。" +
            "要接着办，请等用户主动说明，或换个问法再问。"

    /** ★★ 「跳过」的取值（UI 传这个 ⇒ 引擎走 NO_ANSWER / ASK_SKIPPED）；与 [top.nephari.engine.AgentSession.SKIP] 同值 */
    const val SKIP_CHOICE = "__SKIP__"
}
