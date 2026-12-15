package top.nephari.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.text.InlineTextContent
import androidx.compose.foundation.text.appendInlineContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.isSpecified
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.Placeholder
import androidx.compose.ui.text.PlaceholderVerticalAlign
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.unit.TextUnit
import me.rerere.bettertext.latex.LatexBlock
import me.rerere.bettertext.latex.LatexInline
import me.rerere.bettertext.text.BetterInline
import me.rerere.bettertext.text.BetterSelectionContainer
import me.rerere.bettertext.text.BetterText
import me.rerere.bettertext.text.appendInline

/**
 * RichBody —— 气泡正文的富文本渲染（2026-11-27 重做）
 *
 * 背景：到 r321 为止，气泡正文就是**一整块 `Text`** ⇒ `**加粗**` 原样出两个星号、
 * 代码块没有等宽、链接点不动、表格是竖线乱码。Markdown.kt，
 * 但**不引第三方库**（本项目依赖一直克制），自己拆块 + 自己解析行内样式。
 *
 * 分两层：
 *  ① **块**：段落 / 标题 / 列表 / 引用 / 代码围栏 / 表格 / 分割线
 *  ② **行内**：**加粗** · *斜体* · ~~删除线~~ · `行内代码` · [文字](链接)
 *
 * ★ 流式：`streaming=true` 时，**没闭合的围栏不算代码块**（模型正在写），
 *   先按纯文本显示 + 行尾光标；闭合了才切成代码块/图表。这样不会一坨语法错误在闪。
 * ★ 图表（mermaid / echarts）先按代码块渲染，`ChartView` 接上后在此处分流 —— 见 [ChartLangs]。
 */

// ---------------- 块模型 ----------------

internal sealed interface MdBlock {
    data class Para(val text: String) : MdBlock
    data class Heading(val level: Int, val text: String) : MdBlock
    /** ordered=true ⇒ 有序列表；items 里的编号在渲染时自己出，不依赖原文数字 */
    data class ListBlock(val ordered: Boolean, val items: List<String>) : MdBlock
    data class Quote(val text: String) : MdBlock
    data class Code(val lang: String, val code: String, val closed: Boolean) : MdBlock
    data class Table(val header: List<String>, val rows: List<List<String>>) : MdBlock
    data object Rule : MdBlock
    /** 独立成行的公式（`$$…$$` / `\[…\]`）；`closed=false` ⇒ 模型还在写 */
    data class Math(val latex: String, val closed: Boolean) : MdBlock
    /** ★ beta 0.5.0：独立成行的图片 `![说明](来源)` */
    data class Image(val alt: String, val src: String) : MdBlock
    /** ★ beta 0.5.2：独立成行的音频（同一条 `![说明](来源)` 语法，按扩展名分流） */
    data class Audio(val alt: String, val src: String) : MdBlock
    /** ★★ 2026-12-05：独立成行的视频（同一条语法；`video_gen` 的落点 + 手贴的 mp4 链接） */
    data class Video(val alt: String, val src: String) : MdBlock
}

/** 会交给 WebView 渲染的语言（先按代码块显示，ChartView 接上后分流） */
internal val ChartLangs = setOf("mermaid", "echarts", "chart", "graphviz", "dot")

// ---------------- 解析 ----------------

private val FENCE = Regex("^\\s*```\\s*([A-Za-z0-9_+\\-]*)\\s*$")
private val HEADING = Regex("^\\s{0,3}(#{1,6})\\s+(.*)$")
private val BULLET = Regex("^\\s*([-*+])\\s+(.*)$")
private val ORDERED = Regex("^\\s*(\\d{1,3})[.)]\\s+(.*)$")
private val QUOTE = Regex("^\\s*>\\s?(.*)$")
private val RULE = Regex("^\\s{0,3}(-{3,}|\\*{3,}|_{3,})\\s*$")
/** ★ 整行图片：`![说明](来源)`（来源里允许括号外的空白，不许换行） */
private val IMAGE_LINE = Regex("^!\\[([^\\]]*)]\\(([^)\\n]+)\\)$")

private val TABLE_SEP = Regex("^\\s*\\|?\\s*:?-{2,}:?\\s*(\\|\\s*:?-{2,}:?\\s*)*\\|?\\s*$")

/** 把一段 markdown 切成块。`streaming=true` 时末尾没闭合的围栏标成 closed=false。 */
internal fun parseBlocks(src: String, streaming: Boolean): List<MdBlock> {
    if (src.isBlank()) return emptyList()
    val lines = src.replace("\r\n", "\n").split('\n')
    val out = ArrayList<MdBlock>()
    var i = 0

    fun flushPara(buf: MutableList<String>) {
        if (buf.isNotEmpty()) {
            out += MdBlock.Para(buf.joinToString("\n").trim())
            buf.clear()
        }
    }

    val para = ArrayList<String>()
    while (i < lines.size) {
        val line = lines[i]

        // ① 围栏（开）
        val f = FENCE.matchEntire(line)
        if (f != null) {
            flushPara(para)
            val lang = f.groupValues[1].lowercase()
            val body = ArrayList<String>()
            var closed = false
            var j = i + 1
            while (j < lines.size) {
                if (FENCE.matches(lines[j])) { closed = true; break }
                body += lines[j]
                j++
            }
            // ★ 流式时没闭合：说明模型正在写 ⇒ 当普通段落显示（带光标），不切代码块
            if (!closed && streaming) {
                out += MdBlock.Para(body.joinToString("\n"))
            } else {
                out += MdBlock.Code(lang, body.joinToString("\n"), closed)
            }
            i = if (closed) j + 1 else j
            continue
        }

        // ①'' 独立成行的图片：`![说明](来源)` —— 只认**整行只有图片**那种（夹在句子中间的不算，别乱吞正文）
        val imgM = IMAGE_LINE.matchEntire(line.trim())
        if (imgM != null) {
            flushPara(para)
            val alt = imgM.groupValues[1].trim()
            val src = imgM.groupValues[2].trim()
            // ★ beta 0.5.2：同一条语法，按扩展名分流 —— 音频画播放器（见 AudioBlock）
            // ★★ 2026-12-05：视频也走这条（见 VideoBlock；xAI/生图都是 mp4）
            val kind = top.nephari.data.mediaKindOfPath(src)
            when {
                kind == top.nephari.data.MediaKind.VIDEO -> out += MdBlock.Video(alt, src)
                AudioKind.isAudio(src) -> out += MdBlock.Audio(alt, src)
                else -> out += MdBlock.Image(alt, src)
            }
            i++
            continue
        }

        // ①' 独立公式：`$$ … $$` / `\[ … \]`（模型写数学时最常用的两种）
        //   ★ 跟围栏一样：**没闭合且还在流式** ⇒ 先当普通段落显示，别把一坨 `$$` 闪给人看
        val tl = line.trim()
        if (tl.startsWith("$$") || tl.startsWith("\\[")) {
            flushPara(para)
            val mark = if (tl.startsWith("$$")) "$$" else "\\["
            val close = if (mark == "$$") "$$" else "\\]"
            val buf = ArrayList<String>()
            var closed = false
            var j = i
            var cur = tl.removePrefix(mark)
            while (true) {
                val k = cur.indexOf(close)
                if (k >= 0) { buf += cur.substring(0, k); closed = true; break }
                buf += cur
                j++
                if (j >= lines.size) break
                cur = lines[j]
            }
            if (!closed && streaming) {
                out += MdBlock.Para(lines.subList(i, minOf(j + 1, lines.size)).joinToString("\n"))
            } else {
                out += MdBlock.Math(buf.joinToString("\n").trim(), closed)
            }
            i = minOf(j + 1, lines.size)
            continue
        }

        // ② 分割线
        if (RULE.matches(line)) { flushPara(para); out += MdBlock.Rule; i++; continue }

        // ③ 标题
        val h = HEADING.matchEntire(line)
        if (h != null) {
            flushPara(para)
            out += MdBlock.Heading(h.groupValues[1].length, h.groupValues[2].trim())
            i++
            continue
        }

        // ④ 表格（表头 + 分隔行 + 数据行）
        if (line.contains('|') && i + 1 < lines.size && TABLE_SEP.matches(lines[i + 1])) {
            flushPara(para)
            val header = splitRow(line)
            val rows = ArrayList<List<String>>()
            var j = i + 2
            while (j < lines.size && lines[j].contains('|') && lines[j].isNotBlank()) {
                rows += splitRow(lines[j]); j++
            }
            out += MdBlock.Table(header, rows)
            i = j
            continue
        }

        // ⑤ 引用
        val q = QUOTE.matchEntire(line)
        if (q != null) {
            flushPara(para)
            val buf = ArrayList<String>()
            var j = i
            while (j < lines.size) {
                val m = QUOTE.matchEntire(lines[j]) ?: break
                buf += m.groupValues[1]; j++
            }
            out += MdBlock.Quote(buf.joinToString("\n").trim())
            i = j
            continue
        }

        // ⑥ 列表（连续同类项合成一块）
        val b0 = BULLET.matchEntire(line)
        val o0 = ORDERED.matchEntire(line)
        if (b0 != null || o0 != null) {
            flushPara(para)
            val ordered = b0 == null
            val items = ArrayList<String>()
            var j = i
            while (j < lines.size) {
                val bm = BULLET.matchEntire(lines[j])
                val om = ORDERED.matchEntire(lines[j])
                if (ordered && om != null) { items += om.groupValues[2]; j++; continue }
                if (!ordered && bm != null) { items += bm.groupValues[2]; j++; continue }
                // 续行（缩进的非空行）并到上一项
                if (lines[j].isNotBlank() && lines[j].startsWith("  ") && items.isNotEmpty()) {
                    items[items.size - 1] = items.last() + " " + lines[j].trim(); j++; continue
                }
                break
            }
            out += MdBlock.ListBlock(ordered, items)
            i = j
            continue
        }

        // ⑦ 空行 ⇒ 段落断
        if (line.isBlank()) { flushPara(para); i++; continue }

        // ⑧ 普通段落行
        para += line
        i++
    }
    flushPara(para)
    return out
}

private fun splitRow(line: String): List<String> =
    line.trim().trim('|').split('|').map { it.trim() }

// ---------------- 行内解析 ----------------

private val INLINE_CODE = Regex("`([^`]+)`")
private val LINK = Regex("\\[([^\\]]+)]\\(([^)\\s]+)\\)")
private val AUTO_URL = Regex("https?://[^\\s<>()\\[\\]]+")

/**
 * 行内样式 → AnnotatedString。支持 **加粗** / __加粗__ / *斜体* / _斜体_ / ~~删除线~~ /
 * `行内代码` / [文字](链接) / 裸链接。不追求 100% CommonMark，够聊天用。
 */
/**
 * 行内样式 → AnnotatedString。支持 **加粗** / __加粗__ / *斜体* / _斜体_ / ~~删除线~~ /
 * `行内代码` / [文字](链接) / 裸链接 / **公式 `$…$`、`\(…\)`**。不追求 100% CommonMark，够聊天用。
 *
 * 公式只在传了 [math] + [ctx] 时才认（否则 `$` 原样显示）：认了就把这段公式换成一个
 * `DrawnInline` 占位（`LatexInline`），由 `BetterText` 在**基线**上画出来；
 * 公式源码同时当 altText 存着（复制时有字、语义上有内容）。
 */
internal fun inlineMd(
    src: String,
    mono: Boolean = false,
    linkColor: Color = Color.Unspecified,
    codeBg: Color = Color.Unspecified,
    math: MutableMap<String, BetterInline>? = null,
    ctx: android.content.Context? = null,
): AnnotatedString = buildAnnotatedString {
    var i = 0
    val s = src

    /** 公式 → 行内占位 id；排版失败（KaTeX 语法不认）就返回 null，退回显示源码 */
    fun putMath(latex: String): String? {
        if (math == null || ctx == null || latex.isBlank()) return null
        val inline = runCatching { LatexInline.cached(latex, ctx) }.getOrNull() ?: return null
        val id = "m${math.size}"
        math[id] = inline
        return id
    }

    while (i < s.length) {
        // 行内代码优先（里面不做别的解析）
        if (s[i] == '`') {
            val end = s.indexOf('`', i + 1)
            if (end > i) {
                val code = s.substring(i + 1, end)
                withStyle(
                    SpanStyle(
                        fontFamily = FontFamily.Monospace,
                        background = codeBg,
                    )
                ) { append(code) }
                i = end + 1
                continue
            }
        }
        // \[…\] 这种行内写法（模型偶尔用）：整行已是块级，这里只处理嵌套场景
        // 转义美元：`\$` 就是钱/字面量，不是公式
        if (s.startsWith("\\$", i)) { append('$'); i += 2; continue }
        // 公式 \( … \)
        if (s.startsWith("\\(", i)) {
            val end = s.indexOf("\\)", i + 2)
            if (end > i + 1) {
                val latex = s.substring(i + 2, end)
                val id = putMath(latex)
                if (id != null) { appendInline(id, latex); i = end + 2; continue }
            }
        }
        // 公式 $ … $ ：第一条不收跨行；第二条不许以空白贴边（躲开 "$5 和 $10" 这种钱数）；
        // `$$` 跳过（那是块级，由 parseBlocks 拿）；`\$` 当字面美元符号
        if (s[i] == '$') {
            if (i > 0 && s[i - 1] == '\\') { append('$'); i++; continue }
            if (i + 1 < s.length && s[i + 1] != '$' && !s[i + 1].isWhitespace()) {
                var j = i + 1
                var end = -1
                while (j < s.length) {
                    if (s[j] == '\n') break
                    if (s[j] == '$' && s[j - 1] != '\\' && !s[j - 1].isWhitespace()) { end = j; break }
                    j++
                }
                if (end > i + 1) {
                    val latex = s.substring(i + 1, end)
                    val id = putMath(latex)
                    if (id != null) { appendInline(id, latex); i = end + 1; continue }
                }
            }
        }
        // 链接 [文字](url)
        if (s[i] == '[') {
            val m = LINK.find(s.substring(i))
            if (m != null && m.range.first == 0) {
                val text = m.groupValues[1]
                val url = m.groupValues[2]
                withLink(
                    LinkAnnotation.Url(
                        url = url,
                        styles = TextLinkStyles(
                            style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
                        )
                    )
                ) { append(text) }
                i += m.value.length
                continue
            }
        }
        // 加粗 ** 或 __
        if ((s.startsWith("**", i) || s.startsWith("__", i))) {
            val tok = s.substring(i, i + 2)
            val end = s.indexOf(tok, i + 2)
            if (end > i + 2) {
                val inner = s.substring(i + 2, end)
                withStyle(SpanStyle(fontWeight = FontWeight.Bold)) { append(inlineMd(inner, mono, linkColor, codeBg, math, ctx)) }
                i = end + 2
                continue
            }
        }
        // 删除线 ~~
        if (s.startsWith("~~", i)) {
            val end = s.indexOf("~~", i + 2)
            if (end > i + 2) {
                val inner = s.substring(i + 2, end)
                withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { append(inner) }
                i = end + 2
                continue
            }
        }
        // 斜体 * 或 _
        if (s[i] == '*' || s[i] == '_') {
            val tok = s[i]
            val end = s.indexOf(tok, i + 1)
            if (end > i + 1) {
                val inner = s.substring(i + 1, end)
                withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append(inner) }
                i = end + 1
                continue
            }
        }
        // 裸链接
        if (s.startsWith("http", i)) {
            val m = AUTO_URL.find(s.substring(i))
            if (m != null && m.range.first == 0) {
                val url = m.value
                withLink(
                    LinkAnnotation.Url(
                        url = url,
                        styles = TextLinkStyles(
                            style = SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline)
                        )
                    )
                ) { append(url) }
                i += url.length
                continue
            }
        }
        append(s[i])
        i++
    }
}

// ---------------- 渲染 ----------------

/**
 * 气泡正文。`streaming=true` ⇒ 末尾挂光标（沿用 GenAnim 的观感，块内联不抖）。
 * `mine=true`（用户自己发的）⇒ 不做任何 markdown 解读，原样显示（原文里带星号是常态）。
 */
@Composable
fun RichBody(
    text: String,
    streaming: Boolean = false,
    mine: Boolean = false,
    fontSize: TextUnit = Neph.type.body.fontSize,
) {
    if (mine || text.isBlank()) {
        SelectionContainer { StreamingText(text, streaming = streaming, fontSize = fontSize) }
        return
    }
    val blocks = remember(text, streaming) { parseBlocks(text, streaming) }
    val cs = MaterialTheme.colorScheme
    Column(verticalArrangement = Arrangement.spacedBy(Neph.spacing.space2)) {
        blocks.forEachIndexed { idx, b ->
            val last = idx == blocks.lastIndex
            when (b) {
                is MdBlock.Para -> MdText(
                    b.text,
                    fontSize = fontSize,
                    streaming = streaming && last,
                )
                is MdBlock.Heading -> MdText(
                    b.text,
                    fontSize = if (b.level == 1) Neph.type.h1.fontSize else Neph.type.h2.fontSize,
                    color = cs.onSurface,
                    fontWeight = FontWeight.SemiBold,
                )
                is MdBlock.ListBlock -> Column(verticalArrangement = Arrangement.spacedBy(Neph.spacing.space1)) {
                    b.items.forEachIndexed { n, item ->
                        Row {
                            Text(
                                if (b.ordered) "${n + 1}. " else "• ",
                                fontSize = fontSize, color = cs.onSurfaceVariant,
                            )
                            MdText(item, fontSize = fontSize, color = cs.onSurface)
                        }
                    }
                }
                is MdBlock.Quote -> Row(Modifier.height(IntrinsicSize.Min)) {
                    Box(
                        Modifier
                            .fillMaxHeight()
                            .width(3.dp)
                            .padding(end = 8.dp)
                            .background(cs.outline)
                    )
                    MdText(
                        b.text,
                        fontSize = fontSize,
                        color = cs.onSurfaceVariant,
                        italic = true,
                    )
                }
                is MdBlock.Code ->
                    // ★ 图表：闭合的 mermaid/echarts 交给 WebView 渲染；没闭合（还在写）先当代码看
                    if (b.closed && ChartLangs.contains(b.lang)) ChartView(kind = b.lang, code = b.code)
                    else CodeBlock(lang = b.lang, code = b.code, closed = b.closed)
                // ★ 公式：独立成行的走 LatexBlock（居中，太宽自己横向滚）
                is MdBlock.Math -> SelectionContainer {
                    LatexBlock(
                        latex = b.latex,
                        modifier = Modifier.fillMaxWidth(),
                        fontSize = fontSize,
                        color = cs.onSurface,
                    )
                }
                // ★ 图片：独立成行时按图块画（png/jpg/webp/heif + svg，见 ChatImage）
                is MdBlock.Image -> ImageBlock(spec = b.src, alt = b.alt)
                is MdBlock.Audio -> AudioBlock(spec = b.src, alt = b.alt)
                is MdBlock.Video -> VideoBlock(spec = b.src, alt = b.alt)
                is MdBlock.Table -> TableBlock(b.header, b.rows, fontSize)
                is MdBlock.Rule -> HorizontalDivider(color = cs.outline.copy(alpha = 0.4f))
            }
        }
    }
}

// ---------------- 正文（带公式）----------------

/** 流式光标在 Compose `Text` 里的占位 id */
private const val CURSOR_ID = "cursor"

/**
 * 一段行内文本（段落 / 标题 / 列表项 / 引用 / 表格单元格）—— 两条路：
 *  ① **没有公式**（绝大多数）：原路不变，Compose `Text` + 流式光标占位
 *  ② **有 `$…$` / `\(…\)`**：交给 bettertext 的 `BetterText`
 *     · 为什么不用 Compose 自带的 InlineTextContent：它的占位符是**固定尺寸**、不参与基线
 *       ⇒ 高公式（分式/求和/根号）会和上下行叠在一起，也无法在关系符后折行
 *     · `BetterText` 用 StaticLayout 排字，行内内容按**基线**对齐、行高能跟着公式长高、
 *       长公式能在二元运算符后换行（跟浏览器里的 KaTeX 一样），并且整段还能选中复制
 */
@Composable
private fun MdText(
    src: String,
    fontSize: TextUnit,
    color: Color = Color.Unspecified,
    fontWeight: FontWeight? = null,
    italic: Boolean = false,
    streaming: Boolean = false,
) {
    val cs = MaterialTheme.colorScheme
    val ctx = LocalContext.current
    val math = remember(src, cs.primary, cs.surfaceVariant) {
        val map = LinkedHashMap<String, BetterInline>()
        val a = inlineMd(
            src,
            linkColor = cs.primary,
            codeBg = cs.surfaceVariant.copy(alpha = 0.2f),
            math = map,
            ctx = ctx,
        )
        a to map
    }
    val eff = if (color.isSpecified) color else cs.onSurface
    val fstyle = if (italic) FontStyle.Italic else null

    if (math.second.isEmpty()) {
        val txt = remember(math.first, streaming) {
            buildAnnotatedString {
                append(math.first)
                if (streaming) appendInlineContent(CURSOR_ID)
            }
        }
        val inline = remember(streaming, fontSize) {
            if (!streaming) emptyMap() else mapOf(
                CURSOR_ID to InlineTextContent(
                    Placeholder(
                        width = 9.sp,
                        height = (fontSize.value + 3).sp,
                        placeholderVerticalAlign = PlaceholderVerticalAlign.TextBottom,
                    ),
                ) { TypingCursor() }
            )
        }
        SelectionContainer {
            Text(txt, style = Neph.type.body.copy(fontSize = fontSize, lineHeight = (fontSize.value * 1.5f).sp), color = eff, fontWeight = fontWeight, fontStyle = fstyle, inlineContent = inline)
        }
        return
    }

    val txt = remember(math.first, streaming) {
        buildAnnotatedString {
            append(math.first)
            // 光标这里直接当字符写：BetterText 的 ComposableInline 量尺寸时拿不到字宽，懒得折腾
            if (streaming) append("▍")
        }
    }
    BetterSelectionContainer {
        BetterText(
            text = txt,
            style = Neph.type.body.copy(fontSize = fontSize, lineHeight = (fontSize.value * 1.5f).sp, color = eff, fontWeight = fontWeight, fontStyle = fstyle),
            inlineContent = math.second,
        )
    }
}

// ---------------- 表格 ----------------

@Composable
private fun TableBlock(header: List<String>, rows: List<List<String>>, fontSize: TextUnit) {
    val cs = MaterialTheme.colorScheme
    val cell = fontSize // Table cells are body content, never shrink below the body token.
    // ★ 列多就横向滚，别把气泡撑爆
    val scroll = rememberScrollState()
    Column(Modifier.horizontalScroll(scroll)) {
        Row(Modifier.background(cs.surfaceVariant.copy(alpha = 0.5f))) {
            header.forEach { h ->
                Box(Modifier.padding(horizontal = 12.dp, vertical = 8.dp)) {
                    MdText(h, fontSize = cell, fontWeight = FontWeight.SemiBold)
                }
            }
        }
        HorizontalDivider(color = cs.outline.copy(alpha = 0.3f))
        rows.forEach { r ->
            Row {
                r.forEach { c ->
                    Box(Modifier.padding(horizontal = 12.dp, vertical = 4.dp)) {
                        MdText(c, fontSize = cell, color = cs.onSurface)
                    }
                }
            }
            HorizontalDivider(color = cs.outline.copy(alpha = 0.15f))
        }
    }
}

// ---------------- 代码块 ----------------

/** 折叠预览保留多少行（超过它才折；16 行大约是一屏能舒服看完的量） */
private const val PREVIEW_LINES = 16

/**
 * ★ 折叠判据（纯函数，单测覆盖）：**已写完**且行数超过 [PREVIEW_LINES] 才折。
 * 流式中（`closed=false`）永远不折 —— 正在写的代码被折起来等于看不见。
 */
internal fun shouldFoldCode(lineCount: Int, closed: Boolean, preview: Int = PREVIEW_LINES): Boolean =
    closed && lineCount > preview

private val KEYWORDS: Map<String, Set<String>> = mapOf(
    "kotlin" to setOf("fun", "val", "var", "class", "object", "interface", "if", "else", "when", "for", "while", "return", "import", "package", "private", "public", "internal", "suspend", "override", "null", "true", "false", "try", "catch", "throw"),
    "java" to setOf("public", "private", "protected", "class", "interface", "void", "int", "long", "String", "new", "if", "else", "for", "while", "return", "import", "package", "static", "final", "try", "catch", "throw", "null", "true", "false"),
    "python" to setOf("def", "class", "import", "from", "if", "elif", "else", "for", "while", "return", "try", "except", "finally", "with", "as", "lambda", "None", "True", "False", "raise", "yield", "async", "await"),
    "bash" to setOf("if", "then", "else", "fi", "for", "do", "done", "while", "case", "esac", "function", "export", "local", "echo", "return"),
    "sh" to setOf("if", "then", "else", "fi", "for", "do", "done", "while", "case", "esac", "export", "echo", "return"),
    "json" to emptySet(),
    "sql" to setOf("select", "from", "where", "join", "left", "right", "group", "by", "order", "insert", "into", "values", "update", "set", "delete", "create", "table", "index"),
)

/**
 * 代码块：等宽 + 行号 + 右上角「复制」+ 语言标签；关键字/字符串/注释**轻量着色**
 * （不引高亮库：聊天里的代码块要的是"看得清结构"，不是 IDE）。
 */
@Composable
internal fun CodeBlock(lang: String, code: String, closed: Boolean) {
    val cs = MaterialTheme.colorScheme
    val clipboard = LocalClipboardManager.current
    val lines = remember(code) { code.split('\n') }
    // ★★ beta 0.5.3：**长代码块可折叠** —— 模型贴 200 行代码时，整段占满一屏，聊天就翻不动了。
    //   规则：超过 [PREVIEW_LINES] 行才折；**还在流式写的那块不折**（否则正在写的代码看不见）。
    val foldable = shouldFoldCode(lines.size, closed)
    var expanded by remember(code) { mutableStateOf(false) }
    val shown = if (foldable && !expanded) lines.take(PREVIEW_LINES) else lines
    val shownCode = remember(shown) { shown.joinToString("\n") }
    val hiddenLines = lines.size - shown.size

    Column(
        Modifier
            .fillMaxWidth()
            .background(Neph.colors.surfaceSunken, MaterialTheme.shapes.medium)
            .padding(vertical = Neph.spacing.space2)
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = Neph.spacing.space3, vertical = Neph.spacing.space1),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Text(
                (if (lang.isBlank()) (if (closed) "code" else "正在写…") else lang) +
                    " · ${lines.size} 行" +
                    (if (ChartLangs.contains(lang)) " · 图表待接入" else ""),
                style = Neph.type.label,
                color = Neph.colors.muted,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                if (foldable) {
                    Text(
                        if (expanded) "收起" else "展开",
                        style = Neph.type.body, color = Neph.colors.primary,
                        modifier = Modifier
                            .clickable { expanded = !expanded }
                            .a11yButton(if (expanded) "收起代码" else "展开全部代码", "共 ${lines.size} 行")
                            .padding(end = 12.dp),
                    )
                }
                Text(
                    "复制", style = Neph.type.body, color = Neph.colors.primary,
                    modifier = Modifier
                        .clickable { clipboard.setText(AnnotatedString(code)) }
                        .a11yButton("复制代码", "${lines.size} 行"),
                )
            }
        }
        val scroll = rememberScrollState()
        Row(Modifier.horizontalScroll(scroll).padding(vertical = 4.dp)) {
            // 行号列
            Text(
                shown.indices.joinToString("\n") { (it + 1).toString() },
                style = Neph.type.body,
                fontFamily = FontFamily.Monospace,
                color = Neph.colors.muted,
                modifier = Modifier.padding(start = Neph.spacing.space3, end = Neph.spacing.space2),
            )
            Text(
                highlight(
                    shownCode, lang, Neph.colors.text, Neph.colors.primary, Neph.colors.muted,
                    ThemeColor.ensureContrast(Neph.colors.positive, Neph.colors.surfaceSunken, 4.5).first,
                    ThemeColor.ensureContrast(Neph.colors.warning, Neph.colors.surfaceSunken, 4.5).first,
                ),
                style = Neph.type.body,
                fontFamily = FontFamily.Monospace,
                modifier = Modifier.padding(end = Neph.spacing.space3),
            )
        }
        // ★ 折叠时给一条"还有多少没显示"的实底，别让人以为代码就到这儿
        if (foldable && !expanded) {
            Text(
                "⋯ 还有 $hiddenLines 行（点「展开」看全部）",
                style = Neph.type.label,
                color = Neph.colors.muted,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable { expanded = true }
                    .padding(start = 12.dp, top = 4.dp),
            )
        }
    }
}

/**
 * 轻量高亮：一次性扫字符串 / 注释 / 数字 / 关键字。
 * 只保证不误伤（宁可少染也不要把正常文本染色）。
 */
private fun highlight(
    code: String,
    lang: String,
    base: Color,
    keyword: Color,
    comment: Color,
    stringColor: Color,
    numberColor: Color,
): AnnotatedString = buildAnnotatedString {
    val kws = KEYWORDS[lang] ?: emptySet()
    val hashComment = lang in setOf("python", "bash", "sh", "yaml", "yml", "toml", "conf", "ini")
    var i = 0
    val s = code
    while (i < s.length) {
        val c = s[i]
        // 行注释 // 或 #
        if ((c == '/' && i + 1 < s.length && s[i + 1] == '/') || (hashComment && c == '#')) {
            val end = s.indexOf('\n', i).let { if (it < 0) s.length else it }
            withStyle(SpanStyle(color = comment)) { append(s.substring(i, end)) }
            i = end
            continue
        }
        // 字符串
        if (c == '"' || c == '\'' || c == '`') {
            var j = i + 1
            while (j < s.length) {
                if (s[j] == '\\') { j += 2; continue }
                if (s[j] == c) { j++; break }
                if (s[j] == '\n') break
                j++
            }
            withStyle(SpanStyle(color = stringColor)) { append(s.substring(i, j.coerceAtMost(s.length))) }
            i = j.coerceAtMost(s.length)
            continue
        }
        // 标识符/关键字
        if (c.isLetter() || c == '_') {
            var j = i
            while (j < s.length && (s[j].isLetterOrDigit() || s[j] == '_')) j++
            val word = s.substring(i, j)
            val isKw = kws.contains(word) || kws.contains(word.lowercase())
            withStyle(SpanStyle(color = if (isKw) keyword else base, fontWeight = if (isKw) FontWeight.SemiBold else FontWeight.Normal)) {
                append(word)
            }
            i = j
            continue
        }
        // 数字
        if (c.isDigit()) {
            var j = i
            while (j < s.length && (s[j].isDigit() || s[j] == '.' || s[j] == 'x' || s[j].isLetter() && s[j] in "abcdefABCDEF")) j++
            withStyle(SpanStyle(color = numberColor)) { append(s.substring(i, j)) }
            i = j
            continue
        }
        withStyle(SpanStyle(color = base)) { append(c) }
        i++
    }
}
