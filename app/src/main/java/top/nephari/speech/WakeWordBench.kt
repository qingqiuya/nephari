package top.nephari.speech

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import top.nephari.Prefs

/**
 * ★★ 2026-10-17（B8 计划里那条「唤醒成功率测试」）：**App 内自测**。
 *
 * 口径（能算得清、不骗人）：
 *   · 计时窗口内，**常听真实命中一次算一次**（走的就是生产那条路径，不是另起一套模型）
 *   · 命中后**只重新武装、不弹浮窗、不打开界面** —— 自测时别去打扰用户
 *   · 结束时如实给「N 次 / M 秒」，**不给"成功率"这种需要分母的词**（用户张嘴几次我们不知道）
 *
 * 用法（设置 → 其它 → 语音唤醒 → 开始自测）：点开始，然后反复喊唤醒词，倒计时结束看次数。
 */
object WakeWordBench {

    data class S(
        val running: Boolean = false,
        val hits: Int = 0,
        val totalSec: Int = 30,
        val leftSec: Int = 30,
        val note: String = "",
    )

    private val _state = MutableStateFlow(S())
    val state: StateFlow<S> = _state.asStateFlow()

    /** 自测进行中 ⇒ 命中只计数，不弹浮窗 */
    @Volatile var active: Boolean = false
        private set

    private var scope: CoroutineScope? = null
    private var job: Job? = null

    fun start(ctx: Context, secs: Int = 30) {
        if (active) return
        val app = ctx.applicationContext
        runCatching { Prefs.init(app) }
        active = true
        _state.value = S(running = true, hits = 0, totalSec = secs, leftSec = secs)
        // 自测必须有常听在跑（复用生产路径）
        if (!WakeWordService.running) WakeWordService.start(app)
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope = sc
        job = sc.launch {
            for (i in secs downTo 1) {
                _state.value = _state.value.copy(leftSec = i)
                delay(1000)
                if (!active) return@launch
            }
            active = false
            _state.value = _state.value.copy(
                running = false, leftSec = 0,
                note = "这一轮：${_state.value.hits} 次 / $secs 秒（命中后会自动重新武装）",
            )
            android.util.Log.i("NephosBench", "自测结束：${_state.value.hits} 次 / $secs 秒")
        }
    }

    /** 常听命中时由 [WakeWordService] 调（只在 active 时计） */
    fun onHit() {
        if (!active) return
        _state.value = _state.value.copy(hits = _state.value.hits + 1)
    }

    fun stop(reason: String = "已停止自测") {
        if (!active && !_state.value.running) return
        active = false
        job?.cancel(); job = null
        scope = null
        _state.value = _state.value.copy(
            running = false,
            note = if (_state.value.hits > 0) "已停止：此前听到 ${_state.value.hits} 次" else reason,
        )
    }
}
