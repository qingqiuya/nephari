package top.nephari.speech

import android.content.Context
import java.io.BufferedReader
import java.util.zip.GZIPInputStream

/**
 * ★★ 2026-10-17（作者 · B8）：**唤醒词 → KWS token 编码器**（把官方 `text2token.py` 的规则搬到 Kotlin）。
 *
 * 为什么要在设备上编码：sherpa 的 KWS 模型 token 是**音素/拼音**，不是汉字——
 *   中文要 `字 → 拼音 → 声母/韵母 → token`，英文要 `词 → CMU 音素 → token`。
 *   目标是「用户随便写一句中文/英文/混合，保存即生效」，所以不能靠电脑预生成。
 *
 * 数据（都在 assets/kws/，压缩后 ~1.1MB）：
 *   · `tokens.txt`   —— 模型自带的 token 表（263 个）
 *   · `pinyin.tsv.gz`—— 字 → 拼音（pypinyin 数据）
 *   · `cmudict.tsv.gz`—— 英文词 → ARPA 音素（CMU 发音词典）
 *
 * ★ 口径：编不出来就**如实报错**（哪一段不认识），不静默丢词 —— 丢词等于唤醒词悄悄变短。
 */
object KeywordEncoder {

    private var tokens: Set<String>? = null
    private var pinyinMap: Map<Char, String>? = null
    private var cmuMap: Map<String, String>? = null

    private val INITIALS = listOf("zh", "ch", "sh", "b", "p", "m", "f", "d", "t", "n", "l",
        "g", "k", "h", "j", "q", "x", "r", "z", "c", "s", "y", "w")
    /** 韵母的不同拼法（token 表里只收一种） */
    private val FINAL_ALIASES = mapOf(
        "iu" to listOf("iu", "iou"), "ui" to listOf("ui", "uei"), "un" to listOf("un", "uen"),
        "vn" to listOf("vn", "un", "ven"), "ve" to listOf("ve", "ue"), "v" to listOf("v", "u"),
        "ue" to listOf("ue", "ve"), "iong" to listOf("iong", "vng"), "ong" to listOf("ong", "ung"),
    )

    fun load(ctx: Context) {
        if (tokens != null) return
        synchronized(this) {
            if (tokens != null) return
            tokens = runCatching {
                ctx.assets.open("kws/tokens.txt").bufferedReader().useLines { seq ->
                    seq.mapNotNull { it.substringBefore(' ').trim().takeIf { t -> t.isNotEmpty() } }.toSet()
                }
            }.getOrDefault(emptySet())
            pinyinMap = runCatching {
                readGz(ctx, "kws/pinyin.tsv").mapNotNull { line ->
                    val p = line.split('\t')
                    if (p.size >= 2 && p[0].isNotEmpty()) p[0][0] to p[1] else null
                }.toMap()
            }.getOrDefault(emptyMap())
            cmuMap = runCatching {
                readGz(ctx, "kws/cmudict.tsv").mapNotNull { line ->
                    val p = line.split('\t')
                    if (p.size >= 2) p[0].lowercase() to p[1].trim() else null
                }.toMap()
            }.getOrDefault(emptyMap())
        }
    }

    /**
     * 读表：先试 `<name>.gz`，没有就试 `<name>`。
     * ★ 踩过的坑：AGP 打包时会把 assets 里的 `.gz` **改名成去掉 .gz**（按"已压缩"处理），
     *   所以运行时 `assets/kws/pinyin.tsv.gz` 打不开、只有 `assets/kws/pinyin.tsv`。
     */
    private fun readGz(ctx: Context, nameNoGz: String): Sequence<String> = runCatching {
        GZIPInputStream(ctx.assets.open("$nameNoGz.gz")).bufferedReader().use { r -> r.readLines() }.asSequence()
    }.getOrElse {
        ctx.assets.open(nameNoGz).bufferedReader().use { r -> r.readLines() }.asSequence()
    }

    /**
     * 编码一句唤醒词。
     * @return `"tok1 tok2 … @原文"`（KWS keywords.txt 的一行）
     * @throws IllegalArgumentException 编不出来时（会把不认识的那一段写进消息）
     */
    /** 诊断：各表条数（排查"编不出来"用） */
    fun stats(ctx: Context): String {
        load(ctx)
        return "tokens=${tokens?.size} pinyin=${pinyinMap?.size} cmu=${cmuMap?.size}"
    }

    fun encode(ctx: Context, phrase: String): String {
        load(ctx)
        val t = tokens ?: emptySet()
        require(t.isNotEmpty()) { "token 表没加载出来（assets/kws/tokens.txt）" }
        val out = ArrayList<String>()
        val unknown = ArrayList<String>()

        // 按「中文单字」与「英文/数字词」切开
        val parts = Regex("([\\u3400-\\u9fff])|([A-Za-z']+)").findAll(phrase)
        parts.forEach { m ->
            val han = m.groupValues[1]
            val word = m.groupValues[2]
            when {
                han.isNotEmpty() -> {
                    val p = pinyinMap?.get(han[0])
                    if (p.isNullOrBlank()) { unknown.add(han); return@forEach }
                    // ★★ 2026-10-17（真机排错）：这个模型 token 是**带声调的韵母**（ǐ / ǎo / uì…），
                    //   去掉声调反而一个都匹配不上 ⇒ 先按带调编，编不出再退回无调。
                    val withTone = syllableTokens(p.lowercase(), t)
                    val toks = if (withTone.isNotEmpty()) withTone else syllableTokens(stripTone(p), t)
                    if (toks.isEmpty()) unknown.add("$han($p)") else out.addAll(toks)
                }
                word.isNotEmpty() -> {
                    // ★ 缩写/生词回退：按字母逐个念（cmudict 里有单字母发音，如 "g"→JH IY1）
                    val phones = cmuMap?.get(word.lowercase()) ?: run {
                        val sb = ArrayList<String>()
                        for (ch in word.lowercase()) {
                            val ph = cmuMap?.get(ch.toString()) ?: return@run null
                            sb.addAll(ph.split(' ').filter { it.isNotBlank() })
                        }
                        if (sb.isEmpty()) null else sb.joinToString(" ")
                    }
                    if (phones.isNullOrBlank()) { unknown.add(word); return@forEach }
                    val toks = phones.split(' ').filter { it.isNotBlank() }
                    // ★ 音素可能带重音数字（AA1），token 表里没有就去掉数字再试
                    toks.forEach { ph -> if (ph in t) out.add(ph) else ph.replace(Regex("[0-9]$"), "").let { if (it in t) out.add(it) else unknown.add("$word/$ph") } }
                }
            }
        }
        require(unknown.isEmpty()) { "这些编不出来：${unknown.distinct().joinToString("、")}" }
        require(out.isNotEmpty()) { "没有一个可用的 token（唤醒词是不是空的？）" }
        return out.joinToString(" ") + " @" + phrase.trim()
    }

    /** 去掉拼音上的声调符号（ā á ǎ à → a） */
    private fun stripTone(p: String): String {
        val m = mapOf(
            'ā' to 'a', 'á' to 'a', 'ǎ' to 'a', 'à' to 'a',
            'ē' to 'e', 'é' to 'e', 'ě' to 'e', 'è' to 'e',
            'ī' to 'i', 'í' to 'i', 'ǐ' to 'i', 'ì' to 'i',
            'ō' to 'o', 'ó' to 'o', 'ǒ' to 'o', 'ò' to 'o',
            'ū' to 'u', 'ú' to 'u', 'ǔ' to 'u', 'ù' to 'u',
            'ǖ' to 'v', 'ǘ' to 'v', 'ǚ' to 'v', 'ǜ' to 'v', 'ü' to 'v',
        )
        val sb = StringBuilder()
        p.forEach { c -> sb.append(m[c] ?: c) }
        return sb.toString().lowercase()
    }

    /** 一个音节 → token 列表（声母 + 韵母，各自在 token 表里找；找不到就试别名） */
    private fun syllableTokens(syl: String, t: Set<String>): List<String> {
        if (t.isEmpty()) return emptyList()
        val init = INITIALS.firstOrNull { syl.startsWith(it) && syl.length > it.length }
        val fin = if (init != null) syl.substring(init.length) else syl
        val out = ArrayList<String>()
        if (init != null) {
            if (init in t) out.add(init) else return emptyList()
        }
        if (fin.isEmpty()) return out
        // ★ 先原样（可能带声调：ǐ / ǎo / uì），再试无调
        if (t.contains(fin)) { out.add(fin); return out }
        val finPlain = stripTone(fin)
        val cands = (FINAL_ALIASES[fin] ?: FINAL_ALIASES[finPlain] ?: listOf(finPlain))
        if (finPlain != fin && t.contains(finPlain)) { out.add(finPlain); return out }
        cands.forEach { c -> if (c in t) { out.add(c); return out } }
        // 拆成「介音 + 韵母」再试（如 "iao" 拆 "i"+"ao"）
        if (fin.length > 2) {
            val med = fin.substring(0, 1); val rest = fin.substring(1)
            if (med in t && (rest in t || (FINAL_ALIASES[rest]?.any { it in t } == true))) {
                out.add(med)
                out.add(if (rest in t) rest else FINAL_ALIASES[rest]!!.first { it in t })
                return out
            }
        }
        return emptyList()
    }
}
