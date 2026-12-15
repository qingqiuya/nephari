package top.nephari.tools

import android.content.Context
import okhttp3.MediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit

/**
 * ★★ 2026-12-06：`web_visit` —— **抓网页正文给模型读**。
 *
 * 为什么要有它：`web_search` 只回标题 + 链接 + 摘要，模型**点不进去**；
 *   沙盒里的 curl 拿到的是整坨 HTML（标签/脚本/样式全在里面，正文被埋住），沙盒不可用时更是没路。
 *   ⇒ 这儿只做一件事：**GET 一个 http(s) 链接 → 抽成可读文本**。
 *
 * ★ 口径（都写死在这，不猜）：
 *   · 只认 `http://` / `https://`；`file://` / `content://` / `javascript:` 一律拒（别让它变成读本地文件的旁路）
 *   · 只读前 [MAX_BYTES] 字节（网页动辄几 MB，全塞进上下文没意义）；超了在结果里**如实说明**
 *   · 按 Content-Type 分流：HTML 抽正文；文本类原样；PDF / 图片 / 二进制**说清楚不支持**
 *   · 异常一律折成一句人话返回（`runCatching` 兜住）—— ✗ 不抛给上层，✗ 不让工具调用崩
 *   · 超长正文走 [ToolOutputs.spill] 落盘（和 `sandbox_exec` 同一套），模型用 `tool_output_read` 翻页读
 *
 * ★ 不做什么（免得模型误以为它能干）：不执行 JS、不带登录态、不过反爬。
 *   动态渲染的页面（内容全靠脚本拼）**抽不到正文是正常的**，结果里会提示这一点。
 */
object WebVisit {

    /** 单次最多读多少字节（5MB）—— 超过就截断，并在结果里注明 */
    internal const val MAX_BYTES = 5 * 1024 * 1024

    /** `max_chars` 的下限 / 上限（下限防模型只要几十字看不出东西，上限防一口气倒进上下文） */
    internal const val MIN_CHARS = 1000
    internal const val MAX_CHARS = 40000

    /** 默认返回多少字（和 `ToolOutputs.PREVIEW_CHARS` 同量级，模型侧不再二次截断） */
    internal const val DEFAULT_CHARS = 8000

    /** ★ 常见桌面 Chrome 的 UA —— 不少站点对空 UA / 爬虫 UA 直接 403 */
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/126.0.0.0 Safari/537.36"

    /** 连接 10s / 读 30s：慢站别把整轮对话拖死 */
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** 按 Content-Type 认作 HTML 的那几种 */
    private val HTML_MIMES = setOf("text/html", "application/xhtml+xml", "application/xml+xhtml")

    /** 按 Content-Type 认作"能直接给模型读"的文本类 */
    private val TEXT_MIMES = setOf(
        "application/json", "application/xml", "application/csv", "application/x-ndjson",
        "application/javascript", "application/x-yaml", "application/yaml",
    )

    /** 内联 MIME：`text/html; charset=utf-8` → `text/html` */
    private fun mimeOf(ct: MediaType?): String =
        ct?.toString()?.substringBefore(';')?.trim()?.lowercase().orEmpty()

    // ==================== 入口 ====================

    /**
     * 抓一个网页，回给模型看的文本。
     *
     * @param ctx App 上下文（落盘用 `filesDir/toolout`）；**拿不到就退化成普通截断**，不假装存过
     * @param url 要读的地址（只认 http / https）
     * @param maxChars 正文最多返回多少字（夹在 [MIN_CHARS]..[MAX_CHARS]）
     */
    fun run(ctx: Context?, url: String, maxChars: Int = DEFAULT_CHARS): String {
        val limit = maxChars.coerceIn(MIN_CHARS, MAX_CHARS)
        val target = url.trim()
        if (target.isEmpty()) return "读取失败：缺少网址（要给 http:// 或 https:// 开头的完整链接）"
        val lower = target.lowercase()
        if (!lower.startsWith("http://") && !lower.startsWith("https://")) {
            return "读取失败：只认 http:// 和 https:// 的网页。`" + target.take(60) + "` 这种协议不行" +
                "（file:// / content:// / javascript: 一律拒 —— 这不是读本地文件的工具）。"
        }
        val req = try {
            Request.Builder()
                .url(target)
                .get()
                .header("User-Agent", UA)
                .header(
                    "Accept",
                    "text/html,application/xhtml+xml,application/xml;q=0.9,text/plain;q=0.8,*/*;q=0.5",
                )
                .header("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
                .build()
        } catch (e: Exception) {
            // 地址本身不合法（空格 / 非法字符 / 只写了个域名没 scheme 之外的问题）
            return "网址不合法：" + (e.message ?: e.javaClass.simpleName)
        }
        return runCatching {
            http.newCall(req).execute().use { resp -> readResponse(ctx, resp, limit) }
        }.getOrElse { e ->
            // ★ 连不上 / 超时 / DNS / TLS 证书 —— 都把原因原样带出来，别只说"失败了"
            "抓取失败：" + (e.message ?: e.javaClass.simpleName)
        }
    }

    // ==================== 抓取 ====================

    private fun readResponse(ctx: Context?, resp: Response, limit: Int): String {
        val finalUrl = resp.request.url.toString()
        // ★ 兼容两种 OkHttp 声明（body 可能为空）—— 没 body 就如实说，别硬解
        val body = resp.body ?: return "抓取失败：HTTP " + resp.code + " 没有返回内容（空 body）"
        val ct = body.contentType()
        val mime = mimeOf(ct)
        val declaredLen = runCatching { body.contentLength() }.getOrDefault(-1L)

        if (!resp.isSuccessful) {
            // ★ 失败页也可能有有用的原因（403 说明被拦、404 说明地址错了）⇒ 带一小段站点回的内容
            val snippet = runCatching {
                // ★ 只要开头一小段（取 200 字就够），不为一段错误页读满 5MB
                body.byteStream().use { readLimited(it, 4096).first }
            }.getOrNull()
            val head = snippet?.let { decode(it, ct, isHtml = false) }
                ?.replace(WHITESPACE, " ")?.trim().orEmpty()
            return buildString {
                append("抓取失败：HTTP ").append(resp.code)
                if (resp.message.isNotBlank()) append(' ').append(resp.message)
                append("\nURL: ").append(finalUrl)
                if (mime.isNotEmpty()) append("\n类型: ").append(mime)
                if (head.isNotEmpty()) append("\n站点回的内容开头：").append(head.take(200))
            }
        }

        // ★ PDF：直接给模型没用（二进制流），要它自己走「先下载 → 再用 local_pdf 读」
        if (mime == "application/pdf" || mime == "application/x-pdf") {
            return buildString {
                append("【网页】").append("(PDF 文件)").append('\n')
                append("URL: ").append(finalUrl).append('\n')
                append("这是 PDF").append(sizeHint(declaredLen)).append("，直接把 PDF 塞给模型没用。\n")
                append("要读它：先把文件下载到手机，再用 local_pdf 工具（info 看几页/有无文本层，text 读指定页，")
                append("扫描版用 render 渲染成图交给看图模型）。")
            }
        }

        // ★ 其它非文本（图片 / 音视频 / 压缩包 / 二进制）：说清类型和大小，明确不支持
        val isText = mime.isEmpty() || mime.startsWith("text/") || mime in TEXT_MIMES
        if (!isText) {
            return buildString {
                append("【网页】").append("(非文本)").append('\n')
                append("URL: ").append(finalUrl).append('\n')
                append("这个地址回的是 `").append(if (mime.isEmpty()) "未知类型" else mime).append('`')
                append(sizeHint(declaredLen)).append("，不是网页正文 —— web_visit 只读文本，")
                append("图片 / 音视频 / 二进制都没有可读内容。")
            }
        }

        // ★ 读前 5MB（超出的部分丢弃，并在结果里说明）
        val (bytes, overBytes) = body.byteStream().use { readLimited(it, MAX_BYTES) }
        val isHtmlMime = mime in HTML_MIMES
        val raw = decode(bytes, ct, isHtml = isHtmlMime || mime.isEmpty())
        // ★ 没有 Content-Type（或类型写错）时按内容认：开头像 HTML 就当 HTML 抽
        val isHtml = isHtmlMime ||
            (mime.isEmpty() || mime == "text/plain" || mime == "application/xml") && looksLikeHtml(raw)

        val title: String
        val content: String
        if (isHtml) {
            title = htmlTitle(raw).ifBlank { "(无标题)" }
            content = htmlToText(raw)
        } else {
            title = "(无标题)"
            content = raw.trim()
        }

        if (content.isEmpty()) {
            return buildString {
                append("【网页】").append(title).append('\n')
                append("URL: ").append(finalUrl).append('\n')
                append("（没抽出可用正文：可能全是脚本/样式，或内容要靠 JS 渲染才出来 —— 这个工具不执行 JS。）")
                if (overBytes) append(overBytesHint(declaredLen))
            }
        }
        return render(ctx, title, finalUrl, content, limit, overBytes, declaredLen)
    }

    /** 拼给模型看的最终文本（短 ⇒ 直接放；长 ⇒ 落盘 + 翻页提示；落不了盘 ⇒ 普通截断） */
    private fun render(
        ctx: Context?,
        title: String,
        finalUrl: String,
        content: String,
        limit: Int,
        overBytes: Boolean,
        declaredLen: Long,
    ): String = buildString {
        append("【网页】").append(title.trim().ifBlank { "(无标题)" }).append('\n')
        append("URL: ").append(finalUrl).append('\n')
        val spill = if (content.length > limit && ctx != null) {
            runCatching {
                ToolOutputs.spill(File(ctx.filesDir, ToolOutputs.DIR_NAME), "web_visit", content, limit)
            }.getOrNull()
        } else null
        when {
            content.length <= limit -> {
                append("（正文共 ").append(content.length).append(" 字）\n")
                append(content)
            }
            // ★ 落盘成功 ⇒ preview 里自带「正文共 N 字 / 存在 #xxx / 怎么翻页读」，直接用它，别再说一遍
            spill != null && spill.id != null -> append(spill.preview)
            else -> {
                append("（正文共 ").append(content.length).append(" 字，此处只显示前 ")
                    .append(limit).append(" 字）\n")
                append(head(content, limit))
                append("\n…（已截断）")
            }
        }
        if (overBytes) append(overBytesHint(declaredLen))
    }

    private fun overBytesHint(declaredLen: Long): String {
        val mb = MAX_BYTES / (1024 * 1024)
        val total = if (declaredLen > 0) "，这个文件共 $declaredLen 字节" else ""
        return "\n（★ 本次只读了前 ${mb}MB$total —— 后面的没读）"
    }

    private fun sizeHint(declaredLen: Long): String =
        if (declaredLen >= 0) "（${declaredLen} 字节）" else ""

    // ==================== 读 + 解码 ====================

    /** 最多读 [limit] 字节；返回（读到的字节, 是否还有更多没读） */
    private fun readLimited(src: InputStream, limit: Int): Pair<ByteArray, Boolean> {
        val out = ByteArrayOutputStream()
        val chunk = ByteArray(16 * 1024)
        var total = 0
        var over = false
        while (true) {
            val n = src.read(chunk)
            if (n < 0) break
            if (total + n > limit) {
                val room = limit - total
                if (room > 0) out.write(chunk, 0, room)
                over = true
                break
            }
            out.write(chunk, 0, n)
            total += n
        }
        return out.toByteArray() to over
    }

    /**
     * 字节 → 字符串。编码优先级：Content-Type 里的 charset → HTML 里 `<meta charset>` 的声明 → UTF-8。
     * 解不出来就按 UTF-8 硬解（宁可有个别乱码，也别整个失败）。
     */
    private fun decode(bytes: ByteArray, ct: MediaType?, isHtml: Boolean): String {
        val declared = ct?.parameter("charset")
            ?.let { name -> runCatching { Charset.forName(name) }.getOrNull() }
        val cs = declared
            ?: (if (isHtml) sniffCharset(bytes) else null)
            ?: Charsets.UTF_8
        return runCatching { String(bytes, cs) }.getOrDefault(String(bytes, Charsets.UTF_8))
    }

    /** 从 HTML 前 4KB 的 `<meta ... charset=xxx>` 里嗅编码（GBK 之类没声明就真是乱码了） */
    private fun sniffCharset(bytes: ByteArray): Charset? {
        if (bytes.isEmpty()) return null
        val probe = String(bytes, 0, minOf(bytes.size, 4096), Charsets.ISO_8859_1)
        val m = META_CHARSET.find(probe) ?: return null
        return runCatching { Charset.forName(m.groupValues[1]) }.getOrNull()
    }

    /** 开头像不像 HTML（没有 Content-Type 时用来兜底判断） */
    private fun looksLikeHtml(text: String): Boolean {
        val head = text.take(2048).trimStart().lowercase()
        return head.startsWith("<!doctype html") || head.startsWith("<html") ||
            head.contains("<head") || head.contains("<body")
    }

    // ==================== 正文抽取（纯函数，单测重点） ====================

    /**
     * HTML → 可读纯文本。
     *
     * 顺序不能乱：**先整块删掉**脚本/样式这类"内容不能留"的，再把块级标签换成换行，
     * 然后去掉剩下的所有标签，最后才反转义实体 —— 反早了，`&lt;script&gt;` 会被当成真标签删掉。
     */
    internal fun htmlToText(html: String): String {
        if (html.isEmpty()) return ""
        var s = html
        // ① 注释：连内容一起去（<!-- ... -->）；换空串，免得把前后两个字粘成一个词
        s = COMMENT.replace(s, "")
        // ② 整块丢弃：脚本 / 样式 / noscript / svg / head（标题另有 htmlTitle 取，正文里不要它）
        s = DROP_BLOCK.replace(s, "\n")
        // ③ 列表项：<li> 起一个新行 + `· ` 前缀；</li> 直接兑掉（否则会和 <li> 的换行叠成空行）
        //   ★ HTML 里 </li> 常可省 ⇒ 两种写法都要得到「一行一项」
        s = LI_CLOSE.replace(s, "")
        s = LI_OPEN.replace(s, "\n· ")
        // ④ 块级标签 ⇒ 换行；<br> / <hr> 同理
        s = BLOCK.replace(s, "\n")
        // ⑤ 表格单元格之间留个空格，别把两格的字粘一起
        s = CELL_END.replace(s, " ")
        // ⑥ 去掉剩余所有标签
        s = TAG.replace(s, "")
        // ⑦ 反转义实体
        s = unescapeEntities(s)
        // ⑧ 每行 trim、连续空行压到最多一个、整体 trim
        return tidyLines(s)
    }

    /** 从 HTML 里取 `<title>`（取不到 = 空串，由调用方决定写「(无标题)」） */
    internal fun htmlTitle(html: String): String {
        val m = TITLE.find(html) ?: return ""
        val t = unescapeEntities(TAG.replace(m.groupValues[1], ""))
        return t.replace(WHITESPACE, " ").trim()
    }

    /** 实体反转义：常见命名实体 + 数字实体（`&#39;` / `&#x27;`）；只过一遍，`&amp;lt;` 不会被二次解开 */
    private fun unescapeEntities(s: String): String {
        if (!s.contains('&')) return s
        var out = NAMED_ENTITY.replace(s) { m ->
            when (m.groupValues[1].lowercase()) {
                "nbsp" -> " "
                "amp" -> "&"
                "lt" -> "<"
                "gt" -> ">"
                "quot" -> "\""
                "apos" -> "'"
                "mdash" -> "—"
                "ndash" -> "–"
                "hellip" -> "…"
                "middot" -> "·"
                "laquo" -> "«"
                "raquo" -> "»"
                "ldquo" -> "“"
                "rdquo" -> "”"
                else -> m.value
            }
        }
        out = NUM_ENTITY.replace(out) { m ->
            val code = if (m.groupValues[1].isNotEmpty())
                m.groupValues[1].toIntOrNull(16) else m.groupValues[2].toIntOrNull()
            val ch = code?.takeIf { it in 1..0x10FFFF }?.let { c ->
                runCatching { String(Character.toChars(c)) }.getOrNull()
            }
            ch ?: m.value
        }
        return out
    }

    /** 每行 trim；连续空行最多留一个空行（即最多两个连续 `\n`）；首尾空白去掉 */
    private fun tidyLines(s: String): String {
        val out = StringBuilder()
        var afterBlank = true   // 开头/上一个输出是空行 ⇒ 不再重复插空行
        for (raw in s.split('\n')) {
            val line = raw.trim()
            if (line.isEmpty()) {
                if (!afterBlank) {
                    out.append('\n')
                    afterBlank = true
                }
            } else {
                out.append(line).append('\n')
                afterBlank = false
            }
        }
        return out.toString().trim()
    }

    /** 取前 n 个字，**不把代理对劈开**（否则预览末尾会多一个方块） */
    private fun head(text: String, n: Int): String {
        if (n >= text.length) return text
        var end = n.coerceAtLeast(0)
        if (end > 0 && text[end - 1].code in 0xD800..0xDBFF) end -= 1
        return text.substring(0, end)
    }

    // ==================== 正则 ====================

    private val IGN = setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
    private val COMMENT = Regex("<!--.*?-->", IGN)
    private val DROP_BLOCK = Regex(
        "<(script|style|noscript|svg|head|title)\\b[^>]*>.*?</\\1\\s*>", IGN,
    )
    private val LI_OPEN = Regex("<li\\b[^>]*>", setOf(RegexOption.IGNORE_CASE))
    private val LI_CLOSE = Regex("</li\\s*>", setOf(RegexOption.IGNORE_CASE))
    private val BLOCK = Regex(
        "</(?:p|div|tr|h[1-6]|section|article|table|thead|tbody|tfoot|blockquote|pre|ul|ol|dl|dt|dd|" +
            "header|footer|nav|main|aside|figure|figcaption|form|fieldset|address|option|select|textarea)>" +
            "|<br\\s*/?>|<hr\\s*/?>",
        setOf(RegexOption.IGNORE_CASE),
    )
    private val CELL_END = Regex("</(?:td|th)>", setOf(RegexOption.IGNORE_CASE))
    private val TAG = Regex("<[^>]+>")
    private val TITLE = Regex("<title\\b[^>]*>(.*?)</title\\s*>", IGN)
    private val NAMED_ENTITY = Regex(
        "&(nbsp|amp|lt|gt|quot|apos|mdash|ndash|hellip|middot|laquo|raquo|ldquo|rdquo);",
        setOf(RegexOption.IGNORE_CASE),
    )
    private val NUM_ENTITY = Regex("&#(?:[xX]([0-9a-fA-F]{1,6})|(\\d{1,7}));")
    private val META_CHARSET = Regex(
        "charset\\s*=\\s*[\"']?([A-Za-z0-9._-]+)", setOf(RegexOption.IGNORE_CASE),
    )
    private val WHITESPACE = Regex("\\s+")
}
