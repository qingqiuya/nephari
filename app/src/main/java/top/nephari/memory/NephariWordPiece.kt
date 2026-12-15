package top.nephari.memory

/**
 * BERT WordPiece 分词器 —— **纯 Kotlin、零 native、零依赖**
 *
 * 为什么自己撸（评审 `41` 号「路 3」）：`tokenizers` 没有 aarch64 轮子，
 * 而"为了省一两百行，往 APK 里再塞一个带 native 库的依赖"不划算 ——
 * 每多一个 native 依赖 = 多一个"会在某些机型上崩"的可能。
 *
 * ★★ 判据（`41` §三）：**同一个字符串，在 Python（HF 版）和这里，token ids 必须一模一样。**
 *    对不上不会报错，只会"检索得莫名其妙" —— 所以要靠对拍（`TEST_TOK` 钩子）。
 *
 * 管线（严格照 HF 的 `BertNormalizer` + `BertPreTokenizer` + `WordPiece`）：
 *   ① clean_text：丢控制字符（\t\n\r 除外）、空白归一成空格
 *   ② handle_chinese_chars：汉字两侧插空格（⇒ 每个汉字一个 token）
 *   ③ 不加小写/不去重音 —— ★ 本模型 `lowercase=false`（实测自 tokenizer.json）
 *   ④ 按空白切 + **标点单独成 token**
 *   ⑤ WordPiece 最长匹配 + `##` 续接；查不到或超 100 字符 ⇒ `[UNK]`
 *   ⑥ `[CLS] … [SEP]`，按 maxLen 截断
 */
object NephariWordPiece {

    const val PAD = 0
    const val UNK = 100
    const val CLS = 101
    const val SEP = 102
    const val MAX_LEN = 512
    private const val MAX_CHARS_PER_WORD = 100
    private const val CONT_PREFIX = "##"

    @Volatile private var vocab: Map<String, Int> = emptyMap()
    @Volatile var loaded: Boolean = false
        private set

    /** 从 `vocab.txt` 的正文加载（一行一个 token，行号 = id） */
    fun load(vocabText: String) {
        val m = HashMap<String, Int>(24000)
        var id = 0
        var start = 0
        val n = vocabText.length
        while (start <= n) {
            var end = vocabText.indexOf('\n', start)
            if (end < 0) end = n
            var line = vocabText.substring(start, end)
            if (line.endsWith("\r")) line = line.dropLast(1)
            m[line] = id
            id++
            if (end == n) break
            start = end + 1
        }
        vocab = m
        loaded = true
    }

    /** @return Pair(ids, attentionMask) */
    fun encode(text: String, maxLen: Int = MAX_LEN): Pair<IntArray, IntArray> {
        val pieces = wordPiece(basicTokens(text))
        val ids = ArrayList<Int>(pieces.size + 2)
        ids.add(CLS)
        for (p in pieces) {
            if (ids.size >= maxLen - 1) break
            ids.add(p)
        }
        ids.add(SEP)
        val mask = IntArray(ids.size) { 1 }
        return ids.toIntArray() to mask
    }

    /** 给对拍用：只出 WordPiece 之后的 token 串 */
    fun pieces(text: String): List<String> = basicTokens(text)

    // ───────────────── ①②③④ 基础切分 ─────────────────

    private fun basicTokens(text: String): List<String> {
        // ① clean_text + ② 汉字插空格
        val sb = StringBuilder(text.length + 16)
        for (c in text) {
            val cp = c.code
            if (cp == 0 || cp == 0xFFFD || isControl(cp)) continue
            val ch = if (isWhitespaceCp(cp)) ' ' else c
            if (isChineseChar(ch.code)) sb.append(' ').append(ch).append(' ')
            else sb.append(ch)
        }
        // ④ 按空白切 + 标点单独成 token
        val out = ArrayList<String>()
        var cur = StringBuilder()
        for (c in sb) {
            when {
                c == ' ' -> { if (cur.isNotEmpty()) { out.add(cur.toString()); cur = StringBuilder() } }
                isPunctuation(c.code) -> {
                    if (cur.isNotEmpty()) { out.add(cur.toString()); cur = StringBuilder() }
                    out.add(c.toString())
                }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty()) out.add(cur.toString())
        return out
    }

    // ───────────────── ⑤ WordPiece ─────────────────

    private fun wordPiece(words: List<String>): List<Int> {
        val out = ArrayList<Int>(words.size * 2)
        val v = vocab
        for (w in words) {
            if (w.length > MAX_CHARS_PER_WORD) { out.add(UNK); continue }
            var start = 0
            val sub = ArrayList<Int>(4)
            var bad = false
            while (start < w.length) {
                var end = w.length
                var hit = -1
                while (start < end) {
                    val piece = (if (start > 0) CONT_PREFIX else "") + w.substring(start, end)
                    val id = v[piece]
                    if (id != null) { hit = id; break }
                    end--
                }
                if (hit < 0) { bad = true; break }
                sub.add(hit)
                start = end
            }
            if (bad) out.add(UNK) else out.addAll(sub)
        }
        return out
    }

    // ───────────────── BERT 的字符判定表（照 HF 实现）─────────────────

    private fun isWhitespaceCp(cp: Int): Boolean {
        if (cp == 0x20 || cp == 0x09 || cp == 0x0A || cp == 0x0D) return true
        return try { Character.getType(cp) == Character.SPACE_SEPARATOR.toInt() } catch (_: Exception) { false }
    }

    private fun isControl(cp: Int): Boolean {
        if (cp == 0x09 || cp == 0x0A || cp == 0x0D) return false
        return try {
            val t = Character.getType(cp)
            t == Character.CONTROL.toInt() || t == Character.FORMAT.toInt()
        } catch (_: Exception) { false }
    }

    private fun isPunctuation(cp: Int): Boolean {
        // ASCII 段（BERT 原表）
        if ((cp in 33..47) || (cp in 58..64) || (cp in 91..96) || (cp in 123..126)) return true
        return try {
            when (Character.getType(cp)) {
                Character.CONNECTOR_PUNCTUATION.toInt(),
                Character.DASH_PUNCTUATION.toInt(),
                Character.START_PUNCTUATION.toInt(),
                Character.END_PUNCTUATION.toInt(),
                Character.INITIAL_QUOTE_PUNCTUATION.toInt(),
                Character.FINAL_QUOTE_PUNCTUATION.toInt(),
                Character.OTHER_PUNCTUATION.toInt(),
                -> true
                else -> false
            }
        } catch (_: Exception) { false }
    }

    private fun isChineseChar(cp: Int): Boolean =
        (cp in 0x4E00..0x9FFF) || (cp in 0x3400..0x4DBF) ||
            (cp in 0x20000..0x2A6DF) || (cp in 0x2A700..0x2B73F) ||
            (cp in 0x2B740..0x2B81F) || (cp in 0x2B820..0x2CEAF) ||
            (cp in 0xF900..0xFAFF) || (cp in 0x2F800..0x2FA1F)
}
