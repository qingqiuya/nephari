package top.nephari.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import top.nephari.data.ConversationRepo
import top.nephari.engine.AgentEngine
import top.nephari.engine.AgentEvent
import top.nephari.engine.ChatMsg

/**
 * ★★ 乙-10（r201）· **VoiceMode（语音会话）** —— 边说边聊的那台状态机。
 *
 * 一轮闭环（口径 09-27）：
 *   `听(ASR) → 识别文本 → 自动发出 → 回复到达 → 说(TTS 自动播回) → 播完自动回到听`
 * 连续两轮以上 ✓（本类就是那个环）。
 *
 * ★ 复用既有岗位（✗ 不新造第二套 ASR/TTS）：ASR 走 [AsrRouter]，TTS 走 [TtsManager]。
 * ★ 配套：
 *   · 打断（barge-in）：说的时候留一只耳朵（barge ASR）—— 听到**不是自己喇叭回声**的话 ⇒ 停播 ＋ 立刻开始听
 *   · 退出/停止：停麦 ＋ 停播（不留录音会话、不占麦克风）
 *   · `ON_STOP` / 来电 / 别的 App 抢焦点 ⇒ **如实暂停**（AudioFocus LOSS ＋ AudioManager.mode 轮询）
 *
 * 测试口（★ 测试专用，产品路径不读）：[testResponder] —— 两台机器都没配模型 ⇒ 验「回复到达」这步时
 *   用一条不依赖模型的回复源；走的是与真模型回复**同一条出口**（[onReply]）。
 */
enum class VoicePhase { IDLE, LISTENING, THINKING, SPEAKING, PAUSED, ERROR }

data class VoiceSessionState(
    val phase: VoicePhase = VoicePhase.IDLE,
    /** 这一轮听到的（实时/最终）转写 */
    val transcript: String = "",
    /** 助手回的那条（正在读 / 已读） */
    val reply: String = "",
    /** 录音音量（最近 N 个 0~1）—— 画音量条 */
    val amplitudes: List<Float> = emptyList(),
    /** 已经聊完几轮 */
    val round: Int = 0,
    /** 被打断过几次（barge-in） */
    val bargeInCount: Int = 0,
    /** 如实提示（能力位 / 暂停原因 / 打断） */
    val note: String = "",
    val error: String = "",
    val ttsProvider: String = "",
    val speaking: Boolean = false,
    val durationMs: Long = 0L,
    val positionMs: Long = 0L,
)

/** 进程内唯一的「当前语音会话」指针 + 状态源（UI 与自检钩子共用这一份） */
object VoiceSessionBus {
    private val _state = MutableStateFlow(VoiceSessionState())
    val state: StateFlow<VoiceSessionState> = _state.asStateFlow()

    @Volatile var current: VoiceSessionController? = null

    fun publish(s: VoiceSessionState) { _state.value = s }
}

class VoiceSessionController(
    ctx: Context,
    private val convId: Long,
) {
    private val app = ctx.applicationContext
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    /** ★ 真模型那条线的会话（与聊天页各自的会话独立） */
    private var session = AgentEngine.newSession(convId = convId)

    private var asr: AsrController? = null
    private var asrJob: Job? = null
    private var bargeAsr: AsrController? = null
    private var bargeJob: Job? = null
    private var thinkJob: Job? = null
    private var speakJob: Job? = null

    @Volatile private var phase = VoicePhase.IDLE
    @Volatile private var running = false
    @Volatile private var ownFocus = false
    @Volatile private var hardError = false

    private var transcript = ""
    private var reply = ""
    private var lastReplyText = ""
    @Volatile private var lastSpeakEndAt = 0L
    private var note = ""
    private var errorMsg = ""
    private var amps: List<Float> = emptyList()
    private var round = 0
    private var bargeCount = 0

    private var focusReq: AudioFocusRequest? = null
    private var ticker: Job? = null
    private var modeJob: Job? = null

    /** ★ 测试专用（两机无模型）：非 null 时用它产回复，走与真回复同一条出口；产品路径为 null */
    @Volatile var testResponder: ((String) -> String)? = null

    val isRunning: Boolean get() = running

    // ------------------------------------------------------------------ 对外

    fun start() {
        if (running) return
        running = true
        hardError = false
        errorMsg = ""; note = ""
        requestFocus()
        startTicker()
        startModePoll()
        listen()
        Log.i(TAG, "语音会话开始（conv=$convId）")
    }

    /** 退出 / 停止 ⇒ 停麦 ＋ 停播（不留录音会话、不占麦克风） */
    fun stop() {
        running = false
        detachAsr(dispose = true)
        stopBarge()
        TtsManager.stop()
        abandonFocus()
        ticker?.cancel(); ticker = null
        modeJob?.cancel(); modeJob = null
        thinkJob?.cancel(); thinkJob = null
        speakJob?.cancel(); speakJob = null
        phase = VoicePhase.IDLE
        emit()
        Log.i(TAG, "语音会话停止（conv=$convId）")
    }

    /** ★ 外部中断（来电 / 别的 App 抢焦点 / ON_STOP）⇒ 如实暂停：停麦停播，但不销毁会话 */
    fun pauseExternal(reason: String) {
        if (!running || phase == VoicePhase.PAUSED) return
        detachAsr(dispose = true)
        stopBarge()
        TtsManager.stop()
        phase = VoicePhase.PAUSED
        note = reason
        Log.i(TAG, "语音会话暂停：$reason")
        emit()
    }

    /** 从暂停里继续（用户自己点「继续」—— ✗ 不自动抢回来） */
    fun resume() {
        if (!running) { start(); return }
        if (phase != VoicePhase.PAUSED) return
        note = ""
        errorMsg = ""
        listen()
    }

    /** ★ 测试专用：注入一次「外部中断」，走的就是焦点丢失那条暂停路径 */
    fun simulateExternalInterrupt() {
        pauseExternal("★（测试）注入一次外部中断：模拟来电 / 别的 App 抢焦点 ⇒ 已如实暂停")
    }

    /** ★ 测试专用：注入一次「播放中听到一句非回声的话」—— 走的就是 [onBargeState] 那条打断路径 */
    fun simulateBargeIn(heard: String) {
        if (phase != VoicePhase.SPEAKING) return
        bargeCount++
        note = "★ 打断（barge-in）：播放中你说话了 ⇒ 已停播 ＋ 立刻开始听"
        Log.i(TAG, "打断（注入）：$heard")
        TtsManager.stop()
        stopBarge()
        if (running) { emit(); listen() }
    }

    fun dispose() {
        stop()
        runCatching { asr?.dispose() }
        asr = null
        scope.coroutineContext[Job]?.cancel()
        if (VoiceSessionBus.current === this) VoiceSessionBus.current = null
    }

    // ------------------------------------------------------------------ 听

    private fun listen() {
        if (!running) return
        stopBarge()
        detachAsr(dispose = true)          // ★ 每段「听」都用**干净的**识别器（复用会被 MIUI 卡住：ERROR_SERVER_DISCONNECTED）
        phase = VoicePhase.LISTENING
        transcript = ""
        if (!hardError) errorMsg = ""       // 软错不常驻（硬错保留如实）
        if (!note.startsWith("★")) note = ""
        emit()
        val c = AsrRouter.create(app)
        asr = c
        asrJob = scope.launch { c.state.collect { s -> onAsrState(s) } }
        ownFocus = true
        c.start { t -> transcript = t; emit() }
    }

    private fun onAsrState(s: AsrState) {
        amps = s.amplitudes
        if (s.transcript.isNotBlank()) transcript = s.transcript
        if (s.status == AsrStatus.ERROR && s.errorMessage.isNotBlank()) {
            errorMsg = s.errorMessage
            if (phase == VoicePhase.LISTENING) {
                note = s.errorMessage
                // ★ 硬错（引擎缺失 / 没权限 / 能力位 false）⇒ 如实进 ERROR；瞬时错 ⇒ 稍后接着听
                if (!s.isAvailable) { hardError = true; phase = VoicePhase.ERROR }
                else scope.launch { delay(600); if (running && phase == VoicePhase.LISTENING) listen() }
            }
        }
        if (s.voiceTurnEnded && phase == VoicePhase.LISTENING) {
            val t = s.transcript.trim()
            // ★ 刚播完那一小段里听到的、且**被刚才那条回复包含**的话 ⇒ 判为自己喇叭回声，不是用户在说
            val maybeEcho = t.isNotEmpty() &&
                (System.currentTimeMillis() - lastSpeakEndAt) < 2000 && isEcho(t, lastReplyText)
            if (t.isNotEmpty() && !maybeEcho) onUserSpoke(t)
            else scope.launch { delay(400); if (running && phase == VoicePhase.LISTENING) listen() }
        }
        emit()
    }

    private fun onUserSpoke(t: String) {
        detachAsr(dispose = true)           // 这一轮说完了 ⇒ 停麦并释放（一次只留一个识别器）
        phase = VoicePhase.THINKING
        reply = ""
        emit()
        think(t)
    }

    // ------------------------------------------------------------------ 想

    private fun think(text: String) {
        thinkJob?.cancel()
        thinkJob = scope.launch {
            val stub = testResponder
            if (stub != null) {
                val rep = runCatching { stub(text) }.getOrElse { "（测试回复源失败：${it.message}）" }
                withContext(Dispatchers.IO) { runCatching { ConversationRepo.append(convId, ChatMsg("assistant", rep)) } }
                onReply(rep)
                return@launch
            }
            val done = CompletableDeferred<String?>()
            val handler: (AgentEvent) -> Unit = { ev ->
                when (ev) {
                    is AgentEvent.AssistantDone -> done.complete(ev.fullText)
                    is AgentEvent.Failed -> done.completeExceptionally(IllegalStateException(ev.message))
                    // ★★ 2026-12-06：工具轮次到上限 ⇒ 这一轮**不会再出 AssistantDone**（引擎没硬停，等用户点「继续」）
                    //   不接的话只能干等 90s 超时；这里如实收尾（语音模式没「继续」按钮）
                    is AgentEvent.TurnLimit -> done.complete("（工具轮次到上限，这一轮先停在这里）")
                    else -> {}
                }
            }
            withContext(Dispatchers.IO) { runCatching { session.send(text, emptyList(), handler) } }
            val rep = withTimeoutOrNull(90_000) { runCatching { done.await() }.getOrNull() }
            if (!running || phase != VoicePhase.THINKING) return@launch
            if (rep.isNullOrBlank()) {
                errorMsg = "这一轮没拿到回复（模型没配 / 调用失败）—— ★ 如实"
                note = errorMsg
                phase = VoicePhase.ERROR
                emit()
                return@launch
            }
            onReply(rep)
        }
    }

    // ------------------------------------------------------------------ 说

    private fun onReply(rep: String) {
        reply = rep
        lastReplyText = rep
        phase = VoicePhase.SPEAKING
        emit()
        speak(rep)
    }

    private fun speak(text: String) {
        speakJob?.cancel()
        speakJob = scope.launch {
            val key = "vm:$convId:" + text.hashCode()
            startBarge(text)
            try {
                TtsManager.playBlocking(app, key, text)
            } catch (e: kotlinx.coroutines.CancellationException) {
                // 被打断 / 停止 —— 正常路径，不报错
            } catch (e: Exception) {
                errorMsg = e.message ?: "TTS 失败"
                note = errorMsg
                Log.w(TAG, "播回失败：${e.message}")
                // ★ 播不出来（引擎缺失 / 云端失败）⇒ 如实停在这一步，别假装还能接着聊
                if (running && phase == VoicePhase.SPEAKING) phase = VoicePhase.ERROR
            }
            stopBarge()
            if (running && phase == VoicePhase.ERROR) emit()
            if (!running || phase != VoicePhase.SPEAKING) return@launch   // 被打断/暂停/停止/出错 ⇒ 不自动回听
            lastSpeakEndAt = System.currentTimeMillis()
            delay(600)                       // 等喇叭余音散一散（不然会把自己的尾音当成用户说话）
            if (phase != VoicePhase.SPEAKING) return@launch
            round++
            listen()
        }
    }

    // ------------------------------------------------------------------ 打断（barge-in）

    private fun startBarge(ttsText: String) {
        stopBarge()
        bargeJob = scope.launch {
            delay(700)                       // 让音频先起来一点（不然会把「刚开始还没声」当打断）
            if (!running || phase != VoicePhase.SPEAKING) return@launch
            val c = AsrRouter.create(app).also { bargeAsr = it }
            ownFocus = true
            val j = launch { c.state.collect { s -> onBargeState(s, ttsText) } }
            c.start { }
            while (running && phase == VoicePhase.SPEAKING) delay(120)
            j.cancel()
        }
    }

    private fun onBargeState(s: AsrState, ttsText: String) {
        if (phase != VoicePhase.SPEAKING) return
        val t = s.transcript.trim()
        if (t.length < 2) return
        if (isEcho(t, ttsText)) return       // 自己的喇叭回声 ⇒ 不算打断
        bargeCount++
        note = "★ 打断（barge-in）：播放中你说话了 ⇒ 已停播 ＋ 立刻开始听"
        Log.i(TAG, "打断：听到「$t」")
        TtsManager.stop()
        stopBarge()
        if (running) listen()
    }

    /** 归一（去空白/标点）后：听到的文本被正在读的文本**包含** ⇒ 判为自己喇叭的回声 */
    private fun isEcho(heard: String, tts: String): Boolean {
        val a = normalize(heard)
        val b = normalize(tts)
        if (a.isEmpty()) return true
        if (b.isEmpty()) return false
        return b.contains(a)
    }

    private fun normalize(s: String): String = s.replace(PUNCT, "")

    // ------------------------------------------------------------------ AudioFocus / 模式

    private val focusListener = AudioManager.OnAudioFocusChangeListener { change ->
        when (change) {
            AudioManager.AUDIOFOCUS_LOSS,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
            AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                // ★ 我们自己的 ASR 也在抢（ownFocus=true）⇒ 那是自己人，不算外部中断
                if (!ownFocus && running && phase != VoicePhase.IDLE && phase != VoicePhase.PAUSED) {
                    scope.launch { pauseExternal("别的 App / 来电抢走了音频焦点（AudioFocus LOSS）⇒ 已如实暂停") }
                }
            }
            AudioManager.AUDIOFOCUS_GAIN -> Unit
        }
    }

    private fun requestFocus() {
        runCatching {
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(focusListener)
                .build()
            focusReq = req
            am.requestAudioFocus(req)
        }
    }

    private fun abandonFocus() {
        runCatching { focusReq?.let { am.abandonAudioFocusRequest(it) } }
        focusReq = null
    }

    /** ★ 来电兜底：轮询 AudioManager.mode（读它**不需要任何权限**） */
    private fun startModePoll() {
        modeJob?.cancel()
        modeJob = scope.launch {
            while (running) {
                delay(1000)
                val m = runCatching { am.mode }.getOrDefault(AudioManager.MODE_NORMAL)
                if (m == AudioManager.MODE_IN_CALL || m == AudioManager.MODE_IN_COMMUNICATION || m == AudioManager.MODE_RINGTONE) {
                    if (phase != VoicePhase.PAUSED) pauseExternal("检测到通话状态（AudioManager.mode=$m）⇒ 已如实暂停")
                }
            }
        }
    }

    // ------------------------------------------------------------------ 内部

    private fun detachAsr(dispose: Boolean) {
        ownFocus = false
        val c = asr ?: return
        runCatching { c.stop() }
        if (dispose) {
            runCatching { c.dispose() }
            asr = null
            asrJob?.cancel(); asrJob = null
        }
    }

    private fun stopBarge() {
        bargeJob?.cancel(); bargeJob = null
        bargeAsr?.let { runCatching { it.stop(); it.dispose() } }
        bargeAsr = null
        ownFocus = false
    }

    private fun startTicker() {
        ticker?.cancel()
        ticker = scope.launch {
            while (running) { emit(); delay(120) }
        }
    }

    private fun emit() {
        val tu = TtsManager.ui.value
        VoiceSessionBus.publish(
            VoiceSessionState(
                phase = phase,
                transcript = transcript,
                reply = reply,
                amplitudes = amps,
                round = round,
                bargeInCount = bargeCount,
                note = note,
                error = errorMsg,
                ttsProvider = tu.provider,
                speaking = tu.playing || tu.preparing,
                durationMs = tu.durationMs,
                positionMs = tu.positionMs,
            ),
        )
    }

    companion object {
        private const val TAG = "NephariVoiceMode"
        private val PUNCT = Regex("[\\s\\p{Punct}，。！？、；：“”‘’（）《》…—·]+")
    }
}
