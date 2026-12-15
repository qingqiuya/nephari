package top.nephari.engine

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.util.Base64
import top.nephari.data.CapSource
import top.nephari.data.Capability
import top.nephari.data.CapabilityStore
import java.io.ByteArrayOutputStream

/**
 * 能力位**主动探测**（依据 `10-模型岗位设计.md` §看图 · "三件套"之②）
 *
 * ★ 为什么不能只测 200/400：**有的接口收下图片参数却静默忽略**（返回 200，模型其实没看见图）。
 *   所以判据两条，**缺一不可**：
 *     ① **读出极小已知图里的内容**（读对才算过 —— "接受"≠"理解"）
 *     ② **prompt_tokens 明显大于纯文本基线**（图真被吃进上下文）
 *
 * ★ 结论写进能力表（键 = provider + base_url + model_id），来源标 `PROBED`；
 *   人工标过 `MANUAL` 的格子，自动写入会被 [CapabilityStore.put] 拒绝。
 *
 * 实测参考（2026-09-23 深夜，同一 DeepSeek key）：
 *   deepseek-v4-flash / chat / reasoner → 读对 K7Q（245/219/245 tokens）⇒ 支持
 *   deepseek-v4-pro                      → "图片未能加载…"（114 tokens）⇒ 不支持
 */
object VisionProbe {

    /** 已知内容：字母+数字混排 —— 猜不出来（纯数字有蒙对的余地） */
    const val SECRET = "K7Q"

    private const val ASK = "图里那串字符是什么？只回那串字符，别的话都不要说。"

    /** 判据②的门槛：带图比纯文本至少多这么多 tokens 才算"图真进去了" */
    private const val TOKEN_DELTA_MIN = 50

    /**
     * ★ 三态（评审 2026-09-24 补）：支持 / 不支持 / **收下了但读不出来**
     *   —— `deepseek-v4-pro` 就是第三种：接口收了图（200、token 涨到 114），但模型自称看不到。
     *   判据优先级：**先看返回文案 → 再看 token 增量 → 最后看能不能读出内容**。
     */
    enum class State { SUPPORTED, UNSUPPORTED, UNREADABLE }

    data class Result(
        val state: State,
        val detail: String,
        val ts: Long = System.currentTimeMillis(),   // ★ 带时间戳（模型会更新），用户可清掉重测
    ) {
        val supported: Boolean get() = state == State.SUPPORTED
    }

    /** 模型「自己承认看不到」的文案特征（先过这一关） */
    private val SELF_DENY = listOf(
        "未能加载", "无法查看图", "无法看到图", "看不到图", "图片没有加载", "没有收到图", "无法加载图",
        "cannot see", "can't see", "unable to view", "image was not loaded", "no image",
    )

    /** 现造极小已知图（240×160 紫底 + 白字 K7Q + 右上角绿三角）→ base64 PNG */
    fun knownImageB64(): String {
        val bmp = Bitmap.createBitmap(240, 160, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.rgb(90, 40, 140))
        val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 72f
            isFakeBoldText = true
        }
        c.drawText(SECRET, 20f, 112f, text)
        val tri = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(0, 200, 80) }
        c.drawPath(
            Path().apply { moveTo(200f, 20f); lineTo(232f, 20f); lineTo(216f, 52f); close() },
            tri,
        )
        val bos = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.PNG, 100, bos)
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    /**
     * 探测一个绑定支不支持看图。**同步**调用（务必放 IO 线程）。
     * 不写表 —— 要写表用 [probeAndStore]。
     */
    fun probe(provider: String, baseUrl: String, apiKey: String, model: String): Result {
        // ★★ r318：按连接选线（ChatGPT 登录 ⇒ responses 线；老连接行为一字不变）
        val client = ChatApiFactory.of(baseUrl, apiKey, model)

        // 基线：纯文本
        val textPt = runCatching { client.chatTextOnce(ASK).promptTokens }.getOrDefault(0)

        val withImage = runCatching { client.chatVisionOnce(ASK, knownImageB64()) }
        withImage.exceptionOrNull()?.let { e ->
            val msg = e.message ?: e.toString()
            val looksUnsupported = msg.contains("HTTP 400") || msg.contains("HTTP 415") || msg.contains("HTTP 422")
            return if (looksUnsupported)
                Result(State.UNSUPPORTED, "接口直接拒了图片请求（$msg）")
            else
                Result(State.UNREADABLE, "请求失败：$msg ⇒ **不作结论**（网络/key 错，不是能力问题）")
        }

        val reply = withImage.getOrThrow()
        val body = reply.content.trim()
        val delta = reply.promptTokens - textPt
        val base = "回答=${body.take(60).ifBlank { "(空)" }}｜prompt_tokens 带图=${reply.promptTokens} 纯文本=${textPt}（差 $delta）"

        // ① 先看文案：模型自己承认看不到 → 「收下了但读不出来」
        if (SELF_DENY.any { body.lowercase().contains(it) }) {
            return Result(State.UNREADABLE, "$base ⇒ ⚠️ 收下了但**读不出来**（模型自称看不到图）")
        }
        // ② 双判据：读对已知内容 + 图真被吃进去
        val readIt = body.uppercase().contains(SECRET)
        val eaten = delta >= TOKEN_DELTA_MIN
        return when {
            readIt && eaten -> Result(State.SUPPORTED, "$base ⇒ ✅ 读对了，判定**支持看图**")
            readIt -> Result(State.UNREADABLE, "$base ⇒ ⚠️ 读对了但 token 增量不足（可疑，建议重测）")
            else -> Result(State.UNSUPPORTED, "$base ⇒ ❌ 判定**不支持**（没读对）")
        }
    }

    /** 探测 + 写能力表（UI 的「测试」按钮直接调这个） */
    fun probeAndStore(provider: String, baseUrl: String, apiKey: String, model: String): Result {
        val res = probe(provider, baseUrl, apiKey, model)
        // 只有「支持 / 不支持」当结论写表；「读不出来 / 未定」不写（留给人工或重测）
        if (res.state == State.SUPPORTED || res.state == State.UNSUPPORTED) {
            CapabilityStore.put(provider, baseUrl, model, Capability.IMAGE_IN, res.supported, CapSource.PROBED)
        }
        return res
    }
}
