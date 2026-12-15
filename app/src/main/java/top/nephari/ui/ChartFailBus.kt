package top.nephari.ui

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * ChartFailBus —— 图表渲染失败 → 回灌给模型重画一次（2026-11-27）
 *
 * 为什么要有它：`ChartView` 在 UI 层渲染，失败时**那一轮早就结束了**，模型不知道自己写错了；
 * 用户只看到一张「⚠ 渲染失败」的卡片。这条总线把失败事件抛回会话层，由 ChatScreen 触发一次
 * "把错误告诉模型，让它只重发修正后的围栏"的回合。
 *
 * 三条纪律（防止它变成烧钱的死循环）：
 *  ① 同一段代码（kind+code 的哈希）**自动回灌只做一次**；再做必须由用户点「重画」按钮（manual）
 *  ② manual 总次数也有上限（同一段代码最多 3 次）
 *  ③ `ChartView` 自己也会去重（一次失败只上报一次）—— 重组/滚动不该重复触发
 */
object ChartFailBus {

    data class Req(val kind: String, val code: String, val err: String, val manual: Boolean)

    private val _events = MutableSharedFlow<Req>(extraBufferCapacity = 8)
    val events = _events.asSharedFlow()

    private val autoUsed = ConcurrentHashMap<String, Int>()
    private val manualUsed = ConcurrentHashMap<String, Int>()
    private const val MANUAL_CAP = 3

    private fun key(kind: String, code: String) = "${kind}|${code.hashCode()}"

    /**
     * 自动回灌请求（只成功一次）。返回 false ⇒ 这段代码已经试过了，别再来。
     * 一律异步投递，调用方（UI 线程）不会被阻塞。
     */
    fun requestAuto(kind: String, code: String, err: String): Boolean {
        val k = key(kind, code)
        if ((autoUsed[k] ?: 0) >= 1) return false
        autoUsed[k] = (autoUsed[k] ?: 0) + 1
        _events.tryEmit(Req(kind, code, err, manual = false))
        return true
    }

    /** 用户点「重画」——上限 3 次 */
    fun requestManual(kind: String, code: String, err: String): Boolean {
        val k = key(kind, code)
        val n = manualUsed[k] ?: 0
        if (n >= MANUAL_CAP) return false
        manualUsed[k] = n + 1
        _events.tryEmit(Req(kind, code, err, manual = true))
        return true
    }

    /** 会话切换时清账（别让上一个会话的哈希挡住新的） */
    fun reset() {
        autoUsed.clear()
        manualUsed.clear()
    }
}
