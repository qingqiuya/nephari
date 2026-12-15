package top.nephari.speech

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.util.concurrent.TimeUnit

/**
 * ★★ 2026-10-17（作者）：**百炼（DashScope）** —— TTS（qwen3-tts-flash）+ ASR（qwen-audio-3.0-asr-flash）。
 *
 * 口径（实测过，别改成"猜的"）：
 *   · 都用 `POST /api/v1/services/aigc/multimodal-generation/generation`
 *   · **TTS**：`{"model":"qwen3-tts-flash","input":{"text":…,"voice":"Cherry"}}`
 *       ⇒ `output.audio.url`（OSS 签名链接，直接 GET 就是 wav）
 *   · **ASR**：`{"model":"qwen-audio-3.0-asr-flash","input":{"messages":[{"role":"user",
 *        "content":[{"audio":"data:;base64,<b64>"}]}]},"parameters":{"format":"wav"}}`
 *       ⇒ `output.output.sentence.text`
 *       ★ `format` 必须在 **parameters** 里：塞进 audio 对象会报 `UNSUPPORTED_FORMAT: format is empty`
 *   · key 从**百炼那条连接**取（保险柜）；没有就回落 `Prefs.apiKey`（✗ 不落明文、不写日志）
 */
object DashScope {

    private const val BASE = "https://dashscope.aliyuncs.com"
    private const val ENDPOINT = "$BASE/api/v1/services/aigc/multimodal-generation/generation"
    const val TTS_MODEL = "qwen3-tts-flash"
    const val ASR_MODEL = "qwen-audio-3.0-asr-flash"

    private val http = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(180, TimeUnit.SECONDS)
        .build()

    /** 取 key：优先"baseUrl 里含 dashscope"的那条连接；否则 Prefs.apiKey */
    fun key(): String {
        val fromPool = runCatching {
            top.nephari.data.ModelStore.connections()
                .firstOrNull { it.baseUrl.contains("dashscope", ignoreCase = true) }
                ?.apiKey?.takeIf { it.isNotBlank() }
        }.getOrNull()
        return fromPool ?: runCatching { top.nephari.Prefs.apiKey }.getOrDefault("")
    }

    /** 合成：返回 wav 字节（失败抛异常，带人能看懂的原因） */
    fun tts(text: String, voice: String = "Cherry", model: String = TTS_MODEL): ByteArray {
        val k = key()
        require(k.isNotBlank()) { "百炼没有 key：先在「模型（池）」里填好百炼那条连接的 API Key" }
        val body = JSONObject().apply {
            put("model", model)
            put("input", JSONObject().apply { put("text", text); put("voice", voice) })
        }.toString()
        val req = Request.Builder().url(ENDPOINT)
            .header("Authorization", "Bearer $k")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        return http.newCall(req).execute().use { r ->
            val s = r.body?.string().orEmpty()
            if (!r.isSuccessful) error("百炼 TTS 失败（HTTP ${r.code}）：${s.take(200)}")
            val url = JSONObject(s).optJSONObject("output")?.optJSONObject("audio")?.optString("url").orEmpty()
            if (url.isBlank()) error("百炼 TTS 没返回音频链接：${s.take(200)}")
            val dl = Request.Builder().url(url).get().build()
            http.newCall(dl).execute().use { r2 ->
                if (!r2.isSuccessful) error("音频下载失败（HTTP ${r2.code}）")
                r2.body?.bytes() ?: error("音频下载为空")
            }
        }
    }

    /** 转写：给 wav/mp3 字节，返回文字（失败抛异常） */
    fun asr(audio: ByteArray, format: String = "wav", model: String = ASR_MODEL): String {
        val k = key()
        require(k.isNotBlank()) { "百炼没有 key：先在「模型（池）」里填好百炼那条连接的 API Key" }
        val b64 = android.util.Base64.encodeToString(audio, android.util.Base64.NO_WRAP)
        val body = JSONObject().apply {
            put("model", model)
            put("input", JSONObject().apply {
                put("messages", org.json.JSONArray().put(JSONObject().apply {
                    put("role", "user")
                    put("content", org.json.JSONArray().put(JSONObject().apply {
                        put("audio", "data:;base64,$b64")
                    }))
                }))
            })
            put("parameters", JSONObject().apply { put("format", format) })   // ★ 必须在这儿
        }.toString()
        val req = Request.Builder().url(ENDPOINT)
            .header("Authorization", "Bearer $k")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        return http.newCall(req).execute().use { r ->
            val s = r.body?.string().orEmpty()
            if (!r.isSuccessful) error("百炼 ASR 失败（HTTP ${r.code}）：${s.take(200)}")
            val o = JSONObject(s).optJSONObject("output")?.optJSONObject("output")
            o?.optJSONObject("sentence")?.optString("text")?.takeIf { it.isNotBlank() }
                ?: o?.optString("text")?.takeIf { it.isNotBlank() }
                ?: error("百炼 ASR 没给文本：${s.take(200)}")
        }
    }
}
