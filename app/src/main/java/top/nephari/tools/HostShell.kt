package top.nephari.tools

import android.content.Context
import top.nephari.exec.ActionKind
import top.nephari.exec.CapsTable
import top.nephari.exec.TierRouter

/**
 * 宿主面（Android）语义化动作 —— **必须跑在沙盒外**，且**由 App 按“动作类型”挑档执行**
 *
 * ★ 2026-09-26 起改走【四档路由】：`exec.TierRouter`
 *   · 管理类动作 ⇒ 管理员(DeviceOwner) → su → adb → 明说 ✗
 *   · 操作类动作 ⇒ su → adb → 明说 ✗
 *   · 每格失败往下滚；全过程留一行日志（`files/tier-router.log`）
 *   · 用户关掉的档**永不使用**
 *
 * ★ 两条链并排（口径 20:41 item 1）：`模型工具 → ToolRegistry → HostShell → host.exec → helper`
 *   · su 档 ⇒ helper 以 **uid 0** 跑；adb 档 ⇒ helper 以 **uid 2000 / u:r:shell:s0** 跑（**同一条链，只是 helper 身份不同**）
 *
 * 沙盒侧只发**语义化动作**（[TierRouter.hostActions]），永远不发 `run_shell`；
 * 具体挑哪档由这里（App 侧）决定 —— 沙盒结构上够不到任何档（helper r12：socket 不接进沙盒）。
 */
object HostShell {

    @Volatile private var appCtx: Context? = null
    fun init(ctx: Context) { appCtx = ctx.applicationContext }

    /** 跑一个语义化动作（`host.*`） */
    fun runAction(action: String, payload: String = ""): String {
        val ctx = appCtx ?: return "宿主面不可用：未初始化（HostShell.init）"
        val o = TierRouter.run(ctx, action, payload)
        // ★★ r193（乙-2）：许可「每次问」⇒ 判口返回**待确认标记**（要出内联卡、本次不阻塞）
        //   ⇒ 原样上抛给引擎识别（✗ 别包装成「失败（由【无档可用】）」那套文本）
        if (o.askPending) return o.detail
        return buildString {
            append(if (o.ok) "成功" else "失败")
            append("（由【").append(o.tier?.label ?: "无档可用").append("】）\n")
            append(o.detail)
            append("\n日志：").append(o.trace)
        }
    }

    /**
     * 通用命令入口 —— **危险动作** `host.exec`（真·整机 root，一条命令）
     * ★ 许可判口在 [TierRouter.run] 的**唯一入口**：未授权 ⇒ 直接拒 ✗（不默默跑）
     */
    fun run(cmd: String): String = runAction("host.exec", cmd)

    /** 一眼现状（给设置页显示“实际用哪档”） */
    fun currentLine(): String {
        val ctx = appCtx ?: return "宿主面未初始化"
        return TierRouter.currentLine(ctx)
    }

    fun kindLabel(action: String): String = CapsTable.kindOf(action).label

    /** 暴露给别处（如沙盒状态显示）用的动作清单 */
    fun actions(): Map<String, String> = TierRouter.hostActions

    @Suppress("unused")
    private val kinds = ActionKind.entries
}
