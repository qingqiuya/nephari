package top.nephari.ui

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.Image
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import top.nephari.ui.NephTextButton as TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import org.json.JSONArray
import java.io.File
import java.io.InputStream

// =====================================================================================
// ★★ r273（乙-70）：**附件（＋文件）** 的**唯一一处**规则表 ＋ 共用渲染
//
//   为什么要有这个文件：r240 已有一整套「附件条 UI」（类型图标 ＋ 文件名超长省略 ＋ 大小；
//   图片 ⇒ App 内预览 · 其它 ⇒ 交系统打开，走 FileProvider）。本轮「输入栏 ＋文件」**必须复用这一套**
//   ⇒ 把「规则表」「类型/图标/大小/文件名解析」「附件条渲染」「点开附件」收进这里，**消息气泡与输入栏两处共用**
//   —— ✗ 别处不许再各写一份（否则两处表现会漂移）。
//
//   ★★ r274（改口径 · 作者 2026-09-29 16:17 亲定）：
//     · 选中的文件 ⇒ **复制进【当前工作区】的可写目录**（host = 当前人格工作区 rootDir；沙盒内挂在 `/work`）
//     · **重名不覆盖**（自动加序号，并如实说明）
//     · ★ **回填给模型的是【沙盒内路径】**（如 `/work/名字.txt`）＋「用 exec / 沙盒工具去读」
//       —— ✗ **不再默认把文本读进上下文**（改掉 r273 的做法）；让它自己去读
// =====================================================================================

/**
 * ★★ r273 建 · r274 改：附件规则 —— **只此一处**（各种上限 / 类型判定 都在这里改）
 *
 * ★★ r274 口径变化（作者 16:17）：文件**不再读进上下文**，改为**复制进【当前工作区】**并把
 *    【沙盒内路径】回填给模型（见 [ingestPickedFiles] / [buildWorkspaceAttachText]）。
 * 上限三档：单文件大小 / 单条消息附件数 / 单条消息附件总大小 —— 超了**如实提示**（✗ 不静默丢）。
 */
object AttachRules {
    /** 单条消息最多几个附件（★ 这是唯一保留的「一次选太多」硬闸） */
    const val MAX_FILES_PER_MSG = 5

    // ★★ r275（P7）：**去掉固定大小上限** —— 文件只落盘不进上下文 ⇒ 不再按 20MB 硬拒；
    //   只在「磁盘剩余空间不够」时如实拒绝（见 [ingestPickedFiles]）。

    /** ★ 至少留出的磁盘余量（低于它就拒收，避免把盘写满） */
    const val DISK_RESERVE_BYTES = 4L * 1024 * 1024

    /** 扩展名（小写，无点） */
    fun ext(name: String): String = name.substringAfterLast('.', "").lowercase()
}

/**
 * ★★ 2026-10-17（作者：「软件内不能处理吗 抽字不行再识图」）：
 *   附件处理时**顺手渲染出来的图**（扫描版 PDF 的页）从这里交给发送路径 ——
 *   `buildWorkspaceAttachText` 只返回文本，图得走 send(images=…)。
 *   ★ 每次发送前 `reset()`、发送前 `take()`；不落盘、不跨消息残留。
 */
object AttachExtra {
    private var imgs: MutableList<String> = mutableListOf()
    fun reset() = synchronized(this) { imgs = mutableListOf() }
    fun add(b64: String) = synchronized(this) { imgs.add(b64) }
    fun take(): List<String> = synchronized(this) { val t = imgs; imgs = mutableListOf(); t }
}

/**
 * ★★ r274：工作区（本工作区自己的可写目录）在沙盒里的**挂载落点** —— 恒挂到 `/work`
 *   （`PersonaStore/WorkspaceStore.bindsFor()` 把 own rootDir 绑到 `/work`；底座内默认池也是 `/work`）。
 */
const val SANDBOX_WORK_DIR = "/work"

/**
 * ★★ r273 建 · r274 改：一条**待发**附件（已复制进【当前工作区】的可写目录）。
 *   name = 落盘文件名（= 入库 attachments 列用的名）；sandboxPath = **回填给模型的沙盒内路径**（如 `/work/名字.txt`）。
 */
data class PendingFile(
    val name: String,
    val path: String,
    val size: Long,
    /** image / audio / video / doc / file（见 [attachKindOf]） */
    val kind: String,
    /** ★★ r274：沙盒内路径（如 `/work/名字.txt`）—— 回填给模型让它用 exec 去读 */
    val sandboxPath: String = "",
)

// ---------------------------------------------------------------- 类型 / 大小 / 名字解析（共用）

/** 按扩展名定类型（image / audio / video / doc / file）—— 与下载站图标分类呼应（r240 口径） */
fun attachKindOf(name: String): String = when (AttachRules.ext(name)) {
    "jpg", "jpeg", "png", "webp", "gif", "bmp", "heic" -> "image"
    "mp3", "wav", "ogg", "m4a", "aac", "opus", "flac" -> "audio"
    "mp4", "mov", "mkv", "webm" -> "video"
    "pdf", "doc", "docx", "txt", "md", "csv", "json", "xlsx" -> "doc"
    else -> "file"
}

fun attachIconOf(kind: String): String = when (kind) {
    "image" -> "\uD83D\uDDBC"   // 🖼
    "audio" -> "\uD83C\uDFB5"   // 🎵
    "video" -> "\uD83C\uDFAC"   // 🎬
    "doc" -> "\uD83D\uDCC4"     // 📄
    else -> "\uD83D\uDCCE"      // 📎
}

/** 人类可读大小（B / KB / MB） */
fun humanBytes(b: Long): String = when {
    b >= 1024L * 1024 -> String.format(java.util.Locale.ROOT, "%.1f MB", b / 1024.0 / 1024.0)
    b >= 1024 -> String.format(java.util.Locale.ROOT, "%.1f KB", b / 1024.0)
    else -> "$b B"
}

/** 附件名解析（JSON 数组 → 名字列表）—— 与 [top.nephari.export.SessionExport] 同口径 */
fun attachNamesOf(json: String?): List<String> {
    if (json.isNullOrBlank()) return emptyList()
    return runCatching {
        val a = JSONArray(json)
        (0 until a.length()).mapNotNull { i -> a.optString(i, "").takeIf { it.isNotBlank() } }
    }.getOrDefault(emptyList())
}

/** 按名在盘找附件（与 SessionExport.resolveAttachment 同口径；✗ 不许路径穿越） */
fun resolveAttachFile(ctx: Context, name: String): File? {
    val safe = File(name).name
    if (safe.isBlank()) return null
    val cands = mutableListOf(
        File(File(ctx.filesDir, "rikka"), "upload"),
        File(ctx.filesDir, "att"),
        ctx.filesDir,
    )
    // ★★ r274：附件现在落在【当前工作区】的可写目录 ⇒ 也在这里找（消息附件条回放才看得到）
    runCatching { top.nephari.data.WorkspaceStore.list().forEach { w -> cands += File(w.rootDir) } }
    for (d in cands) { val f = File(d, safe); if (f.isFile) return f }
    val att = File(ctx.filesDir, "att")
    att.listFiles()?.forEach { sub -> if (sub.isDirectory) { val f = File(sub, safe); if (f.isFile) return f } }
    return null
}

fun attachMimeOf(name: String): String = when (AttachRules.ext(name)) {
    "jpg", "jpeg" -> "image/jpeg"
    "png" -> "image/png"; "gif" -> "image/gif"; "webp" -> "image/webp"
    "pdf" -> "application/pdf"
    "txt", "md", "csv" -> "text/plain"
    "json" -> "application/json"
    "mp4" -> "video/mp4"; "mp3" -> "audio/mpeg"; "wav" -> "audio/wav"
    else -> "*/*"
}

// ---------------------------------------------------------------- 选文件 → 复制进私有目录（带三档上限）

/** 从 SAF 读显示名 */
internal fun queryName(ctx: Context, uri: Uri): String? = runCatching {
    ctx.contentResolver.query(uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
        if (c.moveToFirst() && !c.isNull(0)) c.getString(0) else null
    }
}.getOrNull()

/** 流式复制，超 [cap] 即放弃（返回 null 并删除半截文件）—— 防未知大小时的无限拷贝；
 *  ★★ r275（P7）：[cap] 现在传的是「当前可用空间余量」；并支持 [isCancelled] **协作取消**。 */
internal fun copyCapped(src: InputStream, dst: File, cap: Long, isCancelled: () -> Boolean = { false }): Long? {
    return try {
        dst.outputStream().use { out ->
            val buf = ByteArray(64 * 1024)
            var total = 0L
            while (true) {
                if (isCancelled()) { dst.delete(); return null }
                val n = src.read(buf)
                if (n < 0) break
                total += n
                if (total > cap) { dst.delete(); return null }
                out.write(buf, 0, n)
            }
        }
        dst.length()
    } catch (t: Throwable) {
        dst.delete(); null
    }
}

/**
 * ★★ r275（P3）：**相册选图（Photo Picker）后的落盘** —— 把选中的图片拷进 App 私有目录，返回**绝对路径**。
 *   为什么不用 content:// 长期授权：`PickVisualMedia` 给的 uri 只在本次进程内有读权（重启后可能失效）
 *   ⇒ 背景图/头像这类**要跨重启存活**的图，一律拷成本地文件（✗ 不依赖长期 URI 授权）。
 *   拷不出来（不是图 / 无读权）⇒ 返回 null（调用方**如实提示**，✗ 不静默）。
 */
fun copyPickedImageToPrivate(ctx: Context, uri: Uri, subDir: String, prefix: String): String? {
    val dir = File(ctx.filesDir, subDir).apply { mkdirs() }
    val dst = File(dir, "$prefix${System.currentTimeMillis()}.img")
    return runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { ins -> dst.outputStream().use { ins.copyTo(it) } }
        if (dst.isFile && dst.length() > 0L) dst.absolutePath else { dst.delete(); null }
    }.getOrNull()
}

/** 落盘用唯一名（重名加序号；也用 [File.name] 去路径成分，✗ 不许穿越） */
internal fun uniqueName(dir: File, name: String): String {
    val safe = File(name).name.ifBlank { "file_${System.currentTimeMillis()}" }
    if (!File(dir, safe).exists()) return safe
    val base = safe.substringBeforeLast('.', safe)
    val ext = safe.substringAfterLast('.', "")
    val dot = if (ext.isNotEmpty() && ext != safe) ".$ext" else ""
    var i = 1
    while (File(dir, "$base($i)$dot").exists()) i++
    return "$base($i)$dot"
}

/**
 * ★★ r274：选中的若干个 SAF uri ⇒ **复制进【当前工作区】的可写目录**（[workDir]）
 *   ⇒ 返回可入包的 [PendingFile]（带**沙盒内路径** [PendingFile.sandboxPath]）。
 *
 * ★★ r275（P7）：**去掉固定大小上限**（文件只落盘不进上下文 ⇒ 不再按 20MB 拒），只剩两条如实拒绝：
 *   · **一次选太多**（> [AttachRules.MAX_FILES_PER_MSG]）
 *   · **磁盘剩余空间不够**（低于 [AttachRules.DISK_RESERVE_BYTES] 或复制中撑爆余量）
 *   ＋ [isCancelled] ⇒ 可取消；[onProgress] ⇒ 报进度。
 *
 * 返回 `(新增附件, 给用户看的如实提示)`。提示一律**明说**（超限 / 空间不足 / 读取失败 / 重名加序号），✗ 绝不静默丢。
 * [existing] = 已经待发的附件（用于累计单条消息的数量）。
 * ★★ r274：**重名不覆盖** —— 用 [uniqueName] 自动加序号，并如实写进提示。
 */
fun ingestPickedFiles(
    ctx: Context,
    workDir: File,
    uris: List<Uri>,
    existing: List<PendingFile>,
    isCancelled: () -> Boolean = { false },
    onProgress: (done: Int, total: Int) -> Unit = { _, _ -> },
): Pair<List<PendingFile>, List<String>> {
    workDir.mkdirs()
    val added = mutableListOf<PendingFile>()
    val notices = mutableListOf<String>()
    val renames = mutableListOf<String>()
    var cancelled = false
    for ((idx, u) in uris.withIndex()) {
        if (isCancelled()) { cancelled = true; break }
        onProgress(idx, uris.size)
        val display = queryName(ctx, u) ?: "file_${System.currentTimeMillis()}"
        if (existing.size + added.size >= AttachRules.MAX_FILES_PER_MSG) {
            notices += "单条消息最多 ${AttachRules.MAX_FILES_PER_MSG} 个附件 —— 未加：$display"; continue
        }
        // ★ 磁盘空间判据（去掉固定上限后的唯一硬闸）
        val free = workDir.usableSpace
        if (free < AttachRules.DISK_RESERVE_BYTES) {
            notices += "磁盘剩余空间不足（可用 ${humanBytes(free)}）—— 未加：$display"; continue
        }
        val safe = uniqueName(workDir, display)
        if (safe != display) renames += "$display → $safe"
        val dst = File(workDir, safe)
        val cap = free - AttachRules.DISK_RESERVE_BYTES   // 只允许写到"留够余量"为止
        val copied = runCatching {
            ctx.contentResolver.openInputStream(u)?.use { ins ->
                copyCapped(ins, dst, cap, isCancelled)
            }
        }.getOrNull()
        if (copied == null) {
            notices += if (isCancelled()) "已取消 —— 未加：$display"
            else "磁盘空间不足或读取失败 —— 未加：$display"
            if (isCancelled()) { cancelled = true; break }
            continue
        }
        added += PendingFile(
            name = safe, path = dst.absolutePath, size = copied, kind = attachKindOf(safe),
            sandboxPath = "$SANDBOX_WORK_DIR/$safe",
        )
    }
    onProgress(uris.size, uris.size)
    if (added.isNotEmpty()) {
        notices += "已把 ${added.size} 个文件放进工作区（沙盒路径：${added.joinToString("、") { it.sandboxPath }}）"
    }
    if (renames.isNotEmpty()) notices += "重名未覆盖，已自动加序号：${renames.joinToString("、")}"
    if (cancelled) notices += "（已取消，其余文件未复制）"
    return added to notices
}

/**
 * ★★ 2026-12-06：**系统分享**进来的文件（已经在盘上，只有文件名）⇒ 待发附件。
 *   · 按名在盘上找 —— [resolveAttachFile] 那套落点（与用户手动附图同一处，✗ 不新造目录）
 *   · 落在工作区里 ⇒ 带上沙盒内路径（模型能用 exec 读到）；不在 ⇒ 留空（✗ 不编一个假路径）
 *   · 找不到 / 读不到大小 ⇒ **跳过这一个**（✗ 不崩、✗ 不占一条空行）
 */
fun pendingFilesOfNames(ctx: Context, names: List<String>): List<PendingFile> {
    if (names.isEmpty()) return emptyList()
    val wsRoots = runCatching {
        top.nephari.data.WorkspaceStore.list().map { File(it.rootDir).absolutePath }
    }.getOrDefault(emptyList())
    return names.distinct().mapNotNull { n ->
        val f = resolveAttachFile(ctx, n) ?: return@mapNotNull null
        val parent = f.parentFile?.absolutePath
        val inWs = parent != null && wsRoots.any { it == parent }
        PendingFile(
            name = f.name,
            path = f.absolutePath,
            size = f.length(),
            kind = attachKindOf(f.name),
            sandboxPath = if (inWs) "$SANDBOX_WORK_DIR/${f.name}" else "",
        )
    }
}

/**
 * ★★ r274：把附件的【沙盒内路径】回填给本轮要发给模型的文本 —— **让它自己去读**（✗ 不再把内容读进上下文）。
 *   · 每个附件追加一行「【工作区文件】/work/名字.txt（已放进当前工作区；用 exec / 沙盒工具去读它）」
 *   · 没有附件 ⇒ 原样返回（老路径不变）
 */
fun buildWorkspaceAttachText(text: String, files: List<PendingFile>): String {
    if (files.isEmpty()) return text
    val sb = StringBuilder(text)
    for (f in files) {
        val path = f.sandboxPath.ifBlank { "$SANDBOX_WORK_DIR/${f.name}" }
        sb.append("\n\n【工作区文件】").append(path)
            .append("（已放进当前工作区；用 exec / 沙盒工具去读它）")
        // ★★ r318：文档类**就地抽成文本** —— PDF/Word/Excel 是二进制，让模型 `cat` 只会得到乱码
        //   （沙盒里也没有 pdftotext）。抽不出就如实说，✗ 不拿半截乱码冒充正文。
        // ★★ 2026-10-17（B9 · 作者）：**音频/视频附件就地转成文字**（百炼 qwen-audio-3.0-asr-flash）
        //   为什么：沙盒里没有 ffmpeg/asr，模型 `cat` 一个 mp3 只会得到乱码；转写好再把文字给它。
        //   ★ 视频只转**音轨不行**（App 端没有解码器）⇒ 如实说"视频先自己转成音频再传"。
        val ext = f.name.substringAfterLast('.', "").lowercase()
        val audio = ext in setOf("wav", "mp3", "m4a", "aac", "ogg", "opus", "flac", "amr")
        if (audio) {
            val r = runCatching {
                val bytes = java.io.File(f.path).readBytes()
                require(bytes.size <= 25 * 1024 * 1024) { "文件 ${bytes.size / 1024 / 1024}MB 超过 25MB 上限" }
                val fmt = when (ext) { "m4a", "aac" -> "m4a"; "ogg", "opus" -> "ogg"; "flac" -> "flac"; "amr" -> "amr"; "mp3" -> "mp3"; else -> "wav" }
                top.nephari.speech.DashScope.asr(bytes, format = fmt)
            }
            r.onSuccess { t ->
                sb.append("\n--- 语音转写（").append(f.name).append("）---\n").append(t)
                    .append("\n--- 转写结束 ---")
            }.onFailure { e ->
                sb.append("\n（音频转写失败：").append(e.message ?: "未知原因").append("）")
            }
        }
        if (ext in setOf("mp4", "mkv", "mov", "avi", "webm")) {
            sb.append("\n（视频不在这里转：请先抽出音轨成 mp3/wav 再附上来）")
        }
        if (f.kind == "doc" || f.kind == "file") {
            val fileObj = java.io.File(f.path)
            val ex = top.nephari.engine.DocText.extractFile(fileObj)
            if (ex.ok) {
                sb.append("\n--- 内容（").append(f.name).append("）---\n").append(ex.text)
                    .append("\n--- 内容结束 ---")
                if (ex.note.isNotBlank()) sb.append("\n（").append(ex.note).append("）")
            } else if (ex.note.isNotBlank()) {
                sb.append("\n（读不了：").append(ex.note).append("）")
            }
            // ★★ 2026-10-17（作者转来的方案：**模型负责理解，工具负责读取**）：
            //   PDF 只在**很小的时候**自动塞文本（省一轮调用）；大文件/扫描版只给路径，
            //   让模型自己用 local_pdf（info / text / render）按页读 —— 不再自动渲染、不烧视觉 token。
            if (ext == "pdf") {
                val pagesTotal = top.nephari.engine.PdfRender.pageCount(fileObj)
                val textLen = if (ex.ok) ex.text.length else 0
                if (textLen > 3000 || textLen < pagesTotal.coerceAtLeast(1) * 50) {
                    // ★ 2026-12-06：这句改成把「扫描版也能读」说透 —— 以前只说「叫模型自己去调 local_pdf」，
                    //   模型看到没文本层容易直接回「这 PDF 没内容」。现在告诉它：text 会自己转识图。
                    //   ★ 仍然**不在这里自动读/自动渲染**：附件阶段就去调模型既烧钱又拖慢发送。
                    sb.append("\n（这份 PDF：$pagesTotal 页 · 文本层 $textLen 字 —— ")
                        .append(if (textLen < pagesTotal.coerceAtLeast(1) * 50) "像扫描版（没文本层）" else "正文太长")
                        .append("，未直接注入全文。）")
                        .append("\n这份 PDF 已就绪（不是扫描版的话可以直接读；如果是扫描版，`local_pdf` 的 `mode=text` 会自动转成识图，也可以用 `mode=render` 指定页）。")
                }
            }
        }
    }
    return sb.toString()
}

// ---------------------------------------------------------------- 共用 UI（附件条）

/**
 * ★★ r273：**一条附件行**（类型图标 ＋ 文件名超长省略 ＋ 大小）—— 消息气泡与输入栏**同一处**渲染。
 *   · 可点（二选一，写清）：图片 ⇒ [onOpen] 由调用方决定（消息里走 App 内预览 / 交系统打开）
 *   · [onRemove] 非空 ⇒ 右侧一个 ✕（待发附件可撤；消息里的附件不给 ✕）
 *   · ★ 无障碍：名字含「附件 文件名，大小」（[a11yButton]）；✕ 是按钮（[a11yButton]）
 */
@Composable
fun AttachRow(
    name: String,
    sizeText: String,
    kind: String,
    onOpen: (() -> Unit)? = null,
    onRemove: (() -> Unit)? = null,
    modifier: Modifier = Modifier,
) {
    Row(
        verticalAlignment = Alignment.CenterVertically,
        modifier = modifier
            .padding(vertical = 4.dp)
            .heightIn(min = 48.dp)
            .clip(MaterialTheme.shapes.small)
            .then(
                if (onOpen != null) Modifier.a11yButton("附件 $name，$sizeText").clickable { onOpen() }
                else Modifier.a11yButton("附件 $name，$sizeText")
            )
            .padding(horizontal = 8.dp, vertical = 4.dp),
    ) {
        Text(attachIconOf(kind), style = Neph.type.body, modifier = Modifier.a11yDecorative())
        Spacer(Modifier.width(8.dp))
        Text(
            name, style = Neph.type.body, maxLines = 2, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f, fill = false), color = MaterialTheme.colorScheme.onSurface,
        )
        Spacer(Modifier.width(8.dp))
        Text(sizeText, style = Neph.type.label, color = Neph.colors.muted)
        if (onRemove != null) {
            RemoveAttachButton(onRemove)
        }
    }
}

/** ✕ 撤附件（触达 ≥48dp，透明区，视觉不变；读得出名字） */
@Composable
private fun RemoveAttachButton(onRemove: () -> Unit) {
    Box(
        Modifier.size(48.dp).clip(CircleShape).a11yButton("移除附件").clickable { onRemove() },
        contentAlignment = Alignment.Center,
    ) {
        androidx.compose.material3.Icon(
            imageVector = androidx.compose.material.icons.Icons.Default.Close,
            contentDescription = null, tint = Neph.colors.muted,
        )
    }
}

/**
 * ★★ r240 建 · r273 迁此：**消息附件条**（回放已发消息的 attachments）——
 *   每条 = 类型图标 ＋ 文件名 ＋ 大小；点：
 *     · **图片 ⇒ App 内预览**（[ImagePreviewDialog]）
 *     · **其他 ⇒ 交给系统 App 打开**（FileProvider `content://top.nephari.fileprovider/…` + ACTION_VIEW）
 *     · 文件不在盘 ⇒ **如实 Toast**（✗ 不静默）
 */
@Composable
fun AttachmentStrip(json: String, modifier: Modifier = Modifier) {
    val ctx = androidx.compose.ui.platform.LocalContext.current
    val names = remember(json) { attachNamesOf(json) }
    if (names.isEmpty()) return
    var preview by remember { mutableStateOf<File?>(null) }
    Column(modifier.fillMaxWidth()) {
        names.forEach { n ->
            val f = remember(n) { resolveAttachFile(ctx, n) }
            val kind = remember(n) { attachKindOf(n) }
            val sizeText = if (f != null && f.isFile) humanBytes(f.length()) else "不在盘"
            AttachRow(
                name = n, sizeText = sizeText, kind = kind,
                onOpen = { openAttachment(ctx, n, f, kind) { preview = it } },
            )
        }
    }
    preview?.let { ImagePreviewDialog(it) { preview = null } }
}

/** ★★ r273：**输入栏待发附件条**（还没发出去的那些）—— 与消息附件条同一 [AttachRow]；右侧带 ✕ 可撤 */
@Composable
fun PendingAttachStrip(
    files: List<PendingFile>,
    onRemove: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (files.isEmpty()) return
    val ctx = androidx.compose.ui.platform.LocalContext.current
    var preview by remember { mutableStateOf<File?>(null) }
    Column(modifier.fillMaxWidth()) {
        files.forEach { p ->
            AttachRow(
                name = p.name, sizeText = humanBytes(p.size), kind = p.kind,
                onOpen = { openAttachment(ctx, p.name, File(p.path), p.kind) { preview = it } },
                onRemove = { onRemove(p.name) },
            )
        }
    }
    preview?.let { ImagePreviewDialog(it) { preview = null } }
}

/** ★★ r240：图片附件 ⇒ **App 内预览**（不依赖系统看图 App；点外部区域关） */
@Composable
fun ImagePreviewDialog(f: File, onDismiss: () -> Unit) {
    Dialog(onDismissRequest = onDismiss) {
        Surface(shape = MaterialTheme.shapes.extraLarge, color = Neph.colors.surfaceElevated) {
            val bmp = remember(f.path) {
                runCatching {
                    val o = android.graphics.BitmapFactory.Options().apply { inSampleSize = 2 }
                    android.graphics.BitmapFactory.decodeFile(f.path, o)
                }.getOrNull()
            }
            Column(Modifier.padding(12.dp)) {
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = "附件图片预览：" + f.name,
                        modifier = Modifier.fillMaxWidth().heightIn(max = 520.dp),
                        contentScale = ContentScale.Fit,
                    )
                } else {
                    Text("这张图读不出来", style = Neph.type.body, color = Neph.colors.danger)
                }
                Spacer(Modifier.height(8.dp))
                Text(
                    f.name, style = Neph.type.label, maxLines = 2, overflow = TextOverflow.Ellipsis,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(Modifier.height(8.dp))
                TextButton(onClick = onDismiss, modifier = Modifier.align(Alignment.End)) { Text("关闭") }
            }
        }
    }
}

/**
 * ★★ r240 建 · r273 迁此：点开附件 —— **二选一，写清**：
 *   · **图片 ⇒ App 内预览**（[ImagePreviewDialog]）
 *   · **其他 ⇒ 交给系统 App 打开**（FileProvider + ACTION_VIEW）
 *   · 文件不在盘 / 没有能打开的 App ⇒ **如实 Toast**（✗ 不静默）
 */
fun openAttachment(ctx: Context, name: String, f: File?, kind: String, onPreview: (File) -> Unit) {
    if (f == null || !f.isFile) {
        android.widget.Toast.makeText(ctx, "文件不在盘：$name（源包就没带）", android.widget.Toast.LENGTH_SHORT).show()
        return
    }
    if (kind == "image") { onPreview(f); return }
    val ok = runCatching {
        val uri = androidx.core.content.FileProvider.getUriForFile(ctx, "top.nephari.fileprovider", f)
        val i = android.content.Intent(android.content.Intent.ACTION_VIEW).apply {
            setDataAndType(uri, attachMimeOf(name))
            addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(android.content.Intent.createChooser(i, "打开附件"))
        true
    }.getOrDefault(false)
    if (!ok) android.widget.Toast.makeText(ctx, "没有能打开该类型的 App（$name）", android.widget.Toast.LENGTH_SHORT).show()
}
