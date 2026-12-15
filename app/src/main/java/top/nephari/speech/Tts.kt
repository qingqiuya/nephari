package top.nephari.speech

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import android.util.Log
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.Prefs
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.Base64
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.abs

/**
 * TTS 抽象 —— **与云端同一接口**（口径 §2、§3.2）
 *
 *   `Provider → Flow<AudioChunk>`：
 *     · 系统兜底 = `TextToSpeech.synthesizeToFile`（出 WAV ⇒ 包成同一个 `AudioChunk` 流）✓
 *     · 云端槽位 = **多家**（r198：MiMo / OpenAI / Gemini / MiniMax）—— 留空即不用它 ✓
 *     · 两者**同形** ⇒ 上层（队列 / 播放 / 语音条）不知道谁在干活 ✓
 *
 * ★★ r198（乙-7）改用**统一字段**（家 · baseUrl · apiKey · model · voice ＋speed）＋
 *   **一个 `when` 分发到各家的请求形状**（`MultiTtsProvider`）—— 见 `TtsVendors.kt` 的家清单。
 *   ✗ 不是「每家一个 data class」；✗ 不在 UI 里分支。加一家 = ①家清单一行 ②`when` 一支 ③设置页自动出现。
 */

/** 一段音频（归一成 16bit PCM + 采样率 + 声道） */
data class AudioChunk(val pcm: ByteArray, val sampleRate: Int, val channels: Int)

interface TtsProvider {
    val label: String
    fun generateSpeech(text: String): Flow<AudioChunk>
}

// =====================================================================================
// ① 系统兜底 —— TextToSpeech.synthesizeToFile（引擎 / 语言 / 音色 / 语速 / 音调都可调）
// =====================================================================================
class SystemTtsProvider private constructor(private val ctx: Context) : TtsProvider {

    override val label = "系统 TTS"

    private var tts: TextToSpeech? = null
    private val files = ConcurrentHashMap<String, File>()
    private val done = ConcurrentHashMap<String, CompletableDeferred<Unit>>()
    private val uid = AtomicInteger(0)

    @Volatile private var init = CompletableDeferred<Boolean>()
    @Volatile private var engineUsed = ""
    @Volatile private var langOk = false
    @Volatile private var wantVoice = ""
    @Volatile private var rate = 1.0f
    @Volatile private var pitch = 1.0f

    init { spawn(null) }

    /** 起一个 TTS 实例（engine 空 = 用系统默认引擎）；每次调用刷新 [init] */
    private fun spawn(engine: String?) {
        val d = CompletableDeferred<Boolean>()
        init = d
        Handler(Looper.getMainLooper()).post {
            try {
                runCatching { tts?.shutdown() }
                val t = TextToSpeech(ctx, { status ->
                    if (status == TextToSpeech.SUCCESS) {
                        val r = tts?.setLanguage(Locale.CHINA) ?: TextToSpeech.LANG_NOT_SUPPORTED
                        langOk = r != TextToSpeech.LANG_MISSING_DATA && r != TextToSpeech.LANG_NOT_SUPPORTED
                        if (!langOk) {
                            // 退回默认语言（可能不是中文，但至少能出声）
                            runCatching { tts?.setLanguage(Locale.getDefault()) }
                            langOk = true
                        }
                        tts?.setOnUtteranceProgressListener(listener)
                        runCatching { tts?.setSpeechRate(rate) }
                        runCatching { tts?.setPitch(pitch) }
                        d.complete(true)
                    } else {
                        d.complete(false)
                    }
                }, engine?.takeIf { it.isNotBlank() })
                tts = t
                engineUsed = engine.orEmpty()
            } catch (e: Exception) {
                Log.w(TAG, "系统 TTS 初始化异常：${e.message}")
                d.complete(false)
            }
        }
    }

    private val listener = object : UtteranceProgressListener() {
        override fun onStart(utteranceId: String?) {}
        override fun onDone(utteranceId: String?) { utteranceId?.let { done.remove(it)?.complete(Unit) } }
        @Deprecated("Deprecated in Java")
        override fun onError(utteranceId: String?) { utteranceId?.let { done.remove(it)?.completeExceptionally(IllegalStateException("系统 TTS 合成出错")) } }
        override fun onError(utteranceId: String?, errorCode: Int) {
            utteranceId?.let { done.remove(it)?.completeExceptionally(IllegalStateException("系统 TTS 合成出错（code=$errorCode）")) }
        }
    }

    /** 初始化结论（挂起等一次；超时 ⇒ false） */
    suspend fun ready(): Boolean {
        val d = init
        return withTimeoutOrNull(8_000) { d.await() } ?: false
    }

    /** ★ 应用设置页那几格（引擎变了就重起；音色/语速/音调下次合成生效） */
    suspend fun applyConfig(engine: String, voice: String, rate: Float, pitch: Float) {
        this.rate = rate.coerceIn(0.2f, 3f)
        this.pitch = pitch.coerceIn(0.2f, 3f)
        this.wantVoice = voice.trim()
        val e = engine.trim()
        if (e != engineUsed) {
            spawn(e.ifBlank { null })
            ready()
        }
        withContext(Dispatchers.Main) {
            runCatching { tts?.setSpeechRate(this@SystemTtsProvider.rate) }
            runCatching { tts?.setPitch(this@SystemTtsProvider.pitch) }
            applyVoiceOnMain()
        }
    }

    /** 按（手填 / 拉到的）音色名给系统引擎挑一个 [TextToSpeech.Voice]（找不到就保持默认 ⇒ 不报错） */
    private fun applyVoiceOnMain() {
        val t = tts ?: return
        val want = wantVoice
        if (want.isBlank()) return
        val v = runCatching {
            val all = t.voices ?: return@runCatching null
            all.firstOrNull { it.name == want } ?: all.firstOrNull { it.name?.endsWith(want) == true }
        }.getOrNull()
        if (v != null) runCatching { t.setVoice(v) }
    }

    /** ★ 音色清单（`getVoices()` 拉）—— 名称即 `voice_name`，可手填 */
    suspend fun voiceNames(): List<String> = withContext(Dispatchers.Main) {
        if (!ready()) return@withContext emptyList()
        runCatching {
            tts?.voices?.mapNotNull { v -> v.name?.takeIf { it.isNotBlank() } }?.distinct()?.sorted() ?: emptyList()
        }.getOrDefault(emptyList())
    }

    /** ★ 引擎清单（`getEngines()` 拉） */
    suspend fun engineNames(): List<String> = withContext(Dispatchers.Main) {
        if (!ready()) return@withContext emptyList()
        runCatching {
            tts?.engines?.mapNotNull { e -> e.name?.takeIf { it.isNotBlank() } }?.distinct()?.sorted() ?: emptyList()
        }.getOrDefault(emptyList())
    }

    override fun generateSpeech(text: String): Flow<AudioChunk> = flow {
        if (!ready()) throw IllegalStateException("系统 TTS 不可用（引擎没装 / 初始化失败）—— ★ 能力位如实")
        val t = tts ?: throw IllegalStateException("系统 TTS 未初始化")
        if (!langOk) throw IllegalStateException("系统 TTS 没有可用语音数据")
        val id = "nephari_tts_" + uid.incrementAndGet()
        val f = File(ctx.cacheDir, "$id.wav")
        val d = CompletableDeferred<Unit>()
        done[id] = d
        files[id] = f
        runCatching { t.setSpeechRate(rate) }
        runCatching { t.setPitch(pitch) }
        val r = t.synthesizeToFile(text, null, f, id)
        if (r != TextToSpeech.SUCCESS) {
            done.remove(id); files.remove(id)
            throw IllegalStateException("系统 TTS 合成请求失败（code=$r）")
        }
        withTimeoutOrNull(60_000) { d.await() }
            ?: run { done.remove(id); files.remove(id); throw IllegalStateException("系统 TTS 合成超时") }
        done.remove(id)
        val bytes = runCatching { f.readBytes() }.getOrDefault(ByteArray(0))
        files.remove(id); runCatching { f.delete() }
        val p = Wav.parse(bytes) ?: throw IllegalStateException("系统 TTS 输出格式认不出来（不是 16bit PCM WAV）")
        emit(AudioChunk(p.first, p.second, p.third))
    }.flowOn(Dispatchers.IO)

    companion object {
        private const val TAG = "NephariTts"
        @Volatile private var inst: SystemTtsProvider? = null
        fun of(ctx: Context): SystemTtsProvider =
            inst ?: synchronized(this) { inst ?: SystemTtsProvider(ctx.applicationContext).also { inst = it } }
    }
}

// =====================================================================================
// ② 云端槽位 —— **多家**（统一字段 + 一个 when 分发；内部按家改请求形状）
// =====================================================================================
class CloudTtsProvider(
    private val ctx: Context,
    private val vendor: TtsVendor,
    private val base: String,
    private val key: String,
    private val model: String,
    private val voice: String,
    private val speed: Float,
) : TtsProvider {

    override val label: String = vendor.short + "（$model）"

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS).readTimeout(120, TimeUnit.SECONDS).build()

    private data class Raw(val bytes: ByteArray, val rate: Int, val channels: Int)

    override fun generateSpeech(text: String): Flow<AudioChunk> = flow {
        // ★ 一个 when 分发（TTSManager）—— 加一家只加一支
        val raw = when (vendor) {
            TtsVendor.MIMO -> mimoBase(text)
            TtsVendor.OPENAI -> openai(text)
            TtsVendor.GEMINI -> gemini(text)
            TtsVendor.MINIMAX -> minimax(text)
            TtsVendor.DASHSCOPE -> {
                // ★★ 2026-10-17：百炼 qwen3-tts-flash（返回 wav；音色/语速在这里收口）
                val bytes = DashScope.tts(text, voice = voice.ifBlank { "Cherry" }, model = model)
                Raw(bytes, 0, 0)
            }
            TtsVendor.SYSTEM -> throw IllegalStateException("系统 TTS 不走云端分支")
        }
        val norm = AudioSniff.normalize(ctx, raw.bytes, raw.rate, raw.channels)
            ?: throw IllegalStateException("${vendor.short} 返回的音频认不出来（既不是 WAV / MP3，也不像 PCM）")
        emit(AudioChunk(norm.first, norm.second, norm.third))
    }.flowOn(Dispatchers.IO)

    // ---------------- 各家请求形状（字段名都在这里收口）----------------

    /**
     * ★ MiMo **基础版**：走 `/chat/completions`（跟本机 `scripts/mimo_tts.py` 同形）。
     *   ★ 实测口径（作者 09-27 15:55 真 key 打样）：`messages` **必须含 assistant 角色**，
     *     只给 user ⇒ 400 `messages must contain an assistant role for TTS model`。
     *   ⇒ 这里用 `[{role:assistant, content:<文本>}]` ⇒ HTTP 200，音频在 `choices[0].message.audio.data`（base64，RIFF WAV）。
     */
    private fun mimoBase(text: String): Raw {
        val body = JSONObject()
            .put("model", model)
            .put("messages", JSONArray().put(
                JSONObject().put("role", "assistant").put("content", text)
            ))
            .put("audio", JSONObject().put("format", "wav").put("voice", voice))
            .put("stream", false)
        return mimoPost(body, "audio.voice")
    }

    /** MiMo 家共用的 POST＋响应解析（音频都在 `choices[0].message.audio.data`） */
    private fun mimoPost(body: JSONObject, how: String): Raw {
        val req = Request.Builder()
            .url(base.trimEnd('/') + "/chat/completions")
            .apply { if (key.isNotBlank()) { addHeader("Authorization", "Bearer $key"); addHeader("api-key", key) } }  // ★ 2026-10-11：key 空时不发（空 Bearer 会让服务器报"格式错"，实际是没给 key）

            .post(body.toString().toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { r ->
            val raw = r.body?.bytes() ?: ByteArray(0)
            if (!r.isSuccessful) throw IllegalStateException("${vendor.short} 失败 HTTP ${r.code}：${String(raw).take(200)}")
            val jo = runCatching { JSONObject(String(raw)) }.getOrNull()
            val b64 = jo?.optJSONArray("choices")?.optJSONObject(0)
                ?.optJSONObject("message")?.optJSONObject("audio")?.optString("data").orEmpty()
            if (b64.isBlank())
                throw IllegalStateException("${vendor.short} 没返回音频（choices[0].message.audio.data 为空；$how）：${String(raw).take(240)}")
            return Raw(Base64.getDecoder().decode(b64), 24000, 1)
        }
    }

    /** OpenAI 兼容 `/audio/speech` */
    private fun openai(text: String): Raw {
        val body = JSONObject()
            .put("model", model).put("input", text).put("voice", voice)
            .put("response_format", "wav")
            .put("speed", speed.toDouble())
        val req = Request.Builder()
            .url(base.trimEnd('/') + "/audio/speech")
            .apply { if (key.isNotBlank()) addHeader("Authorization", "Bearer $key") }  // ★ 2026-10-11：key 空时不发（空 Bearer 会让服务器报"格式错"，实际是没给 key）
            .post(body.toString().toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { r ->
            val raw = r.body?.bytes() ?: ByteArray(0)
            if (!r.isSuccessful) throw IllegalStateException("OpenAI 失败 HTTP ${r.code}：${String(raw).take(200)}")
            return Raw(raw, 24000, 1)
        }
    }

    /** Gemini 原生 generateContent（voiceName） */
    private fun gemini(text: String): Raw {
        val body = JSONObject()
            .put("contents", JSONArray().put(
                JSONObject().put("parts", JSONArray().put(JSONObject().put("text", text)))
            ))
            .put("generationConfig", JSONObject()
                .put("responseModalities", JSONArray().put("AUDIO"))
                .put("speechConfig", JSONObject().put("voiceConfig",
                    JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", voice)))))
            .put("model", model)
        val req = Request.Builder()
            .url(base.trimEnd('/') + "/models/" + model + ":generateContent")
            .addHeader("x-goog-api-key", key)
            .post(body.toString().toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { r ->
            val raw = r.body?.bytes() ?: ByteArray(0)
            if (!r.isSuccessful) throw IllegalStateException("Gemini 失败 HTTP ${r.code}：${String(raw).take(200)}")
            val jo = runCatching { JSONObject(String(raw)) }.getOrNull()
            val inline = jo?.optJSONArray("candidates")?.optJSONObject(0)
                ?.optJSONObject("content")?.optJSONArray("parts")?.optJSONObject(0)?.optJSONObject("inlineData")
            val b64 = inline?.optString("data").orEmpty()
            if (b64.isBlank()) throw IllegalStateException("Gemini 没返回音频：${String(raw).take(240)}")
            return Raw(Base64.getDecoder().decode(b64), AudioSniff.rateFromMime(inline?.optString("mimeType"), 24000), 1)
        }
    }

    /** MiniMax `/t2a_v2`：output_format=hex ⇒ 返回 hex（MP3） */
    private fun minimax(text: String): Raw {
        val body = JSONObject()
            .put("model", model)
            .put("text", text)
            .put("stream", false)
            .put("output_format", "hex")
            .put("voice_setting", JSONObject().put("voice_id", voice).put("speed", speed.toDouble()))
            .put("audio_setting", JSONObject()
                .put("sample_rate", 32000).put("bitrate", 128000).put("format", "mp3").put("channel", 1))
        val req = Request.Builder()
            .url(base.trimEnd('/') + "/t2a_v2")
            .apply { if (key.isNotBlank()) addHeader("Authorization", "Bearer $key") }  // ★ 2026-10-11：key 空时不发（空 Bearer 会让服务器报"格式错"，实际是没给 key）
            .post(body.toString().toRequestBody(JSON))
            .build()
        client.newCall(req).execute().use { r ->
            val raw = r.body?.bytes() ?: ByteArray(0)
            if (!r.isSuccessful) throw IllegalStateException("MiniMax 失败 HTTP ${r.code}：${String(raw).take(200)}")
            val jo = runCatching { JSONObject(String(raw)) }.getOrNull()
            val hex = jo?.optJSONObject("data")?.optString("audio").orEmpty()
            if (hex.isBlank()) {
                val msg = jo?.optJSONObject("base_resp")?.optString("status_msg").orEmpty()
                throw IllegalStateException("MiniMax 没返回音频${if (msg.isNotBlank()) "（$msg）" else ""}：${String(raw).take(240)}")
            }
            return Raw(hexToBytes(hex), 32000, 1)
        }
    }

    private fun hexToBytes(hex: String): ByteArray {
        val clean = hex.replace("\\s+".toRegex(), "")
        val n = clean.length
        if (n % 2 != 0) throw IllegalArgumentException("hex 长度不是偶数（${n}）")
        val out = ByteArray(n / 2)
        for (i in 0 until n step 2) out[i / 2] = clean.substring(i, i + 2).toInt(16).toByte()
        return out
    }

    private val JSON = "application/json".toMediaType()
}

// =====================================================================================
// 选路（★ 留空 / 失败 ⇒ 回落系统兜底）
// =====================================================================================
object TtsRouter {

    fun describe(ctx: Context): String {
        val v = TtsCatalog.of(Prefs.ttsVendorId)
        if (v == TtsVendor.SYSTEM) return "系统 TTS（TextToSpeech）"
        return "云端 TTS：${v.short}｜${Prefs.ttsModel(v.id)}｜${Prefs.ttsVoice(v.id)}"
    }

    /** ★ 能力位**如实**：系统引擎到底能不能用 */
    suspend fun availabilityText(ctx: Context): String =
        if (available(ctx)) "可用 ✓" else "不可用 ✗（引擎缺失 / 初始化失败）"

    /** 这台机器**现在**能不能出声（配了云端 ＋ key ⇒ 真；否则问系统引擎） */
    suspend fun available(ctx: Context): Boolean {
        val v = TtsCatalog.of(Prefs.ttsVendorId)
        if (v != TtsVendor.SYSTEM && cloudReady(v)) return true
        return SystemTtsProvider.of(ctx).ready()
    }

    /**
     * 合成器：
     *   · 配了云端（家 ≠ 系统 ＋ key 在）⇒ 云端
     *   · 否则（留空 / 缺 key）⇒ 系统兜底；系统也不可用 ⇒ null（**如实**）
     */
    suspend fun resolve(ctx: Context): TtsProvider? {
        val v = TtsCatalog.of(Prefs.ttsVendorId)
        if (v != TtsVendor.SYSTEM && cloudReady(v)) {
            val base = Prefs.ttsBase(v.id)
            val model = Prefs.ttsModel(v.id)
            if (base.isNotBlank() && model.isNotBlank()) {
                return CloudTtsProvider(ctx, v, base, Prefs.ttsKey(v.id), model, Prefs.ttsVoice(v.id), Prefs.ttsSpeed(v.id))
            }
        }
        val sys = SystemTtsProvider.of(ctx)
        if (sys.ready()) {
            runCatching { sys.applyConfig(Prefs.ttsSystemEngine, Prefs.ttsSystemVoice, Prefs.ttsSystemRate, Prefs.ttsSystemPitch) }
            return sys
        }
        return null
    }

    /** 云端这家「现在算配好没有」（缺 key ⇒ 不算） */
    fun cloudReady(v: TtsVendor): Boolean = !v.needsKey || Prefs.ttsKey(v.id).isNotBlank()
}

// =====================================================================================
// 队列播放 + 状态（语音条就靠它）
// =====================================================================================
/**
 * 三件套（口径 §3.4）：**分块（按标点切）＋ 队列播放（边合成边播）＋ 后台播**。
 *
 * 播放用 `AudioTrack`（MODE_STREAM）—— 合成一块写一块 ⇒ 真「边合成边播」；
 * 暂停/继续 / 只允许一条在播 / 缓存，都在这里收口（上层只管调 [toggle]）。
 * ★ 不起通知、不弹浮层（口径 §4）—— 播放跟着进程走（切后台继续播）。
 * ★★ r198：**云端合成失败 ⇒ 自动回落系统兜底**（口径「留空 / 失败 ⇒ 回落系统」）。
 */
object TtsManager {

    data class Speech(
        val pcm: ByteArray,
        val sampleRate: Int,
        val channels: Int,
        val durationMs: Long,
        val bars: List<Float>,
        /** 合成它的那个 provider（缓存重播时显示用） */
        val label: String = "",
    ) {
        override fun equals(other: Any?): Boolean = this === other
        override fun hashCode(): Int = System.identityHashCode(this)
    }

    data class UiState(
        val key: String? = null,
        val preparing: Boolean = false,
        val playing: Boolean = false,
        val positionMs: Long = 0L,
        val durationMs: Long = 0L,
        val error: String = "",
        val provider: String = "",
    )

    private val _ui = MutableStateFlow(UiState())
    val ui: StateFlow<UiState> = _ui.asStateFlow()

    private val cache = ConcurrentHashMap<String, Speech>()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var job: Job? = null
    private var tick: Job? = null

    /** ★★ r223（乙-33）：波形柱子数（更密）＋ 两条计数（验收取证：真 RMS 只算一次/条） */
    private const val BAR_N = 40
    private val realBarsCount = AtomicInteger(0)
    private val pseudoBarsCount = AtomicInteger(0)

    @Volatile private var track: AudioTrack? = null
    @Volatile private var paused = false
    @Volatile private var curRate = 22050
    @Volatile private var curDuration = 0L
    @Volatile private var playStartedAt = 0L
    /** ★★ r201：播放「代数」—— 每次 stop/换一条都 +1；等待播放结束的循环靠它**尽快退出**（打断/退出不拖） */
    @Volatile private var gen = 0

    fun isCached(key: String): Boolean = cache.containsKey(key)
    fun durationOf(key: String): Long = cache[key]?.durationMs ?: 0L

    /** ★★ r223：这条消息的波形是不是**真 RMS**（合成过才是）—— UI 据此决定要不要如实标「示意」 */
    fun barsIsReal(key: String): Boolean = cache.containsKey(key)

    /** 波形：合成过就用**真 RMS**；没合成 ⇒ 按文本算一条**稳定**的静态波形（不抖，★ 如实标「示意」） */
    fun barsOf(key: String, text: String): List<Float> {
        cache[key]?.let { return it.bars }
        pseudoBarsCount.incrementAndGet()
        return pseudoBars(text)
    }

    /** ★ 波形统计（验收取证用）：真 RMS 只算一次/条；pseudo 与 UI 重组同阶（O($BAR_N) 很轻） */
    fun barStats(): String =
        "real=${realBarsCount.get()} pseudo=${pseudoBarsCount.get()} cached=${cache.size} barN=$BAR_N"

    /** ★ r223：这条波形是不是「还没合成 ⇒ 静态示意」（UI 用来决定标不标「示意」） */
    fun barsArePseudo(key: String): Boolean = !cache.containsKey(key)

    /** 点一下播 / 再点暂停（只允许一条在播 —— 点新的停旧的） */
    fun toggle(ctx: Context, key: String, text: String) {
        val u = _ui.value
        if (u.key == key && u.playing) { pause(); return }
        if (u.key == key && !u.playing && track != null && !u.preparing) { resume(); return }
        play(ctx, key, text, autoPlay = true)
    }

    fun play(ctx: Context, key: String, text: String, autoPlay: Boolean = true) {
        stopInternal()
        val appCtx = ctx.applicationContext
        val g = gen
        job = scope.launch {
            try {
                // ★ 缓存优先：同一条消息二次点播**不重新合成**（口径要求）
                val hit = cache[key]
                if (hit != null) playFromSpeech(key, hit, autoPlay, g) else synthAndPlay(appCtx, key, text, autoPlay, g)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                _ui.value = UiState(key = key, error = e.message ?: "TTS 失败")
                Log.w("NephariTts", "TTS 失败：${e.message}")
            }
        }
    }

    /**
     * ★★ r201（乙-10 语音会话）：**播完才返回**（含缓存直出）。
     *   · 给「说 → 播完 → 回到听」这条闭环用；
     *   · 被 [stop] / 被打断（换了 gen）⇒ 尽快返回；
     *   · 合成/播放失败 ⇒ 抛异常（上层如实报，不吞）。
     */
    suspend fun playBlocking(ctx: Context, key: String, text: String): Speech? {
        stopInternal()
        val g = gen
        val appCtx = ctx.applicationContext
        val hit = cache[key]
        return if (hit != null) {
            playFromSpeech(key, hit, true, g)
            hit
        } else {
            synthAndPlay(appCtx, key, text, true, g)
        }
    }

    /** ★ 缓存直出（**不重新合成**）—— 口径「同一条消息二次点播不重新合成」 */
    private suspend fun playFromSpeech(key: String, sp: Speech, autoPlay: Boolean, g: Int) {
        _ui.value = UiState(key = key, durationMs = sp.durationMs, provider = sp.label)
        curRate = sp.sampleRate; curDuration = sp.durationMs
        if (!autoPlay) return
        val trk = buildTrack(sp.sampleRate, sp.channels)
        track = trk; paused = false
        trk.play()
        startTick()
        withContext(Dispatchers.IO) { runCatching { trk.write(sp.pcm, 0, sp.pcm.size) } }
        waitDrain(trk, sp.durationMs, g)
        if (gen != g) return
        _ui.value = UiState(key = key, durationMs = sp.durationMs, provider = sp.label)
        tick?.cancel(); tick = null
        runCatching { trk.stop(); trk.release() }
        track = null
    }

    fun pause() {
        paused = true
        runCatching { track?.pause() }
        _ui.value = _ui.value.copy(playing = false)
    }

    fun resume() {
        paused = false
        runCatching { track?.play() }
        _ui.value = _ui.value.copy(playing = true)
    }

    fun stop() {
        stopInternal()
        // ★ r201：停下就把“在播”清掉（不然停完界面还显示在说）
        _ui.value = _ui.value.copy(playing = false, preparing = false)
    }

    private fun stopInternal() {
        gen++
        job?.cancel(); job = null
        tick?.cancel(); tick = null
        runCatching { track?.pause(); track?.flush(); track?.release() }
        track = null
        paused = false
    }

    // ==================== ★★ r223（乙-33）：可拖拽 seek ====================

    /**
     * 时间轴定位三段式（波形上拖动改播放位置）：
     *   · [scrubBegin] 拖动开始 —— ★ **暂挂播放**（只 pause、不解构 ⇒ 不卡不抖）
     *   · [scrubTo]    拖动中 —— ★ **只改预览位置**（UI 跟手），✗ 不碰音频
     *   · [endScrub]   松手 —— 真跳：从落点续播；★ 拖到末尾 ⇒ 停住（可重播）
     */
    private val scrubbing = AtomicBoolean(false)

    fun scrubBegin() {
        if (!scrubbing.compareAndSet(false, true)) return
        if (_ui.value.playing) {
            paused = true
            runCatching { track?.pause() }
            _ui.value = _ui.value.copy(playing = false)
        }
    }

    fun scrubTo(ctx: Context, key: String, ms: Long) {
        val dur = durationOf(key)
        val t = if (dur > 0) ms.coerceIn(0L, dur) else ms.coerceAtLeast(0L)
        _ui.value = _ui.value.copy(key = key, positionMs = t, playing = false)
    }

    fun endScrub(ctx: Context, key: String, ms: Long) {
        scrubbing.set(false)
        seekTo(ctx, key, ms, play = true)
    }

    /** ★ 真跳：从 [ms] 续播（[play]=false ⇒ 只定位不发声）。★ 没合成过 ⇒ 无处可跳（如实，不假装跳了） */
    fun seekTo(ctx: Context, key: String, ms: Long, play: Boolean = true) {
        val sp = cache[key] ?: return
        val target = ms.coerceIn(0L, sp.durationMs)
        stopInternal()
        // ★ 拖到末尾 / 只定位 ⇒ 停在目标位（末尾 ⇒ 下次点播放从头重播）
        if (!play || target >= sp.durationMs) {
            _ui.value = UiState(key = key, durationMs = sp.durationMs, positionMs = target, provider = sp.label)
            return
        }
        val appCtx = ctx.applicationContext
        val g = gen
        job = scope.launch {
            try { playFrom(appCtx, key, sp, target, g) }
            catch (e: kotlinx.coroutines.CancellationException) { throw e }
            catch (e: Exception) {
                _ui.value = UiState(key = key, error = e.message ?: "TTS 失败")
                Log.w("NephariTts", "TTS seek 失败：${e.message}")
            }
        }
    }

    /** ★★ r223：从 [startMs] 播这条**已缓存**的音频（重开 track ＋ 从对应字节偏移续写） */
    private suspend fun playFrom(ctx: Context, key: String, sp: Speech, startMs: Long, g: Int) {
        _ui.value = UiState(key = key, durationMs = sp.durationMs, positionMs = startMs, provider = sp.label)
        curRate = sp.sampleRate; curDuration = sp.durationMs
        val trk = buildTrack(sp.sampleRate, sp.channels)
        track = trk; paused = false
        val frameBytes = 2 * maxOf(1, sp.channels)
        var off = ((startMs / 1000.0) * sp.sampleRate).toLong().toInt() * frameBytes
        off = off.coerceIn(0, sp.pcm.size); off -= off % frameBytes
        trk.play()
        startTick(startMs)
        withContext(Dispatchers.IO) { runCatching { trk.write(sp.pcm, off, sp.pcm.size - off) } }
        waitDrain(trk, sp.durationMs - startMs, g)
        if (gen != g) return
        _ui.value = UiState(key = key, durationMs = sp.durationMs, provider = sp.label)
        tick?.cancel(); tick = null
        runCatching { trk.stop(); trk.release() }
        track = null
    }

    /**
     * ★★ r198：合成 + 播放。**云端失败 ⇒ 回落系统兜底**（口径「失败 ⇒ 回落系统」）；
     *    回落也失败 ⇒ 两条失败都如实报出来（不吞）。
     *    只在**还没写进任何音频**时回落（写到一半失败 = 已出声，不重头来过）。
     */
    private suspend fun synthAndPlay(ctx: Context, key: String, text: String, autoPlay: Boolean, g: Int): Speech {
        val primary = TtsRouter.resolve(ctx)
            ?: throw IllegalStateException("本机没有可用的系统 TTS 引擎，也没配云端 TTS —— ★ 能力位如实")
        if (text.isBlank()) throw IllegalStateException("没内容可读")
        _ui.value = UiState(key = key, preparing = true, provider = primary.label)

        var label = primary.label
        var result: Triple<ByteArray, Int, Int>
        try {
            result = synthToStream(ctx, key, text, primary, label, autoPlay)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            // ★ 被打断/主动停止（gen 变了）⇒ 如实当取消，**绝不回落重来**（否则打断后又会出声）
            if (gen != g) throw kotlinx.coroutines.CancellationException("已停止/被打断")
            // 云端失败 ⇒ 回落系统（写了一半就不回落；那时 track 已建）
            val canFallback = primary !is SystemTtsProvider && track == null
            if (!canFallback) throw e
            val sys = SystemTtsProvider.of(ctx)
            if (!sys.ready()) throw e
            runCatching { sys.applyConfig(Prefs.ttsSystemEngine, Prefs.ttsSystemVoice, Prefs.ttsSystemRate, Prefs.ttsSystemPitch) }
            label = "系统 TTS（云端失败已回落：${(e.message ?: "").take(60)}）"
            _ui.value = UiState(key = key, preparing = true, provider = label)
            result = synthToStream(ctx, key, text, sys, label, autoPlay)
        }

        val (pcm, sr, ch) = result
        if (pcm.isEmpty()) throw IllegalStateException("合成结果是空音频（引擎没出声）")
        val speech = Speech(pcm, sr, ch, Wav.durationMs(pcm.size, sr, ch), computeBars(pcm, sr, ch), label)
        cache[key] = speech
        curRate = sr
        curDuration = speech.durationMs

        val finalTrack = track
        if (autoPlay && finalTrack != null) {
            waitDrain(finalTrack, speech.durationMs, g)
            if (gen != g) return speech
            _ui.value = UiState(key = key, durationMs = speech.durationMs, provider = label)
        } else {
            _ui.value = UiState(key = key, durationMs = speech.durationMs, provider = label)
        }
        tick?.cancel(); tick = null
        finalTrack?.let { runCatching { it.stop(); it.release() } }
        track = null
        return speech
    }

    /** 把 provider 的分块合成结果**边合成边写进 AudioTrack**，返回整段 PCM */
    private suspend fun synthToStream(
        ctx: Context, key: String, text: String,
        provider: TtsProvider, label: String, autoPlay: Boolean,
    ): Triple<ByteArray, Int, Int> {
        val chunks = TextChunker.chunk(text)
        val all = ByteArrayOutputStream()
        var sr = 0
        var ch = 1
        var trk: AudioTrack? = null
        for (c in chunks) {
            provider.generateSpeech(c).collect { chunk ->
                var t2 = trk
                if (t2 == null) {
                    sr = chunk.sampleRate; ch = chunk.channels
                    t2 = buildTrack(sr, ch)
                    trk = t2
                    track = t2
                    curRate = sr
                    if (autoPlay) { t2.play(); paused = false }
                    startTick()
                }
                if (chunk.pcm.isNotEmpty()) {
                    t2.write(chunk.pcm, 0, chunk.pcm.size)
                    all.write(chunk.pcm)
                }
                curDuration = Wav.durationMs(all.size(), sr, ch)
                _ui.value = _ui.value.copy(
                    preparing = false, playing = autoPlay && !paused,
                    durationMs = curDuration, provider = label,
                )
            }
        }
        return Triple(all.toByteArray(), sr, ch)
    }

    private fun startTick(baselineMs: Long = 0L) {
        if (tick != null) return
        // ★ r223：可带起点（seek 后进度 = 墙钟 − playStartedAt ⇒ 从 baselineMs 起算）
        playStartedAt = System.currentTimeMillis() - baselineMs
        tick = scope.launch {
            while (true) {
                delay(80)
                val t = track ?: break
                if (paused) continue
                // ★ r201：进度用**墙钟**算（`playbackHeadPosition` 在这里会一次性跳到底，不可信）
                val pos = (System.currentTimeMillis() - playStartedAt).coerceAtMost(curDuration)
                _ui.value = _ui.value.copy(positionMs = pos, playing = true)
                if (curDuration > 0 && pos >= curDuration) break
            }
        }
    }

    /** ★ r201：等这段放完 —— 用**墙钟**（音频是实时播的，总时长就是它的时长） */
    private suspend fun waitDrain(trk: AudioTrack, totalMs: Long, g: Int) {
        val start = System.currentTimeMillis()
        while (true) {
            delay(100)
            if (gen != g) break                        // 被打断/停止/换条 ⇒ 尽快退出
            if (paused) { continue }
            val elapsed = System.currentTimeMillis() - start
            if (elapsed >= totalMs) break
            if (elapsed > totalMs + 20_000) break
        }
    }

    private fun buildTrack(sampleRate: Int, channels: Int): AudioTrack {
        val channelMask = if (channels >= 2) AudioFormat.CHANNEL_OUT_STEREO else AudioFormat.CHANNEL_OUT_MONO
        val fmt = AudioFormat.Builder()
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
            .setSampleRate(sampleRate)
            .setChannelMask(channelMask)
            .build()
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, channelMask, AudioFormat.ENCODING_PCM_16BIT)
        val buf = maxOf(minBuf, sampleRate * channels * 2 / 2)   // ~0.5s
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build()
        return AudioTrack.Builder()
            .setAudioAttributes(attrs)
            .setAudioFormat(fmt)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(buf)
            .build()
    }

    /** 真 RMS 波形（★ r223：N=40 段更密 ＋ 3 点平滑 ⇒ 更圆润；归一化到 0..1） */
    private fun computeBars(pcm: ByteArray, sampleRate: Int, channels: Int): List<Float> {
        realBarsCount.incrementAndGet()
        val n = BAR_N
        val frameBytes = 2 * maxOf(1, channels)
        val frames = pcm.size / frameBytes
        if (frames <= 0) return List(n) { 0.2f }
        val seg = maxOf(1, frames / n)
        val rms = FloatArray(n)
        for (i in 0 until n) {
            val from = i * seg
            val to = minOf(frames, from + seg)
            var sum = 0.0
            var cnt = 0
            var f = from
            while (f < to) {
                val off = f * frameBytes
                val s = ((pcm[off + 1].toInt() shl 8) or (pcm[off].toInt() and 0xff)).toShort().toInt()
                sum += (s.toDouble() / 32768.0) * (s.toDouble() / 32768.0)
                cnt++; f++
            }
            rms[i] = kotlin.math.sqrt(sum / maxOf(1, cnt)).toFloat()
        }
        // ★ 轻度平滑（端点钳位，不循环卷绕）⇒ 观感更圆润（不改变「真 RMS」这一事实）
        val sm = FloatArray(n)
        for (i in 0 until n) {
            val a = rms[maxOf(0, i - 1)]; val b = rms[i]; val c = rms[minOf(n - 1, i + 1)]
            sm[i] = (a + 2f * b + c) / 4f
        }
        val mx = sm.maxOrNull() ?: 0f
        return sm.map { if (mx <= 0f) 0.2f else (it / mx).coerceIn(0.12f, 1f) }
    }

    /** 未合成时的静态波形：由文本**确定性地**算（同一句话永远同一条，不抖；★ UI 标「示意」） */
    private fun pseudoBars(text: String): List<Float> {
        val n = BAR_N
        var h = text.hashCode()
        return List(n) { i ->
            h = h * 31 + i
            val v = abs(h % 100) / 100f
            0.25f + v * 0.7f
        }
    }
}
