package top.nephari.speech

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.MultipartBody
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import top.nephari.ModelRole
import top.nephari.Prefs
import top.nephari.data.Capability
import top.nephari.data.CapabilityStore
import java.io.ByteArrayOutputStream
import java.util.concurrent.TimeUnit

/**
 * ASR 抽象 —— **与云端同一接口**（口径见 内部设计文档 §1、§3.1）
 *
 *   ASR = `Controller + StateFlow<ASRState>`：
 *     · 上层（UI / 引擎）只认这个接口 ⇒ 换家（系统 ↔ 云端）不改上层 ✓
 *     · 系统兜底 = `SpeechRecognizer`（**零依赖、不要 key**）—— 与它们不同：
 *       它 ASR 五家**全要 key**（空 ⇒ 不可用），我家口径是**留空 = 回落系统** ✓
 */

/** 识别状态（五态） */
enum class AsrStatus { IDLE, CONNECTING, LISTENING, STOPPING, ERROR }

data class AsrState(
    val status: AsrStatus = AsrStatus.IDLE,
    /** 这台机器**现在**能不能识别（引擎在 + 权限有）—— ★ 能力位如实 */
    val isAvailable: Boolean = false,
    /** 当前（可能是中间结果的）转写文本 */
    val transcript: String = "",
    val errorMessage: String = "",
    /** 客户端算出的音量（最近 N 个，0~1）—— 录音时的反馈 */
    val amplitudes: List<Float> = emptyList(),
    /** 这一轮话说完了（拿到最终结果） */
    val voiceTurnEnded: Boolean = false,
) {
    val listening: Boolean get() = status == AsrStatus.LISTENING || status == AsrStatus.CONNECTING
}

interface AsrController {
    val state: StateFlow<AsrState>
    fun start(onTranscriptChange: (String) -> Unit)
    fun stop()

    /** ★ 停麦但**保连接**（等最后一段）—— `pauseCapture()` 口径 */
    fun pauseCapture() = stop()
    fun dispose()
}

/**
 * 选路：**配了云端槽位（且能力位不是 false）⇒ 云端；留空 / 没能力 ⇒ 回落系统**。
 * ★ 与 G 组对表口径一致：「留空 = 回落」，回落能不能成**由能力位决定**。
 */
object AsrRouter {

    fun describe(ctx: Context): String {
        val ov = Prefs.modelOverride(ModelRole.ASR).trim()
        if (ov.isNotBlank()) return "云端槽位：$ov"
        if (!SystemAsr.enginePresent(ctx)) return "无可用识别（这台机器没有系统识别服务）"
        val perm = ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        return "系统语音识别（SpeechRecognizer）" + if (perm) "" else " · 缺录音权限"
    }

    fun create(ctx: Context): AsrController {
        val ov = Prefs.modelOverride(ModelRole.ASR).trim()
        if (ov.isNotBlank()) {
            val base = Prefs.baseOverride(ModelRole.ASR).ifBlank { Prefs.baseUrl }
            // ★★ 2026-12-05：走唯一 key 解析口（岗位 → 主配置 → 连接池）
            val key = Prefs.effectiveKey(ModelRole.ASR, base)
            val cap = runCatching {
                CapabilityStore.get(CapabilityStore.providerKey(base), base, ov, Capability.AUDIO_IN)
            }.getOrNull()
            // 能力位**如实**：明确标注不支持 ⇒ 不硬上云端，回落系统
            if (key.isNotBlank() && cap?.value != false) return CloudAsrController(ctx, base, key, ov)
        }
        return SystemAsrController(ctx)
    }
}

// =====================================================================================
// ① 系统兜底 —— SpeechRecognizer（零依赖、不要 key）
// =====================================================================================
object SystemAsr {
    fun supported(ctx: Context): Boolean =
        runCatching { SpeechRecognizer.isRecognitionAvailable(ctx) }.getOrDefault(false) &&
            ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    fun enginePresent(ctx: Context): Boolean =
        runCatching { SpeechRecognizer.isRecognitionAvailable(ctx) }.getOrDefault(false)
}

class SystemAsrController(private val ctx: Context) : AsrController {

    private val _state = MutableStateFlow(AsrState(isAvailable = SystemAsr.supported(ctx)))
    override val state: StateFlow<AsrState> = _state.asStateFlow()

    private val main = Handler(Looper.getMainLooper())
    private var recognizer: SpeechRecognizer? = null
    private var onText: ((String) -> Unit)? = null
    private var focus: AudioFocusRequest? = null
    private val amps = ArrayDeque<Float>()

    private val listener = object : RecognitionListener {
        override fun onReadyForSpeech(params: Bundle?) { update { it.copy(status = AsrStatus.LISTENING) } }
        override fun onBeginningOfSpeech() {}
        override fun onRmsChanged(rmsdB: Float) {
            // ★ 音量反馈：客户端 RMS（dB，-2~10 一带）⇒ 0~1
            pushAmp(((rmsdB + 2f) / 12f).coerceIn(0f, 1f))
        }
        override fun onBufferReceived(buffer: ByteArray?) {}
        override fun onEndOfSpeech() { update { it.copy(status = AsrStatus.STOPPING) } }
        override fun onPartialResults(partialResults: Bundle?) {
            val t = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: return
            onText?.invoke(t)
            update { it.copy(transcript = t) }
        }
        override fun onResults(results: Bundle?) {
            val t = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)?.firstOrNull() ?: ""
            onText?.invoke(t)
            update { it.copy(status = AsrStatus.IDLE, transcript = t, voiceTurnEnded = true) }
            abandonFocus()
        }
        override fun onError(error: Int) {
            update {
                it.copy(
                    status = AsrStatus.ERROR, errorMessage = errText(error),
                    isAvailable = error != SpeechRecognizer.ERROR_CLIENT || it.isAvailable,
                )
            }
            abandonFocus()
        }
        override fun onEvent(eventType: Int, params: Bundle?) {}
    }

    override fun start(onTranscriptChange: (String) -> Unit) {
        onText = onTranscriptChange
        if (!SystemAsr.enginePresent(ctx)) {
            _state.value = _state.value.copy(
                status = AsrStatus.ERROR, isAvailable = false,
                errorMessage = "这台机器没有系统语音识别服务（SpeechRecognizer 不可用）",
            )
            return
        }
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _state.value = _state.value.copy(
                status = AsrStatus.ERROR, errorMessage = "没有录音权限（RECORD_AUDIO）—— 去系统设置里给权限",
            )
            return
        }
        requestFocus()
        amps.clear()
        _state.value = _state.value.copy(
            status = AsrStatus.CONNECTING, isAvailable = true, errorMessage = "",
            transcript = "", amplitudes = emptyList(), voiceTurnEnded = false,
        )
        main.post {
            try {
                if (recognizer == null) {
                    recognizer = SpeechRecognizer.createSpeechRecognizer(ctx).apply { setRecognitionListener(listener) }
                }
                recognizer?.startListening(intent())
            } catch (e: Exception) {
                _state.value = _state.value.copy(status = AsrStatus.ERROR, errorMessage = "启动识别失败：${e.message}")
            }
        }
    }

    private fun intent() = android.content.Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
        putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
        putExtra(RecognizerIntent.EXTRA_LANGUAGE, "zh-CN")
        putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
        putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
        putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, ctx.packageName)
    }

    override fun stop() {
        update { it.copy(status = AsrStatus.STOPPING) }
        main.post { runCatching { recognizer?.stopListening() } }
    }

    override fun dispose() {
        abandonFocus()
        main.post { runCatching { recognizer?.destroy() }; recognizer = null }
    }

    private fun pushAmp(v: Float) {
        amps.addLast(v)
        while (amps.size > 32) amps.removeFirst()
        _state.value = _state.value.copy(amplitudes = amps.toList())
    }

    private inline fun update(f: (AsrState) -> AsrState) { _state.value = f(_state.value) }

    /** ★ AudioFocus（口径：`TRANSIENT_EXCLUSIVE` + `USAGE_VOICE_COMMUNICATION`） */
    private fun requestFocus() {
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener { }
                .build()
            focus = req
            am.requestAudioFocus(req)
        }
    }

    private fun abandonFocus() {
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            focus?.let { am.abandonAudioFocusRequest(it) }
        }
        focus = null
    }

    private fun errText(code: Int): String = when (code) {
        SpeechRecognizer.ERROR_AUDIO -> "麦克风错误（ERROR_AUDIO）"
        SpeechRecognizer.ERROR_CLIENT -> "识别客户端错误（ERROR_CLIENT）"
        SpeechRecognizer.ERROR_INSUFFICIENT_PERMISSIONS -> "没有录音权限（ERROR_INSUFFICIENT_PERMISSIONS）"
        SpeechRecognizer.ERROR_NETWORK -> "识别需要联网，网络不可用（ERROR_NETWORK）"
        SpeechRecognizer.ERROR_NETWORK_TIMEOUT -> "识别网络超时（ERROR_NETWORK_TIMEOUT）"
        SpeechRecognizer.ERROR_NO_MATCH -> "没听清（ERROR_NO_MATCH）"
        SpeechRecognizer.ERROR_RECOGNIZER_BUSY -> "识别服务忙（ERROR_RECOGNIZER_BUSY）"
        SpeechRecognizer.ERROR_SERVER -> "识别服务端错误（ERROR_SERVER）"
        SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> "没听到声音（ERROR_SPEECH_TIMEOUT）"
        else -> "识别失败（code=$code）"
    }
}

// =====================================================================================
// ② 云端槽位 —— OpenAI 兼容 `/audio/transcriptions`（留空即不用它）
// =====================================================================================
/**
 * 录 PCM16/16k/单声道 → WAV → multipart 上传 → 取 `text`。
 * ★ 与系统实现**同一个接口**；上层不知道谁在干活 ⇒ 换家不改上层 ✓
 */
class CloudAsrController(
    private val ctx: Context,
    private val base: String,
    private val key: String,
    private val model: String,
) : AsrController {

    private val _state = MutableStateFlow(AsrState(isAvailable = true))
    override val state: StateFlow<AsrState> = _state.asStateFlow()

    private val client = OkHttpClient.Builder().connectTimeout(20, TimeUnit.SECONDS).writeTimeout(60, TimeUnit.SECONDS).build()
    private var record: AudioRecord? = null
    private var worker: Thread? = null
    @Volatile private var running = false
    private var focus: AudioFocusRequest? = null
    private val amps = ArrayDeque<Float>()

    override fun start(onTranscriptChange: (String) -> Unit) {
        if (ctx.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            _state.value = _state.value.copy(status = AsrStatus.ERROR, errorMessage = "没有录音权限（RECORD_AUDIO）")
            return
        }
        requestFocus()
        amps.clear()
        _state.value = _state.value.copy(
            status = AsrStatus.CONNECTING, isAvailable = true, errorMessage = "",
            transcript = "", amplitudes = emptyList(), voiceTurnEnded = false,
        )
        running = true
        worker = Thread {
            val sr = 16000
            val minBuf = AudioRecord.getMinBufferSize(sr, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
            val bufSize = maxOf(minBuf, sr)              // 0.5s @16k mono
            val rec = try {
                AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, sr, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, bufSize)
            } catch (e: Exception) {
                fail("开麦克风失败：${e.message}"); return@Thread
            }
            if (rec.state != AudioRecord.STATE_INITIALIZED) { rec.release(); fail("麦克风初始化失败"); return@Thread }
            record = rec
            _state.value = _state.value.copy(status = AsrStatus.LISTENING)
            val out = ByteArrayOutputStream()
            val buf = ByteArray(bufSize)
            try {
                rec.startRecording()
                while (running) {
                    val n = rec.read(buf, 0, buf.size)
                    if (n > 0) { out.write(buf, 0, n); pushAmp(rms(buf, n)) }
                }
                rec.stop()
            } catch (e: Exception) {
                Log.w(TAG, "录音异常：${e.message}")
            } finally {
                runCatching { rec.release() }
                record = null
            }
            _state.value = _state.value.copy(status = AsrStatus.STOPPING)
            val text = transcribe(out.toByteArray(), sr)
            _state.value = _state.value.copy(status = AsrStatus.IDLE, transcript = text, voiceTurnEnded = true)
            onTranscriptChange(text)
            abandonFocus()
        }.also { it.isDaemon = true; it.start() }
    }

    private fun transcribe(pcm: ByteArray, sr: Int): String {
        if (pcm.isEmpty()) return ""
        return try {
            val wav = Wav.encodePcm16(pcm, sr, 1)
            val body = MultipartBody.Builder().setType(MultipartBody.FORM)
                .addFormDataPart("model", model)
                .addFormDataPart(
                    "file", "asr.wav",
                    wav.toRequestBody("audio/wav".toMediaType()),
                )
                .build()
            val url = base.trimEnd('/') + "/audio/transcriptions"
            val req = Request.Builder().url(url)
                .apply { if (key.isNotBlank()) addHeader("Authorization", "Bearer $key") }  // ★ 2026-10-11：key 空时不发（空 Bearer 会让服务器报"格式错"，实际是没给 key）
                .post(body).build()
            client.newCall(req).execute().use { r ->
                val s = r.body?.string() ?: ""
                if (!r.isSuccessful) { fail("云端识别失败 HTTP ${r.code}：${s.take(200)}"); return "" }
                JSONObject(s).optString("text")
            }
        } catch (e: Exception) {
            fail("云端识别异常：${e.message}")
            ""
        }
    }

    override fun stop() {
        if (!running) return
        running = false
        _state.value = _state.value.copy(status = AsrStatus.STOPPING)
    }

    override fun dispose() {
        running = false
        runCatching { record?.stop() }
        abandonFocus()
    }

    private fun fail(msg: String) { _state.value = _state.value.copy(status = AsrStatus.ERROR, errorMessage = msg) }

    private fun pushAmp(v: Float) {
        amps.addLast(v); while (amps.size > 32) amps.removeFirst()
        _state.value = _state.value.copy(amplitudes = amps.toList())
    }

    private fun rms(buf: ByteArray, n: Int): Float {
        var sum = 0.0
        var i = 0
        while (i + 1 < n) {
            val s = ((buf[i + 1].toInt() shl 8) or (buf[i].toInt() and 0xff)).toShort().toInt()
            sum += (s.toDouble() / 32768.0) * (s.toDouble() / 32768.0)
            i += 2
        }
        val r = kotlin.math.sqrt(sum / maxOf(1, n / 2))
        return (r * 3.0).coerceIn(0.0, 1.0).toFloat()
    }

    private fun requestFocus() {
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val attrs = AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)
                .setAudioAttributes(attrs).setOnAudioFocusChangeListener { }.build()
            focus = req; am.requestAudioFocus(req)
        }
    }

    private fun abandonFocus() {
        runCatching {
            val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            focus?.let { am.abandonAudioFocusRequest(it) }
        }
        focus = null
    }

    companion object { private const val TAG = "NephariAsr" }
}
