package top.nephari.export

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.SystemClock
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import top.nephari.data.ConversationRepo
import top.nephari.data.PersonaStore
import top.nephari.data.StoredMsgFull
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ★★ r229（乙-40 · A4）：把一次会话**渲染成长图**（分享用）
 *
 * ★ 核心口径：**分块渲染 ✗ 不 OOM** ——
 *   ① [StaticLayout] 逐条消息排版（**一条 = 一块**），量完即弃 ⇒ 内存里**不同时留全部 layout**
 *   ② 按**块边界**切段：每段 ≤ [MAX_PART_H] 像素（≈48MB 位图）⇒ 一段一段画，**一段画完即编码回收**
 *      ⇒ 峰值内存**只跟一段有关**，✗ 不随会话长度线性涨（大会话 = 多段，✗ 不是一张巨图）
 *   ③ 30+ 轮 ⇒ 单段（1080 宽，scale=1.0，真全分辨率）；超长会话 ⇒ **多段各自全宽**（✗ 不缩成看不清）
 *   ④ 万一单段还是 OOM ⇒ **段高减半重试**（如实上报），✗ 不崩
 *
 * ✗ 不改数据、✗ 不碰引擎。
 */
object LongImage {

    /** 单段位图像素预算（RGB_565 = 2B/px）—— 48MB 峰值 */
    private const val MAX_BYTES = 48L * 1024 * 1024
    private const val BASE_WIDTH = 1080
    /** 单段最大高度（由预算推得，限制横屏爆炸） */
    private val MAX_PART_H = (MAX_BYTES / 2 / BASE_WIDTH).toInt()   // ≈ 23301

    private const val PAD = 40
    private const val BUBBLE_PAD_H = 28
    private const val BUBBLE_PAD_V = 22
    private const val GAP = 22
    private const val LABEL_H = 36
    private const val HEAD_GAP = 16

    private const val BG = 0xFFFFFFFF.toInt()
    private const val HEAD_TXT = 0xFF101417.toInt()
    private const val HEAD_SUB = 0xFF6B7280.toInt()
    private const val LABEL = 0xFF6B7280.toInt()
    private const val USER_FILL = 0xFFD6E4FF.toInt()
    private const val USER_TXT = 0xFF0B1B33.toInt()
    private const val AC_FILL = 0xFFF1F3F5.toInt()
    private const val AC_TXT = 0xFF1A1C1E.toInt()
    private const val TOOL_FILL = 0xFFEFEFEF.toInt()
    private const val TOOL_TXT = 0xFF333638.toInt()

    data class Result(
        val ok: Boolean,
        val width: Int = 0,
        val height: Int = 0,
        val parts: Int = 0,
        val scale: Float = 1f,
        val chunks: Int = 0,
        val bytes: Int = 0,
        val ms: Long = 0,
        val error: String? = null,
    ) {
        fun line(): String =
            if (!ok) "长图 ✗ ${error ?: "?"}"
            else "长图 ✓ 1080 宽 · $parts 段 · 总高 $height · scale=${"%.2f".format(scale)} · $chunks 块 · ${bytes}B · ${ms}ms"
    }

    /**
     * 渲染。对每一段调用 [onPart]（index 从 1 起、total 总段数）——
     * **调用方负责**把 bitmap 编码/落盘并 `recycle()`（本函数不回收）。
     */
    fun render(ctx: Context, convId: Long, onPart: (index: Int, total: Int, bitmap: Bitmap) -> Int): Result {
        val t0 = SystemClock.elapsedRealtime()
        val meta = ConversationRepo.meta(convId)
        val msgs = ConversationRepo.messagesFull(convId)
        val title = meta?.title?.ifBlank { "会话" } ?: "会话"
        val personaName = runCatching { PersonaStore.byId(meta?.personaId ?: 0L)?.name }
            .getOrNull()?.takeIf { it.isNotBlank() } ?: "助手"

        val contentW = BASE_WIDTH - 2 * PAD - 2 * BUBBLE_PAD_H
        val headSub = "会话 #${convId} · 消息 ${msgs.size} 条 · 导出 " +
            SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date())

        val titlePaint = textPaint(46f, HEAD_TXT, bold = true)
        val subPaint = textPaint(26f, HEAD_SUB)
        val titleL = layout(title, titlePaint, BASE_WIDTH - 2 * PAD)
        val subL = layout(headSub, subPaint, BASE_WIDTH - 2 * PAD)
        val headerH = titleL.height + HEAD_GAP + subL.height + GAP * 2

        val blocks = buildBlocks(msgs, personaName)

        // ---- Pass A：逐块量高（layout 量完即弃） ----
        val heights = IntArray(blocks.size)
        var i = 0
        while (i < blocks.size) { heights[i] = (LABEL_H + bubbleHeight(blocks[i], contentW) + GAP).toInt(); i++ }

        // ---- 按块边界切段（一段 ≤ MAX_PART_H） ----
        val parts = ArrayList<MutableList<Int>>()
        run {
            var cur = ArrayList<Int>(); var curH = 0
            for (k in blocks.indices) {
                val oh = heights[k]
                val cap = if (cur.isEmpty() && parts.isEmpty()) MAX_PART_H - (PAD + headerH) else MAX_PART_H
                if (cur.isNotEmpty() && curH + oh > cap) { parts += cur; cur = ArrayList(); curH = 0 }
                cur += k; curH += oh
            }
            if (cur.isNotEmpty()) parts += cur
        }
        if (parts.isEmpty()) parts += ArrayList<Int>()   // 空会话 ⇒ 至少一张（只有头）

        var totalBytes = 0L
        var chunks = 0
        var minScale = 1f
        var totalH = 0
        val lastPart = parts.size - 1
        for (pi in parts.indices) {
            val idxs = parts[pi]
            var bodyH = 0
            for (k in idxs) bodyH += heights[k]
            val topPad = if (pi == 0) PAD + headerH else GAP / 2
            val bottomPad = if (pi == lastPart) PAD else 0
            val partH = topPad + bodyH + bottomPad
            totalH += partH

            // 单段过大（单块超高）⇒ 缩这一段
            var scale = 1f
            if (partH > MAX_PART_H) scale = (MAX_PART_H.toFloat() / partH).coerceIn(0.25f, 1f)
            if (scale < minScale) minScale = scale

            var bmp: Bitmap? = null
            var ts = scale; var attempt = 0
            while (bmp == null && attempt < 5) {
                try {
                    bmp = Bitmap.createBitmap(Math.ceil(BASE_WIDTH * ts.toDouble()).toInt().coerceAtLeast(1),
                        Math.ceil(partH * ts.toDouble()).toInt().coerceAtLeast(1), Bitmap.Config.RGB_565)
                    scale = ts
                } catch (e: OutOfMemoryError) { ts *= 0.5f; attempt++ }
            }
            val out = bmp ?: return Result(false, error = "第${pi + 1}段位图分配失败")

            val c = Canvas(out)
            c.drawColor(BG)
            c.save(); c.scale(scale, scale)
            var y = 0f
            if (pi == 0) {
                y = PAD.toFloat()
                c.save(); c.translate(PAD.toFloat(), y); titleL.draw(c); c.restore(); y += titleL.height + HEAD_GAP
                c.save(); c.translate(PAD.toFloat(), y); subL.draw(c); c.restore(); y += subL.height + GAP * 2
            } else {
                y = (GAP / 2).toFloat()
            }
            val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
            for (k in idxs) { y = drawBlock(c, blocks[k], contentW, y, fill); chunks++ }
            c.restore()

            // ★ 交给调用方编码/落盘（返回写入字节数）；本函数负责回收
            val n = runCatching { onPart(pi + 1, parts.size, out) }.getOrDefault(0)
            totalBytes += n
            out.recycle()
        }
        val ms = SystemClock.elapsedRealtime() - t0
        return Result(true, width = BASE_WIDTH, height = totalH, parts = parts.size, scale = minScale, chunks = chunks, bytes = totalBytes.toInt(), ms = ms)
    }

    /** 便利：把段写进一个 `OutputStream`（只在**单段**时有意义；多段会被覆盖 ⇒ 手工用 [render]） */
    fun renderTo(ctx: Context, convId: Long, os: OutputStream): Result {
        val counting = CountingOutputStream(os)
        return render(ctx, convId) { _, _, bmp ->
            bmp.compress(Bitmap.CompressFormat.PNG, 100, counting)
            counting.flush()
            counting.count.toInt()
        }
    }

    private class CountingOutputStream(os: OutputStream) : java.io.FilterOutputStream(os) {
        var count = 0L
        override fun write(b: Int) { out.write(b); count++ }
        override fun write(b: ByteArray, off: Int, len: Int) { out.write(b, off, len); count += len }
    }

    private fun drawBlock(c: Canvas, b: Block, contentW: Int, yIn: Float, fill: Paint): Float {
        var y = yIn
        val lPaint = textPaint(26f, LABEL)
        val lL = layout(b.label, lPaint, contentW)
        val right = b.kind == Kind.USER
        val lx = if (right) (BASE_WIDTH - PAD - lL.width).toFloat() else PAD.toFloat()
        c.save(); c.translate(lx, y); lL.draw(c); c.restore()
        y += LABEL_H

        val paint = textPaint(if (b.mono) 27f else 34f, b.txtColor, mono = b.mono)
        val tl = layout(b.text, paint, contentW)
        var maxLine = 0f
        for (i in 0 until tl.lineCount) maxLine = Math.max(maxLine, tl.getLineWidth(i))
        val bw = (Math.min(contentW.toFloat(), maxLine) + 2 * BUBBLE_PAD_H).coerceAtMost((BASE_WIDTH - 2 * PAD).toFloat())
        val bh = (tl.height + 2 * BUBBLE_PAD_V).toFloat()
        val bx = if (right) (BASE_WIDTH - PAD - bw) else PAD.toFloat()
        fill.color = b.fillColor
        c.drawRoundRect(RectF(bx, y, bx + bw, y + bh), 26f, 26f, fill)
        c.save(); c.translate(bx + BUBBLE_PAD_H, y + BUBBLE_PAD_V); tl.draw(c); c.restore()
        y += bh + GAP
        return y
    }

    private fun bubbleHeight(b: Block, contentW: Int): Float {
        val paint = textPaint(if (b.mono) 27f else 34f, b.txtColor, mono = b.mono)
        return (layout(b.text, paint, contentW).height + 2 * BUBBLE_PAD_V).toFloat()
    }

    private fun layout(text: String, p: TextPaint, width: Int): StaticLayout {
        val s = if (text.isEmpty()) " " else text
        return StaticLayout.Builder.obtain(s, 0, s.length, p, width)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(false)
            .setLineSpacing(6f, 1f)
            .build()
    }

    private fun textPaint(size: Float, color: Int, bold: Boolean = false, mono: Boolean = false): TextPaint =
        TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = size
            this.color = color
            if (bold) typeface = Typeface.create(Typeface.DEFAULT, Typeface.BOLD)
            if (mono) typeface = Typeface.MONOSPACE
        }

    private enum class Kind { USER, ASSISTANT, TOOL, SYSTEM }

    private class Block(
        val kind: Kind, val label: String, val text: String,
        val fillColor: Int, val txtColor: Int, val mono: Boolean,
    )

    private fun buildBlocks(msgs: List<StoredMsgFull>, personaName: String): List<Block> {
        val out = ArrayList<Block>(msgs.size)
        for (m in msgs) {
            when (m.role) {
                "user" -> out += Block(Kind.USER, "用户", m.content.ifBlank { "（空）" }, USER_FILL, USER_TXT, false)
                "assistant" -> {
                    val sb = StringBuilder()
                    if (!m.reasoning.isNullOrBlank()) sb.append("（思考）").append(m.reasoning.trim()).append("\n")
                    if (m.content.isNotBlank()) sb.append(m.content.trim())
                    for (tc in m.toolCalls) {
                        if (sb.isNotEmpty()) sb.append("\n\n")
                        sb.append("🛠 工具调用 · ").append(tc.name).append("\n").append(tc.argsJson)
                    }
                    out += Block(Kind.ASSISTANT, personaName, sb.toString().ifBlank { "（空）" }, AC_FILL, AC_TXT, false)
                }
                "tool" -> {
                    val sb = StringBuilder()
                    if (!m.cmd.isNullOrBlank()) sb.append("$ ").append(m.cmd).append("\n")
                    if (!m.status.isNullOrBlank()) sb.append("(").append(m.status).append(")\n")
                    sb.append(m.content.trim())
                    out += Block(Kind.TOOL, "工具 · " + (m.toolName ?: "exec"), sb.toString().ifBlank { "（无输出）" }, TOOL_FILL, TOOL_TXT, true)
                }
                "system" -> out += Block(Kind.SYSTEM, "系统", m.content.trim(), AC_FILL, AC_TXT, false)
                // ★★ 2026-12-06：失败痕迹（role=error）单独一行，✗ 不冒充人格说的话
                "error" -> out += Block(Kind.SYSTEM, "⚠ 请求失败", m.content.trim(), AC_FILL, AC_TXT, false)
                else -> if (m.content.isNotBlank()) out += Block(Kind.ASSISTANT, m.role, m.content.trim(), AC_FILL, AC_TXT, false)
            }
            val atts = attachNamesOf(m.attachments)
            if (atts.isNotEmpty()) out += Block(Kind.SYSTEM, "附件", atts.joinToString("、"), AC_FILL, TOOL_TXT, false)
        }
        return out
    }

    private fun attachNamesOf(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val a = org.json.JSONArray(json)
            (0 until a.length()).mapNotNull { i -> a.optString(i, "").takeIf { it.isNotBlank() } }
        }.getOrDefault(emptyList())
    }
}
