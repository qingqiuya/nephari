package top.nephari.tools

import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.Random

/**
 * 工具大输出的**落盘 + 分段读取**。
 *
 * ★★ r322：以前工具输出超长就 `take(8000)` 一砍了事 —— **后半段信息永久丢失**
 *   （`logcat` / `dmesg` / `apt list` / 长日志这类输出，真要的信息常在后半段）。
 *   现在改成：**完整落盘**到 App 私有目录（`filesDir/toolout/`），模型只看到前 8000 字预览
 *   ＋一句提示（存在哪个 id、用 `tool_output_read` 从哪一行接着读）。
 *
 * ★ 落盘的三条底线（都不许破）：
 *   ① 单次最多 [MAX_FILE_BYTES]（4MB）—— 再大只存前 4MB，提示里**如实说**「文件本身被截了」
 *   ② 目录里最多留 [KEEP_FILES] 个 —— 超了按 `lastModified` 删最旧的（是 App 自己产生的临时文件，不是用户数据）
 *   ③ **写盘失败绝不抛异常** —— 退化成老的「…（已截断）」预览，工具调用照常返回（✗ 不能因为存不下就崩）
 *
 * ★ 读回（[read]）只认 root 目录里**直接**躺着的普通文件、只认纯文件名：
 *   带 `/`、带 `..`、绝对路径一律拒（防路径穿越）；分页用 `bufferedReader().useLines` **单遍**扫完
 *   （几 MB 的文件不整读进内存，更不读两遍）。
 */
object ToolOutputs {

    /** 模型**直接看到**的预览上限（沿用老的 8000 —— 再长就是往上下文里倒垃圾了） */
    const val PREVIEW_CHARS = 8000

    /** 单次落盘的字节上限（4MB）—— 超出只写前 4MB，并在提示里注明 */
    const val MAX_FILE_BYTES = 4L * 1024 * 1024

    /** 目录里最多留多少个文件（超了删最旧的） */
    const val KEEP_FILES = 60

    /** 落盘子目录名：生产 = `filesDir/toolout`，单测 = TemporaryFolder 下的临时目录 */
    const val DIR_NAME = "toolout"

    /** `read` 默认一次读多少行 / 最多一次读多少行（后者防模型一口气要八十万行） */
    const val DEFAULT_READ_LINES = 500
    private const val MAX_READ_LINES = 2000

    /** 文件名主干的非法字符（一律换成 `_`） */
    private val UNSAFE = Regex("[^A-Za-z0-9_-]")
    private const val HEX = "0123456789abcdef"

    /**
     * 落盘结果。
     * @param preview 要返回给模型的文本（**已含提示**：共多少字、存在哪个 id、怎么翻页读）
     * @param id 落盘后的文件名（不含目录）；**没落盘 = null**（短输出 / 写盘失败）
     * @param totalChars 原始输出共多少字符（预览里报的就是它）
     * @param truncated 是否被截过（落盘成功也算 true —— 模型看到的确实只是前段）
     */
    class Spilled(
        val preview: String,
        val id: String?,
        val totalChars: Int,
        val truncated: Boolean,
    )

    /**
     * 写盘主入口。
     *
     * ★ 口径：`text.length <= previewChars` ⇒ **不落盘**（短输出没必要留个文件，还占清理配额）；
     *   超长 ⇒ 先按配额清旧文件、再写新文件，返回「预览 + 提示」。
     * ★ 任何异常都在这里吃掉（[spill] 外层还有一道 `runCatching`）：落盘是**锦上添花**，
     *   ✗ 不能让它把整条工具调用弄崩。
     *
     * @param root 存放目录（生产传 `filesDir/toolout`，单测传临时目录；不存在会自动建）
     * @param tool 工具名（进文件名，非 `[A-Za-z0-9_-]` 的字符换成 `_`）
     */
    fun spill(root: File, tool: String, text: String, previewChars: Int = PREVIEW_CHARS): Spilled {
        val limit = previewChars.coerceAtLeast(1)
        if (text.length <= limit) return Spilled(text, null, text.length, false)
        return runCatching { write(root, tool, text, limit) }.getOrElse { fallback(text, limit) }
    }

    /**
     * 读回一段（分页）。
     *
     * ★ 第一行是**定位行**（`[#id 第 a–b 行 / 共 N 行]`），之后才是正文；
     *   末尾还有剩就追加一句「继续读请 offset=b」—— 模型照着 [Spilled.preview] 里的提示往下翻即可。
     *
     * @param offsetLine 起始行（**0 起算**；负数按 0）
     * @param lines 这次读多少行（夹在 1..2000）
     */
    fun read(root: File, id: String, offsetLine: Int = 0, lines: Int = DEFAULT_READ_LINES): String {
        val name = id.trim()
        if (!safeName(name)) return "读取失败：文件名不合法"
        val file = resolve(root, name) ?: return "读取失败：没有这个输出（可能已被清理）"
        val from = offsetLine.coerceAtLeast(0)
        val want = lines.coerceIn(1, MAX_READ_LINES)

        val body = StringBuilder()
        var total = 0        // 文件总共多少行
        var emitted = 0      // 这次实际吐出多少行
        var lastIdx = -1     // 这次吐出的最后一行的 0 起算行号
        try {
            file.bufferedReader(Charsets.UTF_8).useLines { seq ->
                for (line in seq) {
                    if (total >= from && emitted < want) {
                        if (emitted > 0) body.append('\n')
                        body.append(line)
                        emitted++
                        lastIdx = total
                    }
                    total++
                }
            }
        } catch (e: Exception) {
            // 读不动就说清楚（文件被别的进程占着 / 权限变了 —— 不让异常冒到工具调用层）
            return "读取失败：这个输出读不出来（" + (e.message ?: e.javaClass.simpleName) + "）"
        }

        val out = StringBuilder()
        val a = if (emitted > 0) from + 1 else 0
        val b = if (emitted > 0) lastIdx + 1 else 0
        out.append("[#").append(file.name)
            .append(" 第 ").append(a).append('–').append(b)
            .append(" 行 / 共 ").append(total).append(" 行]")
        if (emitted == 0) {
            out.append('\n').append(
                if (total == 0) "（这个输出是空的）"
                else "（offset=$from 已在末尾之后：共 $total 行，offset 从 0 起算；要从头读请 offset=0）"
            )
            return out.toString()
        }
        out.append('\n').append(body)
        if (lastIdx + 1 < total) {
            out.append("\n…（还有剩余，继续读请 offset=").append(lastIdx + 1).append("）")
        }
        return out.toString()
    }

    // ==================== 内部实现 ====================

    /**
     * 真写盘。★ 失败一律不让异常外逃 —— 内部 `try` 兜住后返回老的截断预览。
     */
    private fun write(root: File, tool: String, text: String, limit: Int): Spilled {
        try {
            if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) return fallback(text, limit)
            prune(root, KEEP_FILES)

            val file = newFile(root, tool)
            // ★ 4MB 上限：**按字节**截，再解回字符串时末尾半个多字节字符会变成 U+FFFD ⇒ 收尾抹掉
            val bytes = text.toByteArray(Charsets.UTF_8)
            val overBytes = bytes.size > MAX_FILE_BYTES
            val body =
                if (!overBytes) text
                else String(bytes, 0, MAX_FILE_BYTES.toInt(), Charsets.UTF_8).trimEnd { it == '\uFFFD' }
            file.writeText(body, Charsets.UTF_8)
            return Spilled(previewText(text, limit, file.name, if (overBytes) bytes.size else -1), file.name, text.length, true)
        } catch (e: Exception) {
            // ★ IOException / SecurityException / 磁盘满 …… 都在这儿消化：**退化成老行为**，不崩
            return fallback(text, limit)
        }
    }

    /** 生成一个**当前不存在**的文件名（同秒 + 同随机撞了就重来，最多 8 次） */
    private fun newFile(root: File, tool: String): File {
        val safe = tool.trim().replace(UNSAFE, "_").take(40).ifBlank { "tool" }
        val ts = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())
        val rnd = Random()
        repeat(8) {
            val tail = (1..4).map { HEX[rnd.nextInt(HEX.length)] }.joinToString("")
            val f = File(root, safe + "_" + ts + "_" + tail + ".txt")
            if (!f.exists()) return f
        }
        // ★ 极端情况（8 次全撞）：加个纳秒尾巴，仍保证落在同一个目录里
        return File(root, safe + "_" + ts + "_" + System.nanoTime().toString().takeLast(4) + ".txt")
    }

    /**
     * 配额清理：按 `lastModified` 升序（同毫秒的按名字 —— 名字里带时间戳，顺序一致），
     * 删到只剩 `keep - 1` 个，**给即将写的这一个留位置**。
     */
    private fun prune(root: File, keep: Int) {
        val files = root.listFiles()?.filter { it.isFile } ?: return
        val target = (keep - 1).coerceAtLeast(0)
        val extra = files.size - target
        if (extra <= 0) return
        files.sortedWith(compareBy<File>({ it.lastModified() }, { it.name }))
            .take(extra)
            .forEach { runCatching { it.delete() } }
    }

    /** 预览正文：前 N 字 + 一句「共多少字、存在哪、怎么翻页读」 */
    private fun previewText(text: String, limit: Int, id: String, originBytes: Int): String = buildString {
        append(head(text, limit))
        append("\n…（输出共 ").append(text.length).append(" 字，此处只显示前 ").append(limit).append(" 字；")
        append("完整内容已存为 #").append(id)
        append("，用 tool_output_read 翻页读，例如 id=").append(id)
            .append(" offset=0 lines=").append(DEFAULT_READ_LINES).append("）")
        if (originBytes > 0) {
            append("\n（★ 文件本身已按 ").append(MAX_FILE_BYTES / (1024 * 1024)).append("MB 上限截断：原文 ")
                .append(originBytes).append(" 字节，只存了前 ").append(MAX_FILE_BYTES).append(" 字节）")
        }
    }

    /** 老行为：原样截断预览、不落盘（写盘失败时的兜底） */
    private fun fallback(text: String, limit: Int): Spilled =
        Spilled(head(text, limit) + "\n…（已截断）", null, text.length, true)

    /** 取前 n 个字符，**不许把代理对劈开**（否则预览末尾会多一个方块） */
    private fun head(text: String, n: Int): String {
        if (n >= text.length) return text
        var end = n.coerceAtLeast(0)
        // 0xD800..0xDBFF = 代理对的高位（高位在末 ⇒ 它后面那半个没了，整个丢掉）
        if (end > 0 && text[end - 1].code in 0xD800..0xDBFF) end -= 1
        return text.substring(0, end)
    }

    /** 纯文件名（不含目录）才收：禁 `/`、`\`、`..`、控制字符、超长 */
    private fun safeName(n: String): Boolean =
        n.isNotEmpty() && n.length <= 128 &&
            !n.contains('/') && !n.contains('\\') && !n.contains("..") &&
            n.none { it.code < 0x20 }

    /**
     * 解析成 root 目录**直接**下的普通文件。
     * ★ 两道闸：① `canonicalPath` 的父目录必须正是 root（符号链接跳出去也拦住）；
     *   ② `id` 允许省略 `.txt`（模型照着提示抄时常漏）—— 两种写法都认，命中不了就是没有。
     */
    private fun resolve(root: File, name: String): File? {
        val rootAbs = runCatching { root.canonicalFile }.getOrDefault(root.absoluteFile)
        val candidates = listOf(File(rootAbs, name), File(rootAbs, name + ".txt"))
        for (c in candidates) {
            val f = runCatching { c.canonicalFile }.getOrNull() ?: continue
            if (f.parentFile?.path != rootAbs.path) continue
            if (!f.isFile) continue
            return f
        }
        return null
    }
}
