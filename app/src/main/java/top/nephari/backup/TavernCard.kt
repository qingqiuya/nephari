package top.nephari.backup

import android.util.Base64 as ABase64
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.Base64
import java.util.zip.CRC32
import java.util.zip.Deflater

/**
 * ★★ r204（乙-13）：酒馆卡（SillyTavern / 外部助手卡）**编解码**
 *
 * 依据：内部设计文档 §②③ ＋ 内部设计文档 C7 工程要点
 *   · 卡 = **PNG 里的 `tEXt` chunk**（keyword=`chara`，值 = **base64(JSON)**）⇒ ✗ 别用图像库，直接扫 chunk
 *   · V2 spec：`{"spec":"chara_card_v2","spec_version":"2.0","data":{name,description,personality,scenario,first_mes,…}}`
 *   · 外部的**导入只认两种 mime**（已核源码 `AssistantImporter.kt`）：
 *       `image/png`（从卡里取 meta，走 metadata-extractor ⇒ 拿到 `[chara:BASE64]`）
 *       `application/json`（**要求 `spec` 字段** ⇒ `TAVERN_PARSERS[spec]`，键 = `chara_card_v2` / `chara_card_v3`）
 *
 * ★ 只对字段/格式，本文件**全部自研**（PNG chunk、base64、spec 字段）。
 * ★ 本文件不引任何图像库：写卡只做 **插一个 chunk**（在首位文字块的基图上），无基图就自造一张纯色 PNG。
 */
object TavernCard {

    /** V2 规范名（兼容端按 `TAVERN_PARSERS` 识别） */
    const val SPEC_V2 = "chara_card_v2"
    const val SPEC_V3 = "chara_card_v3"

    private val PNG_SIG = byteArrayOf(
        0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A,
    )

    // ==================== 卡 JSON 构造 / 解析 ====================

    /**
     * 人格 → V2 卡 JSON。
     * @param name 名字  ·  @param prompt 提示词  ·  @param creator 作者署名
     *
     * ★ 字段放置：把**提示词**放进 `description`（SillyTavern/外部都会把它并进人设），
     *   `system_prompt` 留空（避免同一段出现两遍）；`first_mes` 为空。
     */
    fun buildCardJson(
        name: String,
        prompt: String,
        creator: String = "Nephari",
        firstMes: String = "",
        mesExample: String = "",
        postHistory: String = "",
        alternates: List<String> = emptyList(),
        characterBook: String? = null,
    ): String {
        val n = name.trim().ifBlank { "人格" }
        val alts = JSONArray().apply { alternates.filter { it.isNotBlank() }.forEach { put(it) } }
        val book = characterBook?.let { runCatching { JSONObject(it) }.getOrNull() } ?: JSONObject.NULL
        val data = JSONObject().apply {
            put("name", n)
            put("description", prompt.trim())
            put("personality", "")
            put("scenario", "")
            put("first_mes", firstMes)
            put("mes_example", mesExample)
            put("creator_notes", "由 Nephari 导出（酒馆 V2 卡）")
            put("system_prompt", "")
            put("post_history_instructions", postHistory)
            put("alternate_greetings", alts)
            put("character_book", book)
            put("tags", JSONArray())
            put("creator", creator)
            put("character_version", "1.0")
            put("extensions", JSONObject())
        }
        return JSONObject().apply {
            put("spec", SPEC_V2)
            put("spec_version", "2.0")
            put("data", data)
        }.toString()
    }

    /** 解析结果（映射成我们的人格字段） */
    data class CardFields(
        val name: String,
        val prompt: String,
        val spec: String,
        val firstMes: String = "",
        /** 对话示例（`<START>` 分隔的原文，做提示词参考，不逐条塞进消息） */
        val mesExample: String = "",
        /** 后置指令（放在本轮最后，优先于普通提示词） */
        val postHistory: String = "",
        /** 备选开场白 */
        val alternateGreetings: List<String> = emptyList(),
        /** 卡内世界书（JSON 原文；导入人格时由 `CardWorldBook` 转成只挂这个人格的世界书） */
        val characterBook: String? = null,
        val specVersion: String = "",
    )

    /**
     * 卡 JSON → 字段。**读不了就返回 null / 带明确原因**（✗ 不静默回退默认值）。
     * 支持 `chara_card_v2` / `chara_card_v3`（都是 `data.*`）。
     */
    fun parseCardJson(json: String): CardFields? {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return null
        val spec = o.optString("spec", "")
        val data = o.optJSONObject("data") ?: return null
        val name = data.optString("name", "").ifBlank { return null }
        val description = data.optString("description", "")
        val personality = data.optString("personality", "")
        val scenario = data.optString("scenario", "")
        val system = data.optString("system_prompt", "")
        // ★ 提示词合成顺序：system_prompt → description → personality → scenario（缺的跳过）
        val prompt = listOf(system, description, personality, scenario)
            .map { it.trim() }.filter { it.isNotBlank() }.joinToString("\n\n")
        val alts = data.optJSONArray("alternate_greetings")?.let { a ->
            (0 until a.length()).mapNotNull { i -> a.optString(i).takeIf { it.isNotBlank() } }
        } ?: emptyList()
        val book = data.opt("character_book")
            ?.takeIf { it != JSONObject.NULL }
            ?.toString()
        return CardFields(
            name = name.trim(),
            prompt = prompt,
            spec = spec.ifBlank { "(无 spec)" },
            firstMes = data.optString("first_mes", ""),
            mesExample = data.optString("mes_example", ""),
            postHistory = data.optString("post_history_instructions", ""),
            alternateGreetings = alts,
            characterBook = book,
            specVersion = o.optString("spec_version", ""),
        )
    }

    // ==================== PNG 卡：写 ====================

    /**
     * 把卡 JSON 写进 PNG：**优先在已有 PNG 上插一个 `tEXt` chunk**（就在 IHDR 之后、IEND 之前）；
     * 没有基图 ⇒ 自造一张纯色 PNG（`solidPng`）。
     * @return PNG 字节；异常 ⇒ 抛（调用点如实报）
     */
    fun writePngCard(cardJson: String, baseImage: ByteArray? = null): ByteArray {
        val base = baseImage?.takeIf { it.size > 8 && it.copyOfRange(0, 8).contentEquals(PNG_SIG) }
            ?: solidPng(seedColor(cardJson))
        val b64 = Base64.getEncoder().encodeToString(cardJson.toByteArray(Charsets.UTF_8))
        val text = byteArrayOut {
            write("chara".toByteArray(Charsets.ISO_8859_1))   // keyword（Latin-1）
            write(0x00)
            write(b64.toByteArray(Charsets.ISO_8859_1))       // 值 = base64（ASCII）
        }
        val chunk = chunk("tEXt", text)
        return insertBeforeIend(base, chunk)
    }

    /** 找 IEND chunk 起点，把新 chunk 插在它前面（顺带保留原文件完整性） */
    private fun insertBeforeIend(png: ByteArray, chunk: ByteArray): ByteArray {
        var pos = 8
        var iendAt = -1
        while (pos + 8 <= png.size) {
            val len = beInt(png, pos)
            val type = String(png, pos + 4, 4, Charsets.US_ASCII)
            if (type == "IEND") { iendAt = pos; break }
            pos += 12 + len    // len(4) + type(4) + data(len) + crc(4)
        }
        val at = if (iendAt >= 0) iendAt else png.size
        val out = ByteArrayOutputStream()
        out.write(png, 0, at)
        out.write(chunk)
        out.write(png, at, png.size - at)
        return out.toByteArray()
    }

    private fun chunk(type: String, data: ByteArray): ByteArray {
        val out = ByteArrayOutputStream()
        out.write(beIntBytes(data.size))
        val typeB = type.toByteArray(Charsets.US_ASCII)
        out.write(typeB)
        out.write(data)
        val crc = CRC32().apply { update(typeB); update(data) }.value.toInt()
        out.write(beIntBytes(crc))
        return out.toByteArray()
    }

    // ==================== PNG 卡：读 ====================

    /**
     * 从 PNG 字节里取卡 JSON（扫 `tEXt` / `zTXt` / `iTXt`，keyword 认 `chara` / `ccv3` / `chara_card_v2`）。
     * **支持两种存法**：① 值 = base64(JSON)；② 值 = `[chara:BASE64]`（metadata-extractor 风格，兼容手抄）。
     * @return 卡 JSON 字符串；没有卡 ⇒ null
     */
    fun readPngCard(png: ByteArray): String? {
        if (png.size < 8 || !png.copyOfRange(0, 8).contentEquals(PNG_SIG)) return null
        var pos = 8
        while (pos + 8 <= png.size) {
            val len = beInt(png, pos)
            if (len < 0 || pos + 12 + len > png.size) break
            val type = String(png, pos + 4, 4, Charsets.US_ASCII)
            val data = png.copyOfRange(pos + 8, pos + 8 + len)
            if (type == "IEND") break
            val json = when (type) {
                "tEXt" -> textChunk(data)
                "zTXt" -> ztxtChunk(data)
                "iTXt" -> itxtChunk(data)
                else -> null
            }
            if (json != null) return decodeCard(json)
            pos += 12 + len
        }
        return null
    }

    /** tEXt：keyword\0text（Latin-1） */
    private fun textChunk(data: ByteArray): String? {
        val nul = data.indexOf(0.toByte())
        if (nul <= 0) return null
        val kw = String(data, 0, nul, Charsets.ISO_8859_1)
        if (!knownKeyword(kw)) return null
        return String(data, nul + 1, data.size - nul - 1, Charsets.ISO_8859_1)
    }

    /** zTXt：keyword\0method(1) + zlib(text) */
    private fun ztxtChunk(data: ByteArray): String? {
        val nul = data.indexOf(0.toByte())
        if (nul <= 0 || nul + 2 > data.size) return null
        val kw = String(data, 0, nul, Charsets.ISO_8859_1)
        if (!knownKeyword(kw)) return null
        val raw = inflate(data.copyOfRange(nul + 2, data.size)) ?: return null
        return String(raw, Charsets.ISO_8859_1)
    }

    /** iTXt：keyword\0 compFlag(1) compMethod(1) langTag\0 translatedKw\0 text(utf8，可能 zlib) */
    private fun itxtChunk(data: ByteArray): String? {
        val nul = data.indexOf(0.toByte())
        if (nul <= 0 || nul + 3 > data.size) return null
        val kw = String(data, 0, nul, Charsets.ISO_8859_1)
        if (!knownKeyword(kw)) return null
        var p = nul + 1
        val compFlag = data[p].toInt(); p += 1
        p += 1 // compMethod
        val langEnd = indexOfFrom(data, 0, p); if (langEnd < 0) return null
        val transEnd = indexOfFrom(data, 0, langEnd + 1); if (transEnd < 0) return null
        val textBytes = data.copyOfRange(transEnd + 1, data.size)
        val raw = if (compFlag == 1) inflate(textBytes) ?: return null else textBytes
        return String(raw, Charsets.UTF_8)
    }

    private fun knownKeyword(kw: String): Boolean {
        val k = kw.trim().lowercase()
        return k == "chara" || k == "ccv3" || k.startsWith("chara_card")
    }

    /** 值可能是纯 base64，也可能是 `[chara:BASE64]` ⇒ 都还原成 JSON 文本 */
    private fun decodeCard(v: String): String? {
        var s = v.trim()
        val m = Regex("""\[chara:\s*(.+?)]""").find(s)
        if (m != null) s = m.groupValues[1].trim()
        val decoded = runCatching {
            String(Base64.getDecoder().decode(s), Charsets.UTF_8)
        }.getOrNull() ?: runCatching {
            String(ABase64.decode(s, ABase64.DEFAULT), Charsets.UTF_8)
        }.getOrNull()
        if (decoded != null && decoded.trimStart().startsWith("{")) return decoded
        // 万一存的是明文 JSON
        return if (s.startsWith("{")) s else null
    }

    // ==================== 自造基图（无头像时的占位） ====================

    /** 造一张 256×256 的纯色 PNG（颜色由内容决定，稳定可复现） */
    fun solidPng(rgb: Int): ByteArray {
        val w = 256; val h = 256
        val r = (rgb shr 16) and 0xFF; val g = (rgb shr 8) and 0xFF; val b = rgb and 0xFF
        val row = ByteArray(1 + w * 3)
        row[0] = 0
        for (x in 0 until w) { row[1 + x * 3] = r.toByte(); row[2 + x * 3] = g.toByte(); row[3 + x * 3] = b.toByte() }
        val rawPixels = ByteArrayOutputStream().apply { repeat(h) { write(row) } }.toByteArray()
        val idat = deflate(rawPixels)
        val ihdr = byteArrayOut {
            write(beIntBytes(w)); write(beIntBytes(h))
            write(8); write(2); write(0); write(0); write(0)   // 8bit, RGB, deflate, filter0, no-interlace
        }
        val out = ByteArrayOutputStream()
        out.write(PNG_SIG)
        out.write(chunk("IHDR", ihdr))
        out.write(chunk("IDAT", idat))
        out.write(chunk("IEND", ByteArray(0)))
        return out.toByteArray()
    }

    fun seedColor(text: String): Int {
        var h = 0x811C9DC5.toInt()
        text.toByteArray(Charsets.UTF_8).forEach { h = (h xor it.toInt()) * 16777619 }
        val r = 48 + (h and 0x3F); val g = 48 + ((h shr 8) and 0x3F); val bl = 48 + ((h shr 16) and 0x3F)
        return (r shl 16) or (g shl 8) or bl
    }

    // ==================== 小工具 ====================

    private fun deflate(data: ByteArray): ByteArray {
        val d = Deflater(Deflater.BEST_COMPRESSION)
        d.setInput(data); d.finish()
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!d.finished()) { val n = d.deflate(buf); out.write(buf, 0, n) }
        d.end()
        return out.toByteArray()
    }

    private fun inflate(data: ByteArray): ByteArray? = runCatching {
        val inf = java.util.zip.Inflater()
        inf.setInput(data)
        val out = ByteArrayOutputStream()
        val buf = ByteArray(8192)
        while (!inf.finished()) { val n = inf.inflate(buf); if (n == 0) break; out.write(buf, 0, n) }
        inf.end()
        out.toByteArray()
    }.getOrNull()

    /** ByteArray 里从 [from] 起找字节 [target]（Kotlin stdlib 的 indexOf 不带起点，自己扫） */
    private fun indexOfFrom(b: ByteArray, target: Byte, from: Int): Int {
        var i = from.coerceAtLeast(0)
        while (i < b.size) { if (b[i] == target) return i; i++ }
        return -1
    }

    private fun beInt(b: ByteArray, at: Int): Int =
        ((b[at].toInt() and 0xFF) shl 24) or ((b[at + 1].toInt() and 0xFF) shl 16) or
            ((b[at + 2].toInt() and 0xFF) shl 8) or (b[at + 3].toInt() and 0xFF)

    private fun beIntBytes(v: Int): ByteArray =
        byteArrayOf((v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())

    private inline fun byteArrayOut(block: ByteArrayOutputStream.() -> Unit): ByteArray =
        ByteArrayOutputStream().apply(block).toByteArray()
}
