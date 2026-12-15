package top.nephari.backup

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.Prefs
import top.nephari.data.ConversationRepo
import top.nephari.data.NephariDb
import top.nephari.data.PersonaStore
import top.nephari.data.WorkspaceStore
import top.nephari.security.BackupCrypto
import top.nephari.security.SecretStore
import java.io.ByteArrayOutputStream
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * ★★ r204（乙-13）：App 备份 / 还原（原生）＋ 兼容（酒馆卡）
 *
 * 依据：内部设计文档（全篇）
 *
 * 口径：
 *  ① 备份内容 = 设置（四档/许可/已记住的授权/岗位）· **人格** · **记忆（含 owner/scope/共享关系）** ·
 *     工作区（清单＋开关＋共用关系）· 会话（默认开）· ⚙ 工作区用户文件（默认关）· ★ key（带 ⇒ 口令加密）
 *  ② 格式版本化 `{"schema":1,"app":"…","createdAt":…,"data":{…}}`；★ **读不了就报错让人决定**（✗ 不静默回退默认值）
 *  ③ 备份到哪：本地（App 目录，零权限）/ SAF 目录；自动备份（频率 ＋ 保留 N 份轮转）；可选分享
 *  ④ 还原：选包 ⇒ **校验**（schema/完整性/是否需口令）⇒ ★ **列出"将要恢复什么"让人确认** ⇒ 两种模式
 *     全量（先自动存"还原前快照"）/ 合并追加
 *  ⑤ 内存口径：导出/导入时 key 只在内存（✗ 不落临时文件）；✗ **不打印 key**
 *  ⑥ ★ 绝不含 rootfs 底座（环境可再生）；记忆向量也不进包（可再生）
 */
object BackupManager {

    private const val TAG = "NephariBackup"
    const val SCHEMA = 1
    const val APP_TAG = "0.7.69-backup"
    const val EXT = "zip"
    const val CARD_EXT_JSON = "json"
    const val CARD_EXT_PNG = "png"

    /** 要打包/还原的 SharedPreferences 文件（设置类） —— 逐个类型化转 JSON */
    private val SP_FILES = listOf("agent", "caps", "models", "nephari_search")

    /** ★ 本机备份目录名（App 外部私有目录优先 ⇒ 零权限且 `adb pull` 可取） */
    private const val DIR_NAME = "backups"

    // ==================== 内容开关 ====================

    data class Options(
        val settings: Boolean = true,
        val personas: Boolean = true,
        val memories: Boolean = true,
        val conversations: Boolean = true,
        val workspaceFiles: Boolean = false,
        val keys: Boolean = true,
        /** ★★ r210（乙-19）：用户档案（★ 全局一份；含头像） */
        val profile: Boolean = true,
    ) {
        fun summary(): String = buildString {
            append("设置"); if (personas) append("＋人格"); if (memories) append("＋记忆")
            if (conversations) append("＋会话"); if (workspaceFiles) append("＋工作区文件")
            if (profile) append("＋用户档案")
            if (keys) append("＋key(加密)")
        }
    }

    /** 默认：key 一定要带（作者 09-27 17:04 定）⇒ 选了 key 就要求口令 */
    fun defaultOptions() = Options(settings = true, personas = true, memories = true, conversations = true, workspaceFiles = false, keys = true, profile = true)

    // ★★ r292（B4）：**包含项预设**（`includeDatabase/includeFiles` 口径）—— 轻量 / 全量
    /** 轻量：设置/人格/记忆（✗ 不带会话/工作区/档案/key） */
    fun presetLight() = Options(settings = true, personas = true, memories = true, conversations = false, workspaceFiles = false, keys = false, profile = false)
    /** 全量：＋会话 ＋工作区文件 ＋用户档案 ＋key */
    fun presetFull() = Options(settings = true, personas = true, memories = true, conversations = true, workspaceFiles = true, keys = true, profile = true)

    // ==================== 目标目录 ====================

    /** 本机归档目录（优先外部私有目录 ⇒ adb pull 可取；不可用则退回收内部私有目录） */
    fun localDir(ctx: Context): File {
        val ext = runCatching { ctx.getExternalFilesDir(null) }.getOrNull()
        val base = ext ?: ctx.filesDir
        return File(base, DIR_NAME).apply { mkdirs() }
    }

    /** 目标：SAF 树（用户选过）优先，否则本机目录 */
    fun targetLabel(ctx: Context): String {
        val u = Prefs.backupDirUri
        return if (u.isNotBlank()) "SAF 目录：$u" else "本机目录：${localDir(ctx).absolutePath}"
    }

    private val stamp: String
        get() = SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date())

    // ==================== 导出（原生） ====================

    data class ExportResult(
        val ok: Boolean,
        val file: String,
        val bytes: Long,
        val manifest: String,
        val error: String = "",
    )

    /**
     * 一键导出：写一个 zip（`data.json` ＋ 可选 `files/`）。
     * @param pass 口令（含 key 时必填；空 ⇔ 不含 key）
     */
    fun exportNative(ctx: Context, opts: Options = defaultOptions(), pass: String = "", tag: String = "backup"): ExportResult {
        return try {
            if (opts.keys && pass.isBlank()) return ExportResult(false, "", 0, "", "选了 key ⇒ 必须设口令（✗ 拒绝产出无口令的加密包）")
            val data = buildData(ctx, opts, pass)
            val zipBytes = buildZip(ctx, data, opts)
            val name = "nephari-$tag-$stamp.$EXT"
            val written = writeOut(ctx, name, zipBytes)
            if (!written.ok) return ExportResult(false, "", 0, "", written.error)
            // 轮转（保留 N 份）
            rotate(ctx)
            val manifest = manifestOf(data)
            Log.i(TAG, "导出 ✓ $name ${zipBytes.size}B ｜ $manifest")
            ExportResult(true, name, zipBytes.size.toLong(), manifest)
        } catch (e: Exception) {
            Log.e(TAG, "导出失败", e)
            ExportResult(false, "", 0, "", "导出失败：${e.message}")
        }
    }

    /**
     * ★★ r209（乙-18）：导出到 SAF `ACTION_CREATE_DOCUMENT` 选定的**单个文档 Uri**（“另存为…”）。
     *  与 [exportNative] 同内容（同一个 `buildData`/`buildZip`），只是目的地换成用户当场选的文档；
     *  ★ 不跑轮转（轮转只管本机归档目录，不碰用户自己选的地方）。
     */
    fun exportToUri(ctx: Context, uri: Uri, opts: Options = defaultOptions(), pass: String = "", tag: String = "backup"): ExportResult {
        return try {
            if (opts.keys && pass.isBlank()) return ExportResult(false, "", 0, "", "选了 key ⇒ 必须设口令（✗ 拒绝产出无口令的加密包）")
            val data = buildData(ctx, opts, pass)
            val zipBytes = buildZip(ctx, data, opts)
            val name = uri.lastPathSegment?.substringAfterLast('/') ?: "nephari-$tag.$EXT"
            val written = runCatching {
                ctx.contentResolver.openOutputStream(uri)?.use { it.write(zipBytes) } != null
            }.getOrDefault(false)
            if (!written) return ExportResult(false, "", 0, "", "SAF 写入失败（文档 Uri 不可写？）")
            Log.i(TAG, "导出(SAF) ✓ $name ${zipBytes.size}B")
            ExportResult(true, name, zipBytes.size.toLong(), manifestOf(data))
        } catch (e: Exception) {
            Log.e(TAG, "导出(SAF)失败", e)
            ExportResult(false, "", 0, "", "导出失败：${e.message}")
        }
    }

    /** 组装 `{schema,app,createdAt,data}` —— 也叫"包的内容清单"（counts 在里面） */
    fun buildData(ctx: Context, opts: Options, pass: String): JSONObject {
        // ★★ r285 修：buildData 用到的仓储（MCP / 世界书）各有自己的 helper ⇒ **先保证初始化**，
        //   否则从「非 MainActivity 入口」（测试钩子 / 外部包导入前快照）调用会 NPE
        //   （实测：McpRepo.db() 空指针 ⇒ 整包导出失败「导出失败：null」）。幂等，✗ 无副作用。
        runCatching { top.nephari.data.McpRepo.init(ctx) }
        runCatching { top.nephari.data.WorldInfoRepo.init(ctx) }
        val data = JSONObject()
        if (opts.settings) data.put("settings", dumpSettings(ctx))
        // ★★ r210（乙-19）：用户档案（★ 全局一份；头像原图单独进 zip 的 `profile/avatar`，✗ 不进 data.json）
        if (opts.profile) data.put("profile", top.nephari.data.UserProfileStore.toJson())
        if (opts.personas) {
            data.put("personas", personasJson(ctx))
            data.put("workspaces", workspacesJson(ctx))
        }
        if (opts.memories) {
            data.put("memories", memoriesJson(ctx))
            data.put("memoryAudit", auditJson(ctx))
        }
        if (opts.conversations) {
            data.put("conversations", conversationsJson(ctx))
            // ★★ r232（乙-43 · A3）：会话级组织（文件夹）＋ 消息级收藏 —— ★ 随备份一起带走
            //   ★ schema 仍为 1（**不改格式版本号**）：新增键是**加法**——
            //     老版本读新包 ⇒ 忽略不认识的键（不报错）；本版读旧包 ⇒ optJSONArray 取不到 ⇒ 走默认（空）
            //   ⇒ 双向兼容，不需要新增迁移分支
            data.put("convFolders", foldersJson(ctx))
            data.put("favorites", favoritesJson(ctx))
            // ★★ r234（乙-45 · A5）：技能库（用户可保存/复用的提示词）—— ★ 同样**加法式**新键 `skills`，schema 仍 1
            //   老版读新包 ⇒ 忽略不认得的键；本版读旧包 ⇒ optJSONArray 取不到 ⇒ 走默认（空）⇒ 双向兼容
            data.put("skills", skillsJson(ctx))
            // ★★ r236（乙-47）：MCP 服务器（HTTP/SSE 型远程 MCP）—— ★ 加法式新键 `mcpServers`，schema 仍 1
            //   ★ 凭据（token）**不在这份 json 里** —— 它们躺在加密的 `keys` 信封内（名字 `mcp_token_<id>`）
            //   ⇒ 选「**凭据加密随包走**」（✗ 不落明文）：与模型/搜索/TTS key 同一口径（BackupCrypto 口令信封）
            data.put("mcpServers", top.nephari.data.McpRepo.toJson())
            // ★★ r237（乙-48 · A6）：世界书（World Info）—— ★ 加法式新键 `worldBooks`，schema 仍 1
            //   （对象形态：`{books:[{…,entries:[…]}]}`；老版读新包 ⇒ 忽略；本版读旧包 ⇒ 取不到 ⇒ 空）
            data.put("worldBooks", top.nephari.data.WorldInfoRepo.toJson())
        }
        // ★ key：★ 口令加密（明文只在内存，加密即弃）; 包里标记 enc=true
        if (opts.keys) {
            val snap = SecretStore.snapshot()          // ★ r209：只取**业务 key**（保留名/自动口令不入包）
            val plain = JSONObject().apply { snap.forEach { (k, v) -> put(k, v) } }.toString()
            data.put("keys", BackupCrypto.encrypt(plain, pass))
            data.put("keyCount", snap.size)
            // ★ r209：本机自用口令**单列**（如自动备份口令）—— ✗ 不混进业务 key、✗ 不入包
            data.put("reservedCount", SecretStore.reservedNames().size)
        }
        return JSONObject().apply {
            put("schema", SCHEMA)
            put("app", APP_TAG)
            put("createdAt", System.currentTimeMillis())
            put("options", JSONObject().apply {
                put("settings", opts.settings); put("personas", opts.personas); put("memories", opts.memories)
                put("conversations", opts.conversations); put("workspaceFiles", opts.workspaceFiles); put("keys", opts.keys)
                put("profile", opts.profile)
            })
            put("counts", countsOf(data))
            put("data", data)
        }
    }

    /** zip：`data.json` ＋ 可选 `files/<wsid>/<rel>`（★ rootfs 底座绝不进包） */
    private fun buildZip(ctx: Context, root: JSONObject, opts: Options): ByteArray {
        val bos = ByteArrayOutputStream()
        ZipOutputStream(bos).use { zos ->
            zos.putNextEntry(ZipEntry("data.json"))
            zos.write(root.toString(2).toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            zos.putNextEntry(ZipEntry("manifest.txt"))
            zos.write((manifestOf(root) + "\n编码：UTF-8；包内标记 enc=" + (opts.keys) + "。\n").toByteArray(Charsets.UTF_8))
            zos.closeEntry()
            if (opts.workspaceFiles) writeWorkspaceFiles(ctx, zos)
            // ★★ r210（乙-19）：用户档案的头像原图（★ 全局一份）—— ✗ 不进 data.json（二进制），单独一条
            if (opts.profile) {
                runCatching {
                    val af = top.nephari.data.UserProfileStore.avatarFile()
                    if (af != null) {
                        zos.putNextEntry(ZipEntry("profile/avatar"))
                        zos.write(af.readBytes())
                        zos.closeEntry()
                    }
                }
            }
        }
        return bos.toByteArray()
    }

    private fun writeWorkspaceFiles(ctx: Context, zos: ZipOutputStream) {
        val fileList = JSONArray()
        WorkspaceStore.list().forEach { w ->
            val root = File(w.rootDir)
            if (!root.isDirectory) return@forEach
            root.walkTopDown().filter { it.isFile }.take(2000).forEach { f ->
                runCatching {
                    // ★★ r292：归档口径 `files/<目录>/<相对路径>`（递归）；rel 走 resolveInside 核一遍（导出侧同样规约）
                    val rel = f.relativeTo(root).path.replace('\\', '/')
                    val safe = top.nephari.backup.PathSafety.resolveInside(root, rel) ?: return@runCatching
                    val entry = "files/${w.id}/$rel"
                    zos.putNextEntry(ZipEntry(entry))
                    zos.write(safe.readBytes())
                    zos.closeEntry()
                    fileList.put(JSONObject().apply { put("ws", w.id); put("rel", rel); put("bytes", safe.length()) })
                }
            }
        }
        // 附带清单（还原时按它核对）
        runCatching {
            zos.putNextEntry(ZipEntry("files/index.json"))
            zos.write(fileList.toString(2).toByteArray(Charsets.UTF_8))
            zos.closeEntry()
        }
    }

    // ==================== 落盘 / 轮转 / 列表 ====================

    private data class WriteOut(val ok: Boolean, val error: String = "")

    /** 写到目标（SAF 树优先，否则本机文件） */
    private fun writeOut(ctx: Context, name: String, bytes: ByteArray): WriteOut {
        val treeUri = Prefs.backupDirUri
        if (treeUri.isNotBlank()) {
            return runCatching {
                val tree = Uri.parse(treeUri)
                val parent = DocumentsContract.buildDocumentUriUsingTree(
                    tree, DocumentsContract.getTreeDocumentId(tree),
                )
                val doc = DocumentsContract.createDocument(
                    ctx.contentResolver, parent, "application/zip", name,
                ) ?: return WriteOut(false, "SAF 建文件失败（目录不可写？）")
                ctx.contentResolver.openOutputStream(doc)?.use { it.write(bytes) }
                    ?: return WriteOut(false, "SAF 打开输出流失败")
                WriteOut(true)
            }.getOrElse { WriteOut(false, "SAF 写入异常：${it.message}") }
        }
        val f = File(localDir(ctx), name)
        return runCatching { f.writeBytes(bytes); WriteOut(true) }
            .getOrElse { WriteOut(false, "本机写入失败：${it.message}") }
    }

    data class Snapshot(val name: String, val bytes: Long, val at: Long, val local: Boolean)

    /** 快照列表（本机 + SAF 目录；时间倒序） */
    fun listSnapshots(ctx: Context): List<Snapshot> {
        val out = mutableListOf<Snapshot>()
        localDir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".$EXT") }?.forEach {
            out += Snapshot(it.name, it.length(), it.lastModified(), true)
        }
        val tree = Prefs.backupDirUri
        if (tree.isNotBlank()) {
            runCatching {
                val treeUri = Uri.parse(tree)
                val parent = DocumentsContract.buildChildDocumentsUriUsingTree(
                    treeUri, DocumentsContract.getTreeDocumentId(treeUri),
                )
                ctx.contentResolver.query(
                    parent,
                    arrayOf(DocumentsContract.Document.COLUMN_DISPLAY_NAME, DocumentsContract.Document.COLUMN_SIZE, DocumentsContract.Document.COLUMN_LAST_MODIFIED),
                    null, null, null,
                )?.use { c ->
                    while (c.moveToNext()) {
                        val n = c.getString(0) ?: continue
                        if (!n.endsWith(".$EXT")) continue
                        out += Snapshot(n, c.getLong(1), c.getLong(2), false)
                    }
                }
            }
        }
        return out.sortedByDescending { it.at }
    }

    /**
     * ★★ beta 0.3.x：按名字读回一份快照的字节（本机目录优先，SAF 目录兜底）。
     * 用途：WebDAV 上传要从「同一份产物」取字节（✗ 不重新出一次包 —— 否则远端那份和本机那份不是一个东西）。
     */
    fun readSnapshot(ctx: Context, name: String): ByteArray? {
        val f = File(localDir(ctx), name)
        if (f.isFile) return runCatching { f.readBytes() }.getOrNull()
        val tree = Prefs.backupDirUri
        if (tree.isBlank()) return null
        return runCatching {
            val treeUri = Uri.parse(tree)
            val child = DocumentsContract.buildChildDocumentsUriUsingTree(
                treeUri, DocumentsContract.getTreeDocumentId(treeUri),
            )
            var docId: String? = null
            ctx.contentResolver.query(
                child,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID, DocumentsContract.Document.COLUMN_DISPLAY_NAME),
                null, null, null,
            )?.use { c ->
                while (c.moveToNext()) {
                    if (c.getString(1) == name) { docId = c.getString(0); break }
                }
            }
            val id = docId ?: return null
            val uri = DocumentsContract.buildDocumentUriUsingTree(treeUri, id)
            ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
        }.getOrNull()
    }

    /** 删除本机目录里的一份快照（SAF 目录里的不删：那是用户自己的地方） */
    fun deleteSnapshot(ctx: Context, name: String): Boolean {
        val f = File(localDir(ctx), name)
        return f.isFile && runCatching { f.delete() }.getOrDefault(false)
    }

    /** 轮转：保留 N 份最新（只滚本机目录里的；N<=0 = 不滚） */
    fun rotate(ctx: Context, keep: Int = Prefs.backupKeep): Int {
        if (keep <= 0) return 0
        val files = localDir(ctx).listFiles { f -> f.isFile && f.name.endsWith(".$EXT") }
            ?.sortedByDescending { it.lastModified() } ?: return 0
        var removed = 0
        files.drop(keep).forEach { if (runCatching { it.delete() }.getOrDefault(false)) removed++ }
        if (removed > 0) Log.i(TAG, "轮转：保留 $keep 份，滚掉 $removed 份")
        return removed
    }

    // ==================== 还原 ====================

    enum class Mode { FULL, MERGE }

    data class Plan(
        val ok: Boolean,
        val schema: Int,
        val app: String,
        val needsPass: Boolean,
        val options: Map<String, Boolean>,
        val counts: Map<String, Int>,
        val error: String = "",
    ) {
        /** ★ 人话：将要恢复什么 */
        fun describe(): String = buildString {
            if (!ok) { append("✗ 读不了：").append(error); return@buildString }
            append("包里 schema=").append(schema).append("（app=").append(app).append("）\n")
            append("将恢复：")
            val parts = mutableListOf<String>()
            options.filterValues { it }.keys.forEach { k ->
                val n = counts[k] ?: 0
                val label = when (k) {
                    "settings" -> "设置"; "personas" -> "人格 $n 个"; "workspaces" -> "工作区 $n"
                    "profile" -> if (n > 0) "用户档案（含头像）" else "用户档案（空）"
                    "memories" -> "记忆 $n 条"; "conversations" -> "会话 $n 段"; "keys" -> "key $n 把（${
                        if (needsPass) "需口令" else "明文"})"
                    else -> k
                }
                parts += label
            }
            append(parts.joinToString(" · ").ifBlank { "（包里没勾内容）" })
            val rk = counts["keysReserved"] ?: 0
            if (rk > 0) append("\n★ 本机自用口令 $rk 条（如自动备份口令）**不入包**（✗ 不混进业务 key）")
            append("\n★ 全量还原前会自动存一份「还原前快照」")
        }
    }

    /** 只读校验：能不能读、schema 认不认、要不要口令、将要恢复什么（✗ 不闷头覆盖） */
    fun preview(ctx: Context, bytes: ByteArray): Plan {
        val root = readRoot(bytes) ?: return Plan(false, -1, "", false, emptyMap(), emptyMap(), "不是有效的备份包（读不出 data.json）")
        val schema = root.optInt("schema", -1)
        val app = root.optString("app", "?")
        if (schema != SCHEMA) {
            // ★ 读不了就报错让人决定（✗ 不静默回退默认值）
            return Plan(false, schema, app, false, emptyMap(), emptyMap(), "包 schema=$schema 与本 App（支持 $SCHEMA）对不上 ⇒ 请换对应版本或人工确认")
        }
        val data = root.optJSONObject("data") ?: return Plan(false, schema, app, false, emptyMap(), emptyMap(), "包内缺 data 段")
        val optsJson = root.optJSONObject("options") ?: JSONObject()
        val opts = mapOf(
            "settings" to optsJson.optBoolean("settings", data.has("settings")),
            "profile" to optsJson.optBoolean("profile", data.has("profile")),
            "personas" to optsJson.optBoolean("personas", data.has("personas")),
            "memories" to optsJson.optBoolean("memories", data.has("memories")),
            "conversations" to optsJson.optBoolean("conversations", data.has("conversations")),
            "workspaceFiles" to optsJson.optBoolean("workspaceFiles", false),
            "keys" to (data.has("keys") && BackupCrypto.isEnvelope(data.opt("keys"))),
        )
        val counts = mutableMapOf<String, Int>()
        counts["settings"] = if (data.has("settings")) data.optJSONObject("settings")?.let { s -> s.keys().asSequence().sumOf { k -> (s.optJSONObject(k)?.length() ?: 0) } } ?: 0 else 0
        counts["profile"] = if (top.nephari.data.UserProfileStore.jsonHasContent(data.optJSONObject("profile"))) 1 else 0
        counts["personas"] = data.optJSONArray("personas")?.length() ?: 0
        counts["workspaces"] = data.optJSONArray("workspaces")?.length() ?: 0
        counts["memories"] = data.optJSONArray("memories")?.length() ?: 0
        counts["conversations"] = data.optJSONArray("conversations")?.length() ?: 0
        // ★★ r232（乙-43）：文件夹 / 收藏
        counts["convFolders"] = data.optJSONArray("convFolders")?.length() ?: 0
        counts["favorites"] = data.optJSONArray("favorites")?.length() ?: 0
        // ★★ r234（乙-45 · A5）：技能
        counts["skills"] = data.optJSONArray("skills")?.length() ?: 0
        counts["mcpServers"] = data.optJSONArray("mcpServers")?.length() ?: 0
        // ★★ r237（乙-48 · A6）：世界书（数「本」数）
        counts["worldBooks"] = data.optJSONObject("worldBooks")?.optJSONArray("books")?.length() ?: 0
        counts["keys"] = data.optInt("keyCount", 0)
        counts["keysReserved"] = data.optInt("reservedCount", 0)
        return Plan(true, schema, app, opts["keys"] == true, opts, counts)
    }

    data class RestoreReport(
        val ok: Boolean,
        val mode: String,
        val applied: String,
        val snapshot: String = "",
        val error: String = "",
    )

    /**
     * 还原。**先校验**（[preview]），**全量先存快照**。
     * @param passForKeys 口令（包里含 key 时用；错 ⇒ 明确报错，✗ 不硬解）
     */
    fun restore(ctx: Context, bytes: ByteArray, mode: Mode, passForKeys: String = ""): RestoreReport {
        // ★★ r292：并发/连点防护 —— 抢不到锁 ⇒ 如实拒绝（与 RikkaImporter 同一把全局锁）
        if (!BackupImporter.IMPORT_MUTEX.tryLock())
            return RestoreReport(false, mode.name, "", error = "已有一次导入/恢复正在进行 ⇒ 本次已如实拒绝（★ 防连点/并发）")
        return try {
            restoreLocked(ctx, bytes, mode, passForKeys)
        } finally {
            BackupImporter.IMPORT_MUTEX.unlock()
        }
    }

    /** 抢到锁之后才跑（原 restore 主体，✗ 未改动） */
    private fun restoreLocked(ctx: Context, bytes: ByteArray, mode: Mode, passForKeys: String = ""): RestoreReport {
        val plan = preview(ctx, bytes)
        if (!plan.ok) return RestoreReport(false, mode.name, "", error = plan.error)
        val root = readRoot(bytes)!!
        val data = root.optJSONObject("data")!!

        // ① 先解 key（若需要）——错口令在这里就报死
        var keyMap: Map<String, String>? = null
        val keysEnv = data.optJSONObject("keys")
        if (keysEnv != null && BackupCrypto.isEnvelope(keysEnv)) {
            val plain = BackupCrypto.decrypt(keysEnv, passForKeys)
                ?: return RestoreReport(false, mode.name, "", error = "口令错（或包被篡改）⇒ 解不开密钥段，✗ 不硬解、✗ 未改动任何数据")
            val o = runCatching { JSONObject(plain) }.getOrNull()
                ?: return RestoreReport(false, mode.name, "", error = "密钥段解出来不是 JSON ⇒ 包损坏")
            keyMap = LinkedHashMap<String, String>().apply { o.keys().forEach { k -> put(k, o.optString(k)) } }
        }

        // Validate native workspace payload before any metadata/settings are changed.
        val workspaceItems = try {
            val items = WorkspaceFileRestore.read(bytes, plan.options["workspaceFiles"] == true)
            if (items != null) {
                val workspaces = data.optJSONArray("workspaces") ?: error("工作区文件缺少工作区元数据")
                val ids = hashSetOf<Long>()
                for (i in 0 until workspaces.length()) {
                    val id = workspaces.getJSONObject(i).getLong("id")
                    require(id > 0 && ids.add(id)) { "工作区身份非法或重复" }
                }
                require(items.all { it.workspace in ids }) { "工作区文件引用未知工作区" }
            }
            items
        } catch (e: Exception) {
            return RestoreReport(false, mode.name, "", error = "工作区文件校验失败，未改动数据：${e.message}")
        }

        // ② 全量 ⇒ 先自动存「还原前快照」
        var snap = ""
        if (mode == Mode.FULL) {
            // ★★ r285 修：本机 key 选项开但没口令 ⇒ 退一步存**不含 key** 的快照（✗ 不因此整包失败）
            val baseOpts = Prefs.backupOptions()
            val s = exportNative(ctx, baseOpts, pass = if (keysEnv != null) passForKeys else "", tag = "pre-restore")
            snap = if (s.ok) s.file else runCatching {
                val s2 = exportNative(ctx, baseOpts.copy(keys = false), pass = "", tag = "pre-restore-nokey")
                if (s2.ok) "${s2.file}（★ 不含 key：本机未设自用口令）" else "（快照失败：${s2.error}）"
            }.getOrDefault("（快照失败：${s.error}）")
        }

        return try {
            val applied = mutableListOf<String>()
            var workspaceMap = emptyMap<Long, Long>()
            if (mode == Mode.FULL) {
                data.optJSONObject("settings")?.let { applySettings(ctx, it); applied += "设置" }
                // ★★ r210（乙-19）：用户档案（★ 全局一份）—— 全量：替换（含头像原图 `profile/avatar`）
                data.optJSONObject("profile")?.let {
                    val av = readEntry(bytes, "profile/avatar")
                    if (top.nephari.data.UserProfileStore.fromJson(ctx, it, av, replace = true)) applied += "用户档案"
                }
                data.optJSONArray("workspaces")?.let {
                    replaceWorkspaces(ctx, it)
                    workspaceMap = (0 until it.length()).associate { i ->
                        val id = it.getJSONObject(i).getLong("id")
                        id to id
                    }
                    applied += "工作区"
                }
                data.optJSONArray("personas")?.let { replacePersonas(ctx, it); applied += "人格" }
                data.optJSONArray("memories")?.let { replaceMemories(ctx, it); applied += "记忆" }
                data.optJSONArray("memoryAudit")?.let { replaceAudit(ctx, it) }
                val conversations = data.optJSONArray("conversations")
                val favorites = data.optJSONArray("favorites")
                if (conversations != null || favorites != null) {
                    val detached = replaceChatData(ctx, conversations, favorites)
                    if (conversations != null) applied += "会话"
                    if (favorites != null) applied += "收藏 ${favorites.length()}"
                    if (detached > 0) applied += "收藏 $detached 条仅保留摘录（备份无可靠消息引用，未关联）"
                }
                // ★★ r232（乙-43）：文件夹 + 收藏（★ 会话已入库 ⇒ 引用得上的）
                data.optJSONArray("convFolders")?.let { replaceFolders(ctx, it); applied += "文件夹 ${it.length()}" }
                // ★★ r234（乙-45 · A5）：技能库（全量替换）
                data.optJSONArray("skills")?.let { replaceSkills(ctx, it); applied += "技能 ${it.length()}" }
                // ★★ r236（乙-47）：MCP 服务器 —— 整体替换（★ token 由加密 keys 信封另行还原到保险柜）
                data.optJSONArray("mcpServers")?.let { top.nephari.data.McpRepo.replaceAll(it); applied += "MCP ${it.length()}" }
                // ★★ r237（乙-48 · A6）：世界书 —— 整体替换（★ 显式写回原 id 防漂移；条目随本走）
                data.optJSONObject("worldBooks")?.let {
                    top.nephari.data.WorldInfoRepo.replaceAll(it)
                    applied += "世界书 ${it.optJSONArray("books")?.length() ?: 0} 本"
                }
            } else {
                // ★ 合并/追加：只把备份里的人格/记忆加进来（重映射 id + 关系）
                // ★★ r210：用户档案是**全局单例** ⇒ 合并时**只在本地空档时填**（✗ 不覆盖用户现有档案）
                data.optJSONObject("profile")?.let {
                    val av = readEntry(bytes, "profile/avatar")
                    applied += if (top.nephari.data.UserProfileStore.fromJson(ctx, it, av, replace = false)) "用户档案+1"
                    else "用户档案（本地已有，未覆盖）"
                }
                val wsMap = data.optJSONArray("workspaces")?.let { mergeWorkspaces(ctx, it) } ?: emptyMap()
                workspaceMap = wsMap
                val pRes = data.optJSONArray("personas")?.let { mergePersonas(ctx, it, wsMap) }
                val pMap = pRes?.map ?: emptyMap()
                if (pRes != null && pRes.added > 0) applied += "人格+${pRes.added}"
                if (pRes != null && pRes.map.size > pRes.added) applied += "按名去重 ${pRes.map.size - pRes.added} 个"
                val m = data.optJSONArray("memories")?.let { mergeMemories(ctx, it, pMap) } ?: 0
                if (m > 0) applied += "记忆+$m"
                // ★ 如实报策略（✗ 不许把“全被去重”报成“已加 N”）——一次性合并靠名字/内容去重，重复跑就是它
                if ((pRes?.added ?: 0) == 0 && m == 0) applied += "无新增（按名/内容去重，✗ 不重复加）"
            }
            val workspaceResult = workspaceItems?.let { items ->
                val local = WorkspaceStore.list().associateBy { it.id }
                val targets = workspaceMap.mapNotNull { (old, new) ->
                    local[new]?.let { old to WorkspaceFileRestore.Target(new, it.rootDir) }
                }.toMap()
                WorkspaceFileRestore.restore(ctx.filesDir, items, targets).also { applied += it.summary }
            }
            // ③ 写 key（明文只在内存 → 本机 Keystore 重加密落盘）
            if (keyMap != null) {
                val n = SecretStore.importAll(keyMap)
                applied += "key $n 把（已升级为本机加密）"
            }
            // ④ 让当前人格缓存跟上
            runCatching { PersonaStore.setActive(Prefs.activePersona) }
            val status = if (workspaceResult?.complete == false) "部分还原" else "已还原"
            val msg = "$status（${if (mode == Mode.FULL) "全量" else "合并"}）：${applied.joinToString(" · ").ifBlank { "无" }}"
            Log.i(TAG, msg)
            if (workspaceResult?.complete == false) {
                RestoreReport(false, mode.name, msg, snap,
                    "部分还原（其他已应用内容未回滚）：${applied.joinToString(" · ")}；请保留原备份，未恢复文件需另行处理")
            } else RestoreReport(true, mode.name, msg, snap)
        } catch (e: Exception) {
            Log.e(TAG, "还原失败", e)
            RestoreReport(false, mode.name, "", snap, "还原失败：${e.message}")
        }
    }

    // ==================== 数据采集 ====================

    private fun countsOf(data: JSONObject): JSONObject = JSONObject().apply {
        put("settings", data.optJSONObject("settings")?.let { s -> s.keys().asSequence().sumOf { k -> s.optJSONObject(k)?.length() ?: 0 } } ?: 0)
        put("profile", if (top.nephari.data.UserProfileStore.jsonHasContent(data.optJSONObject("profile"))) 1 else 0)
        put("personas", data.optJSONArray("personas")?.length() ?: 0)
        put("workspaces", data.optJSONArray("workspaces")?.length() ?: 0)
        put("memories", data.optJSONArray("memories")?.length() ?: 0)
        put("memoryAudit", data.optJSONArray("memoryAudit")?.length() ?: 0)
        put("conversations", data.optJSONArray("conversations")?.length() ?: 0)
        // ★★ r232（乙-43）：文件夹 / 收藏
        put("convFolders", data.optJSONArray("convFolders")?.length() ?: 0)
        put("favorites", data.optJSONArray("favorites")?.length() ?: 0)
        // ★★ r234（乙-45 · A5）：技能
        put("skills", data.optJSONArray("skills")?.length() ?: 0)
        put("mcpServers", data.optJSONArray("mcpServers")?.length() ?: 0)
        // ★★ r237（乙-48 · A6）：世界书
        put("worldBooks", data.optJSONObject("worldBooks")?.optJSONArray("books")?.length() ?: 0)
        put("keys", data.optInt("keyCount", 0))
        put("keysReserved", data.optInt("reservedCount", 0))   // ★ r209：本机自用口令（✗ 不入包）
    }

    private fun manifestOf(root: JSONObject): String {
        val c = root.optJSONObject("counts") ?: JSONObject()
        val o = root.optJSONObject("options") ?: JSONObject()
        return "Nephari 备份包 schema=${root.optInt("schema", -1)} app=${root.optString("app")} " +
            "createdAt=${root.optLong("createdAt")}\n" +
            "内容：设置 ${c.optInt("settings")} 项｜用户档案 ${c.optInt("profile")}（1=有·0=空）｜人格 ${c.optInt("personas")}｜工作区 ${c.optInt("workspaces")}｜" +
            "记忆 ${c.optInt("memories")}（共享台账 ${c.optInt("memoryAudit")}）｜会话 ${c.optInt("conversations")}｜" +
            "收藏 ${c.optInt("favorites")}（文件夹 ${c.optInt("convFolders")}）｜" +
            "技能 ${c.optInt("skills")}｜" +
            "MCP ${c.optInt("mcpServers")}｜" +
            "世界书 ${c.optInt("worldBooks")} 本｜" +
            "key ${c.optInt("keys")}（另：本机自用口令 ${c.optInt("keysReserved")} 条，✗ 不入包）｜工作区文件=${o.optBoolean("workspaceFiles")}"
    }

    // ---------------- 设置（sp 类型化 dump/restore） ----------------

    private fun dumpSettings(ctx: Context): JSONObject {
        val out = JSONObject()
        SP_FILES.forEach { file ->
            val sp = ctx.getSharedPreferences(file, Context.MODE_PRIVATE)
            val o = JSONObject()
            sp.all.forEach { (k, v) ->
                val cell = JSONObject()
                when (v) {
                    is Boolean -> { cell.put("t", "b"); cell.put("v", v) }
                    is Int -> { cell.put("t", "i"); cell.put("v", v) }
                    is Long -> { cell.put("t", "l"); cell.put("v", v) }
                    is Float -> { cell.put("t", "f"); cell.put("v", v.toDouble()) }
                    is String -> { cell.put("t", "s"); cell.put("v", v) }
                    is Set<*> -> {
                        cell.put("t", "ss"); cell.put("v", JSONArray().apply { v.forEach { put(it.toString()) } })
                    }
                    else -> { cell.put("t", "s"); cell.put("v", v.toString()) }
                }
                o.put(k, cell)
            }
            out.put(file, o)
        }
        return out
    }

    private fun applySettings(ctx: Context, settings: JSONObject) {
        assertVersionGuard()
        SP_FILES.forEach { file ->
            val o = settings.optJSONObject(file) ?: return@forEach
            val sp = ctx.getSharedPreferences(file, Context.MODE_PRIVATE)
            val e = sp.edit().clear()
            o.keys().forEach { k ->
                val cell = o.optJSONObject(k) ?: return@forEach
                when (cell.optString("t")) {
                    "b" -> e.putBoolean(k, cell.optBoolean("v"))
                    "i" -> e.putInt(k, cell.optInt("v"))
                    "l" -> e.putLong(k, cell.optLong("v"))
                    "f" -> e.putFloat(k, cell.optDouble("v").toFloat())
                    "s" -> e.putString(k, cell.optString("v"))
                    "ss" -> e.putStringSet(k, cell.optJSONArray("v")?.let { a -> (0 until a.length()).map { a.optString(it) }.toSet() } ?: emptySet())
                }
            }
            e.commit()
        }
    }

    private fun assertVersionGuard() { /* 占位：将来 schema 变更时在此分派迁移，✗ 不许静默丢字段
        ★★ r232（乙-43）：收藏/文件夹是**加法式**扩包（新增 convFolders / favorites 两键，schema 仍 1）⇒、
        无需在此新增迁移分派：本版读旧包 取不到 ⇒ 默认空；老版读新包 忽略不认得的键。*/
    }

    // ---------------- 人格 / 工作区 / 记忆 / 会话 / 台账 ----------------

    private fun personasJson(ctx: Context): JSONArray {
        val a = JSONArray()
        PersonaStore.list().forEach { p ->
            a.put(JSONObject().apply {
                put("id", p.id); put("name", p.name); put("avatar", p.avatar)
                put("systemPrompt", p.systemPrompt); put("workspaceId", p.workspaceId)
                put("modelRef", p.modelRef); put("createdAt", p.createdAt)
                // ★★ r293（P1 · 技能目录版）：该人格启用的技能目录名（加法式 —— 老版忽略此键；老包没此键 ⇒ 空 = 默认关）
                put("enabledSkills", org.json.JSONArray(PersonaStore.enabledSkillDirs(p.id)))
            })
        }
        return a
    }

    private fun workspacesJson(ctx: Context): JSONArray {
        val a = JSONArray()
        WorkspaceStore.list().forEach { w ->
            a.put(JSONObject().apply {
                put("id", w.id); put("name", w.name); put("rootDir", w.rootDir)
                put("sandboxOn", w.sandboxOn); put("shared", w.shared); put("createdAt", w.createdAt)
                // ★★ r241（乙-52 · A11）：可写目录白名单（加法式 —— 老包没这键 ⇒ 取空走默认；旧版本忽略不认识的键）
                put("writeDirs", org.json.JSONArray(WorkspaceStore.explicitWriteDirs(w.id)))
            })
        }
        return a
    }

    private fun memoriesJson(ctx: Context): JSONArray {
        val a = JSONArray()
        val db = NephariDb(ctx).readableDatabase
        db.rawQuery(
            "SELECT id,content,source,tags,hits,importance,layer,archived,created_at,updated_at,owner,scope " +
                "FROM memories ORDER BY id ASC", null,
        ).use { r ->
            while (r.moveToNext()) {
                a.put(JSONObject().apply {
                    put("id", r.getLong(0)); put("content", r.getString(1)); put("source", r.getString(2))
                    put("tags", r.getString(3)); put("hits", r.getInt(4)); put("importance", r.getDouble(5))
                    put("layer", r.getString(6)); put("archived", r.getInt(7) == 1)
                    put("createdAt", r.getLong(8)); put("updatedAt", r.getLong(9))
                    put("owner", r.getLong(10)); put("scope", r.getString(11))   // ★ 共享关系必带
                })
            }
        }
        return a
    }

    private fun auditJson(ctx: Context): JSONArray {
        val a = JSONArray()
        val db = NephariDb(ctx).readableDatabase
        runCatching {
            db.rawQuery("SELECT id,at,actor,action,mem_id,targets,note FROM memory_audit ORDER BY id ASC", null).use { r ->
                while (r.moveToNext()) {
                    a.put(JSONObject().apply {
                        put("id", r.getLong(0)); put("at", r.getLong(1)); put("actor", r.getLong(2))
                        put("action", r.getString(3)); put("memId", r.getLong(4))
                        put("targets", r.getString(5)); put("note", r.getString(6))
                    })
                }
            }
        }
        return a
    }

    private fun conversationsJson(ctx: Context): JSONArray {
        val a = JSONArray()
        val db = NephariDb(ctx).readableDatabase
        // ★★ r232（乙-43）：带出 pinned/archived/folder_id（会话级组织随包走）
        // ★★ r274（P2 · 标未读）：带出 unread（加法式 —— 老包没这键 ⇒ 取默认 false，✗ 不报错）
        db.rawQuery("SELECT id,title,persona_id,created_at,updated_at,pinned,archived,folder_id,unread FROM conversations ORDER BY id ASC", null).use { r ->
            while (r.moveToNext()) {
                val cid = r.getLong(0)
                a.put(JSONObject().apply {
                    put("id", cid); put("title", r.getString(1)); put("personaId", r.getLong(2))
                    put("createdAt", r.getLong(3)); put("updatedAt", r.getLong(4))
                    put("pinned", r.getInt(5) == 1); put("archived", r.getInt(6) == 1); put("folderId", r.getLong(7))
                    put("unread", r.getInt(8) == 1)
                    put("messages", messagesJson(ctx, cid))
                    put("activeBranches", JSONArray().apply {
                        db.rawQuery("SELECT user_mid,branch FROM branch_active WHERE conv_id=?", arrayOf(cid.toString())).use { b ->
                            while (b.moveToNext()) put(JSONObject().put("userMid", b.getLong(0)).put("branch", b.getInt(1)))
                        }
                    })
                })
            }
        }
        return a
    }

    /** ★★ r232（乙-43）：文件夹表 → JSON（id 保留 ⇒ 会话的 folderId 引用得上） */
    private fun foldersJson(ctx: Context): JSONArray {
        val a = JSONArray()
        val db = NephariDb(ctx).readableDatabase
        db.rawQuery("SELECT id,name,sort_index,created_at FROM conv_folders ORDER BY id ASC", null).use { r ->
            while (r.moveToNext()) {
                a.put(JSONObject().apply {
                    put("id", r.getLong(0)); put("name", r.getString(1) ?: "")
                    put("sortIndex", r.getInt(2)); put("createdAt", r.getLong(3))
                })
            }
        }
        return a
    }

    /** ★★ r232（乙-43）：收藏表 → JSON（含快照：convId/msgId/seq/role/excerpt） */
    private fun favoritesJson(ctx: Context): JSONArray {
        val a = JSONArray()
        val db = NephariDb(ctx).readableDatabase
        db.rawQuery("SELECT conv_id,msg_id,seq,role,excerpt,created_at FROM favorites ORDER BY id ASC", null).use { r ->
            while (r.moveToNext()) {
                a.put(JSONObject().apply {
                    put("convId", r.getLong(0)); put("msgId", r.getLong(1)); put("seq", r.getLong(2))
                    put("role", r.getString(3) ?: ""); put("excerpt", r.getString(4) ?: ""); put("createdAt", r.getLong(5))
                })
            }
        }
        return a
    }

    /** ★★ r234（乙-45 · A5）：技能库表 → JSON（名称/图标/描述/正文/附加参数/排序位） */
    private fun skillsJson(ctx: Context): JSONArray {
        val a = JSONArray()
        val db = NephariDb(ctx).readableDatabase
        db.rawQuery(
            "SELECT id,name,icon,description,body,extra,sort_index,created_at,updated_at,dir_name FROM skills ORDER BY sort_index ASC, id ASC",
            null,
        ).use { r ->
            while (r.moveToNext()) {
                a.put(JSONObject().apply {
                    put("id", r.getLong(0)); put("name", r.getString(1) ?: "")
                    put("icon", r.getString(2) ?: ""); put("description", r.getString(3) ?: "")
                    put("body", r.getString(4) ?: ""); put("extra", r.getString(5) ?: "")
                    put("sortIndex", r.getInt(6)); put("createdAt", r.getLong(7)); put("updatedAt", r.getLong(8))
                    // ★★ r293（P1 · 技能目录版）：目录名（加法式 —— 老版忽略此键；老包没此键 ⇒ 空 ⇒ 还原时就地物化）
                    put("dirName", r.getString(9) ?: "")
                })
            }
        }
        return a
    }

    private fun messagesJson(ctx: Context, convId: Long): JSONArray {
        val a = JSONArray()
        val db = NephariDb(ctx).readableDatabase
        db.rawQuery(
            "SELECT seq,role,content,cmd,tool_calls,tool_call_id,tool_name,status,created_at,id,parent_id,branch FROM messages WHERE conv_id=? ORDER BY seq ASC",
            arrayOf(convId.toString()),
        ).use { r ->
            while (r.moveToNext()) {
                a.put(JSONObject().apply {
                    put("seq", r.getLong(0)); put("role", r.getString(1)); put("content", r.getString(2))
                    put("cmd", r.getString(3)); put("toolCalls", r.getString(4)); put("toolCallId", r.getString(5))
                    put("toolName", r.getString(6)); put("status", r.getString(7)); put("createdAt", r.getLong(8))
                    put("id", r.getLong(9)); put("parentId", r.getLong(10)); put("branch", r.getInt(11))
                })
            }
        }
        return a
    }

    // ---------------- 还原写库 ----------------

    /** ★★ r232（乙-43）：文件夹替换（FULL 还原）—— id 保留（会话的 folder_id 引用得上） */
    private fun replaceFolders(ctx: Context, arr: JSONArray) {
        val db = NephariDb(ctx).writableDatabase
        db.beginTransaction()
        try {
            db.delete("conv_folders", null, null)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                db.execSQL(
                    "INSERT INTO conv_folders(id,name,sort_index,created_at) VALUES(?,?,?,?)",
                    arrayOf<Any?>(o.optLong("id"), o.optString("name"), o.optInt("sortIndex"), o.optLong("createdAt")),
                )
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** ★★ r232（乙-43）：收藏替换（FULL 还原） */
    private fun replaceFavorites(db: android.database.sqlite.SQLiteDatabase, arr: JSONArray, refs: MessageReferenceMap): Int {
        var detached = 0
        db.beginTransaction()
        try {
            db.delete("favorites", null, null)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val mapped = refs.favorite(o.optLong("convId"), o.optLong("msgId"), o.optLong("seq"), o.optString("role"))
                if (mapped == null) detached++
                db.execSQL(
                    "INSERT OR REPLACE INTO favorites(conv_id,msg_id,seq,role,excerpt,created_at) VALUES(?,?,?,?,?,?)",
                    arrayOf<Any?>(o.optLong("convId"), mapped ?: refs.detachedId(i), o.optLong("seq"),
                        o.optString("role"), o.optString("excerpt"), o.optLong("createdAt")),
                )
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return detached
    }

    /** ★★ r234（乙-45 · A5）技能库替换（FULL 还原）—— id 保留；★★ r293：目录（磁盘）也一并同步 */
    private fun replaceSkills(ctx: Context, arr: JSONArray) {
        val db = NephariDb(ctx).writableDatabase
        db.beginTransaction()
        try {
            db.delete("skills", null, null)
            // ★★ r293：FULL 还原 ⇒ 先清空技能目录（避免残留旧目录 → 收编成重复技能）
            runCatching { top.nephari.data.SkillFs.skillDirs(ctx).forEach { top.nephari.data.SkillFs.deleteSkillDir(ctx, it) } }
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                var dirName = o.optString("dirName", "")
                val nm = o.optString("name").ifBlank { "技能" }
                val md = top.nephari.data.SkillFs.compose(nm, o.optString("description"), o.optString("body"))
                if (dirName.isBlank()) {
                    // ★ 老包没带 dirName ⇒ 就地物化一份「只有正文」的 SKILL.md
                    val dn = top.nephari.data.SkillFs.uniqueDirName(ctx, nm)
                    if (top.nephari.data.SkillFs.writeSkill(ctx, dn, mapOf(top.nephari.data.SkillFs.SKILL_MD to md.toByteArray()))) dirName = dn
                } else {
                    runCatching { top.nephari.data.SkillFs.writeSkill(ctx, dirName, mapOf(top.nephari.data.SkillFs.SKILL_MD to md.toByteArray())) }
                }
                db.execSQL(
                    "INSERT INTO skills(id,name,icon,description,body,extra,sort_index,created_at,updated_at,dir_name) VALUES(?,?,?,?,?,?,?,?,?,?)",
                    arrayOf<Any?>(
                        o.optLong("id"), o.optString("name"), o.optString("icon"), o.optString("description"),
                        o.optString("body"), o.optString("extra"), o.optInt("sortIndex"),
                        o.optLong("createdAt"), o.optLong("updatedAt"), dirName,
                    ),
                )
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private fun replaceWorkspaces(ctx: Context, arr: JSONArray) {
        val db = NephariDb(ctx).writableDatabase
        db.beginTransaction()
        try {
            db.delete("workspaces", null, null)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                db.execSQL(
                    "INSERT INTO workspaces(id,name,root_dir,sandbox_on,shared,created_at,write_dirs) VALUES(?,?,?,?,?,?,?)",
                    arrayOf<Any?>(o.optLong("id"), o.optString("name"),
                        WorkspaceFileRestore.fullRoot(ctx.filesDir, o.optString("rootDir"), o.optLong("id")),
                        if (o.optBoolean("sandboxOn", true)) 1 else 0, if (o.optBoolean("shared")) 1 else 0, o.optLong("createdAt"),
                        runCatching { o.optJSONArray("writeDirs")?.toString() ?: "" }.getOrDefault("")),
                )
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private fun replacePersonas(ctx: Context, arr: JSONArray) {
        val db = NephariDb(ctx).writableDatabase
        db.beginTransaction()
        try {
            db.delete("personas", null, null)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                db.execSQL(
                    "INSERT INTO personas(id,name,avatar,system_prompt,workspace_id,model_ref,created_at,enabled_skills) VALUES(?,?,?,?,?,?,?,?)",
                    arrayOf<Any?>(o.optLong("id"), o.optString("name"), o.optString("avatar"), o.optString("systemPrompt"),
                        o.optLong("workspaceId"), o.optString("modelRef"), o.optLong("createdAt"),
                        o.optJSONArray("enabledSkills")?.toString() ?: ""),
                )
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private fun replaceMemories(ctx: Context, arr: JSONArray) {
        val db = NephariDb(ctx).writableDatabase
        db.beginTransaction()
        try {
            db.delete("memories", null, null)
            for (i in 0 until arr.length()) insertMemory(db, arr.optJSONObject(i) ?: continue, idOverride = -1L, ownerOverride = -1L)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private fun replaceAudit(ctx: Context, arr: JSONArray) {
        val db = NephariDb(ctx).writableDatabase
        db.beginTransaction()
        try {
            db.delete("memory_audit", null, null)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                db.execSQL(
                    "INSERT INTO memory_audit(id,at,actor,action,mem_id,targets,note) VALUES(?,?,?,?,?,?,?)",
                    arrayOf<Any?>(o.optLong("id"), o.optLong("at"), o.optLong("actor"), o.optString("action"),
                        o.optLong("memId"), o.optString("targets"), o.optString("note")),
                )
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    /** Messages, their references and favorites commit together; MERGE never calls this. */
    private fun replaceChatData(ctx: Context, conversations: JSONArray?, favorites: JSONArray?): Int {
        val db = NephariDb(ctx).writableDatabase
        val refs = MessageReferenceMap()
        var detached = 0
        db.beginTransaction()
        try {
            if (conversations != null) {
                replaceConversations(db, conversations, refs)
                // A partial package without favorites must not leave local references pointing
                // at newly allocated message identities. Preserve those snapshots, detached.
                if (favorites == null) {
                    val snapshots = JSONArray()
                    db.rawQuery("SELECT conv_id,msg_id,seq,role,excerpt,created_at FROM favorites ORDER BY id", null).use { r ->
                        while (r.moveToNext()) snapshots.put(JSONObject().apply {
                            put("convId", r.getLong(0)); put("msgId", r.getLong(1)); put("seq", r.getLong(2))
                            put("role", r.getString(3)); put("excerpt", r.getString(4)); put("createdAt", r.getLong(5))
                        })
                    }
                    detached = replaceFavorites(db, snapshots, MessageReferenceMap())
                }
            }
            if (favorites != null) detached = replaceFavorites(db, favorites, refs)
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return detached
    }

    private fun replaceConversations(db: android.database.sqlite.SQLiteDatabase, arr: JSONArray, refs: MessageReferenceMap) {
        db.beginTransaction()
        try {
            db.delete("branch_active", null, null)
            db.delete("messages", null, null)
            db.delete("conversations", null, null)
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val cid = o.optLong("id")
                // ★★ r232（乙-43）：写回 pinned/archived/folder_id（老包没这三键 ⇒ 取默认 0/false，✗ 不报错）
                // ★★ r274（P2 · 标未读）：写回 unread（老包没这键 ⇒ 默认已读）
                db.execSQL(
                    "INSERT INTO conversations(id,title,persona_id,created_at,updated_at,pinned,archived,folder_id,unread) VALUES(?,?,?,?,?,?,?,?,?)",
                    arrayOf<Any?>(cid, o.optString("title"), o.optLong("personaId"), o.optLong("createdAt"), o.optLong("updatedAt"),
                        if (o.optBoolean("pinned")) 1 else 0, if (o.optBoolean("archived")) 1 else 0, o.optLong("folderId"),
                        if (o.optBoolean("unread")) 1 else 0),
                )
                val msgs = o.optJSONArray("messages") ?: continue
                for (j in 0 until msgs.length()) {
                    val m = msgs.optJSONObject(j) ?: continue
                    db.execSQL(
                        "INSERT INTO messages(conv_id,seq,role,content,cmd,tool_calls,tool_call_id,tool_name,status,created_at) VALUES(?,?,?,?,?,?,?,?,?,?)",
                        arrayOf<Any?>(cid, m.optLong("seq"), m.optString("role"), m.optString("content"),
                            m.optString("cmd").ifBlank { null }, m.optString("toolCalls").ifBlank { null },
                            m.optString("toolCallId").ifBlank { null }, m.optString("toolName").ifBlank { null },
                            m.optString("status").ifBlank { null }, m.optLong("createdAt")),
                    )
                    val newId = db.rawQuery("SELECT last_insert_rowid()", null).use { r -> r.moveToFirst(); r.getLong(0) }
                    refs.record(cid, m.optLong("id"), newId, m.optLong("seq"), m.optString("role"))
                }
            }
            // Second pass: parents may follow their children in a package. Never reuse
            // a source id or infer a parent from a seq shared by another conversation.
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val cid = o.optLong("id")
                val msgs = o.optJSONArray("messages") ?: continue
                for (j in 0 until msgs.length()) {
                    val m = msgs.optJSONObject(j) ?: continue
                    val id = refs.message(cid, m.optLong("id")) ?: continue
                    val parent = refs.message(cid, m.optLong("parentId")) ?: 0L
                    db.execSQL("UPDATE messages SET parent_id=?,branch=? WHERE id=? AND conv_id=?",
                        arrayOf<Any?>(parent, if (parent > 0) m.optInt("branch") else 0, id, cid))
                }
                val branches = o.optJSONArray("activeBranches") ?: continue
                for (j in 0 until branches.length()) {
                    val b = branches.optJSONObject(j) ?: continue
                    val parent = refs.message(cid, b.optLong("userMid")) ?: continue
                    db.execSQL("INSERT OR REPLACE INTO branch_active(conv_id,user_mid,branch,updated_at) VALUES(?,?,?,?)",
                        arrayOf<Any?>(cid, parent, b.optInt("branch"), System.currentTimeMillis()))
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
    }

    private fun insertMemory(db: android.database.sqlite.SQLiteDatabase, o: JSONObject, idOverride: Long, ownerOverride: Long) {
        val id = if (idOverride > 0) idOverride else o.optLong("id")
        val owner = if (ownerOverride >= 0) ownerOverride else o.optLong("owner")
        db.execSQL(
            "INSERT INTO memories(id,content,source,tags,hits,importance,layer,archived,created_at,updated_at,owner,scope) VALUES(?,?,?,?,?,?,?,?,?,?,?,?)",
            arrayOf<Any?>(id, o.optString("content"), o.optString("source", "model"), o.optString("tags"),
                o.optInt("hits"), o.optDouble("importance", 0.5), o.optString("layer", "external"),
                if (o.optBoolean("archived")) 1 else 0, o.optLong("createdAt"), o.optLong("updatedAt"),
                owner, top.nephari.memory.MemoryStore.normalizeScope(o.optString("scope"))),
        )
    }

    // ---------------- 合并（追加） ----------------

    private fun mergeWorkspaces(ctx: Context, arr: JSONArray): Map<Long, Long> {
        val map = mutableMapOf<Long, Long>()
        val existing = WorkspaceStore.list().associateBy { it.name }
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val oldId = o.optLong("id")
            val name = o.optString("name")
            val hit = existing[name]
            if (hit != null) { map[oldId] = hit.id; continue }
            val newId = WorkspaceStore.create(name, o.optBoolean("sandboxOn", true), ctx)
            if (o.optBoolean("shared")) WorkspaceStore.setShared(newId, true)
            // ★★ r241：可写目录白名单随合并走（加法式；老包无此键 ⇒ 不设）
            runCatching {
                val wd = o.optJSONArray("writeDirs")
                if (wd != null && wd.length() > 0) {
                    WorkspaceStore.setWriteDirs(newId, (0 until wd.length()).map { wd.optString(it) })
                }
            }
            map[oldId] = newId
        }
        return map
    }

    private data class PersonaMerge(val map: Map<Long, Long>, val added: Int)

    /**
     * ★ 合并人格：**按名字去重**。
     *  · 包里某人格名字**已在目标机** ⇒ **只建立 id 映射**（老号→本机号），✗ 不建新的、✗ 不覆盖提示词；
     *    ★ 关键：**也把它记进映射** —— 否则它的记忆 owner / 共享关系会变成孤儿（owner=0 ⇒ 谁都看不见）。
     *  · 名字不存在 ⇒ 新建（`added++`），并把新 id 记进映射。
     * @return map = 老 id→本机 id；added = **真新建**的个数（✗ 不含被去重跳过的）
     */
    private fun mergePersonas(ctx: Context, arr: JSONArray, wsMap: Map<Long, Long>): PersonaMerge {
        val map = mutableMapOf<Long, Long>()
        var added = 0
        val db = NephariDb(ctx).writableDatabase
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val oldId = o.optLong("id")
            val name = o.optString("name").trim()
            val hit = if (name.isNotBlank()) PersonaStore.byName(name) else null
            if (hit != null) { map[oldId] = hit.id; continue }
            val newWs = wsMap[o.optLong("workspaceId")] ?: WorkspaceStore.create("${name.ifBlank { "人格" }}的工作区", true, ctx)
            db.execSQL(
                "INSERT INTO personas(name,avatar,system_prompt,workspace_id,model_ref,created_at,enabled_skills) VALUES(?,?,?,?,?,?,?)",
                arrayOf<Any?>(name.ifBlank { "人格" }, o.optString("avatar"), o.optString("systemPrompt"),
                    newWs, o.optString("modelRef"), o.optLong("createdAt", System.currentTimeMillis()),
                    ""),
            )
            val newId = PersonaStore.list().maxByOrNull { it.id }?.id ?: -1L
            map[oldId] = newId; added++
        }
        return PersonaMerge(map, added)
    }

    private fun mergeMemories(ctx: Context, arr: JSONArray, personaMap: Map<Long, Long>): Int {
        val db = NephariDb(ctx).writableDatabase
        val have = top.nephari.memory.MemoryStore.listAll(5000, includeArchived = true).map { it.content.trim() }.toHashSet()
        var n = 0
        db.beginTransaction()
        try {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val content = o.optString("content")
                if (content.isBlank() || !have.add(content.trim())) continue     // 去重
                val newOwner = personaMap[o.optLong("owner")] ?: 0L
                val scope = remapScope(o.optString("scope"), personaMap)
                db.execSQL(
                    "INSERT INTO memories(content,source,tags,hits,importance,layer,archived,created_at,updated_at,owner,scope) VALUES(?,?,?,?,?,?,?,?,?,?,?)",
                    arrayOf<Any?>(content, o.optString("source", "model"), o.optString("tags"), o.optInt("hits"),
                        o.optDouble("importance", 0.5), o.optString("layer", "external"),
                        if (o.optBoolean("archived")) 1 else 0, o.optLong("createdAt"), System.currentTimeMillis(), newOwner, scope),
                )
                n++
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        return n
    }

    private fun remapScope(scope: String, map: Map<Long, Long>): String {
        val s = top.nephari.memory.MemoryStore.normalizeScope(scope)
        if (!s.startsWith("share:")) return s
        val ids = s.removePrefix("share:").split(',').mapNotNull { it.trim().toLongOrNull() }.mapNotNull { map[it] }
        return if (ids.isEmpty()) "private" else "share:" + ids.joinToString(",")
    }

    // ==================== 酒馆卡 ====================

    data class CardExport(val ok: Boolean, val file: String, val bytes: Long, val error: String = "", val selfCheck: String = "")

    /** 导出一个人格 → PNG 卡 / JSON 卡 */
    fun exportCard(ctx: Context, personaId: Long, asPng: Boolean): CardExport =
        exportCardNamed(ctx, personaId, asPng, null)

    /** 自检用：固定命名（`测试卡.png` / `测试卡.json`，供 cleanup 认） */
    fun exportTestCard(ctx: Context, personaId: Long, asPng: Boolean): CardExport =
        exportCardNamed(ctx, personaId, asPng, "测试卡")

    private fun exportCardNamed(ctx: Context, personaId: Long, asPng: Boolean, nameBase: String?): CardExport {
        val p = PersonaStore.byId(personaId) ?: return CardExport(false, "", 0, "人格 #$personaId 不存在")
        val rp = top.nephari.data.RpCard.fromPersona(p)
        val json = TavernCard.buildCardJson(
            name = p.name,
            prompt = PersonaStore.promptFor(p),
            firstMes = rp?.firstMes.orEmpty(),
            mesExample = rp?.mesExample.orEmpty(),
            postHistory = rp?.postHistory.orEmpty(),
            alternates = rp?.alternateGreetings.orEmpty(),
            characterBook = rp?.characterBook,
        )
        return try {
            if (asPng) {
                val base = avatarPng(p.avatar)
                val bytes = TavernCard.writePngCard(json, base)
                val name = (nameBase ?: safeName(p.name)) + ".png"
                val w = writeOut(ctx, name, bytes)
                val check = selfCheckPng(bytes)
                if (!w.ok) CardExport(false, "", 0, w.error) else CardExport(true, name, bytes.size.toLong(), selfCheck = check)
            } else {
                val bytes = json.toByteArray(Charsets.UTF_8)
                val name = (nameBase ?: safeName(p.name)) + ".json"
                val w = writeOut(ctx, name, bytes)
                val check = selfCheckJson(json)
                if (!w.ok) CardExport(false, "", 0, w.error) else CardExport(true, name, bytes.size.toLong(), selfCheck = check)
            }
        } catch (e: Exception) {
            CardExport(false, "", 0, "导出卡失败：${e.message}")
        }
    }

    /** 卡格式自检：PNG 必带 `tEXt`/`chara`；JSON 必有 `spec` */
    fun selfCheckPng(bytes: ByteArray): String {
        val hasText = findAscii(bytes, "tEXt") >= 0
        val hasChara = findAscii(bytes, "chara") >= 0
        val back = TavernCard.readPngCard(bytes)
        val round = if (back != null) "回读✓(${TavernCard.parseCardJson(back)?.name ?: "?"})" else "回读✗"
        return "PNG 自检：tEXt=${hasText} ｜ keyword chara=${hasChara} ｜ $round"
    }

    fun selfCheckJson(json: String): String {
        val hasSpec = json.contains("\"spec\"")
        val spec = runCatching { JSONObject(json).optString("spec") }.getOrDefault("")
        val round = TavernCard.parseCardJson(json)
        return "JSON 自检：spec 字段=${hasSpec}（$spec）｜ 回读=${round?.name ?: "✗"}"
    }

    /** 导入一张卡（PNG 或 JSON 字节） → 新建人格 */
    fun importCard(ctx: Context, bytes: ByteArray, fileName: String): CardExport {
        val isPng = bytes.size > 8 && (bytes[0] == 0x89.toByte() && bytes[1] == 0x50.toByte())
        val json = if (isPng) TavernCard.readPngCard(bytes)
        else String(bytes, Charsets.UTF_8)
        if (json == null) return CardExport(false, "", 0, "这张 PNG 里没找到卡（tEXt/chara）")
        val card = TavernCard.parseCardJson(json) ?: return CardExport(false, "", 0, "卡 JSON 读不了（缺 data/name）")
        // 头像：PNG 卡就把整张图存成这个人格的头像
        var avatarPath = ""
        if (isPng) {
            val dir = File(ctx.filesDir, "avatars").apply { mkdirs() }
            val f = File(dir, safeName(card.name) + "-" + System.currentTimeMillis() + ".png")
            runCatching { f.writeBytes(bytes); avatarPath = f.absolutePath }
        }
        val rp = top.nephari.data.RpCard(
            spec = card.spec,
            firstMes = card.firstMes,
            alternateGreetings = card.alternateGreetings,
            mesExample = card.mesExample,
            postHistory = card.postHistory,
            characterBook = card.characterBook,
        )
        val extras = top.nephari.data.RpCard.mergeExtras("", rp)
        val id = PersonaStore.createCard(card.name, card.prompt, extras, avatarPath)
        val p = PersonaStore.byId(id)
        val bits = buildList {
            add("提示词 ${card.prompt.length} 字")
            if (rp.firstMes.isNotBlank()) add("开场白 ${rp.firstMes.length} 字")
            if (rp.alternateGreetings.isNotEmpty()) add("备选开场 ${rp.alternateGreetings.size} 条")
            if (rp.mesExample.isNotBlank()) add("对话示例 ${rp.mesExample.length} 字")
            if (rp.postHistory.isNotBlank()) add("后置指令 ${rp.postHistory.length} 字")
            if (!rp.characterBook.isNullOrBlank()) add("卡内世界书（保真存着）")
        }
        return CardExport(
            true, fileName, bytes.size.toLong(),
            selfCheck = "已生成人格 #$id ${p?.name}（${bits.joinToString(" · ")} · spec=${card.spec} · 头像=${if (avatarPath.isBlank()) "无" else "有"}）",
        )
    }

    private fun avatarPng(path: String): ByteArray? {
        if (path.isBlank()) return null
        return runCatching { File(path).takeIf { it.isFile }?.readBytes() }.getOrNull()
    }

    private fun safeName(s: String) = s.trim().replace(Regex("[^\\w\\u4e00-\\u9fa5-]"), "_").ifBlank { "persona" }.take(40)

    private fun findAscii(b: ByteArray, needle: String): Int {
        val n = needle.toByteArray(Charsets.US_ASCII)
        outer@ for (i in 0..b.size - n.size) {
            for (j in n.indices) if (b[i + j] != n[j]) continue@outer
            return i
        }
        return -1
    }

    // ==================== 读包 ====================

    /** ★★ r210：从 zip 里取一条 entry 的字节（头像原图 `profile/avatar` 用） */
    private fun readEntry(bytes: ByteArray, name: String): ByteArray? = runCatching {
        ZipInputStream(bytes.inputStream()).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                if (e.name == name) return zin.readBytes()
                e = zin.nextEntry
            }
        }
        null
    }.getOrNull()

    private fun readRoot(bytes: ByteArray): JSONObject? {
        // ① 先当 zip 找 data.json
        runCatching {
            ZipInputStream(bytes.inputStream()).use { zin ->
                var e = zin.nextEntry
                while (e != null) {
                    if (e.name == "data.json") return JSONObject(zin.readBytes().toString(Charsets.UTF_8))
                    e = zin.nextEntry
                }
            }
        }
        // ② 也接受裸 JSON（旧/手改包）
        return runCatching { JSONObject(String(bytes, Charsets.UTF_8)) }.getOrNull()
    }

    /** 从文件/uri 读字节（还原入口；SAF 或本机文件都走这） */
    fun readBytes(ctx: Context, uri: Uri): ByteArray? = runCatching {
        ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
    }.getOrNull()
}
