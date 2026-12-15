package top.nephari.priv.adb

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import top.nephari.Prefs

/**
 * ★★ r180：配对结果的**唯一事实源**（权限页卡片 ＋ 通知栏共用）
 *
 * 为什么需要它（r179 刚踩到的同款坑）：**Compose 页面不会因「外部改的 SharedPreferences」自动重组**。
 *   配对是从**通知栏 / 剪贴板**入口完成的（那一刻权限页多半没在前台，甚至没被组合过），
 *   只读 `Prefs` 的卡片不会自己刷新 ⇒ **数据对了、界面还是旧的**（作者 2026-09-27 02:44 亲测）。
 *   ⇒ 配对流程一产出结果就往这里 publish（Compose `collectAsState` ⇒ **立即重组**）；
 *     进页面时再 [reload] 从 `Prefs` 兜一次（进程被重启过、或页面从没在场时也对得上）。
 *
 * 显示口径（与 **存储口径** 一致，见 `Prefs.adbPairLine()`）：
 *   · **成功** ⇒ 显示 `Prefs.adbPairLine()` 原文：`已配对 ✓（MM-dd HH:mm ｜ 上次配对端口 N）`
 *   · **失败** ⇒ 显示原因（同 App 里那句如实说明，不假装成功）
 *   · 6 位码**不落盘、不进这里**（只在内存里用一次）。
 */
object PairState {

    data class Snap(
        /** 配对进行中 */
        val busy: Boolean = false,
        /** null = 还没有结果；true / false = 最近一次结果 */
        val ok: Boolean? = null,
        /** 卡片要显示的那一行（成功 = Prefs 口径原文；失败 = 原因） */
        val line: String = "",
        val at: Long = 0L,
    )

    private val _flow = MutableStateFlow(Snap())
    val flow: StateFlow<Snap> = _flow.asStateFlow()

    /** 任一入口开始配对（通知栏 / 剪贴板 / App 内） */
    fun start(from: String) {
        _flow.value = Snap(
            busy = true,
            line = if (from == "clipboard") "从剪贴板取到码 ⇒ 配对中…" else "配对中…",
        )
    }

    /** 结果落定（成功 = Prefs 口径原文；失败 = 原因） */
    fun finish(ok: Boolean, line: String) {
        _flow.value = Snap(busy = false, ok = ok, line = line, at = System.currentTimeMillis())
    }

    /** 进页面 / 进程重启后：从 `Prefs` 兜一次（**已有结果时不覆盖**，免得把刚出的结果顶掉） */
    fun reload() {
        val cur = _flow.value
        if (cur.busy || cur.ok != null) return
        if (Prefs.adbPaired) {
            _flow.value = Snap(busy = false, ok = true, line = Prefs.adbPairLine(), at = Prefs.adbPairedAt)
        }
    }
}
