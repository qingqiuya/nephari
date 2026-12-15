package top.nephari.tools

/**
 * ★★ 2026-12-04：**子任务跑完 ⇒ 唤醒主模型** 的纯逻辑（不碰 Android、不碰线程、不碰 Store 的锁）。
 *
 * 为什么单独一份：这件事最容易出错的地方是**判据**（什么时候该唤醒、什么时候必须闭嘴），
 *   而 Compose 页面在单测里跑不起来 ⇒ 把判据抽出来，[DelegateWakeTest] 直接打纯函数。
 *
 * 作者定的口径（2026-12-04）：**允许链式**（子任务 → 唤醒 → 又派一个新子任务 → 再唤醒…），
 *   只在两条底线上设护栏：
 *    ① 同一 convId、自上次用户输入以来，自动唤醒累计 20 轮 ⇒ 停，并如实说「已达自动链路上限，等你说话」；
 *    ② 同一 task 文本 + 同一会话、3 分钟内重复提交且未完成 ⇒ 拒（在 [DelegateStore.submit] 里）。
 *   ★ 除这两条外**不加人为限制**（不数 token、不数钱、不猜“该不该继续”）。
 */
internal object DelegateWake {

    /** 自动唤醒链路上限（轮）——到达即停，等用户说话 */
    const val MAX_CHAIN = 20

    /** 系统注入消息的**可识别前缀**（回读历史时靠它把“系统提示”和“用户说的话”分开） */
    const val MARK = "【系统注入"

    /** 渲染/注入用的一条结果（从 [DelegateStore.Task] 抽出来的只读快照） */
    data class Line(
        val taskId: String,
        val state: String,
        val summary: String,
        val unresolved: List<String>,
    )

    /** 链路到顶了没 */
    fun chainLimitReached(wakeCount: Int): Boolean = wakeCount >= MAX_CHAIN

    /**
     * **要不要唤醒**（四件事同时成立才唤）：
     *   ① 设置里开着 `autoWakeOnDelegate`（关掉 ⇒ 只等下一轮静默注入）；
     *   ② 主会话**空闲**（`busy == false` —— 正在跑的时候插话会打断/打架）；
     *   ③ 有已结束但没消费的结果；
     *   ④ 这条链路还没到 20 轮上限。
     */
    fun shouldWake(enabled: Boolean, busy: Boolean, wakeCount: Int, finishedCount: Int): Boolean =
        enabled && !busy && finishedCount > 0 && !chainLimitReached(wakeCount)

    /** 状态的中文名（与 Store 同口径，测试用 text 判据更稳） */
    fun stateText(state: DelegateStore.State): String = when (state) {
        DelegateStore.State.QUEUED -> "排队中"
        DelegateStore.State.RUNNING -> "进行中"
        DelegateStore.State.DONE -> "已完成"
        DelegateStore.State.FAILED -> "失败"
        DelegateStore.State.CANCELLED -> "已取消"
    }

    /** 从仓里的任务抽一条可渲染的（失败/取消的原因写进 summary，别让它空着） */
    fun lineOf(t: DelegateStore.Task): Line = Line(
        taskId = t.taskId,
        state = stateText(t.state),
        summary = t.summary.ifBlank {
            when (t.state) {
                DelegateStore.State.CANCELLED -> "已取消"
                DelegateStore.State.FAILED -> t.failure.ifBlank { "失败（没有错误信息）" }
                DelegateStore.State.DONE -> "（没有结论）"
                else -> "（还在跑）"
            }
        },
        unresolved = t.unresolved,
    )

    /** 真的是系统注入（回读历史时判来源；✗ 不把系统提示画成用户气泡） */
    fun isSystemInjected(text: String): Boolean = text.trimStart().startsWith(MARK)

    /**
     * 注入给模型的那段话（`AgentSession.messages` 里 role=user，**正文自带来源标记**）。
     * 每条摘要截断 —— 子代理结论可能几千字，整段塞回去会把这一轮撑爆。
     */
    fun noticeFor(lines: List<Line>, summaryMax: Int = 1200): String = buildString {
        append(MARK).append(" · 子任务回报】\n")
        lines.forEach { l ->
            append("· 子任务 ").append(l.taskId).append(' ').append(l.state).append("：")
            append(clip(l.summary, summaryMax))
            append("；未解决：")
            append(if (l.unresolved.isEmpty()) "无" else l.unresolved.joinToString("、") { clip(it, 200) })
            append('\n')
        }
        append("（以上不是用户说的话 —— 是后台子任务的自动回报。要接着做：用 delegate 再派任务，")
        append("或用 delegate_status 看全部任务；结果已经处理完就不必回它。）")
    }

    /** UI 上那条系统提示的短文本（气泡区显示，✗ 静默） */
    fun hintFor(lines: List<Line>): String = buildString {
        append(MARK).append(" · 子任务回报】\n")
        lines.forEach { append("· ").append(it.taskId).append(' ').append(it.state).append("：").append(clip(it.summary, 160)).append('\n') }
        trimEnd()
    }

    /** 链路到顶时的如实告知（用户看得懂的一句话） */
    fun chainLimitText(): String =
        "${MARK} · 子任务回报】已达自动链路上限（$MAX_CHAIN 轮），先停在这里 —— 等你说话再继续。"

    private fun clip(s: String, max: Int): String {
        val t = s.replace(Regex("\\s+"), " ").trim()
        return if (t.length <= max) t else t.take(max) + "…（已截断）"
    }
}
