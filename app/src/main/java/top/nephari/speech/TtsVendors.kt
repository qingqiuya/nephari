package top.nephari.speech

import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * ★★ r198（乙-7）**多家 TTS · 家清单**
 *
 * 骨架：每家一组字段 ＋ 9 家枚举统一分派，
 * 但按我们**自己的口径**收口（作者 09-27 硬口径①）：
 *
 *   ✗ **不做「每家一个 data class」** —— 字段就那五个：`家 · baseUrl · apiKey · model · voice(＋speed)`
 *   ✓ **内部按家改请求形状与字段名**（内部统一叫 `voice`，见 `MultiTtsProvider`）
 *
 * `MiMo 内置 9 音色`（Operit `MimoVoiceProvider.AVAILABLE_VOICES` 抄录，作者点头保留）：
 *   `mimo_default · 冰糖 · ★茉莉 · 苏打 · 白桦 · Mia · Chloe · Milo · Dean`
 */
enum class TtsVendor(
    val id: String,
    /** 下拉里的名字 */
    val label: String,
    /** 一行显示用 */
    val short: String,
    val defaultBase: String,
    val defaultModel: String,
    val defaultVoice: String,
    /** 音色位的标题（各家可不同） */
    val voiceLabel: String,
    val voiceHint: String,
    /** 内置音色清单（能拉不到时给这个） */
    val builtinVoices: List<String>,
    /** 能不能「拉」（通用拉取器 / 系统 getVoices） */
    val canFetch: Boolean,
    /** 要不要 key（系统那家不要） */
    val needsKey: Boolean = true,
    /** 有没有 baseUrl / model 这两格（系统那家没有） */
    val needsBase: Boolean = true,
    /** 支不支持 speed（MiniMax / OpenAI / 系统） */
    val supportsSpeed: Boolean = false,
    /** 一句人话说明 */
    val note: String,
) {
    SYSTEM(
        id = "system",
        label = "系统兜底（android.speech.tts）",
        short = "系统 TTS",
        defaultBase = "", defaultModel = "", defaultVoice = "",
        voiceLabel = "音色", voiceHint = "从系统引擎拉（getVoices）",
        builtinVoices = emptyList(),
        canFetch = true,
        needsKey = false, needsBase = false,
        supportsSpeed = true,
        note = "零依赖、不要 key；引擎/语言/音色/语速/音调都可调，带试听",
    ),
    MIMO(
        id = "mimo",
        label = "MiMo（基础 · 内置 9 音色）",
        short = "MiMo",
        defaultBase = "https://api.xiaomimimo.com/v1",
        defaultModel = "mimo-v2.5-tts",
        defaultVoice = "茉莉",
        voiceLabel = "音色", voiceHint = "内置 9 个（MiMo 没有列表接口 ⇒ 拉不到，用内置清单；也能手填）",
        builtinVoices = listOf(
            "mimo_default", "冰糖", "茉莉", "苏打", "白桦", "Mia", "Chloe", "Milo", "Dean",
        ),
        canFetch = false,
        note = "走 /chat/completions ＋ audio{format:wav,voice}；默认「茉莉」",
    ),
    // ★ 口径变更（作者 2026-09-27 15:57）：**不做 VoiceDesign / VoiceClone** ⇒
    //   原 `MIMO_VD` 预设**已删**（连分支一起），设置页不再暴露；将来要做再加回来。
    // ★★ 2026-10-17（作者）：百炼（DashScope）—— qwen3-tts-flash
    DASHSCOPE(
        id = "dashscope",
        label = "百炼（qwen3-tts-flash）",
        short = "百炼",
        defaultBase = "https://dashscope.aliyuncs.com",
        defaultModel = "qwen3-tts-flash",
        defaultVoice = "Cherry",
        voiceLabel = "音色", voiceHint = "内置常用音色（Cherry / Serena / Ethan / Chelsea / Dylan）",
        builtinVoices = listOf("Cherry", "Serena", "Ethan", "Chelsea", "Dylan", "Sunny", "Jada", "Nofish"),
        canFetch = false,
        note = "走 multimodal-generation（qwen3-tts-flash）；key 与百炼那条连接共用",
    ),
    OPENAI(
        id = "openai",
        label = "OpenAI（/audio/speech）",
        short = "OpenAI",
        defaultBase = "https://api.openai.com/v1",
        defaultModel = "gpt-4o-mini-tts",
        defaultVoice = "alloy",
        voiceLabel = "音色", voiceHint = "内置枚举（OpenAI 没有列音色的公开接口）",
        builtinVoices = listOf(
            "alloy", "ash", "ballad", "coral", "echo", "fable", "nova", "onyx", "sage", "shimmer", "verse",
        ),
        canFetch = false,
        supportsSpeed = true,
        note = "通用兜底：多家中转站基本都兼容这一形状",
    ),
    GEMINI(
        id = "gemini",
        label = "Gemini（原生 TTS）",
        short = "Gemini",
        defaultBase = "https://generativelanguage.googleapis.com/v1beta",
        defaultModel = "gemini-2.5-flash-preview-tts",
        defaultVoice = "Kore",
        voiceLabel = "音色（voiceName）", voiceHint = "内置枚举（预置音色名）",
        builtinVoices = listOf(
            "Kore", "Puck", "Charon", "Fenrir", "Aoede", "Leda", "Orus", "Zephyr", "Autonoe",
            "Enceladus", "Iapetus", "Umbriel", "Algieba", "Despina", "Erinome", "Algenib",
            "Rasalgethi", "Laomedeia", "Achernar", "Alnilam", "Schedar", "Gacrux", "Pulcherrima",
            "Achird", "Zubenelgenubi", "Vindemiatrix", "Sadachbia", "Sadaltager", "Sulafat",
        ),
        canFetch = false,
        note = "走 Gemini 原生 generateContent（responseModalities=AUDIO，voiceName）",
    ),
    MINIMAX(
        id = "minimax",
        label = "MiniMax（/t2a_v2）",
        short = "MiniMax",
        defaultBase = "https://api.minimaxi.com/v1",
        defaultModel = "speech-2.8-hd",
        defaultVoice = "female-shaonv",
        voiceLabel = "音色（voice_id）", voiceHint = "能拉就拉（/get_voice）；拉不到就手填",
        builtinVoices = listOf(
            "female-shaonv", "male-qn-qingse", "male-qn-jingying", "female-yujie", "female-chengshu", "presenter_male",
        ),
        canFetch = true,
        supportsSpeed = true,
        note = "返回 hex ⇒ MP3；本机用系统解码器转 PCM（无第三方依赖）",
    ),
}

/** 家清单（读 / 兜底都在这一处，UI 与引擎别各写一份） */
object TtsCatalog {
    fun all(): List<TtsVendor> = TtsVendor.entries
    fun of(id: String?): TtsVendor =
        TtsVendor.entries.firstOrNull { it.id == (id ?: "").trim() } ?: TtsVendor.SYSTEM
}

// =====================================================================================
// ★ 音色控件的数据源：**能拉就拉 · 拉不到给内置 · 永远能手填**（硬口径②）
// =====================================================================================
object VoiceCatalog {

    data class Voices(val list: List<String>, val note: String, val fetched: Boolean)

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS).build()

    /**
     * 拉某家的音色清单。
     *   · SYSTEM   ⇒ `getVoices()`（系统引擎拉）
     *   · 有内置清单的 ⇒ 直接给内置（不去网上瞎猜）
     *   · canFetch ⇒ 照 Operit 的通用拉取器：从 baseUrl 猜候选 voices URL ＋ Bearer GET +
     *                （MiniMax）/get_voice 专用 POST ⇒ 拉不到就回落到内置清单
     */
    suspend fun list(ctx: Context, vendor: TtsVendor, base: String, key: String): Voices =
        withContext(Dispatchers.IO) {
            when (vendor) {
                TtsVendor.SYSTEM -> {
                    val v = runCatching { SystemTtsProvider.of(ctx).voiceNames() }.getOrDefault(emptyList())
                    if (v.isEmpty()) Voices(emptyList(), "系统引擎没给出音色清单（可能未初始化）⇒ 可手填", false)
                    else Voices(v, "系统引擎：${v.size} 个音色（名称即 voice_name，可手填）", true)
                }
                TtsVendor.MIMO -> Voices(vendor.builtinVoices, "内置 ${vendor.builtinVoices.size} 个（MiMo 无列表接口）⇒ 也能手填", false)
                else -> {
                    if (vendor.canFetch && base.isNotBlank() && key.isNotBlank()) {
                        val fetched = runCatching { fetchGeneric(vendor, base, key) }.getOrDefault(emptyList())
                        if (fetched.isNotEmpty())
                            return@withContext Voices(fetched, "已从接口拉到 ${fetched.size} 个音色", true)
                    }
                    val fb = vendor.builtinVoices
                    Voices(
                        fb,
                        if (fb.isEmpty()) "拉不到清单（这家没公开接口 / 缺 key）⇒ 手填"
                        else "拉不到 ⇒ 用内置清单 ${fb.size} 个（也能手填）",
                        false,
                    )
                }
            }
        }

    /** 通用拉取器（照 Operit `VoiceListFetcher`）+ MiniMax `/get_voice` 专用 POST */
    private fun fetchGeneric(vendor: TtsVendor, base: String, key: String): List<String> {
        // ① MiniMax：/get_voice 是 POST（{"voice_type":"all"}），先试这个
        if (vendor == TtsVendor.MINIMAX) {
            runCatching {
                val req = Request.Builder()
                    .url(base.trimEnd('/') + "/get_voice")
                    .apply { if (key.isNotBlank()) addHeader("Authorization", "Bearer $key") }  // ★ 2026-10-11：key 空时不发（空 Bearer 会让服务器报"格式错"，实际是没给 key）
                    .post(JSONObject().put("voice_type", "all").toString().toRequestBody(JSON))
                    .build()
                client.newCall(req).execute().use { r ->
                    if (r.isSuccessful) {
                        val body = r.body?.string().orEmpty()
                        val v = parseVoiceIds(body)
                        if (v.isNotEmpty()) return v
                    }
                }
            }
        }
        // ② 通用：猜候选 URL ＋ Bearer GET，逐个试
        for (u in candidates(base)) {
            runCatching {
                val req = Request.Builder().url(u).get().apply { if (key.isNotBlank()) addHeader("Authorization", "Bearer $key") }.build()
                client.newCall(req).execute().use { r ->
                    if (r.isSuccessful) {
                        val body = r.body?.string().orEmpty()
                        val v = parseVoiceIds(body)
                        if (v.isNotEmpty()) return v
                    }
                }
            }
        }
        return emptyList()
    }

    /** 从 baseUrl 推候选 voices URL（去掉版本段再拼，抄 Operit 的 extractBaseUrl） */
    private fun candidates(base: String): List<String> {
        val b = base.trim().trimEnd('/')
        val root = runCatching {
            val u = java.net.URI(b)
            val path = u.path ?: ""
            val noVer = path.replace(Regex("/v\\d+($|/.*)"), "")
            "${u.scheme}://${u.authority}${noVer.trimEnd('/')}"
        }.getOrDefault(b)
        return linkedSetOf(
            "$root/v1/audio/voices", "$root/v1/voices", "$root/voices",
            "$b/audio/voices", "$b/voices",
        ).toList()
    }

    /** 递归找所有 JSONArray，挑出带 voice_id / id / voice 的字符串（不猜结构，见数组就翻） */
    private fun parseVoiceIds(body: String): List<String> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: runCatching { JSONArray(body) }.getOrNull() ?: return emptyList()
        val arrays = mutableListOf<JSONArray>()
        collect(root, arrays, 0)
        val out = mutableListOf<String>()
        arrays.forEach { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val id = listOf("voice_id", "voiceId", "id", "voice", "name")
                    .firstNotNullOfOrNull { o.optString(it).takeIf { s -> s.isNotBlank() } }
                if (id != null && id.length in 1..64) out.add(id)
            }
        }
        return out.distinct()
    }

    private fun collect(node: Any?, out: MutableList<JSONArray>, depth: Int) {
        if (node == null || depth > 4) return
        when (node) {
            is JSONArray -> {
                out.add(node)
                for (i in 0 until node.length()) collect(node.opt(i), out, depth + 1)
            }
            is JSONObject -> {
                val keys = node.keys()
                while (keys.hasNext()) collect(node.opt(keys.next()), out, depth + 1)
            }
            else -> Unit
        }
    }

    private val JSON = "application/json".toMediaType()
}

// =====================================================================================
// ★ 音频归一：WAV / MP3 / 裸 PCM ⇒ 我们管线那一种（16bit PCM ＋ 采样率 ＋ 声道）
// =====================================================================================
object AudioSniff {

    /** 认不出来 ⇒ null（调用方**如实报错**，不往播放器塞垃圾） */
    fun normalize(ctx: Context, bytes: ByteArray, fallbackRate: Int, fallbackChannels: Int): Triple<ByteArray, Int, Int>? {
        Wav.parse(bytes)?.let { return it }
        if (isMp3(bytes)) return Mp3ToPcm.decode(ctx, bytes)
        if (bytes.size < 320) return null
        return Triple(bytes, fallbackRate, fallbackChannels)   // 当作裸 PCM16
    }

    fun isMp3(b: ByteArray): Boolean =
        (b.size > 3 && b[0] == 'I'.code.toByte() && b[1] == 'D'.code.toByte() && b[2] == '3'.code.toByte()) ||
            (b.size > 1 && (b[0].toInt() and 0xFF) == 0xFF && (b[1].toInt() and 0xE0) == 0xE0)

    /** Gemini 的 mimeType 里带采样率（`audio/L16;rate=24000`）⇒ 取出来；取不到给默认 */
    fun rateFromMime(mime: String?, def: Int): Int {
        val m = mime ?: return def
        val r = Regex("rate=(\\d+)").find(m)?.groupValues?.getOrNull(1)?.toIntOrNull()
        return r ?: def
    }
}

/**
 * MP3 ⇒ 16bit PCM，**用系统自带解码器（MediaCodec/MediaExtractor），零第三方依赖**。
 * 为什么需要：MiniMax 的 `/t2a_v2` 返回 hex ⇒ MP3；我们上层只认 PCM16。
 */
object Mp3ToPcm {
    private const val TAG = "NephariTts"
    private const val TIMEOUT_US = 10_000L

    fun decode(ctx: Context, mp3: ByteArray): Triple<ByteArray, Int, Int>? {
        val f = runCatching { File.createTempFile("tts_", ".mp3", ctx.cacheDir) }.getOrNull() ?: return null
        var ex: MediaExtractor? = null
        var codec: MediaCodec? = null
        return try {
            f.writeBytes(mp3)
            ex = MediaExtractor().apply { setDataSource(f.absolutePath) }
            var track = -1
            var mime = ""
            for (i in 0 until ex.trackCount) {
                val m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("audio/")) { track = i; mime = m; break }
            }
            if (track < 0) return null
            ex.selectTrack(track)
            val fmt = ex.getTrackFormat(track)
            var rate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            codec = MediaCodec.createDecoderByType(mime)
            codec.configure(fmt, null, null, 0)
            codec.start()
            val out = ByteArrayOutputStream()
            val info = MediaCodec.BufferInfo()
            var inEos = false
            var outEos = false
            while (!outEos) {
                if (!inEos) {
                    val inIdx = codec.dequeueInputBuffer(TIMEOUT_US)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val sz = ex.readSampleData(buf, 0)
                        if (sz < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inEos = true
                        } else {
                            codec.queueInputBuffer(inIdx, 0, sz, ex.sampleTime, 0)
                            ex.advance()
                        }
                    }
                }
                when (val outIdx = codec.dequeueOutputBuffer(info, TIMEOUT_US)) {
                    MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val nf = codec.outputFormat
                        rate = nf.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                        ch = nf.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    }
                    else -> if (outIdx >= 0) {
                        val buf = codec.getOutputBuffer(outIdx)!!
                        if (info.size > 0) {
                            val chunk = ByteArray(info.size)
                            buf.position(info.offset)
                            buf.limit(info.offset + info.size)
                            buf.get(chunk)
                            out.write(chunk)
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outEos = true
                    }
                }
            }
            val pcm = out.toByteArray()
            if (pcm.isEmpty()) null else Triple(pcm, rate, ch)
        } catch (e: Exception) {
            Log.w(TAG, "MP3 解码失败：${e.message}")
            null
        } finally {
            runCatching { codec?.stop(); codec?.release() }
            runCatching { ex?.release() }
            runCatching { f.delete() }
        }
    }
}
