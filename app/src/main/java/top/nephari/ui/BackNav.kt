package top.nephari.ui

import androidx.compose.animation.ContentTransform
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally

/**
 * ★★ r249（乙-60 · 返回手势/动画统一 ＋ 降低灵敏度）—— **全 App 返回表现的唯一出处**。
 *
 * 作者 2026-09-29 09:24：「返回不统一 返回又是缩小又是右滑 而且太灵敏了 得修」
 *
 * 核现状（动手前全仓 grep ＋ 拆 `navigation3-ui` 1.2.0-rc01 源码）：
 *  · **路由级**（会话 / 技能库 / MCP / 世界书 / 收藏 / 设置整页 / 语音）走 Nav3 `NavDisplay` 的**默认**过渡：
 *      push/pop = `fadeIn/fadeOut(700ms)`；手势返回 = `defaultPredictivePopTransitionSpec` = `scaleOut(targetScale = 0.7f)` ⇒ ★「**缩小**」
 *  · **页内级**（设置二级 / 记忆三级）走 `PredictiveBackHandler` ＋ `translationX = size.width * progress` ⇒ ★「**右滑**」
 *  ⇒ 两套并存 = 作者看到的「又缩小又右滑」✗
 *
 * 本文件做两件事：
 *  ① **统一**：定义**唯一**的返回变换 —— ★「**纯右滑**」（整宽右移；★ r275 起**去掉缩放**）。
 *     路由级（[push]/[pop]/[predictivePop] 三个 ContentTransform）与页内级（页内 `graphicsLayer` 用 [dragFraction]）**同一套**。
 *     ★ 作者 2026-09-29 点名：**记忆管理 / 技能库 / 设置→主页** 的返回还是「缩放」⇒ 一律收口成**右滑**。
 *  ② **降灵敏度**：给出**门槛**参数（[DEAD_MIN_DP] 起始死区 ＋ [MIN_COMMIT] 完成门槛），
 *     由调用方（页内级）在执行返回前判定 ⇒ ★ 手指轻微晃动 / 小距离慢拖 **不触发**返回。
 *
 * ★ 与 r226 / r231 的关系：**在其基础上统一 ＋ 调参，✗ 不是推翻** ——
 *  · r226 的 `PredictiveBackHandler`（走 OnBackInvokedDispatcher，与 A15 预测性返回同一条路）**保留**；
 *  · r231 的 [Motion] 是时长/曲线的唯一出处 ⇒ 本文件**只引用**它，✗ 不再另写一套时长/曲线。
 *
 * ★ 已知边界（如实）：**路由级的"触发门槛"不在 App 手里** —— Nav3 的 `NavigationBackHandler`
 *   把「是否放行」写死为 `previousEntries.isNotEmpty()`，系统手势一完成就回调 `onBack`，
 *   App 侧拿不到 progress、也无否决权（见 r249 台账 §现状）。App 能控的只有**表现**（本文件①）。
 */
object BackNav {

    // ───────────────────────── ① 表现（统一） ─────────────────────────

    /** 返回/进入的时长（ms）—— ★ 唯一出处是 [Motion.DUR_NAV]（✗ 本文件不再另写一个时长） */
    const val DUR = Motion.DUR_NAV

    /** 曲线：复用 [Motion.Emphasized]（M3 强调曲线）—— ✗ 不另写曲线 */
    val Easing = Motion.Emphasized

    /** 进入时「露出页 / 旧页」的位移比例（整宽的 1/4）—— push 时旧页左移、pop 时露出页从左侧小位移 */
    private const val REVEAL_FRACTION = 4

    /** 统一的进出时长/曲线 —— 各调用点直接 `tween(DUR, easing = Easing)`（spec 的泛型不同：位移是 IntOffset、缩放是 Float） */

    /**
     * ★ 手势进度 → **实际位移比例**（0..1）——页内级用（路由级的 seek 由 Nav3 驱动，取不到死区）。
     * 先扣起始死区，之后 **1:1 线性**（＝真「跟手」：手指移多少，页面移多少；
     * ✗ 不对拖动过程缓动 —— 那会让页面「跟不上手」；缓动只用于**松手后**的收尾动画）。
     * @param progress 系统给的手势进度（`BackEventCompat.progress`，0..1）
     * @param deadProgress 死区（＝ [DEAD_MIN_DP] / 屏宽 dp，调用方按本机屏宽算）
     */
    fun dragFraction(progress: Float, deadProgress: Float): Float =
        ((progress - deadProgress) / (1f - deadProgress).coerceAtLeast(1e-3f)).coerceIn(0f, 1f)

    // ───────────────────────── ② 降灵敏度（门槛） ─────────────────────────

    /** ★ 手势**起始死区**：手指先移动这么多（dp）页面才开始跟手 —— 轻晃不动。★★ r274：24 → **48** */
    const val DEAD_MIN_DP = 48f

    /** ★ **完成门槛 · 位移**。★★ r274：0.28 → **0.42** */
    const val MIN_COMMIT = 0.42f

    /** ★ **完成门槛 · 速度**（dp/s）。★★ r274：300 → **620** */
    const val MIN_VELOCITY_DP_S = 620f

    /**
     * ★ 单一判据（页内级）：**位移够 或 速度够 或 根本没有手势事件** ⇒ 才真正返回。
     *   · `samples == 0` ＝ 没有预测性事件 ⇒ 这是【返回键 / 三键导航 / App 内按钮】的发法
     *     ⇒ ★ **必须放行**（否则门槛就把返回键堵死了 —— 实测踩到，✗ 不是猜测）
     *   · 有事件 ⇒ 按「死区+位移门槛/速度门槛」判 ⇒ 轻见 / 小距离慢拖 不回退
     * ★ 路由级拿不到进度，此判据只作用于页内级。
     */
    fun shouldCommit(samples: Int, maxProgress: Float, maxVelocityDpS: Float): Boolean {
        val ok = samples == 0 || maxProgress >= MIN_COMMIT || maxVelocityDpS >= MIN_VELOCITY_DP_S
        // ★ 自检日志（验收取证：logcat -s NephariBack）—— 松手时记下实测值 vs 门槛
        android.util.Log.i(
            "NephariBack",
            "samples=%d commit=%s maxP=%.3f(门%.2f) maxV=%.0f dp/s(门%.0f)"
                .format(samples, ok, maxProgress, MIN_COMMIT, maxVelocityDpS, MIN_VELOCITY_DP_S),
        )
        return ok
    }

    // ───────────────────────── 路由级：三个 ContentTransform ─────────────────────────

    /** 进（push）：新页**从右侧整屏滑入**；旧页左移 1/4 露出 */
    fun push(durationMs: Int = DUR): ContentTransform = ContentTransform(
        targetContentEnter = slideInHorizontally(animationSpec = tween(durationMs, easing = Easing)) { it },
        initialContentExit = slideOutHorizontally(animationSpec = tween(durationMs, easing = Easing)) { -it / REVEAL_FRACTION },
    )

    /** 出（pop）：当前页**整屏右滑出**（★ r275：纯右滑，无缩放）；露出页静止（与页内级完全一致） */
    fun pop(durationMs: Int = DUR): ContentTransform = ContentTransform(
        targetContentEnter = EnterTransition.None,
        initialContentExit = exit(durationMs),
    )

    /** 出（predictivePop）：手势返回拖动中的表现 —— 与 [pop] 同一变换（Nav3 按手势 seek） */
    fun predictivePop(durationMs: Int = DUR): ContentTransform = ContentTransform(
        targetContentEnter = EnterTransition.None,
        initialContentExit = exit(durationMs),
    )

    /** 返回时「当前页」的退出变换：★ **纯右滑整宽**（✗ 无缩放）—— 唯一实现 */
    private fun exit(durationMs: Int): ExitTransition =
        slideOutHorizontally(animationSpec = tween(durationMs, easing = Easing)) { it }

    /**
     * ★ 页内级进入变换（与 [pop] 配对：进=右进 / 出=右出）。
     * 返回一个 (0..1) 的进度对应的水平位移比例：1→0（新页从右侧整屏滑入）。
     * 用法：`translationX = size.width * (1f - enterProgress)`
     */
    fun enterOffsetFraction(enterProgress: Float): Float = (1f - enterProgress).coerceIn(0f, 1f)
}
