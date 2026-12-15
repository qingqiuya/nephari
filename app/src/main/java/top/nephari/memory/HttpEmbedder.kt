package top.nephari.memory

import android.util.Log
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.ConnectException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.concurrent.TimeUnit

/**
 * 云端向量适配器 —— OpenAI 兼容 `POST /embeddings`（45 号）
 *
 * 请求：`{"model": <model>, "input": <text>}` + `Authorization: Bearer <key>`
 * 响应：`data[0].embedding`（float 数组）
 *
 * ★ 身份（45 号 §三）：`embedding_model` = **云端模型 id**（不是本地常量 `ModelStore.MODEL_ID`）；
 *   `embedding_dim` = 返回向量维度 ⇒ 云端与内置的向量**天然分家、不会混比**。
 *
 * ★★ 机密红线：apiKey **只在内存里**（来源 Prefs，磁盘只存一处）；
 *   本文件任何日志/异常信息都不含 key，并且过一道 `EmbeddingSource.scrub` 兜底。
 *
 * ★ 短超时：检索在**对话路径**上（打完字立刻要）⇒ 云端那条给短超时；
 *   超了 ⇒ 本次没有向量（**不换身份**，避免把两套向量混着比），退回关键词/内置由上层决定。
 */
class HttpEmbedder(
    private val baseUrl: String,
    private val apiKey: String,
    private val model: String,
    override val dim: Int,
) : MemoryStore.Embedder {

    private val TAG = "NephariHttpEmb"

    /** ★ 云端模型 id（写进 embedding_model） */
    override val modelId: String = model

    /** 配置齐了就视为可用（真正的"通不通"由「测试云端」判定，结论存 Prefs.embedCloudOk） */
    override fun isReady(): Boolean = baseUrl.isNotBlank() && model.isNotBlank()

    private val client: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(CONNECT_SEC, TimeUnit.SECONDS)
            .readTimeout(READ_SEC, TimeUnit.SECONDS)
            .callTimeout(READ_SEC, TimeUnit.SECONDS)
            .build()
    }

    override fun embed(text: String): FloatArray? = when (val r = callRaw(text)) {
        is CloudResult.Ok -> {
            if (r.vec.size != dim) {
                // 不该发生（测试时记过维度）；真发生也不写错身份 —— 记一笔、本次不算
                Log.w(TAG, "云端维度与记录不符（期望 $dim，实得 ${r.vec.size}）⇒ 本次无向量，建议重测")
                null
            } else r.vec
        }
        is CloudResult.Err -> {
            Log.w(TAG, "云端 embedding 失败（本次无向量）：${r.reason}")
            null
        }
    }

    /** 「测试云端」用：把失败原因原样带出来（成功时给维度） */
    fun probe(text: String): CloudResult = callRaw(text)

    private fun callRaw(text: String): CloudResult {
        val url = baseUrl.trimEnd('/') + "/embeddings"
        val payload = JSONObject().apply {
            put("model", model)
            put("input", text)
        }.toString()
        val req = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer " + apiKey)
            .post(payload.toRequestBody(JSON))
            .build()
        return try {
            client.newCall(req).execute().use { resp ->
                val raw = resp.body?.string().orEmpty()
                if (!resp.isSuccessful) {
                    // ★ 只取 HTTP 码 + 服务端 error.message（打码兜底），绝不回吐请求头
                    return CloudResult.Err(scrub("HTTP ${resp.code}：${errText(raw)}"))
                }
                val arr = runCatching { JSONObject(raw).getJSONArray("data").getJSONObject(0).getJSONArray("embedding") }
                    .getOrNull()
                    ?: return CloudResult.Err(scrub("返回体缺 data[0].embedding：${raw.take(120)}"))
                if (arr.length() == 0) return CloudResult.Err("返回空向量（维度 0）")
                CloudResult.Ok(FloatArray(arr.length()) { arr.getDouble(it).toFloat() })
            }
        } catch (e: SocketTimeoutException) {
            CloudResult.Err("超时（connect ${CONNECT_SEC}s / read ${READ_SEC}s）")
        } catch (e: UnknownHostException) {
            CloudResult.Err("域名解析失败：${e.message}")
        } catch (e: ConnectException) {
            CloudResult.Err("连接被拒：${e.message}")
        } catch (e: Exception) {
            CloudResult.Err(scrub("${e.javaClass.simpleName}：${e.message ?: ""}"))
        }
    }

    /** 从 OpenAI 兼容错误体里取 `error.message`（取不到就给原文前 160 字） */
    private fun errText(raw: String): String = runCatching {
        JSONObject(raw).optJSONObject("error")?.optString("message").orEmpty()
    }.getOrNull()?.takeIf { it.isNotBlank() } ?: raw.take(160).replace("\n", " ")

    /** ★ 打码兜底：万一 key 混进任何要打出来的字符串 */
    private fun scrub(s: String): String = EmbeddingSource.scrub(apiKey, s)

    companion object {
        const val CONNECT_SEC = 2L
        const val READ_SEC = 6L
        private val JSON = "application/json; charset=utf-8".toMediaType()
    }
}
