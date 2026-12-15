package top.nephari.engine

/** 会话内消息（只留用得到的字段；序列化用 org.json，不引第三方 JSON 库） */
data class ChatMsg(
    val role: String,                        // system / user / assistant / tool
    val content: String = "",
    val toolCalls: List<ToolCall> = emptyList(),
    val toolCallId: String? = null,
    /**
     * ★ G3：随这条消息一起发的图片（**base64，不带 data: 前缀**）。空 = 纯文本（老路径不变）。
     * ⚠️ **图片不落库**（太大）—— 关掉 App 重开后历史里只有文字，图片需要用户重发。
     */
    val images: List<String> = emptyList(),
    /**
     * ★ r277（第四步 7）：这条 assistant 消息的**思考段**（`reasoning_content`）。
     *   默认空；仅在调用方显式带上时才有值。是否随轮发送由客户端 `sendReasoning` 判（默认关）。
     */
    val reasoning: String = "",
    /**
     * ★★ r318：ChatGPT 套餐线的**原始 response items**（每项一个 JSON 字符串）。
     *
     *   为什么必须存：官方这条线**不存服务端状态**（`store:false`），下一轮得把上一轮的
     *   output items（含 reasoning 项）**原样塞回** `input` —— 少一个 reasoning 项，
     *   推理模型的工具轮可能直接 400，或者质量明显掉。
     *   ★ 其它连接（chat/completions）恒为空，行为一字不变。
     */
    val responseItems: List<String> = emptyList(),
)

data class ToolCall(val id: String, val name: String, val argsJson: String)

/**
 * 每次请求的用量（★ P3：**缓存命中率是“省钱”的唯一度量**）
 *
 * 口径来自 `39-设计-记忆与缓存的耦合`：命中 0.02 / 未命中 1 元每百万（差 50 倍）——
 * “注入前后固定前缀的缓存命中不受影响”这条判据，靠的就是这几个数。
 */
data class Usage(
    val prompt: Int,        // 输入 token
    val cached: Int,        // 命中缓存的输入 token
    val miss: Int,          // 未命中（按全价算）
    val completion: Int,    // 输出 token
) {
    val hitRate: Double get() = if (prompt > 0) cached.toDouble() / prompt else 0.0

    /**
     * ★ 回执 58 §三①：**别拿百分比当指标** ——
     *   命中率会随「会话多长」自动变好（会话越长，固定开销占比越小）⇒ **不能跨会话 / 跨版本比** ✗
     *   该看的是 **每轮新增的绝对 token 量**（= 新消息 + 记忆块 = 全价那部分）
     *   —— 那才是“每轮必须付的钱”。
     */
    fun line(): String =
        "本轮新增(全价) $miss token · 输入 $prompt（命中 $cached / 全价 $miss）· 输出 $completion"
}

/**
 * ★★ r240（乙-51 · A12）：`reasoning` = 模型的思考段（`reasoning_content`）。
 *   · 老调用点（ToolRegistry / VisionProbe…）**零改动**（带默认值 ✓）
 *   · ✗ 不参与回传：思考段**不写进下一轮 messages**（与 OpenAI 口径一致，只作展示/落库）
 */
data class AssistantReply(
    val content: String,
    val toolCalls: List<ToolCall>,
    val usage: Usage? = null,
    val reasoning: String = "",
    /** ★★ r318：本轮原始 output items（只有套餐线会给；下一轮原样回放，见 ChatMsg.responseItems） */
    val items: List<String> = emptyList(),
)
