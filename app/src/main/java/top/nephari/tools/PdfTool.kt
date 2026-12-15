package top.nephari.tools

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * ★★ 2026-10-17（作者转来的那套：**模型负责理解，工具负责读取**）：
 *   `local_pdf` —— 按需读 PDF 的工具（PyMuPDF 的等价物，纯 Java、离线）。
 *
 * 三个动作（对应截图里的 read_pdf 思路，但**按页按需**）：
 *   · `info`   → 几页、每页多少字、有没有文本层（决定要不要走识图）
 *   · `text`   → 读指定页的文字（`from`/`to`，默认 1..10）
 *   · `render` → 把指定页渲染成图交给**看图模型**看，返回它的描述（扫描版走这条）
 *
 * ★ 为什么不自动把整本塞上下文：大 PDF 几十 k token，还容易被上限截断；
 *   按页读 ⇒ 模型自己决定看哪几页（跟 `local_env`/`memory_read` 同一套哲学）。
 * ★ 依赖：`PdfBox-Android` 抽文字（按页）、系统 `PdfRenderer` 渲染（见 `PdfRender`）。
 */
object PdfTool {

    private var inited = false
    private fun ensureInit(ctx: Context?) {
        if (inited || ctx == null) return
        runCatching { com.tom_roush.pdfbox.android.PDFBoxResourceLoader.init(ctx.applicationContext) }
        inited = true
    }

    data class Info(val pages: Int, val pageChars: List<Int>, val ok: Boolean, val err: String = "")

    fun info(file: File, ctx: Context? = null): Info = runCatching {
        ensureInit(ctx)
        com.tom_roush.pdfbox.pdmodel.PDDocument.load(file).use { doc ->
            val n = doc.numberOfPages
            val chars = (0 until minOf(n, 300)).map { i -> pageText(doc, i + 1).length }
            Info(n, chars, true)
        }
    }.getOrElse { Info(0, emptyList(), false, "${it.javaClass.simpleName} ${it.message}") }

    /** 用 PDFTextStripper 抽单页文字（PdfBox-Android 的 PDPage 没有 extractText） */
    private fun pageText(doc: com.tom_roush.pdfbox.pdmodel.PDDocument, page: Int): String {
        val st = com.tom_roush.pdfbox.text.PDFTextStripper()
        st.startPage = page
        st.endPage = page
        return st.getText(doc).trim()
    }

    /**
     * ★ 2026-12-06：**「有没有文本层」的判定，只此一处** —— 抽成纯函数才好在单测里钉死。
     *
     * 阈值定在 120 字，理由：
     *   · 中文一页正文通常 300–900 字，扫描版即使 OCR 过一层也常常只剩页眉页脚（十几字）；
     *   · 整段只抽出 < 120 字，基本不可能是「一页正文」，更像页码／水印／扫描图上的零星字；
     *   · 阈值太高（比如 500）会把**真的**只有几行字的封面页／图表页判成扫描版，白烧一次识图钱；
     *   · 阈值太低（比如 30）会漏掉「抽出一堆乱码空格」的假文本层。
     * ★ 只拿**正文总字数**算，不含每页那行「--- 第 N 页（X 字）---」的装饰。
     */
    internal const val TEXT_LAYER_MIN = 120

    /** ★ 抽出来的字够不够当作「有文本层」 */
    internal fun hasTextLayer(chars: Int): Boolean = chars >= TEXT_LAYER_MIN

    /**
     * ★ 自动降级时**拼给模型的那一段**（纯函数，单测钉文案）。
     *
     * 为什么要把三件事说清：
     *  ① 「几乎没有文本层」⇒ 让它别以为这 PDF 是空的；
     *  ② 「不是文本层」⇒ 让它知道下面这段是**看图模型口述**，页码/排版可能不准，别当原文引用；
     *  ③ 「mode=render」⇒ 给它一条**自己继续读**的路（只补一页，更多页得它自己再要）。
     */
    internal fun fallbackNotice(fromPage: Int, toPage: Int, chars: Int, body: String): String =
        "（这个 PDF 几乎没有文本层：第 $fromPage–$toPage 页一共只抽出 $chars 个字，多半是扫描版）\n" +
            "—— 以下是**自动补的一页识图**（把第 $fromPage 页渲成图让看图模型读，不是文本层）——\n" +
            body +
            "\n★ 要更多页请用 mode=render 指定 from/to（最多 5 页）。"

    /** render 那几种「其实没读成」的返回（它内部如实报错，但都是 String，认前缀） */
    private fun looksLikeRenderFailure(body: String): Boolean =
        body.startsWith("没有能吃图的模型") || body.startsWith("渲染失败") || body.startsWith("PDF 打不开")

    /**
     * 读 [from]..[to]（1 基，含端点）页的文字；每页加分隔标记。
     *
     * ★★ 2026-12-06：**抽不出字就自动补一脚**（作者提的「模型很少会二次自救」）。
     *   中文扫描版 PDF 大多没有文本层，`text` 抽出来是空的／几十个字，模型拿到就以为「这 PDF 没内容」，
     *   于是不会再去调一次 `render`。所以这里在字太少时**自己**渲染 1 页交给看图模型，把结果附在后面。
     *   · 字够（≥ [TEXT_LAYER_MIN]）⇒ 原样返回，**行为零变化**；
     *   · 字太少且允许 ⇒ 只渲 **1 页**（`from` 那页）：一页 ≈ 一张图，再多人就烧 token 了；
     *     要更多页让模型自己用 `mode=render` 指定（工具注释里已写明）；
     *   · 不自动降级的三种情况：`autoFallback=false`（调用方主动关）／`ctx == null`（拿不到 Android 上下文，渲染不了）／
     *     `convId <= 0`（不知道是哪个会话 ⇒ 视觉路由无从选模型，硬走会用错模型/白花钱）；
     *   · 降级失败（没配看图模型／渲染失败）⇒ **如实**把原因拼在后面，✗ 不吞。
     */
    fun text(
        file: File, from: Int, to: Int, maxChars: Int = 12000,
        ctx: Context? = null,
        /** ★ 当前会话 id（视觉路由要它；0 = 不已知，自动降级时不走识图） */
        convId: Long = 0L,
        /** ★ 抽出来的字太少时，是否自动渲染一页让看图模型读（默认开） */
        autoFallback: Boolean = true,
    ): String {
        val inf = info(file, ctx)
        if (!inf.ok) return "PDF 打不开：${inf.err}"
        if (inf.pages == 0) return "这份 PDF 没有页"
        val a = from.coerceIn(1, inf.pages)
        val b = to.coerceIn(a, inf.pages)
        val sb = StringBuilder()
        var got = 0   // ★ 只数正文（装饰行、页分隔符不算）
        runCatching {
            ensureInit(ctx)
            com.tom_roush.pdfbox.pdmodel.PDDocument.load(file).use { doc ->
                for (i in a..b) {
                    val t = runCatching { pageText(doc, i) }.getOrDefault("")
                    got += t.length
                    sb.append("\n--- 第 $i 页（${t.length} 字）---\n")
                    sb.append(if (t.isBlank()) "（这页没有文本层 —— 是扫描图；要内容请用 render 看）" else t)
                    if (sb.length > maxChars) {
                        sb.append("\n（已到 ${maxChars} 字上限，后面还有没读完的页；用 from/to 接着读）")
                        break
                    }
                }
            }
        }.onFailure { return "读取失败：${it.javaClass.simpleName} ${it.message}" }
        val raw = sb.toString().trim().ifBlank { "这几页没有文字" }
        if (hasTextLayer(got)) return raw
        // ---- 字太少：多半是扫描版，能补就补一页识图 ----
        val hint = "\n（这 PDF 多半是扫描版，要看内容请用 mode=render）"
        val c = ctx
        if (!autoFallback || c == null || convId <= 0L) return raw + hint
        val body = runCatching {
            render(c, file, a, minOf(a + 1, b), maxPages = 1, question = "", convId = convId)
        }.getOrElse { "看图失败：${it.javaClass.simpleName} ${it.message}" }
        if (body.isBlank() || looksLikeRenderFailure(body)) {
            // ★ 没读成也要说清为什么（模型据此决定是让用户配看图模型，还是自己再试）
            return raw + "\n（自动识图没成：" + body.ifBlank { "看图模型没返回内容" } + "）" + hint
        }
        return raw + "\n" + fallbackNotice(a, b, got, body)
    }

    /** 每页的需求/摘要（给 info 输出用） */
    fun infoJson(file: File, ctx: Context? = null): String {
        val inf = info(file, ctx)
        if (!inf.ok) return JSONObject().put("ok", false).put("error", inf.err).toString()
        val arr = JSONArray()
        inf.pageChars.forEachIndexed { i, c ->
            arr.put(JSONObject().put("page", i + 1).put("chars", c).put("needs_vision", c < 30))
        }
        val visionPages = inf.pageChars.count { it < 30 }
        return JSONObject()
            .put("ok", true)
            .put("pages", inf.pages)
            .put("vision_pages", visionPages)
            .put("note", if (visionPages > 0) "有 $visionPages 页没文本层（扫描图）⇒ 需要 render" else "全部页都有文本层")
            .put("pages_detail", arr)
            .toString()
    }

    /**
     * 渲染指定页 → 交给看图模型 → 返回描述（与 `local_look` 同一条视觉线）。
     * @param question 想问这几页什么（空 = 描述内容/把表格与公式写出来）
     */
    fun render(ctx: Context, file: File, from: Int, to: Int, maxPages: Int, question: String, convId: Long): String {
        val total = top.nephari.engine.PdfRender.pageCount(file)
        if (total == 0) return "PDF 打不开（渲染页数 0）"
        val a = from.coerceIn(1, total)
        val b = to.coerceIn(a, total)
        val pages = (a..b).take(maxPages.coerceIn(1, 5))
        val r = top.nephari.engine.PdfRender.render(file, maxPages = pages.size, pages = pages)
        if (r.pages.isEmpty()) return "渲染失败：${r.note}"
        // 逐页看图（每页单独问，回答再拼起来 —— 一次塞多页容易互相干扰）
        val route = top.nephari.engine.VisionRouter.resolve(convId)
        val ep = route.ep ?: return "没有能吃图的模型（${route.why}）；先把看图模型配好"
        val sb = StringBuilder("（看图模型 ${ep.model} · 「${route.who}」· ${r.note}）\n")
        r.pages.forEachIndexed { i, png ->
            val q = question.ifBlank {
                "这是 PDF 第 ${pages[i]} 页。请：①概述这页讲什么；②把关键文字/表格/公式原样抄下来（不要概括）；③如果有图，说明它画的是什么。"
            }
            runCatching {
                val b64 = android.util.Base64.encodeToString(png, android.util.Base64.NO_WRAP)
                val client = top.nephari.engine.ChatApiFactory.of(ep)
                val t = client.chatVisionOnce(q, b64, "image/png").content.trim()
                sb.append("\n--- 第 ${pages[i]} 页 ---\n").append(t.ifBlank { "（模型没返回内容）" })
            }.onFailure { sb.append("\n--- 第 ${pages[i]} 页 ---\n（看图失败：${it.message}）") }
        }
        return sb.toString()
    }
}
