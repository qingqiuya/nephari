package top.nephari.tools

/**
 * ★★ 子代理（delegate）的**权限地基** —— 一次运行的「能干什么」的完整快照。
 *
 * 口径（设计）：
 *   · 主对话 **没有** scope（`ToolScope? = null`）⇒ 行为与以前**一模一样**（零校验、零额外分支）。
 *   · 子代理 **一定** 带 scope ⇒ 工具白名单、不得派生、只读路径前缀，三道闸都在 [ToolRegistry] 的唯一判口上。
 *
 * ★ 为什么是「结构化 origin」（sessionId + taskId）而不是一个拼好的字符串：
 *   审计/日志/将来的持久化都要能**单独**取到「谁派生的 / 哪个任务」，拼成一句就拆不回来了。
 */
data class ToolScope(
    /** 工具白名单；空集 = **全禁**（不是「全放」—— 失败的默认值必须是关） */
    val allowed: Set<String>,
    /** 子代理不得派生（本期恒 false；将来要开也得显式给） */
    val allowDelegate: Boolean = false,
    /** 只读文件/目录（前缀，已解析过的绝对路径），空 = 文件类全禁 */
    val readablePaths: List<String> = emptyList(),
    /** 结构化 origin：发起它的会话 */
    val sessionId: String,
    /** 结构化 origin：任务 ID */
    val taskId: String,
    /**
     * ★★ 2026-12-04：**父会话的取消信号** —— true ⇒ 这个子代理第一次检查就停。
     *   · 默认恒 false（不可取消）⇒ 老构造点零改动 ✓；行为与以前完全一致
     *   · 填写处只有一处：[top.nephari.engine.AgentSession] 把**自己**的取消信号填进来
     *     （取消是**会话状态**，不能靠调用点各自传）
     */
    val cancelSignal: () -> Boolean = { false },
) {
    val origin: String get() = "session=$sessionId task=$taskId"
}
