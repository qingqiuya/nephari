package top.nephari.tools

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.util.ArrayDeque
import java.util.concurrent.Executors

/**
 * ★★ 2026-12-04：**异步子代理任务仓**（进程内单例，线程安全）。
 *
 * 为什么要有它：`delegate` 原来是**同步阻塞**的（父会话卡在工具里等子会话跑完，几十秒到几分钟）。
 *   改成异步以后要能回答四个问题 —— 「派出去的那个现在在哪」「跑完了没」「结果去哪了」「怎么叫停」，
 *   这些都是**进程级的状态**，不能塞在任一次工具调用里 ⇒ 单独一个仓。
 *
 * 三条纪律：
 *  ① **会话隔离**：`parentConvId` 是唯一的可见性边界 —— `list/cancel/drain` 都按它过滤，
 *     查别人的 taskId 一律当“查不到”（✗ 不泄漏别的会话在干什么）。
 *  ② **并发上限 2**：正在 [State.RUNNING] 的到 2 个就不再起新的 ⇒ 新任务进 [State.QUEUED]，
 *     有空位（某个跑完 / 被取消）时按提交顺序补上。上限低不是省资源的口号 ——
 *     子代理是**另一次完整模型调用**，同时开五个就是五份钱、五个线程抢同一个网络。
 *  ③ **状态只由这里改**：任务跑完由 runner 调 [finish] 落结果；取消由 [cancel] / [cancelAllFor] 落。
 *     重复 finish / 取消已完成的任务都是**无害的空操作**（幂等），✗ 不会把 DONE 翻成 FAILED。
 *
 * ★ 线程模型：状态全部在 [lock] 里改（普通 `synchronized`，不用锁-free 的花活）；
 *   任务体跑在**固定的 2 线程池**里（`nephari-delegate`，daemon ⇒ 不拦进程退出）。
 *   `Task` 里的结果字段是 `@Volatile`，UI 线程只读也不会看到半截值。
 *
 * ★ 可测性：这个 object **不碰 Android**（无 Log / 无 Context），
 *   时间走 [clock]（测试可以拨表验“3 分钟内重复提交”），
 *   任务体由调用方以 `runner` 传进来（测试可以传个假的，不用真跑模型）。
 */
object DelegateStore {

    /** 子任务状态（QUEUED → RUNNING → DONE / FAILED / CANCELLED） */
    enum class State {
        QUEUED, RUNNING, DONE, FAILED, CANCELLED;

        /** 结束态（结果已定，不再变） */
        val isFinal: Boolean get() = this == DONE || this == FAILED || this == CANCELLED
    }

    /** 并发上限：RUNNING 到 2 个 ⇒ 后面的排队 */
    const val MAX_RUNNING = 2

    /** 重复提交窗口：同一会话、同一 task 文本，3 分钟内、还没跑完 ⇒ 拒 */
    const val DUP_WINDOW_MS = 180_000L

    /** 仓里最多留多少条历史（超了先扔最老的**已结束且已消费**的） */
    private const val KEEP_TASKS = 200

    /**
     * 一个子任务。
     *
     * `taskId` 由 [submit] 生成（`sub-<毫秒>-<4 位十六进制>`），父会话拿它来查/取消。
     * `cancel` 是**跑起来之后**由 runner 填的「真断这次请求」（子会话 `cancel()` ＋ `abort()`）——
     *   在填上之前就取消 ⇒ 任务直接落 CANCELLED，runner 不会再跑（见 [dispatch]）。
     */
    data class Task(
        val taskId: String,
        /** 派活的那个会话（`conv-12` / `direct`）—— 审计用，不作为可见性判据 */
        val parentSessionId: String,
        /** ★ 可见性边界：只有这个会话号能查/取消/取结果 */
        val parentConvId: Long,
        /** 派活时那句任务描述（原文，查重复提交用） */
        val taskText: String,
        /** 这次给子代理的工具白名单（审计/展示用；跑起来后按**实际**给的覆盖） */
        @Volatile var toolsUsed: List<String> = emptyList(),
        val startedAt: Long = System.currentTimeMillis(),
    ) {
        @Volatile var state: State = State.QUEUED
        /** 真正开跑的时刻（还在排队时为 0） */
        @Volatile var runningAt: Long = 0L
        @Volatile var endedAt: Long = 0L
        /** 结论（DONE ⇒ 子代理的摘要；FAILED/CANCELLED ⇒ 人读的原因） */
        @Volatile var summary: String = ""
        @Volatile var unresolved: List<String> = emptyList()
        @Volatile var artifacts: List<String> = emptyList()
        /** 失败时机器可读的原因（空 = 没失败） */
        @Volatile var failure: String = ""
        /** 结果**是否已被消费**（被唤醒那一轮取走 / 被下一轮静默注入取走） */
        @Volatile var consumed: Boolean = false
        /** 真断这次请求（runner 填；取消后清空 ⇒ 不会掐错对象） */
        @Volatile var cancel: () -> Unit = {}

        /** 跑了多久（毫秒）；还在排队 = 0；还在跑 = 到现在的时长 */
        fun elapsedMs(now: Long = System.currentTimeMillis()): Long = when {
            startedAt <= 0L -> 0L
            endedAt > 0L -> endedAt - (if (runningAt > 0L) runningAt else startedAt)
            runningAt > 0L -> now - runningAt
            else -> 0L
        }
    }

    /** [submit] 的结果：要么拿到 taskId（已开跑/已排队），要么被拒（含理由） */
    sealed class SubmitResult {
        data class Accepted(val taskId: String, val state: State) : SubmitResult()
        data class Rejected(val reason: String) : SubmitResult()
    }

    private val lock = Any()

    /** taskId → Task（插入序 = 提交序） */
    private val tasks = LinkedHashMap<String, Task>()

    /** 任务体（跑完就摘掉 ⇒ 不长期持有闭包/上下文） */
    private val runners = HashMap<String, (Task) -> Unit>()

    /** 排队中的 taskId（FIFO） */
    private val queue = ArrayDeque<String>()

    /** 正占着并发位的 taskId */
    private val running = LinkedHashSet<String>()

    /** convId → 自上次用户输入以来**自动唤醒**了几轮（链路上限用） */
    private val wakeCounts = HashMap<Long, Int>()

    private val pool = Executors.newFixedThreadPool(MAX_RUNNING) { r ->
        Thread(r, "nephari-delegate").apply { isDaemon = true }
    }

    private val rnd = java.util.Random()

    /** 测试用时钟（生产恒为系统时间） */
    internal var clock: () -> Long = { System.currentTimeMillis() }

    // ★★ UI 观察点：任何状态变化都 +1（ChatScreen 据此判断“要不要唤醒”）
    private val _tick = MutableStateFlow(0L)
    val tick: StateFlow<Long> = _tick.asStateFlow()

    private fun now(): Long = clock()

    private fun bumpTick() {
        _tick.value = _tick.value + 1L
    }

    // ==================== 提交 ====================

    /**
     * 派一个异步子任务 —— **立刻返回**（不等它跑）。
     *
     * @param runner 任务体（在池线程里跑）：它负责建子会话、跑、然后调 [finish] 落结果；
     *               期间把「真断这次请求」填进 [Task.cancel]（取消才能立刻断，而不是等下一行）
     * @return [SubmitResult.Accepted]（带 taskId 与初始状态）或 [SubmitResult.Rejected]（重复提交/参数不对）
     */
    fun submit(
        parentSessionId: String,
        parentConvId: Long,
        taskText: String,
        toolsUsed: List<String> = emptyList(),
        /** 调用方已经造好 taskId（要写进 scope/origin）⇒ 用它；空 = 这里生成 */
        taskId: String? = null,
        runner: (Task) -> Unit,
    ): SubmitResult {
        val text = taskText.trim()
        if (text.isEmpty()) return SubmitResult.Rejected("任务描述为空 ⇒ 不知道该干什么（没有提交）")

        var start: Task? = null
        val result: SubmitResult
        synchronized(lock) {
            // ① 重复提交闸：同一会话 + 同一文本 + 未结束 + 3 分钟内 ⇒ 拒（✗ 不让“再来一遍”变成钱漏）
            duplicateLocked(parentConvId, text, now())?.let { dup ->
                return SubmitResult.Rejected(
                    "重复提交被拒：同一个任务「${brief(text)}」在 ${DUP_WINDOW_MS / 60_000} 分钟内已提交过，" +
                        "而且还没跑完（taskId=${dup.taskId}，状态=${label(dup.state)}）。\n" +
                        "★ 等它出结果（delegate_status 查），或先 delegate_cancel 取消它再重派。",
                )
            }
            val id = taskId?.takeIf { it.isNotBlank() && !tasks.containsKey(it) }
                ?: ("sub-" + now() + "-" + String.format("%04x", rnd.nextInt(0x10000)))
            val t = Task(
                taskId = id,
                parentSessionId = parentSessionId,
                parentConvId = parentConvId,
                taskText = text,
                toolsUsed = toolsUsed,
                startedAt = now(),
            )
            tasks[id] = t
            runners[id] = runner
            if (running.size < MAX_RUNNING) {
                markRunningLocked(t)
                start = t
            } else {
                t.state = State.QUEUED
                queue.addLast(id)
            }
            result = SubmitResult.Accepted(id, t.state)
        }
        start?.let { dispatch(it) }
        bumpTick()
        return result
    }

    /** 重复提交判据（纯读，调用方持有 [lock]） */
    private fun duplicateLocked(convId: Long, text: String, at: Long): Task? =
        tasks.values.firstOrNull { t ->
            t.parentConvId == convId && !t.state.isFinal &&
                t.taskText.trim() == text && at - t.startedAt <= DUP_WINDOW_MS
        }

    private fun markRunningLocked(t: Task) {
        running.add(t.taskId)
        t.state = State.RUNNING
        t.runningAt = now()
    }

    // ==================== 处理完（由 runner 调）====================

    /**
     * 落一个任务的结果（**幂等**：任务已结束 ⇒ 什么都不做）。
     * runner 跑完必须调它（异常也要 —— [dispatch] 里有兜底，忘了也会被记成 FAILED，✗ 不留 RUNNING 僵尸）。
     *
     * @param toolsUsed 非 null ⇒ 覆盖（子代理实际拿到的工具可能比申请时少）
     */
    fun finish(
        taskId: String,
        state: State,
        summary: String = "",
        unresolved: List<String> = emptyList(),
        artifacts: List<String> = emptyList(),
        toolsUsed: List<String>? = null,
    ) {
        val starts = ArrayList<Task>(1)
        synchronized(lock) {
            val t = tasks[taskId] ?: return
            if (t.state.isFinal) return            // ★ 已被取消 / 已落过结果 ⇒ 不覆盖
            t.state = state
            t.endedAt = now()
            t.summary = summary.trim()
            t.unresolved = unresolved.filter { it.isNotBlank() }
            t.artifacts = artifacts.filter { it.isNotBlank() }
            if (state == State.FAILED) t.failure = summary.trim()
            running.remove(taskId)
            runners.remove(taskId)
            t.cancel = {}
            if (toolsUsed != null) t.toolsUsed = toolsUsed
            promoteLocked(starts)
            pruneLocked()
        }
        starts.forEach { dispatch(it) }
        bumpTick()
    }

    /** 有空位就从队头补（调用方持有 [lock]） */
    private fun promoteLocked(out: MutableList<Task>) {
        while (running.size < MAX_RUNNING && queue.isNotEmpty()) {
            val id = queue.removeFirst()
            val next = tasks[id] ?: continue
            if (next.state != State.QUEUED) continue
            markRunningLocked(next)
            out.add(next)
        }
    }

    /** 仓别无限长：超了先扔最老的「已结束 + 已消费」 */
    private fun pruneLocked() {
        if (tasks.size <= KEEP_TASKS) return
        val victims = tasks.values
            .filter { it.state.isFinal && it.consumed && it.taskId !in running }
            .sortedBy { it.startedAt }
            .take(tasks.size - KEEP_TASKS)
        victims.forEach { tasks.remove(it.taskId) }
    }

    // ==================== 跑 ====================

    /** 把一个已登记 RUNNING 的任务丢进池线程（调用方已在 [lock] 里登记过） */
    private fun dispatch(t: Task) {
        pool.execute {
            val runner = synchronized(lock) {
                // ★ 排队期间就被取消 / 已结束 ⇒ 不再跑（取消不该白跑一趟模型）
                if (t.state == State.RUNNING) runners[t.taskId] else null
            }
            if (runner == null) {
                releaseLocked(t.taskId)
                return@execute
            }
            try {
                runner(t)
            } catch (e: Throwable) {
                finish(
                    t.taskId, State.FAILED,
                    "子任务执行异常：${e.message ?: e.javaClass.simpleName}",
                    unresolved = listOf("「${brief(t.taskText)}」未完成"),
                )
            } finally {
                // ★ 兜底（幂等）：runner 没落结果就当失败 —— ✗ 不让任务永远停在 RUNNING
                finish(t.taskId, State.FAILED, "子任务没有返回结果（内部错误）")
            }
        }
    }

    /** runner 没跑起来（已被取消）⇒ 只把并发位还给队列 */
    private fun releaseLocked(taskId: String) {
        val starts = ArrayList<Task>(1)
        synchronized(lock) {
            running.remove(taskId)
            runners.remove(taskId)
            promoteLocked(starts)
        }
        starts.forEach { dispatch(it) }
        bumpTick()
    }

    // ==================== 查询 ====================

    /** 取一个任务（**不做会话过滤** —— 调用方要自己比 `parentConvId`） */
    fun get(taskId: String): Task? = synchronized(lock) { tasks[taskId] }

    /** 本会话的全部任务（按提交顺序） */
    fun list(parentConvId: Long): List<Task> = synchronized(lock) {
        tasks.values.filter { it.parentConvId == parentConvId }.sortedBy { it.startedAt }
    }

    /** 当前正在跑的任务数（诊断/测试用） */
    fun runningCount(): Int = synchronized(lock) { running.size }

    /** 仓里有多少任务（诊断/测试用） */
    fun taskCount(): Int = synchronized(lock) { tasks.size }

    /** 本会话里**已结束但还没被取走**的结果（不消费 —— UI 用来决定“要不要提示/唤醒”） */
    fun peekFinished(parentConvId: Long): List<Task> = synchronized(lock) {
        tasks.values.filter { it.parentConvId == parentConvId && it.state.isFinal && !it.consumed }
            .sortedBy { it.endedAt }
    }

    /**
     * **取出**本会话已完成、未消费的结果（取走即标记 consumed —— 唤醒那一轮就不会重复注入）。
     * 一次可能取回多条（两个任务先后跑完，但主会话那会儿正忙）。
     */
    fun drainFinished(parentConvId: Long): List<Task> {
        val out = synchronized(lock) {
            val got = tasks.values
                .filter { it.parentConvId == parentConvId && it.state.isFinal && !it.consumed }
                .sortedBy { it.endedAt }
            got.forEach { it.consumed = true }
            got
        }
        return out
    }

    // ==================== 取消 ====================

    /**
     * 取消一个任务（只作用于**本会话**的任务 —— 别的会话的 taskId 一律当“查不到”）。
     * 排队中的 ⇒ 直接落 CANCELLED（它还没跑，一分钱没花）；
     * 正在跑的 ⇒ 先调 runner 填的 `cancel`（子会话 `cancel()` ＋ `abort()`，请求当场断），再落状态。
     * @return true = 真的取消了；false = 没有这个任务 / 已经结束 / 不是本会话的
     */
    fun cancelIn(parentConvId: Long, taskId: String): Boolean {
        val t = synchronized(lock) { tasks[taskId] } ?: return false
        if (t.parentConvId != parentConvId) return false
        return cancel(taskId)
    }

    /** 取消一个任务（不校验会话 —— 主会话 cancelAllFor 与测试用） */
    fun cancel(taskId: String): Boolean {
        var act: (() -> Unit)? = null
        val starts = ArrayList<Task>(1)
        synchronized(lock) {
            val t = tasks[taskId] ?: return false
            if (t.state.isFinal) return false
            queue.remove(taskId)
            runners.remove(taskId)
            if (t.state == State.RUNNING) {
                running.remove(taskId)
                act = t.cancel
            }
            t.state = State.CANCELLED
            t.endedAt = now()
            t.summary = if (t.failure.isBlank()) "已取消" else t.failure
            t.unresolved = listOf("「${brief(t.taskText)}」未完成（被取消）")
            t.cancel = {}
            promoteLocked(starts)
        }
        // ★ 真断请求要在**锁外**做（abort 是网络动作，不占着仓的锁）
        runCatching { act?.invoke() }
        starts.forEach { dispatch(it) }
        bumpTick()
        return true
    }

    /** 会话级取消（父会话按停止 / 切换会话 / 关闭会话）：把该会话所有未结束的任务一起取消 */
    fun cancelAllFor(parentConvId: Long): Int {
        val ids = synchronized(lock) {
            tasks.values.filter { it.parentConvId == parentConvId && !it.state.isFinal }.map { it.taskId }
        }
        var n = 0
        ids.forEach { if (cancel(it)) n++ }
        return n
    }

    // ==================== 唤醒链 ====================

    /** 本会话自上次用户输入以来**自动唤醒**了几轮 */
    fun wakeCount(convId: Long): Int = synchronized(lock) { wakeCounts[convId] ?: 0 }

    /** 记一轮自动唤醒，返回累计值 */
    fun bumpWake(convId: Long): Int = synchronized(lock) {
        val n = (wakeCounts[convId] ?: 0) + 1
        wakeCounts[convId] = n
        n
    }

    /** 用户说话了 ⇒ 链路计数归零（“自上次用户输入以来”的唯一重置点） */
    fun resetChain(convId: Long) {
        synchronized(lock) { wakeCounts.remove(convId) }
    }

    // ==================== 诊断 ====================

    /** 状态的中文名（给模型/用户看，别让它猜枚举名） */
    fun label(state: State): String = when (state) {
        State.QUEUED -> "排队中"
        State.RUNNING -> "进行中"
        State.DONE -> "已完成"
        State.FAILED -> "失败"
        State.CANCELLED -> "已取消"
    }

    /** 一句话摘要（列表用；✗ 不铺全文） */
    fun brief(text: String, max: Int = 40): String {
        val t = text.replace(Regex("\\s+"), " ").trim()
        return if (t.length <= max) t else t.take(max) + "…"
    }

    /** 测试用：清空一切（生产别调 —— 会把别的会话的任务也抹了） */
    internal fun resetForTest() {
        synchronized(lock) {
            tasks.clear(); runners.clear(); queue.clear(); running.clear(); wakeCounts.clear()
        }
        bumpTick()
    }
}
