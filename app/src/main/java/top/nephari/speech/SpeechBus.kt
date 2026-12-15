package top.nephari.speech

import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/**
 * ★ r174 · **测试专用**语音总线（不是产品功能）
 *
 * 为什么要有它：`cada6721`（唯一有系统语音的机器）**无 root**，`adb shell input` 被 HyperOS 拦 ⇒
 *   点不动「读一下」/ 话筒；而「模型调 `text_to_speech`」那条路要配模型 + 联网（两台都没配）。
 * ⇒ 用这个总线把「请求朗读 / 请求起 ASR」投给**当前打开的聊天页**，
 *   走的是**与真路径同一条 UI 代码**（ChatScreen 的处理与 `AgentEvent.Speak` / 点话筒完全一致）。
 *
 * 纪律：只在 `priv/TestReceiver` 的 `TEST_VOICE` 钩子里写；产品路径**不读它**。
 * 用 SharedFlow（**持续订阅**）—— 聊天页先开、事件后到（广播驱动）也能收到。
 */
object SpeechBus {

    private val _speak = MutableSharedFlow<String>(extraBufferCapacity = 8)
    val speak: SharedFlow<String> = _speak.asSharedFlow()

    private val _asr = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val asr: SharedFlow<Unit> = _asr.asSharedFlow()

    /** 等价于「模型调了 text_to_speech」 */
    fun requestSpeak(text: String) { _speak.tryEmit(text) }

    /** 等价于「点了话筒」 */
    fun requestAsr() { _asr.tryEmit(Unit) }
}
