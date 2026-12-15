package top.nephari.engine

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction
import java.util.zip.Inflater
import java.util.zip.ZipInputStream

/**
 * ★★ r318（2026-10-17）：**文档附件 → 文本** —— 让 PDF / Word / Excel 真的能被读。
 *
 * ## 之前是什么样
 * `AttachCommon` 把附件一律"放进工作区 + 给沙盒路径，让模型自己 exec 去读"。
 * 对 txt 没问题；但 PDF/Word 是**二进制**，`cat` 出来是乱码，沙盒里又没有 `pdftotext`/`pandoc`
 * ⇒ **附件等于没发**（模型只能瞎猜或者如实说读不了）。
 *
 * ## 现在做什么
 * 发消息时就把文档抽成文本，**随消息一起给模型**（有上限、抽不出就如实说）：
 *   · 纯文本类：UTF-8 → GBK 兜底（中文老文件常见）
 *   · `.docx`：ZIP 里的 `word/document.xml`，按段落拆行
 *   · `.xlsx`：`sharedStrings.xml` + `sheet1.xml`，还原成制表符分隔的行
 *   · `.pdf`：**尽力而为** —— 解 FlateDecode 流、取 `Tj`/`TJ` 文本，只对"有文本层"的 PDF 有效；
 *     扫描件 / CID 字体（不少中文 PDF）抽不出来 ⇒ **明说抽不出来**，别编
 *   · `.doc`（老二进制）/ 其它：不假装能读，如实提示
 *
 * ## 三条纪律
 *   ① **有上限**（[MAX_CHARS]）—— 附件不是上下文垃圾桶；截断要说清
 *   ② **抽不出就说抽不出**（`note` 里写原因 + 建议），✗ 不返回半截乱码冒充正文
 *   ③ **不引第三方库**（本工程依赖刻意最小）—— ZIP 用 `java.util.zip`，PDF 用手写的最小解析
 */
object DocText {

    /** 单份文档最多给多少字（再多就截断并注明） */
    const val MAX_CHARS = 20_000

    /** 解析前最多读多少字节（防一个 200MB 的 PDF 把内存打爆） */
    private const val MAX_BYTES = 8 * 1024 * 1024

    /** 这些扩展名按纯文本读 */
    private val TEXT_EXT = setOf(
        "txt", "md", "markdown", "csv", "tsv", "json", "jsonl", "yaml", "yml", "xml",
        "log", "ini", "conf", "cfg", "toml", "py", "sh", "js", "ts", "kt", "java", "c", "h",
        "cpp", "rs", "go", "sql", "html", "htm", "css", "bat", "ps1",
    )

    /** 抽出来的结果 */
    data class Extracted(
        /** 正文（可能为空 = 抽不出来） */
        val text: String = "",
        /** 给人/模型看的一句说明（截断 / 抽不出 / 为什么） */
        val note: String = "",
    ) {
        val ok: Boolean get() = text.isNotBlank()
    }

    fun extOf(name: String): String = name.substringAfterLast('.', "").lowercase()

    /** 按文件名 + 字节抽文本。**任何异常都变成 note**（✗ 不影响发消息） */
    fun extract(name: String, bytes: ByteArray): Extracted = runCatching {
        val ext = extOf(name)
        when {
            ext in TEXT_EXT || ext.isBlank() -> fromText(bytes, ext)
            ext == "docx" -> fromDocx(bytes)
            ext == "xlsx" -> fromXlsx(bytes)
            ext == "pdf" -> fromPdf(bytes)
            ext == "doc" -> Extracted(note = "旧版 Word（.doc 二进制）读不了 —— 请改存 .docx 或 PDF 再发")
            ext == "xls" -> Extracted(note = "旧版 Excel（.xls 二进制）读不了 —— 请改存 .xlsx 再发")
            else -> Extracted(note = "这种文件抽不了文本（.$ext）—— 需要的话在工作区里用 shell 处理")
        }
    }.getOrElse { e ->
        Extracted(note = "解析失败：${e.javaClass.simpleName}（${e.message?.take(80) ?: ""}）")
    }

    fun extractFile(file: File): Extracted {
        if (!file.isFile) return Extracted(note = "文件不在")
        val len = file.length()
        if (len > MAX_BYTES) {
            return Extracted(note = "文件太大（${len / 1024 / 1024}MB > ${MAX_BYTES / 1024 / 1024}MB）—— 只给了沙盒路径")
        }
        val bytes = runCatching { file.readBytes() }.getOrNull()
            ?: return Extracted(note = "读不出来（权限/磁盘？）")
        return extract(file.name, bytes)
    }

    // ---------------------------------------------------------------- 纯文本

    private fun fromText(bytes: ByteArray, ext: String): Extracted {
        val raw = bytes.copyOf(minOf(bytes.size, MAX_BYTES))
        // ★ 先严格 UTF-8；不行再 GBK（中文老文件多是 GBK/GB18030）；再不行按 latin1 原样
        val text = decodeStrict(raw, Charsets.UTF_8)
            ?: decodeStrict(raw, charset("GBK"))
            ?: String(raw, Charsets.ISO_8859_1)
        return cap(text.removePrefix("\uFEFF").trim())
    }

    private fun decodeStrict(bytes: ByteArray, cs: java.nio.charset.Charset): String? = runCatching {
        cs.newDecoder()
            .onMalformedInput(CodingErrorAction.REPORT)
            .onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(bytes))
            .toString()
    }.getOrNull()

    private fun cap(text: String): Extracted {
        val t = text.trim()
        if (t.isBlank()) return Extracted(note = "文件里没有可读文本（空文件？）")
        if (t.length <= MAX_CHARS) return Extracted(t)
        return Extracted(t.take(MAX_CHARS), "内容太长，只取前 $MAX_CHARS 字（全文在工作区文件里）")
    }

    // ---------------------------------------------------------------- docx

    private fun fromDocx(bytes: ByteArray): Extracted {
        val xml = zipEntry(bytes, "word/document.xml")
            ?: return Extracted(note = "docx 里没有 word/document.xml（文件坏了吗？）")
        var s = xml
        // 段落/换行/制表 先变成真正的换行与制表符
        s = s.replace(Regex("</w:p\\s*>"), "\n")
            .replace(Regex("<w:tab\\s*/>"), "\t")
            .replace(Regex("<w:br\\s*/>"), "\n")
        // 去标签 + 解 XML 实体
        s = s.replace(Regex("<[^>]+>"), "")
        s = unescapeXml(s)
        return cap(s)
    }

    // ---------------------------------------------------------------- xlsx

    private fun fromXlsx(bytes: ByteArray): Extracted {
        val shared = ArrayList<String>()
        zipEntry(bytes, "xl/sharedStrings.xml")?.let { xml ->
            Regex("<si>(.*?)</si>", RegexOption.DOT_MATCHES_ALL).findAll(xml).forEach { m ->
                val t = m.groupValues[1].replace(Regex("<[^>]+>"), "")
                shared.add(unescapeXml(t))
            }
        }
        // ★ 只读第一张表（家庭场景够用；多表就明说只看了一张）
        val sheetName = Regex("xl/worksheets/sheet\\d+\\.xml").findAll(zipNames(bytes)).map { it.value }.sorted().firstOrNull()
            ?: return Extracted(note = "xlsx 里没有工作表（文件坏了吗？）")
        val sheet = zipEntry(bytes, sheetName) ?: return Extracted(note = "读不到工作表 $sheetName")
        val sb = StringBuilder()
        Regex("<row[^>]*>(.*?)</row>", RegexOption.DOT_MATCHES_ALL).findAll(sheet).forEach { row ->
            val cells = Regex("<c\\b([^>]*)>(.*?)</c>", RegexOption.DOT_MATCHES_ALL)
                .findAll(row.groupValues[1])
                .map { m ->
                    val attrs = m.groupValues[1]
                    val body = m.groupValues[2]
                    val type = Regex("t=\"(\\w+)\"").find(attrs)?.groupValues?.get(1) ?: ""
                    val v = Regex("<v>(.*?)</v>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1) ?: ""
                    val inline = Regex("<is>(.*?)</is>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1) ?: ""
                    when {
                        type == "s" -> shared.getOrNull(v.toIntOrNull() ?: -1) ?: ""
                        v.isNotBlank() -> v
                        else -> inline.replace(Regex("<[^>]+>"), "")
                    }
                }
                .toList()
            if (cells.any { it.isNotBlank() }) sb.append(cells.joinToString("\t")).append('\n')
        }
        val out = sb.toString().trim()
        if (out.isBlank()) return Extracted(note = "表格里没读到内容（可能是空的，或只有格式）")
        val capped = cap(out)
        val multi = Regex("xl/worksheets/sheet\\d+\\.xml").findAll(zipNames(bytes)).count() > 1
        return if (multi && capped.note.isBlank()) {
            capped.copy(note = "有多张工作表，这里只给了第一张（$sheetName）")
        } else capped
    }

    // ---------------------------------------------------------------- pdf（尽力而为）

    private fun fromPdf(bytes: ByteArray): Extracted {
        val content = StringBuilder()
        val raw = String(bytes, Charsets.ISO_8859_1)
        var idx = 0
        while (true) {
            val s = raw.indexOf("stream", idx)
            if (s < 0) break
            var p = s + "stream".length
            if (p < raw.length && raw[p] == '\r') p++
            if (p < raw.length && raw[p] == '\n') p++
            val e = raw.indexOf("endstream", p)
            if (e < 0) break
            val chunk = raw.substring(p, e)
            val decoded = inflateOrRaw(chunk.toByteArray(Charsets.ISO_8859_1)) ?: continue
            content.append(extractPdfText(String(decoded, Charsets.ISO_8859_1)))
            idx = e + "endstream".length
            if (content.length > MAX_CHARS * 4) break   // 够多了，别把整本 PDF 都翻一遍
        }
        val text = content.toString().trim()
        // ★ 别拿"长度"当唯一判据：一句短标题也是有效文本（第一版 20 字的门槛把它误杀过）
        if (text.isEmpty()) {
            return Extracted(
                note = "抽不出可读文本（大概是扫描件 / 图片型 PDF，或用了 CID 字体）—— " +
                    "这种要用 pdftotext/OCR；本机没有，别猜内容",
            )
        }
        val printable = text.count { it.isLetterOrDigit() || it.isWhitespace() || it in "，。、；：！？（）【】「」…—,.!?;:()[]" }
        if (printable.toDouble() / text.length < 0.6) {
            return Extracted(note = "PDF 文本层抽出来是乱码（多半是子集字体/编码）—— 别拿它当正文，建议在电脑上转成文本再发")
        }
        val cap = cap(text)
        return if (cap.note.isBlank()) cap.copy(note = "PDF 只抽到文本层（图片/扫描内容不在里面）") else cap
    }

    private fun inflateOrRaw(data: ByteArray): ByteArray? {
        // zlib 头：0x78 开头；不是就先按原始内容试
        if (data.isNotEmpty() && (data[0].toInt() and 0xFF) == 0x78) {
            val inf = Inflater()
            return runCatching {
                inf.setInput(data)
                val out = ByteArrayOutputStream()
                val buf = ByteArray(16 * 1024)
                while (!inf.finished()) {
                    val n = inf.inflate(buf)
                    if (n <= 0) break
                    out.write(buf, 0, n)
                    if (out.size() > MAX_BYTES) break
                }
                out.toByteArray()
            }.getOrNull()
        }
        return data
    }

    /** 从 PDF 内容流里抠 `(...)Tj` / `[...]TJ` 的文本 */
    private fun extractPdfText(src: String): String {
        val sb = StringBuilder()
        // (...) Tj
        Regex("""\((?:\\.|[^\\()])*\)\s*Tj""").findAll(src).forEach { m ->
            sb.append(pdfUnescape(m.value.substringBeforeLast(')').removePrefix("("))).append('\n')
        }
        // [(...) -123 (...)] TJ
        Regex("""\[(.*?)\]\s*TJ""", RegexOption.DOT_MATCHES_ALL).findAll(src).forEach { m ->
            val inner = m.groupValues[1]
            Regex("""\((?:\\.|[^\\()])*\)""").findAll(inner).forEach { p ->
                sb.append(pdfUnescape(p.value.removePrefix("(").removeSuffix(")")))
            }
            sb.append('\n')
        }
        return sb.toString()
    }

    private fun pdfUnescape(s: String): String {
        val sb = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (val n = s[i + 1]) {
                    'n' -> sb.append('\n'); 'r' -> sb.append('\r'); 't' -> sb.append('\t')
                    'b' -> sb.append('\b'); 'f' -> sb.append('\u000C')
                    '(', ')', '\\' -> sb.append(n)
                    else -> if (n in '0'..'7') {
                        // 八进制（最多 3 位）
                        var j = i + 1
                        var v = 0
                        var k = 0
                        while (j < s.length && k < 3 && s[j] in '0'..'7') {
                            v = v * 8 + (s[j] - '0'); j++; k++
                        }
                        sb.append(v.toChar()); i = j - 1
                    } else sb.append(n)
                }
                i += 2
            } else {
                sb.append(c); i++
            }
        }
        return sb.toString()
    }

    // ---------------------------------------------------------------- ZIP 小工具

    private fun zipNames(bytes: ByteArray): String = runCatching {
        val names = ArrayList<String>()
        ZipInputStream(bytes.inputStream()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                names.add(e.name)
            }
        }
        names.joinToString("\n")
    }.getOrDefault("")

    private fun zipEntry(bytes: ByteArray, name: String): String? = runCatching {
        ZipInputStream(bytes.inputStream()).use { z ->
            while (true) {
                val e = z.nextEntry ?: break
                if (e.name == name) {
                    val out = ByteArrayOutputStream()
                    val buf = ByteArray(16 * 1024)
                    while (true) {
                        val n = z.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        if (out.size() > MAX_BYTES) break
                    }
                    return@use out.toString(Charsets.UTF_8.name())
                }
            }
            null
        }
    }.getOrNull()

    private fun unescapeXml(s: String): String = s
        .replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"")
        .replace("&apos;", "'").replace("&#160;", " ")
        .replace(Regex("&#x([0-9a-fA-F]+);")) { m ->
            (m.groupValues[1].toIntOrNull(16) ?: 32).toChar().toString()
        }
        .replace(Regex("&#(\\d+);")) { m ->
            (m.groupValues[1].toIntOrNull() ?: 32).toChar().toString()
        }
        .replace("&amp;", "&")
}
