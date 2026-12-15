package top.nephari.export

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.data.ConversationRepo
import top.nephari.data.ConvMeta
import top.nephari.data.PersonaStore
import top.nephari.data.StoredMsgFull
import top.nephari.engine.ImagePrep
import java.io.File
import java.io.OutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * ★★ r229（乙-40 · A4）：**会话导出**（单会话 + 批量）
 *
 * 口径（照任务卡）：
 *   · ★ **如实导出** —— ✗ 不丢工具调用（`tool_calls` + `tool` 结果）/ ✗ 不丢附件占位（附件名 + 是否在盘 + 字节）
 *   · 三种格式：**Markdown**（可读）/ **纯文本**（最省）/ **JSON**（归档 · 角色/时间/工具调用/附件元数据齐）
 *   · 批量：多会话 ⇒ **单文件合并** 或 **zip**（二选一，用户定）
 *   · 保存走 **SAF**（调用方 CreateDocument），本文件只负责**产出字节/写流** —— ✗ 不写死路径
 *
 * 不进 DB/引擎：纯读取 ∪ 渲染，✗ 不改任何数据。
 */
object SessionExport {

    const val APP = "Nephari"
    const val VERSION = "0.7.93-export"

    /** 三种格式（扩展名 / MIME 一并给出，UI 的 SAF 直接取用） */
    enum class Fmt(val ext: String, val mime: String, val label: String) {
        MD("md", "text/markdown", "Markdown"),
        TXT("txt", "text/plain", "纯文本"),
        JSON("json", "application/json", "JSON"),
    }

    /** 批量导出形态 */
    enum class BatchMode(val label: String) { MERGED("单文件合并"), ZIP("zip 打包") }

    /** 一次导出后给 UI/自检看的数字（判据要「给数字」） */
    data class Stats(
        val conversations: Int,
        val messages: Int,
        val turns: Int,
        val chars: Int,
        val toolCalls: Int,
        val attachments: Int,
    ) {
        fun line() = "会话 $conversations · 消息 $messages（轮 $turns）· $chars 字 · 工具调用 $toolCalls · 附件 $attachments"
    }

    // ==================== 命名 ====================

    fun safeName(s: String): String {
        val t = s.trim().ifBlank { "会话" }.replace(Regex("[\\\\/:*?\"<>|\r\n\t]"), "_")
        return if (t.length <= 40) t else t.substring(0, 40)
    }

    fun stamp(ms: Long = System.currentTimeMillis()): String =
        SimpleDateFormat("yyyyMMdd-HHmm", Locale.ROOT).format(Date(ms))

    fun suggestSingle(convId: Long, fmt: Fmt): String =
        "${safeName(ConversationRepo.title(convId))}-${stamp()}.${fmt.ext}"

    fun suggestBatch(count: Int, fmt: Fmt, mode: BatchMode): String =
        if (mode == BatchMode.ZIP) "Nephari-会话导出-${count}条-${stamp()}.zip"
        else "Nephari-会话导出-${count}条-${stamp()}.${fmt.ext}"

    // ==================== 单会话 ====================

    /** 渲染一个会话为文本（md / txt / json） */
    fun renderText(ctx: Context, convId: Long, fmt: Fmt): String {
        val meta = ConversationRepo.meta(convId)
        val msgs = ConversationRepo.messagesFull(convId)
        return when (fmt) {
            Fmt.MD -> md(ctx, meta, msgs)
            Fmt.TXT -> txt(ctx, meta, msgs)
            Fmt.JSON -> json(ctx, meta, msgs).toString(2)
        }
    }

    fun stats(msgs: List<StoredMsgFull>): Stats {
        var chars = 0; var tool = 0; var att = 0; var turns = 0
        for (m in msgs) {
            chars += m.content.length
            tool += m.toolCalls.size + (if (m.role == "tool") 1 else 0)
            att += attachNames(m.attachments).size
            if (m.role == "user") turns++
        }
        return Stats(1, msgs.size, turns, chars, tool, att)
    }

    // ==================== 批量 ====================

    /**
     * 批量导出。★ 两种形态：
     *   · MERGED ⇒ 一个文本文件（每个会话之间加分隔头）
     *   · ZIP    ⇒ 每会话一个 `<序号>-<标题>.<ext>` ＋ `manifest.json`（清单：标题/条数/字节）
     * @param ids 会话 id（顺序即导出顺序）
     */
    fun renderBatch(ctx: Context, ids: List<Long>, fmt: Fmt, mode: BatchMode): ByteArray {
        if (mode == BatchMode.MERGED) {
            val sb = StringBuilder()
            sb.append("# Nephari 会话合并导出（${ids.size} 条）\n\n")
            sb.append("> 导出时间：${iso(System.currentTimeMillis())} · 版本 $VERSION\n\n")
            var i = 0
            for (id in ids) {
                i++
                if (fmt == Fmt.JSON) {
                    val meta = ConversationRepo.meta(id)
                    val msgs = ConversationRepo.messagesFull(id)
                    sb.append(json(ctx, meta, msgs).toString(2))
                } else {
                    sb.append(renderText(ctx, id, fmt))
                }
                if (i < ids.size) sb.append("\n\n\n<!-- ======= 下一条会话 ======= -->\n\n\n")
            }
            return sb.toString().toByteArray(Charsets.UTF_8)
        }
        // ZIP
        val bos = java.io.ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            val manifest = JSONArray()
            var i = 0
            val used = HashSet<String>()
            for (id in ids) {
                i++
                val meta = ConversationRepo.meta(id)
                val msgs = ConversationRepo.messagesFull(id)
                val body = when (fmt) {
                    Fmt.JSON -> json(ctx, meta, msgs).toString(2)
                    else -> renderText(ctx, id, fmt)
                }
                val base = "%02d-%s".format(i, safeName(meta?.title ?: "会话"))
                var name = "$base.${fmt.ext}"
                var k = 1
                while (!used.add(name)) { name = "$base-$k.${fmt.ext}"; k++ }
                zos.putNextEntry(ZipEntry(name))
                zos.write(body.toByteArray(Charsets.UTF_8))
                zos.closeEntry()
                manifest.put(JSONObject().apply {
                    put("file", name)
                    put("id", id)
                    put("title", meta?.title ?: "")
                    put("messages", msgs.size)
                    put("bytes", body.toByteArray(Charsets.UTF_8).size)
                })
            }
            zos.putNextEntry(ZipEntry("manifest.json"))
            zos.write(JSONObject().apply {
                put("app", APP); put("version", VERSION); put("exportedAt", System.currentTimeMillis())
                put("exportedAtText", iso(System.currentTimeMillis()))
                put("format", fmt.name); put("count", ids.size)
                put("items", manifest)
            }.toString(2).toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
        return bos.toByteArray()
    }

    // ==================== 写流（SAF 用） ====================

    fun writeTo(os: OutputStream, bytes: ByteArray) { os.use { it.write(bytes); it.flush() } }

    // ==================== Markdown ====================

    private fun md(ctx: Context, meta: ConvMeta?, msgs: List<StoredMsgFull>): String {
        val sb = StringBuilder()
        val title = meta?.title?.ifBlank { "会话" } ?: "会话"
        sb.append("# $title\n\n")
        sb.append(metaLine(meta, msgs, md = true)).append("\n\n")
        sb.append("---\n\n")
        for (m in msgs) {
            when (m.role) {
                "user" -> sb.append("## 🧑 用户\n\n").append(quote(m.content)).append("\n\n")
                "assistant" -> {
                    sb.append("## 🤖 ").append(assistantName(ctx, meta)).append("\n\n")
                    if (!m.reasoning.isNullOrBlank()) {
                        sb.append("<details><summary>思考</summary>\n\n").append(m.reasoning.trim()).append("\n\n</details>\n\n")
                    }
                    if (m.content.isNotBlank()) sb.append(m.content.trim()).append("\n\n")
                    if (m.toolCalls.isNotEmpty()) {
                        for (tc in m.toolCalls) {
                            sb.append("🛠 **工具调用** `").append(tc.name).append("`")
                            sb.append("（id=").append(tc.id).append("）\n\n")
                            sb.append("```json\n").append(pretty(tc.argsJson)).append("\n```\n\n")
                        }
                    }
                    if (m.content.isBlank() && m.toolCalls.isEmpty() && m.reasoning.isNullOrBlank()) sb.append("_（空）_\n\n")
                }
                "tool" -> {
                    sb.append("### 🧾 工具结果 `").append(m.toolName ?: "exec").append("`\n\n")
                    if (!m.cmd.isNullOrBlank()) sb.append("命令：`").append(m.cmd).append("`\n\n")
                    m.status?.let { sb.append("状态：`").append(it).append("`\n\n") }
                    sb.append("```\n").append(m.content.trim()).append("\n```\n\n")
                }
                "system" -> sb.append("> ⚙ 系统：").append(m.content.trim()).append("\n\n")
                // ★★ 2026-12-06：失败痕迹（role=error）—— 如实导出，但**不冒充谁的发言**
                "error" -> sb.append("> ⚠ 请求失败：").append(m.content.trim()).append("\n\n")
                else -> if (m.content.isNotBlank()) sb.append(m.content.trim()).append("\n\n")
            }
            attachBlock(ctx, m.attachments)?.let { sb.append(it).append("\n") }
        }
        return sb.toString()
    }

    // ==================== 纯文本 ====================

    private fun txt(ctx: Context, meta: ConvMeta?, msgs: List<StoredMsgFull>): String {
        val sb = StringBuilder()
        val title = meta?.title?.ifBlank { "会话" } ?: "会话"
        sb.append(title).append("\n")
        sb.append(metaLine(meta, msgs, md = false)).append("\n")
        sb.append("=".repeat(40)).append("\n\n")
        val fmtT = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.ROOT)
        for (m in msgs) {
            val t = if (m.at > 0) " [" + fmtT.format(Date(m.at)) + "]" else ""
            when (m.role) {
                "user" -> sb.append("【用户】").append(t).append("\n").append(m.content.trim()).append("\n\n")
                "assistant" -> {
                    sb.append("【").append(assistantName(ctx, meta)).append("】").append(t).append("\n")
                    if (!m.reasoning.isNullOrBlank()) sb.append("（思考）").append(m.reasoning.trim()).append("\n")
                    if (m.content.isNotBlank()) sb.append(m.content.trim()).append("\n")
                    for (tc in m.toolCalls) sb.append("-> 工具调用 ").append(tc.name).append(": ").append(tc.argsJson).append("\n")
                    sb.append("\n")
                }
                "tool" -> {
                    sb.append("【工具·").append(m.toolName ?: "exec").append("】").append(t)
                    if (!m.cmd.isNullOrBlank()) sb.append(" $ ").append(m.cmd)
                    if (!m.status.isNullOrBlank()) sb.append(" (").append(m.status).append(")")
                    sb.append("\n").append(m.content.trim()).append("\n\n")
                }
                "system" -> sb.append("【系统】").append(m.content.trim()).append("\n\n")
                // ★★ 2026-12-06：失败痕迹（role=error）—— 不写成【助手】
                "error" -> sb.append("【⚠ 请求失败】").append(t).append("\n").append(m.content.trim()).append("\n\n")
                else -> if (m.content.isNotBlank()) sb.append(m.content.trim()).append("\n\n")
            }
            attachNames(m.attachments).takeIf { it.isNotEmpty() }?.let { ns ->
                sb.append("[附件] ").append(ns.joinToString("、")).append("\n\n")
            }
        }
        return sb.toString()
    }

    // ==================== JSON ====================

    private fun json(ctx: Context, meta: ConvMeta?, msgs: List<StoredMsgFull>): JSONObject {
        val st = stats(msgs)
        val conv = JSONObject().apply {
            put("id", meta?.id ?: 0L)
            put("title", meta?.title ?: "")
            put("createdAt", meta?.createdAt ?: 0L)
            put("createdAtText", if ((meta?.createdAt ?: 0L) > 0) iso(meta!!.createdAt) else "")
            put("updatedAt", meta?.updatedAt ?: 0L)
            put("updatedAtText", if ((meta?.updatedAt ?: 0L) > 0) iso(meta!!.updatedAt) else "")
            put("persona", JSONObject().apply {
                val pid = meta?.personaId ?: 0L
                put("id", pid)
                put("name", runCatching { PersonaStore.byId(pid)?.name ?: "" }.getOrDefault(""))
            })
        }
        val arr = JSONArray()
        for (m in msgs) {
            arr.put(JSONObject().apply {
                put("id", m.id); put("seq", m.seq); put("role", m.role)
                put("at", m.at); put("atText", if (m.at > 0) iso(m.at) else "")
                put("content", m.content)
                if (!m.reasoning.isNullOrBlank()) put("reasoning", m.reasoning)
                if (m.toolCalls.isNotEmpty()) {
                    put("toolCalls", JSONArray().apply {
                        m.toolCalls.forEach { tc ->
                            put(JSONObject().apply { put("id", tc.id); put("name", tc.name); put("args", tc.argsJson) })
                        }
                    })
                }
                m.toolCallId?.let { put("toolCallId", it) }
                m.toolName?.let { put("toolName", it) }
                m.cmd?.let { put("cmd", it) }
                m.status?.let { put("status", it) }
                val atts = attachmentMeta(ctx, m.attachments)
                if (atts.length() > 0) put("attachments", atts)
            })
        }
        return JSONObject().apply {
            put("app", APP); put("version", VERSION)
            put("exportedAt", System.currentTimeMillis()); put("exportedAtText", iso(System.currentTimeMillis()))
            put("conversation", conv)
            put("stats", JSONObject().apply {
                put("messages", st.messages); put("turns", st.turns); put("chars", st.chars)
                put("toolCalls", st.toolCalls); put("attachments", st.attachments)
            })
            put("messages", arr)
        }
    }

    // ==================== 附件元数据 ====================

    /** 附件文件名（JSON 数组 → 名字列表；解析失败 ⇒ 空，如实） */
    private fun attachNames(json: String?): List<String> {
        if (json.isNullOrBlank()) return emptyList()
        return runCatching {
            val a = JSONArray(json)
            (0 until a.length()).mapNotNull { i -> a.optString(i, "").takeIf { it.isNotBlank() } }
        }.getOrDefault(emptyList())
    }

    /** Markdown 附件占位行（★ 如实：在盘给字节、不在盘明说）—— ✗ 不静默丢 */
    private fun attachBlock(ctx: Context, json: String?): String? {
        val names = attachNames(json)
        if (names.isEmpty()) return null
        val parts = names.joinToString("、") { n ->
            val f = resolveAttachment(ctx, n)
            val state = if (f != null && f.isFile) "${kindOf(n)} · ${f.length()} B · 在盘" else "${kindOf(n)} · 不在盘"
            "`$n`（$state）"
        }
        return "🔗 **附件**：$parts"
    }

    /** 附件元数据（存在？字节？类型？）—— ★ 找不到也保留占位（如实，✗ 不静默丢） */
    private fun attachmentMeta(ctx: Context, json: String?): JSONArray {
        val names = attachNames(json)
        val arr = JSONArray()
        for (n in names) {
            val f = resolveAttachment(ctx, n)
            arr.put(JSONObject().apply {
                put("name", n)
                put("exists", f != null && f.isFile)
                put("bytes", if (f != null && f.isFile) f.length() else 0L)
                put("kind", kindOf(n))
            })
        }
        return arr
    }

    private fun resolveAttachment(ctx: Context, name: String): File? {
        val safe = File(name).name   // ✗ 不许路径穿越
        if (safe.isBlank()) return null
        val cands = listOf(
            File(File(ctx.filesDir, "rikka"), "upload"),
            File(ctx.filesDir, "att"),
            ctx.filesDir,
        )
        for (d in cands) {
            val f = File(d, safe)
            if (f.isFile) return f
        }
        // 会话附件子目录：files/att/conv<id>/*
        val att = File(ctx.filesDir, "att")
        att.listFiles()?.forEach { sub -> if (sub.isDirectory) { val f = File(sub, safe); if (f.isFile) return f } }
        return null
    }

    private fun kindOf(name: String): String {
        val e = name.substringAfterLast('.', "").lowercase()
        return when (e) {
            "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic" -> "image"
            "mp3", "wav", "ogg", "m4a", "aac", "opus", "flac" -> "audio"
            "mp4", "mov", "mkv", "webm" -> "video"
            "pdf", "doc", "docx", "txt", "md", "csv", "json", "xlsx" -> "doc"
            else -> "file"
        }
    }

    // ==================== 小工具 ====================

    private fun assistantName(ctx: Context, meta: ConvMeta?): String {
        val nm = runCatching { PersonaStore.byId(meta?.personaId ?: 0L)?.name }.getOrNull()
        return nm?.takeIf { it.isNotBlank() } ?: "助手"
    }

    private fun metaLine(meta: ConvMeta?, msgs: List<StoredMsgFull>, md: Boolean): String {
        val st = stats(msgs)
        val parts = mutableListOf<String>()
        parts += "会话 #${meta?.id ?: 0}"
        if ((meta?.personaId ?: 0L) > 0) parts += "人格 ${runCatching { PersonaStore.byId(meta!!.personaId)?.name ?: "" }.getOrDefault("")}".trim()
        parts += "消息 ${st.messages} 条"
        parts += "工具调用 ${st.toolCalls}"
        parts += "附件 ${st.attachments}"
        parts += "共 ${st.chars} 字"
        parts += "导出 ${SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(Date())}"
        return if (md) "> " + parts.joinToString(" · ") else parts.joinToString(" · ")
    }

    private fun quote(s: String): String =
        s.trim().lines().joinToString("\n") { if (it.isBlank()) ">" else "> $it" }

    private fun pretty(argsJson: String): String = runCatching {
        if (argsJson.isBlank()) "{}" else JSONObject(argsJson).toString(2)
    }.getOrDefault(argsJson)

    fun iso(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ssZ", Locale.ROOT).format(Date(ms))

    /** 自检用：描述一次导出结果的一行 */
    fun describe(fmt: Fmt, bytes: Int, msgs: Int): String = "${fmt.label} 导出 ✓ $bytes B · $msgs 条消息"
}
