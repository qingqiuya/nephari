package top.nephari.speech

/**
 * 按标点切块 —— TTS 的「分块（按标点切）」那一件。
 *
 * 依据口径（内部设计文档 §3.4）：
 *   长文别整段送 ⇒ 按标点切成小块，一边合成一边播（队列播放）。
 *
 * 规则：
 *   · 在 `。！？；…!?;` 与换行处断句（标点**跟着前一句**）
 *   · 单块超过 [MAX] 字 ⇒ 再按逗号/顿号/空格切；仍超 ⇒ 硬切
 *   · 合并过短的碎块（避免一堆 2 字块来回起播）
 */
object TextChunker {

    private const val MAX = 100
    private const val MIN = 8

    private val HARD = charArrayOf('。', '！', '？', '；', '…', '!', '?', ';', '\n')
    private val SOFT = charArrayOf('，', '、', ',', '：', ':', ' ')

    fun chunk(text: String): List<String> {
        val t = text.trim()
        if (t.isEmpty()) return emptyList()

        // ① 先按「硬标点」断句（标点留在句尾）
        val sentences = mutableListOf<String>()
        val sb = StringBuilder()
        for (c in t) {
            sb.append(c)
            if (c in HARD) { sentences += sb.toString(); sb.clear() }
        }
        if (sb.isNotBlank()) sentences += sb.toString()

        // ② 过长的句子再软化
        val pieces = mutableListOf<String>()
        sentences.forEach { s ->
            if (s.length <= MAX) pieces += s
            else pieces += softSplit(s)
        }

        // ③ 合并碎块（凑到 MIN 以上再发）
        val out = mutableListOf<String>()
        val cur = StringBuilder()
        for (p in pieces) {
            if (cur.isEmpty()) { cur.append(p); continue }
            if (cur.length + p.length <= MAX) cur.append(p)
            else { out += cur.toString(); cur.setLength(0); cur.append(p) }
        }
        if (cur.isNotEmpty()) out += cur.toString()
        return out.filter { it.isNotBlank() }.ifEmpty { listOf(t) }
    }

    private fun softSplit(s: String): List<String> {
        val out = mutableListOf<String>()
        val sb = StringBuilder()
        for (c in s) {
            sb.append(c)
            if ((c in SOFT && sb.length >= MIN) || sb.length >= MAX) { out += sb.toString(); sb.setLength(0) }
        }
        if (sb.isNotEmpty()) out += sb.toString()
        return out
    }
}
