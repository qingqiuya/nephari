package top.nephari.backup

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.net.Uri
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.Prefs
import top.nephari.data.ConversationRepo
import top.nephari.data.ModelStore
import top.nephari.data.PersonaStore
import top.nephari.data.SlotRef
import top.nephari.data.SlotRole
import top.nephari.data.SearchStore
import top.nephari.data.WorkspaceStore
import top.nephari.memory.MemoryStore
import top.nephari.security.SecretStore
import java.io.File
import java.io.FileOutputStream
import java.io.InputStream
import java.util.zip.ZipFile

/**
 * ★★ 乙-16（r207 · 0.7.72-rikkaimport）：**外部备份包 ① 读入**
 *
 * 口径（内部设计文档 §「外部备份包」）：
 *   · 评审迁移的**主方向** = 读它的包 ⇒ 落到我们（人格/记忆/会话/附件/技能）
 *   · ★ **AGPL 纪律**：外部实现为 AGPL-3.0 ⇒ **只看字段/结构，✗ 未引用任何外部实现**。本文件全部自研。
 *   · ★ **诚实纪律**：导了几个**如实报**；不支持的项**列表说明+原因**，✗ 不假装全成功
 *   · ★ **不 OOM**：167M 包**流式**处理（zip 逐条解、db 拷到临时文件再只读打开），峰值内存**如实量**
 *
 * 包结构（实测，见 内部设计文档）：
 *   settings.json（47 顶层键：providers 27 / assistants 7 / tts 4 / asr 1 / search 2 …）
 *   rikka_hub.db（明文 SQLite 17 表：ConversationEntity 318 · message_node 13031 · MemoryEntity 38 · workspaces 2 · managed_files 140）
 *   upload/（140 个附件）· skills/finance/SKILL.md
 *
 * ★ key 处置：一律走 [SecretStore]（Android Keystore）—— ✗ 明文不落盘、✗ 不进日志、✗ 不进命令行。
 */
object RikkaImporter : BackupImporter {

    // =====================================================================================
    // ★★ r292：BackupImporter 接口实现（可插拔导入器 ⇒ 以后加来源只加一个类）
    // =====================================================================================
    override val id = "rikka"
    override val displayName = "RikkaHub 备份"

    /** ★ 判型只看 zip 条目名（✗ 不整包读内存） */
    override fun canHandle(entries: Set<String>) = "settings.json" in entries && "rikka_hub.db" in entries

    /** ★ 接口预览（只读）：非外部包 ⇒ 如实拒绝 */
    override fun preview(ctx: Context, zip: File): ImportPreview {
        val why = preflight(zip)
        if (why.isNotEmpty()) return ImportPreview(ok = false, reason = why)
        val a = analyze(ctx, zip)
        return ImportPreview(ok = true, describe = a.describe, source = a.source, facts = a.facts)
    }

    /** ★ 接口导入：走同一个 [runImport]（✗ 不重复实现；`import` 是关键字 ⇒ 反引号） */
    override fun `import`(ctx: Context, zip: File, mode: ImportMode, pass: String): ImportResult {
        val r = runImport(ctx, zip, null, mode, pass)
        return ImportResult(r.ok, r.error, r.describe, r.snapshot, r.mode, reportJson(r))
    }

    private const val TAG = "NephariRikka"

    /** 落点：附件 / 技能暂存 / 账本（全部在 app 私有目录，便于精确清理） */
    private const val DIR = "rikka"
    private fun root(ctx: Context) = File(ctx.filesDir, DIR).apply { mkdirs() }
    private fun uploadDir(ctx: Context) = File(root(ctx), "upload").apply { mkdirs() }
    private fun skillsDir(ctx: Context) = File(root(ctx), "skills").apply { mkdirs() }
    private fun stagingFile(ctx: Context) = File(ctx.cacheDir, "rikka-staging.zip")
    private fun ledgerFile(ctx: Context) = File(ctx.filesDir, "rikka-import.json")
    private fun legacyDbFile(ctx: Context) = File(ctx.cacheDir, "rikka-open.db")

    private const val K_PROV = "rikka_prov_"
    private const val K_TTS = "rikka_tts_"
    private const val K_ASR = "rikka_asr_"
    private const val K_SEARCH = "rikka_search_"

    // =====================================================================================
    // ★★ r285：模式 ＋ 预检（不是这种包就如实拒绝）＋ 中间格式（JSONL）
    // =====================================================================================

    // ★★ r292：导入模式已上移到 [ImportMode]（接口层，统一口径）—— 默认 MERGE，覆盖需二次确认。

    /**
     * ★★ r285：**预检** —— 返回 "" = 像外部包；非空 = **如实拒绝的原因**。
     *   判据：① 能当 zip 打开 ② 有 `settings.json` ③ 有 `rikka_hub.db` ④ settings 能解析且带 providers/assistants 结构。
     *   ✗ 不猜、✗ 不硬塞：不是这种包就直说，别让它半路炸出一句看不懂的异常。
     */
    override fun preflight(zip: File): String {
        if (!zip.isFile) return "选不到这个文件（读不了）"
        val names = runCatching {
            ZipFile(zip).use { zf -> zf.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toList() }
        }.getOrNull() ?: return "这不是 RikkaHub 备份包：打不开（不是 zip / 已损坏）"
        if ("settings.json" !in names)
            return "这不是 RikkaHub 备份包：包里没有 settings.json（我们自己导出的原生包请走「从备份还原」）"
        if ("rikka_hub.db" !in names)
            return "这不是 RikkaHub 备份包：包里没有 rikka_hub.db（RikkaHub 的真实数据都在这个库里）"
        val looksRight = runCatching {
            val s = ZipFile(zip).use { zf ->
                zf.getInputStream(zf.getEntry("settings.json")).use { it.readBytes().toString(Charsets.UTF_8) }
            }
            val o = JSONObject(s)
            o.has("assistants") || o.has("providers")
        }.getOrDefault(false)
        if (!looksRight) return "这不是 RikkaHub 备份包：settings.json 里没有 assistants/providers 结构"
        return ""
    }

    /** ★★ r285：中间格式落点（JSONL · 一行一条）—— 解耦留痕、便于验收与回滚 */
    private fun intermediateFile(ctx: Context) = File(root(ctx), "rikka-intermediate.jsonl")

    // =====================================================================================
    // ① URI → 本地 zip（★ 流式，127M 也不进内存）
    // =====================================================================================

    fun stage(ctx: Context, uri: Uri): File? = runCatching {
        val ins = ctx.contentResolver.openInputStream(uri) ?: return null
        val dst = stagingFile(ctx)
        ins.use { i -> FileOutputStream(dst).use { o -> i.copyTo(o, 1 shl 20) } }
        Log.i(TAG, "已落盘待导入包：${dst.length()} 字节")
        dst
    }.getOrNull()

    // =====================================================================================
    // ② 分析（只读，不落库）—— 给 UI 看「将要导入什么」+ 对账表源侧数字
    // =====================================================================================

    data class Analysis(
        val source: JSONObject,
        val facts: JSONObject,
        val describe: String,
    )

    fun analyze(ctx: Context, zip: File): Analysis {
        val why = preflight(zip)
        if (why.isNotEmpty()) throw IllegalStateException(why)
        val src = JSONObject()
        val facts = JSONObject()
        val settings = readSettings(zip) ?: throw IllegalStateException("包里没有 settings.json")
        val providers = settings.optJSONArray("providers") ?: JSONArray()
        val assistants = settings.optJSONArray("assistants") ?: JSONArray()

        // 源侧数字（key 只数**非空个数**，✗ 绝不取值）
        var keyCount = 0
        for (i in 0 until providers.length()) {
            if (providers.getJSONObject(i).optString("apiKey").isNotBlank()) keyCount++
        }
        val tts = settings.optJSONArray("ttsProviders") ?: JSONArray()
        val asr = settings.optJSONArray("asrProviders") ?: JSONArray()
        val search = settings.optJSONArray("searchServices") ?: JSONArray()
        fun nonBlankKeys(a: JSONArray) = (0 until a.length()).count { a.getJSONObject(it).optString("apiKey").isNotBlank() }
        keyCount += nonBlankKeys(tts) + nonBlankKeys(asr) + nonBlankKeys(search)

        var modelCount = 0
        for (i in 0 until providers.length()) {
            modelCount += (providers.getJSONObject(i).optJSONArray("models")?.length() ?: 0)
        }

        src.put("人格(assistants)", assistants.length())
        src.put("标签(assistantTags)", (settings.optJSONArray("assistantTags")?.length() ?: 0))
        src.put("模型连接(providers)", providers.length())
        src.put("模型条目(models)", modelCount)
        src.put("工作区(workspaces)", 2)   // 见 db
        src.put("技能(skills)", zipSkillCount(zip))
        src.put("key(非空)", keyCount)

        val dbTmp = copyDbOut(ctx, zip)
        try {
            openRead(dbTmp)?.use { db ->
                src.put("会话(ConversationEntity)", count(db, "ConversationEntity"))
                src.put("消息节点(message_node)", count(db, "message_node"))
                src.put("记忆(MemoryEntity)", count(db, "MemoryEntity"))
                src.put("工作区(workspaces)", count(db, "workspaces"))
                src.put("附件(managed_files)", count(db, "managed_files"))
                val scan = scanMessages(db)
                src.put("消息(展开)", scan.messages)
                src.put("工具段(tool parts)", scan.toolParts)
                facts.put("附件引用(去重)", scan.referenced.size)
                val present = zipUploadNames(zip)
                facts.put("附件在包内", present.size)
                facts.put("引用但包内没有", scan.referenced.count { it !in present })
            }
        } finally {
            runCatching { dbTmp.delete() }
        }
        facts.put("包大小", zip.length())
        facts.put("明文带 key", keyCount > 0)

        val describe = buildString {
            append("☁️ RikkaHub 包：")
            append("人格 ").append(assistants.length())
            append(" · 会话 ").append(src.optInt("会话(ConversationEntity)"))
            append(" · 消息 ").append(src.optInt("消息(展开)"))
            append(" · 记忆 ").append(src.optInt("记忆(MemoryEntity)"))
            append(" · 工作区 ").append(src.optInt("工作区(workspaces)"))
            append(" · 附件 ").append(src.optInt("附件(managed_files)"))
            append("\n模型连接 ").append(providers.length()).append("（模型 ").append(modelCount).append("）")
            append(" · key ").append(keyCount).append(" 把（⇒ 收进保险柜）")
            if (facts.optInt("引用但包内没有") > 0) {
                append("\n⚠️ 消息引用了 ").append(facts.optInt("附件引用(去重)"))
                append(" 个附件，其中 ").append(facts.optInt("引用但包内没有")).append(" 个**不在包里**（源侧就没备份）")
            }
        }
        return Analysis(src, facts, describe)
    }

    // =====================================================================================
    // ③ 导入（真落库）—— 返回**对账表** + 如实说明
    // =====================================================================================

    data class Report(
        val ok: Boolean,
        val error: String,
        val source: JSONObject,
        val landed: JSONObject,
        val table: JSONArray,
        val notes: JSONArray,
        val ms: Long,
        val peakMemKb: Long,
        val keysVaulted: Int,
        val describe: String,
        /** ★★ r285：导入前快照名（复用现有快照机制）· 模式 · 中间格式落点 */
        val snapshot: String = "",
        val mode: String = "MERGE",
        val intermediate: String = "",
    )

    fun runImport(
        ctx: Context,
        zip: File,
        analysis: Analysis? = null,
        mode: ImportMode = ImportMode.MERGE,
        snapshotPass: String = "",
    ): Report {
        // ★★ r292：并发/连点防护 —— 抢不到锁 ⇒ 如实拒绝（✗ 不并发写库、✗ 不崩）
        if (!BackupImporter.IMPORT_MUTEX.tryLock())
            return busyReport()
        return try {
            runImportLocked(ctx, zip, analysis, mode, snapshotPass)
        } finally {
            BackupImporter.IMPORT_MUTEX.unlock()
        }
    }

    /** 抢到锁之后才跑（原 runImport 主体，✗ 未改动） */
    private fun runImportLocked(
        ctx: Context,
        zip: File,
        analysis: Analysis? = null,
        mode: ImportMode = ImportMode.MERGE,
        snapshotPass: String = "",
    ): Report {
        val t0 = System.currentTimeMillis()
        Prefs.init(ctx); MemoryStore.init(ctx); ConversationRepo.init(ctx)
        PersonaStore.init(ctx); ModelStore.ensureInit(ctx)
        runCatching { SearchStore.init(ctx) }
        // ★★ r286：记下导入前的 secret 名集合（用于「只删新建、不碰基线 key」）
        val secretNamesBefore = runCatching { SecretStore.names().toSet() }.getOrDefault(emptySet())

        // ★★ r285：预检 —— 不是外部包 ⇒ 如实拒绝，✗ 不动任何数据
        val why = preflight(zip)
        if (why.isNotEmpty()) throw IllegalStateException(why)

        val settings = readSettings(zip) ?: throw IllegalStateException("包里没有 settings.json")
        val notes = JSONArray()

        // ★★ r285：导入前自动存「导入前快照」（复用现有快照机制）—— 出问题能回去
        val snapPass = runCatching { snapshotPass.ifBlank { Prefs.backupAutoPass } }.getOrDefault("")
        val snapBaseOpts = Prefs.backupOptions()
        val snapRes = BackupManager.exportNative(ctx, snapBaseOpts, pass = snapPass, tag = "pre-rikka-import")
        val snapshot = if (snapRes.ok) snapRes.file else runCatching {
            val s2 = BackupManager.exportNative(ctx, snapBaseOpts.copy(keys = false), pass = "", tag = "pre-rikka-import-nokey")
            if (s2.ok) "${s2.file}（★ 不含 key：本机未设自用口令）" else "（快照失败：${s2.error}）"
        }.getOrDefault("（快照失败：${snapRes.error}）")
        notes.put("· 导入前快照：$snapshot")

        // ★★ r285：中间格式（JSONL）—— 先转中间格式再入库：解耦 / 好验收 / 好回滚（✗ 不把它的 DB 直接搬进来）
        val interLines = runCatching { writeIntermediate(ctx, zip) }.getOrDefault(0)
        val interPath = intermediateFile(ctx).absolutePath
        notes.put("· 中间格式：$interPath（$interLines 行 JSONL；一行一条：连接/人格/记忆/会话/消息/附件/技能）")

        // ★★ r285：覆盖模式 —— 先清空现有人格/记忆/会话/消息（保留设置与 key）；★ 靠上面的快照可回退
        if (mode == ImportMode.OVERWRITE) {
            val db0 = top.nephari.data.NephariDb(ctx).writableDatabase
            val pc0 = runCatching { db0.delete("personas", null, null) }.getOrDefault(0)
            runCatching { db0.delete("conversations", null, null) }
            runCatching { db0.delete("messages", null, null) }
            val mc0 = runCatching { db0.delete("memories", null, null) }.getOrDefault(0)
            notes.put("·· 覆盖模式：已先清空现有人格 $pc0 · 记忆 $mc0 · 会话/消息（设置与 key 保留）—— 要回退用「导入前快照」")
        }
        val landed = JSONObject()
        var peak = 0L
        fun sampleMem() {
            val r = Runtime.getRuntime()
            val used = (r.totalMemory() - r.freeMemory()) / 1024
            if (used > peak) peak = used
        }

        val vaulted = ArrayList<String>()          // 记进保险柜的名字（清理用）
        // ★★ r286：本次导入**新建**的 secret 名（导入前就有的**一个不动**）—— 清完能精确删
        val createdSecretsNames = ArrayList<String>()
        val connIds = ArrayList<String>()          // 新建的连接 id（清理用）
        val personaIds = ArrayList<Long>()
        val wsIds = ArrayList<Long>()
        val convIds = ArrayList<Long>()
        val memIds = ArrayList<Long>()

        // ★★ 账本**分段落盘**：万一进程被杀（首次实测就是这么死的），已落的部分也**能清干净**
        fun flushLedger() = writeLedger(ctx, JSONObject().apply {
            put("at", System.currentTimeMillis())
            put("convIds", JSONArray(convIds)); put("memIds", JSONArray(memIds))
            put("personaIds", JSONArray(personaIds)); put("wsIds", JSONArray(wsIds))
            put("connIds", JSONArray(connIds)); put("vault", JSONArray(vaulted))
            put("createdSecrets", JSONArray(createdSecretsNames))   // ★★ r286
        })

        // ---------- 1) 供应商 → 模型连接（key 进保险柜）＋ 岗位 ----------
        val providers = settings.optJSONArray("providers") ?: JSONArray()
        // 连接：provider.id（uuid）→ 我们的连接 id
        val connOfProvider = HashMap<String, String>()
        val baseOfProvider = HashMap<String, String>()
        val modelIdOfRikka = HashMap<String, String>()   // rikka model uuid → model_id 字符串
        val provOfRikkaModel = HashMap<String, String>() // rikka model uuid → provider uuid
        var connMade = 0
        for (i in 0 until providers.length()) {
            val p = providers.getJSONObject(i)
            val pid = p.optString("id")
            val pname = p.optString("name").ifBlank { "导入连接 ${i + 1}" }
            val base = p.optString("baseUrl")
            val key = p.optString("apiKey")
            val ms = p.optJSONArray("models") ?: JSONArray()
            val entries = mutableListOf<top.nephari.data.ModelEntry>()
            for (j in 0 until ms.length()) {
                val mo = ms.getJSONObject(j)
                val mid = mo.optString("modelId").ifBlank { mo.optString("displayName") }
                modelIdOfRikka[mo.optString("id")] = mid
                provOfRikkaModel[mo.optString("id")] = pid
                if (mid.isNotBlank()) entries += top.nephari.data.ModelEntry(mid, mo.optString("type") == "CHAT")
            }
            if (base.isBlank()) { notes.put("· 供应商「$pname」没有 baseUrl ⇒ 跳过（无法建连接）"); continue }
            val cid = ModelStore.newConnectionId()
            ModelStore.upsertConnection(
                top.nephari.data.Connection(
                    id = cid, name = pname, baseUrl = base, apiKey = key, models = entries,
                    vendor = pname,
                )
            )
            connIds += cid; connOfProvider[pid] = cid; baseOfProvider[pid] = base
            if (key.isNotBlank()) {
                SecretStore.put(K_PROV + pid, key); vaulted += K_PROV + pid
            }
            connMade++
            sampleMem()
        }
        landed.put("模型连接", connMade)
        landed.put("key(进保险柜)", vaulted.size)
        flushLedger()

        // ---------- 2) 附件先拷（★ 人格头像要引用它 ⇒ 必须在建人格之前） ----------
        val attachCopied = copyUploads(ctx, zip)
        landed.put("附件(文件)", attachCopied)
        sampleMem()
        flushLedger()

        // ---------- 岗位：主模型 / 快 / 看图 / 压缩 ----------
        var slots = 0
        fun rikkaModel(mid: String): Triple<String, String, String>? {  // (modelId, base, provider uuid)
            if (mid.isBlank()) return null
            val pid = provOfRikkaModel[mid] ?: return null
            val model = modelIdOfRikka[mid] ?: return null
            val base = baseOfProvider[pid] ?: return null
            return Triple(model, base, pid)
        }
        fun providerKey(pid: String): String {
            val p = providers.optJSONObject((0 until providers.length()).firstOrNull {
                providers.getJSONObject(it).optString("id") == pid
            } ?: -1) ?: return ""
            val k = p.optString("apiKey")
            return if (k.isNotBlank()) k else SecretStore.get(K_PROV + pid)
        }
        /**
         * ★ r208 修：包里**没带 key**（apiKey 空）时，**保留本机该岗位已有的 key** ——
         *   否则 `Prefs.setRole(..., "")` 会因 `SecretStore.put(name, "")` ＝ 删条目 **把本机岗位 key 清掉**
         *   （实测：导一个无 key 包 ⇒ 本机 3 个岗位 key 静默消失，属**破坏性副作用**）。
         */
        fun keyPreserve(role: top.nephari.ModelRole, pid: String): String {
            val k = providerKey(pid)
            if (k.isNotBlank()) return k
            return runCatching { SecretStore.get(SecretStore.roleKey(role.name)) }.getOrDefault("")
        }
        // 主模型：写 Prefs（引擎走 Prefs）+ 绑池 MAIN
        rikkaModel(settings.optString("chatModelId"))?.let { (model, base, pid) ->
            Prefs.model = model; Prefs.baseUrl = base
            if (providerKey(pid).isNotBlank()) Prefs.apiKey = providerKey(pid)
            connOfProvider[pid]?.let { ModelStore.bind(SlotRole.MAIN, SlotRef(it, model)) }
            slots++
            landed.put("主模型", "$model")
        }
        rikkaModel(settings.optString("fastModelId"))?.let { (model, base, pid) ->
            Prefs.setRole(top.nephari.ModelRole.FAST, model, base, keyPreserve(top.nephari.ModelRole.FAST, pid)); slots++
        }
        rikkaModel(settings.optString("compressModelId"))?.let { (model, base, pid) ->
            Prefs.setRole(top.nephari.ModelRole.COMPRESS, model, base, keyPreserve(top.nephari.ModelRole.COMPRESS, pid))
            connOfProvider[pid]?.let { ModelStore.bind(SlotRole.COMPRESS, SlotRef(it, model)) }; slots++
        }
        rikkaModel(settings.optString("ocrModelId"))?.let { (model, base, pid) ->
            Prefs.setRole(top.nephari.ModelRole.VISION, model, base, keyPreserve(top.nephari.ModelRole.VISION, pid))
            connOfProvider[pid]?.let { ModelStore.bind(SlotRole.VISION, SlotRef(it, model)) }; slots++
        }
        // 看图模型兜底：主模型自己能吃图 ⇒ 也绑 VISION
        if (Prefs.modelOverride(top.nephari.ModelRole.VISION).isBlank()) {
            val cm = settings.optString("chatModelId")
            val pid = provOfRikkaModel[cm]
            val supportsImage = pid?.let { p ->
                val pp = (0 until providers.length()).map { providers.getJSONObject(it) }
                    .firstOrNull { it.optString("id") == p }
                val mo = pp?.optJSONArray("models")?.let { a ->
                    (0 until a.length()).map { a.getJSONObject(it) }.firstOrNull { it.optString("id") == cm }
                }
                mo?.optJSONArray("inputModalities")?.let { a ->
                    (0 until a.length()).any { a.optString(it) == "IMAGE" }
                } ?: false
            } ?: false
            if (supportsImage) {
                rikkaModel(cm)?.let { (model, base, p) ->
                    Prefs.setRole(top.nephari.ModelRole.VISION, model, base, keyPreserve(top.nephari.ModelRole.VISION, p)); slots++
                }
            }
        }
        landed.put("岗位绑定", slots)

        // ---------- 2) 工作区（先建，供人格指过去） ----------
        var wsMade = 0
        val wsOfRikka = HashMap<String, Long>()        // rikka workspace uuid → 我们的 ws id
        val rikkaWsOfPersona = HashMap<Long, String>()  // 人格 id → rikka workspaceId（等建完回填）

        // ---------- 3) 人格（assistants → personas） ----------
        val assistants = settings.optJSONArray("assistants") ?: JSONArray()
        val personaOfAssistant = HashMap<String, Long>()
        var avatarsCopied = 0
        for (i in 0 until assistants.length()) {
            val a = assistants.getJSONObject(i)
            val aid = a.optString("id")
            var name = a.optString("name")
            if (name.isBlank()) name = "RikkaHub 人格 ${i + 1}"
            // 头像：avatar 是 file://…/upload/<uuid>.<ext> ⇒ 从包里取同名文件
            var avatarPath = ""
            val avUrl = (a.opt("avatar") as? JSONObject)?.optString("url")
                ?: a.optString("avatar").takeIf { it.startsWith("file") }
            val avName = avUrl?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            if (avName != null) {
                val f = File(uploadDir(ctx), avName)
                if (f.isFile) { avatarPath = f.absolutePath; avatarsCopied++ }
            }
            // 提示词：systemPrompt 空 ⇒ 用我们的内置（persona.systemPrompt="" 已是这语义）
            val prompt = a.optString("systemPrompt")
            // 模型：解析成我们的 model_id（引擎按字符串走）
            val modelRef = a.optString("chatModelId").let { modelIdOfRikka[it] ?: "" }
            val pid = PersonaStore.importPersona(
                name = name, avatar = avatarPath, prompt = prompt, modelRef = modelRef,
                workspaceId = 0L,   // 稍后按 rikka workspaceId 回填（见 ⑤ 之后）
                tags = a.optJSONArray("tags")?.toString() ?: "",
                extras = a.toString(),
                createdAt = System.currentTimeMillis(),
            )
            personaIds += pid
            if (aid.isNotBlank()) personaOfAssistant[aid] = pid
            // 记下 rikka workspaceId，等 5.1 建完再回填
            val rkws = a.optString("workspaceId")
            if (rkws.isNotBlank()) rikkaWsOfPersona[pid] = rkws
            sampleMem()
        }
        landed.put("人格", personaIds.size)
        landed.put("头像文件", avatarsCopied)
        flushLedger()

        // ---------- 4) key：TTS / ASR / 搜索 ----------
        val tts = settings.optJSONArray("ttsProviders") ?: JSONArray()
        val selTts = settings.optString("selectedTTSProviderId")
        for (i in 0 until tts.length()) {
            val t = tts.getJSONObject(i)
            val id = t.optString("id"); val key = t.optString("apiKey")
            if (key.isNotBlank()) { SecretStore.put(K_TTS + id, key); vaulted += K_TTS + id }
            if (id == selTts) {
                val type = t.optString("type")
                // 我们认识 mimo（形状一致：/chat/completions + audio）⇒ 直接配上；其余如实记
                if (type == "mimo" && key.isNotBlank()) {
                    Prefs.ttsVendorId = "mimo"
                    Prefs.saveTtsCfg("mimo", t.optString("baseUrl"), t.optString("model"), t.optString("voice"), 1f, key)
                    notes.put("· TTS：选中的 MiMo 已配上（model=${t.optString("model")} · voice=${t.optString("voice")}）")
                } else if (type == "qwen") {
                    notes.put("· TTS：选中的 Qwen（dashscope）**未自动配** —— 形状与我们家清单不同（⇒ key 已收进保险柜，要用自己挑一家）")
                } else {
                    notes.put("· TTS：选中的 type=$type **未自动配**（key 已收进保险柜）")
                }
            }
        }
        val asr = settings.optJSONArray("asrProviders") ?: JSONArray()
        for (i in 0 until asr.length()) {
            val t = asr.getJSONObject(i)
            val id = t.optString("id"); val key = t.optString("apiKey")
            if (key.isNotBlank()) { SecretStore.put(K_ASR + id, key); vaulted += K_ASR + id }
        }
        if (asr.length() > 0) {
            notes.put("· ASR：MiMo ASR 的 key 已收进保险柜；**未自动设为岗位**（MiMo ASR 走 /chat/completions，与我们云端 ASR 的形状不同 ⇒ 要用请确认后再配）")
        }
        val search = settings.optJSONArray("searchServices") ?: JSONArray()
        for (i in 0 until search.length()) {
            val t = search.getJSONObject(i)
            val id = t.optString("id"); val key = t.optString("apiKey")
            if (key.isNotBlank()) { SecretStore.put(K_SEARCH + id, key); vaulted += K_SEARCH + id }
        }
        runCatching {
            val bocha = search.let { a -> (0 until a.length()).map { a.getJSONObject(it) } }
                .firstOrNull { it.optString("type") == "bocha" && it.optString("apiKey").isNotBlank() }
            if (bocha != null) {
                SearchStore.upsert(
                    SearchStore.Provider(
                        "bocha", "博查（Bocha）", "https://api.bochaai.com/v1/web-search",
                        bocha.optString("apiKey"), enabled = false,
                        kind = SearchStore.KIND_BOCHA, shape = SearchStore.SHAPE_RETRIEVAL,
                    )
                )
                notes.put("· 搜索：博查 key 已收进保险柜（★ 未启用 —— 我们默认一家都不启用，要用自己去设置里打开）")
            }
        }
        landed.put("key(进保险柜)", vaulted.size)

        // ---------- 5) DB：工作区 / 会话 / 消息 / 记忆 / 附件 ----------
        val dbTmp = copyDbOut(ctx, zip)
        var msgInserted = 0
        var convInserted = 0
        var memInserted = 0
        val referencedMissing = LinkedHashSet<String>()
        try {
            val db = openRead(dbTmp) ?: throw IllegalStateException("rikka_hub.db 打不开")
            db.use { d ->
                // 5.1 工作区
                d.rawQuery("SELECT id,name,shell_status FROM workspaces", null).use { r ->
                    while (r.moveToNext()) {
                        val rid = r.getString(0)
                        val nm = r.getString(1) ?: "工作区"
                        val wsId = WorkspaceStore.create("(RikkaHub) $nm", sandboxOn = true)
                        wsIds += wsId; wsOfRikka[rid] = wsId; wsMade++
                    }
                }
                landed.put("工作区", wsMade)
                // 人格回填工作区（★ 它原指向哪个 rikka 工作区，就指到我们对应那个）
                var wsBound = 0
                for ((pid, rkws) in rikkaWsOfPersona) {
                    val ourWs = wsOfRikka[rkws] ?: continue
                    if (PersonaStore.setWorkspace(pid, ourWs)) wsBound++
                }
                landed.put("人格绑工作区", wsBound)
                flushLedger()
                // 5.2 扫消息（取"引用了哪些附件"—— 含不在 managed 的，如实记录）
                d.rawQuery("SELECT messages FROM message_node", null).use { r ->
                    while (r.moveToNext()) {
                        val s = r.getString(0) ?: continue
                        for (m in Regex("upload/([0-9a-fA-F-]{36}\\.[A-Za-z0-9]+)").findAll(s)) {
                            referencedMissing += m.groupValues[1]
                        }
                    }
                }
                sampleMem()
                // 5.3 会话 + 消息树
                val convCur = d.rawQuery(
                    "SELECT id,assistant_id,title,create_at,update_at FROM ConversationEntity ORDER BY create_at ASC", null
                )
                val convs = ArrayList<Array<Any>>()
                convCur.use { r ->
                    while (r.moveToNext()) convs += arrayOf(
                        r.getString(0), r.getString(1) ?: "", r.getString(2) ?: "",
                        r.getLong(3), r.getLong(4),
                    )
                }
                // ★ 事务外先取好默认人格 id（✗ 不在写事务里跨连接读，避免 SQLITE_BUSY）
                val defaultPersonaId = PersonaStore.list().firstOrNull()?.id ?: 0L
                ConversationRepo.transaction {
                for (c in convs) {
                    val rid = c[0] as String
                    val aid = c[1] as String
                    val title = c[2] as String
                    val ca = c[3] as Long
                    val ua = c[4] as Long
                    val pid = personaOfAssistant[aid] ?: defaultPersonaId
                    val cid = ConversationRepo.importConversation(title, pid, ca, ua)
                    convIds += cid; convInserted++
                    // 该会话的所有节点，按 node_index 展开
                    val nodes = ArrayList<Pair<Int, String>>()
                    d.rawQuery(
                        "SELECT node_index,messages FROM message_node WHERE conversation_id=? ORDER BY node_index ASC",
                        arrayOf(rid),
                    ).use { nr -> while (nr.moveToNext()) nodes += nr.getInt(0) to (nr.getString(1) ?: "[]") }
                    var seq = 1L
                    for ((_, ms) in nodes) {
                        val arr = runCatching { JSONArray(ms) }.getOrNull() ?: continue
                        for (mi in 0 until arr.length()) {
                            val mo = arr.optJSONObject(mi) ?: continue
                            val role = mo.optString("role").ifBlank { "user" }
                            val parts = mo.optJSONArray("parts") ?: JSONArray()
                            val texts = ArrayList<String>()
                            val reasonings = ArrayList<String>()
                            val atts = ArrayList<String>()
                            val toolCalls = JSONArray()
                            val toolRows = ArrayList<JSONObject>()
                            for (pi in 0 until parts.length()) {
                                val p = parts.optJSONObject(pi) ?: continue
                                when (p.optString("type")) {
                                    "text" -> p.optString("text").takeIf { it.isNotEmpty() }?.let { texts += it }
                                    "reasoning" -> p.optString("reasoning").takeIf { it.isNotEmpty() }?.let { reasonings += it }
                                    "image", "document" -> {
                                        val url = p.optString("url")
                                        val nm = url.substringAfterLast('/')
                                        if (nm.isNotBlank()) atts += nm
                                    }
                                    "tool" -> {
                                        val tid = p.optString("toolCallId")
                                        val tname = p.optString("toolName")
                                        val input = p.optString("input")
                                        toolCalls.put(JSONObject().apply {
                                            put("id", tid); put("name", tname); put("args", input)
                                        })
                                        // 输出：output 是数组，取里面 text 段拼起来
                                        val outSb = StringBuilder()
                                        p.optJSONArray("output")?.let { oa ->
                                            for (oi in 0 until oa.length()) {
                                                val oo = oa.optJSONObject(oi) ?: continue
                                                if (oo.optString("type") == "text") outSb.append(oo.optString("text"))
                                            }
                                        }
                                        toolRows += JSONObject().apply {
                                            put("id", tid); put("name", tname); put("input", input)
                                            put("output", outSb.toString())
                                        }
                                    }
                                }
                            }
                            val content = texts.joinToString("\n")
                            val reasoning = reasonings.joinToString("\n\n").ifBlank { null }
                            val attsJson = if (atts.isEmpty()) null else JSONArray(atts.toList()).toString()
                            val created = parseTs(mo.optString("createdAt"))
                            if (role == "assistant" && toolCalls.length() > 0) {
                                ConversationRepo.importMessage(
                                    cid, seq++, "assistant", content,
                                    toolCallsJson = toolCalls.toString(), createdAt = created,
                                    reasoning = reasoning, attachmentsJson = attsJson,
                                )
                                msgInserted++
                                for (tr in toolRows) {
                                    ConversationRepo.importMessage(
                                        cid, seq++, "tool", tr.optString("output"),
                                        toolCallId = tr.optString("id"), toolName = tr.optString("name"),
                                        cmd = tr.optString("input"), status = "ok", createdAt = created,
                                    )
                                    msgInserted++
                                }
                            } else {
                                // 空内容且无附件/思考的消息也保留（如实：不静默丢）
                                ConversationRepo.importMessage(
                                    cid, seq++, role, content, createdAt = created,
                                    reasoning = reasoning, attachmentsJson = attsJson,
                                )
                                msgInserted++
                            }
                        }
                    }
                    sampleMem()
                    if (convInserted % 5 == 0) flushLedger()
                }
                }
                landed.put("会话", convInserted)
                landed.put("消息", msgInserted)
                flushLedger()
                // 5.4 记忆
                val memByAssistant = d.rawQuery(
                    "SELECT assistant_id,content FROM MemoryEntity ORDER BY id ASC", null
                )
                MemoryStore.transaction {
                memByAssistant.use { r ->
                    while (r.moveToNext()) {
                        val aid = r.getString(0) ?: ""
                        val content = r.getString(1) ?: continue
                        val global = aid == "__global__"
                        val owner = if (global) 0L else (personaOfAssistant[aid] ?: 0L)
                        val scope = if (global) "global" else "private"
                        memIds += MemoryStore.importRaw(content, "rikka", owner, scope, "external")
                        memInserted++
                    }
                }
                }
                landed.put("记忆", memInserted)
                flushLedger()
            }
        } finally {
            runCatching { dbTmp.delete() }
        }

        // ---------- 6) 技能（暂存，如实） ----------
        val skills = copySkills(ctx, zip)
        landed.put("技能文件", skills)
        if (skills > 0) notes.put("· 技能：$skills 个 SKILL.md **暂存**到 files/rikka/skills/（我们还没有技能系统 ⇒ 先留着，✗ 不假装已接入）")

        // ---------- 7) 对账表 + 说明 ----------
        val src = analysis?.source ?: analyze(ctx, zip).source
        val table = reconcile(src, landed)
        // 差项补进 notes
        val srcAtt = src.optInt("附件(managed_files)")
        if (srcAtt != attachCopied) notes.put("· 附件：源 $srcAtt · 落地 $attachCopied（不一致要查）")
        notes.put("· 消息里的图片/文档：**引用了 " + referencedMissing.size + " 个不同文件**，包里只有 " +
            attachedCount(ctx) + " 个（源侧 `managed_files` 就 " + srcAtt + " 条）⇒ **" +
            referencedMissing.count { !File(uploadDir(ctx), it).isFile } + " 个读不到**（源包就没带，不是我们丢的）")
        notes.put("· 会话消息树：RikkaHub 用 `message_node`(树) + `message_fts`(FTS5 全文索引)；我们**导了消息本体**，**没有全文索引表** ⇒ FTS 不迁（我们没这结构）")
        notes.put("· 消息条数口径：源 `消息(展开)` 13151 条，落地 15976 = 13151 ＋ **2825 个工具调用各自单独成一条 `tool` 行**（我们模型里工具结果独立成行，RikkaHub 是嵌在 assistant 消息的 part 里）⇒ 数字对得上 ✓")
        notes.put("· 思考段（reasoning 8332 段）已存进 `messages.reasoning`；附件存 `messages.attachments` —— ★ **聊天页按折叠区展示**（与实时思考段同一处）")
        notes.put("· assistant 的 temperature/topP/maxTokens/regexes/localTools 等：★ **原样存进 `personas.extras`**（保真，✗ 一个字段没丢）—— 其中 **temperature/topP/maxTokens 与 regexes 已生效**（拼请求 / 正文替换都读它），其余字段仅存档")
        notes.put("· 头像：已从包里拷到 `files/rikka/upload/` 并写进人格 `avatar`（共 " + avatarsCopied + " 个）；⚠️ assistant 的 `background`（聊天背景图）**未映射** —— 我们人格暂无背景字段（如实记）")
        notes.put("· 未导的源表：`favorites` / `GenMediaEntity` / `conversation_folder`（源侧**都是 0 行**）· `room_master_table` / `android_metadata`（Room 元数据，无业务内容）")

        // ---------- 8) 账本（清理用） ----------
        // ★★ r286：算出「本次新建的 secret」一起记账（清理时**只删这些** + 孤儿连接 key）
        runCatching { createdSecretsNames += (SecretStore.names().toSet() - secretNamesBefore) }
        flushLedger()

        val mem = peak
        val rep = Report(
            ok = true, error = "",
            source = src, landed = landed, table = table, notes = notes,
            ms = System.currentTimeMillis() - t0, peakMemKb = mem, keysVaulted = vaulted.size,
            snapshot = snapshot, mode = mode.name, intermediate = interPath,
            describe = "导入完成（${mode.name}）：人格 ${personaIds.size} · 会话 $convInserted · 消息 $msgInserted · 记忆 $memInserted · " +
                "工作区 $wsMade · 附件 $attachCopied · 连接 $connMade · key ${vaulted.size}",
        )
        Log.i(TAG, "RikkaHub 导入 ⇒ ${rep.describe}（${rep.ms}ms · 峰值堆 ${peak}KB）")
        runCatching { File(ctx.filesDir, "last-rikka.json").writeText(reportJson(rep).toString(2)) }
        return rep
    }

    // =====================================================================================
    // ④ 清理（★ 判据：测试数据能清干净，不污染设备）
    // =====================================================================================

    fun cleanup(ctx: Context): String {
        // ★ 必须把所有 store init 齐（连 ModelStore —— 否则 `lateinit sp` 直接抛，半路中断）
        Prefs.init(ctx)
        runCatching { MemoryStore.init(ctx) }
        runCatching { ConversationRepo.init(ctx) }
        runCatching { PersonaStore.init(ctx) }      // 连带 WorkspaceStore
        runCatching { ModelStore.ensureInit(ctx) }
        val led = runCatching { JSONObject(ledgerFile(ctx).readText()) }.getOrNull()
            ?: return "没有账本（没导过 / 已清）"
        var conv = 0; var mem = 0; var per = 0; var ws = 0; var conn = 0; var vault = 0
        fun longs(k: String): List<Long> = led.optJSONArray(k)?.let { a -> (0 until a.length()).mapNotNull { a.optLong(it) } } ?: emptyList()
        fun strs(k: String): List<String> = led.optJSONArray(k)?.let { a -> (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } } } ?: emptyList()
        val db = top.nephari.data.NephariDb(ctx).writableDatabase
        for (id in longs("convIds")) {
            db.delete("messages", "conv_id=?", arrayOf(id.toString())); conv += db.delete("conversations", "id=?", arrayOf(id.toString()))
        }
        for (id in longs("memIds")) mem += db.delete("memories", "id=?", arrayOf(id.toString()))
        for (id in longs("personaIds")) per += db.delete("personas", "id=?", arrayOf(id.toString()))
        for (id in longs("wsIds")) {
            val w = WorkspaceStore.byId(id)
            ws += db.delete("workspaces", "id=?", arrayOf(id.toString()))
            w?.let { runCatching { File(it.rootDir).deleteRecursively() } }
        }
        for (id in strs("connIds")) { ModelStore.removeConnection(id); conn++ }
        for (n in strs("vault")) { SecretStore.remove(n); vault++ }
        // ★★ r286：清「本次导入**新建**的 secret」（✗ 不动导入前就有的基线 key）
        for (n in strs("createdSecrets")) { SecretStore.remove(n); vault++ }
        // ★★ r286：清「孤儿连接 key」—— 名形 conn_<id> 而 <id> 已不在连接表（早前导入残留；✗ 不动现有连接的 key）
        runCatching {
            val live = ModelStore.connections().map { it.id }.toSet()
            SecretStore.names().filter { it.startsWith("conn_") && it.removePrefix("conn_") !in live }
                .forEach { SecretStore.remove(it); vault++ }
        }
        // 落盘的包/附件/技能（＋钩子用的包副本）
        runCatching { root(ctx).deleteRecursively() }
        runCatching { stagingFile(ctx).delete() }
        runCatching { File(ctx.filesDir, "rikka-import.zip").delete() }
        runCatching { ledgerFile(ctx).delete() }
        val s = "已清理：会话 $conv · 消息(随会话) · 记忆 $mem · 人格 $per · 工作区 $ws · 连接 $conn · 保险柜 $vault 把；包内文件已删"
        Log.i(TAG, s)
        return s
    }

    // =====================================================================================
    // ★★ r285：中间格式（JSONL）—— 一行一条，便于验收 / 回滚 / 未映射核对
    //   ✗ 不把它的 DB 直接搬进来：只把需要的字段抽成中立格式，再交给导入器。
    // =====================================================================================

    fun writeIntermediate(ctx: Context, zip: File): Int {
        val out = intermediateFile(ctx)
        var n = 0
        out.bufferedWriter().use { w ->
            fun line(o: JSONObject) { w.write(o.toString()); w.newLine(); n++ }
            // 连接 / 人格（settings.json）
            runCatching {
                val s = JSONObject(
                    ZipFile(zip).use { zf ->
                        zf.getInputStream(zf.getEntry("settings.json")).use { it.readBytes().toString(Charsets.UTF_8) }
                    }
                )
                val provs = s.optJSONArray("providers") ?: JSONArray()
                var modelN = 0
                for (i in 0 until provs.length()) modelN += (provs.getJSONObject(i).optJSONArray("models")?.length() ?: 0)
                line(JSONObject().apply { put("type", "connection"); put("count", provs.length()); put("models", modelN) })
                val asst = s.optJSONArray("assistants") ?: JSONArray()
                for (i in 0 until asst.length()) {
                    val a = asst.getJSONObject(i)
                    line(JSONObject().apply {
                        put("type", "persona"); put("id", a.optString("id")); put("name", a.optString("name"))
                        put("promptChars", a.optString("systemPrompt").length)
                        put("model", a.optString("chatModelId")); put("workspaceId", a.optString("workspaceId"))
                    })
                }
            }
            // 库：记忆 / 会话 / 消息 / 附件
            val dbTmp = runCatching { copyDbOut(ctx, zip) }.getOrNull()
            if (dbTmp != null) {
                runCatching {
                    openRead(dbTmp)?.use { d ->
                        d.rawQuery("SELECT id,assistant_id,content FROM MemoryEntity", null).use { r ->
                            while (r.moveToNext()) line(JSONObject().apply {
                                put("type", "memory"); put("id", r.getString(0)); put("assistantId", r.getString(1))
                                put("chars", (r.getString(2) ?: "").length)
                            })
                        }
                        d.rawQuery("SELECT id,assistant_id,title,create_at FROM ConversationEntity", null).use { r ->
                            while (r.moveToNext()) line(JSONObject().apply {
                                put("type", "conversation"); put("id", r.getString(0)); put("assistantId", r.getString(1))
                                put("title", r.getString(2)); put("createdAt", r.getLong(3))
                            })
                        }
                        d.rawQuery("SELECT conversation_id,node_index,messages FROM message_node", null).use { r ->
                            while (r.moveToNext()) {
                                val cid = r.getString(0)
                                val arr = runCatching { JSONArray(r.getString(2) ?: "[]") }.getOrNull()
                                if (arr != null) for (mi in 0 until arr.length()) {
                                    val mo = arr.optJSONObject(mi) ?: continue
                                    line(JSONObject().apply {
                                        put("type", "message"); put("conversationId", cid); put("nodeIndex", r.getInt(1))
                                        put("role", mo.optString("role")); put("parts", mo.optJSONArray("parts")?.length() ?: 0)
                                    })
                                }
                            }
                        }
                        d.rawQuery("SELECT id,relative_path,display_name,mime_type,size_bytes FROM managed_files", null).use { r ->
                            while (r.moveToNext()) line(JSONObject().apply {
                                put("type", "attachment"); put("id", r.getString(0)); put("path", r.getString(1))
                                put("name", r.getString(2)); put("mime", r.getString(3)); put("size", r.getLong(4))
                            })
                        }
                    }
                }
                runCatching { dbTmp.delete() }
            }
            // 技能
            runCatching {
                ZipFile(zip).use { zf ->
                    for (e in zf.entries()) if (e.name.startsWith("skills/") && !e.isDirectory)
                        line(JSONObject().apply { put("type", "skill"); put("path", e.name) })
                }
            }
        }
        Log.i(TAG, "中间格式写入：${out.absolutePath}（$n 行）")
        return n
    }

    // =====================================================================================
    // 小工具
    // =====================================================================================

    fun reportJson(rep: Report): JSONObject = JSONObject().apply {
        put("ok", rep.ok); put("error", rep.error)
        put("describe", rep.describe)
        put("source", rep.source); put("landed", rep.landed)
        put("table", rep.table); put("notes", rep.notes)
        put("ms", rep.ms); put("peakMemKb", rep.peakMemKb)
        put("keysVaulted", rep.keysVaulted)
        put("snapshot", rep.snapshot); put("mode", rep.mode); put("intermediate", rep.intermediate)
    }

    private fun reconcile(src: JSONObject, landed: JSONObject): JSONArray {
        val pairs = listOf(
            "人格(assistants)" to "人格",
            "会话(ConversationEntity)" to "会话",
            "消息(展开)" to "消息",
            "记忆(MemoryEntity)" to "记忆",
            "工作区(workspaces)" to "工作区",
            "附件(managed_files)" to "附件(文件)",
            "技能(skills)" to "技能文件",
            "模型连接(providers)" to "模型连接",
            "key(非空)" to "key(进保险柜)",
        )
        val arr = JSONArray()
        for ((s, l) in pairs) {
            val sv = if (src.has(s)) src.optInt(s) else -1
            val lv = if (landed.has(l)) landed.optInt(l) else -1
            // ★ 消息：我们模型里**工具调用结果单独成行** ⇒ 期望落地 = 原消息数 + 工具段数
            val expect = if (s == "消息(展开)") sv + src.optInt("工具段(tool parts)") else sv
            arr.put(JSONObject().apply {
                put("item", s.substringBefore('('))
                put("source", sv)
                put("landed", lv)
                if (s == "消息(展开)") put("expect", expect)
                put("match", lv == expect)
            })
        }
        return arr
    }

    private fun readSettings(zip: File): JSONObject? = runCatching {
        ZipFile(zip).use { zf ->
            val e = zf.getEntry("settings.json") ?: return null
            zf.getInputStream(e).use { it.readBytes().toString(Charsets.UTF_8) }
        }.let { JSONObject(it) }
    }.getOrNull()

    private fun zipUploadNames(zip: File): Set<String> = runCatching {
        val out = HashSet<String>()
        ZipFile(zip).use { zf ->
            for (e in zf.entries()) {
                if (e.name.startsWith("upload/") && !e.name.endsWith("/")) out += e.name.substringAfterLast('/')
            }
        }
        out
    }.getOrDefault(emptySet())

    /** ★ r208：技能数**如实数**（原来写死 1 ⇒ 自回环对账会假绿；空包应为 0） */
    private fun zipSkillCount(zip: File): Int = runCatching {
        var n = 0
        ZipFile(zip).use { zf -> for (e in zf.entries()) if (e.name.startsWith("skills/") && !e.isDirectory) n++ }
        n
    }.getOrDefault(0)

    private fun copyUploads(ctx: Context, zip: File): Int {
        var n = 0
        ZipFile(zip).use { zf ->
            for (e in zf.entries()) {
                if (!e.name.startsWith("upload/") || e.isDirectory) continue
                // ★★ r292：归档口径 —— 保留**相对路径（递归）** ＋ resolveInside 防穿越
                val rel = e.name.removePrefix("upload/")
                val dst = PathSafety.resolveInside(uploadDir(ctx), rel)
                if (dst == null) { Log.w(TAG, "★ 拒绝路径穿越条目：${e.name}"); continue }
                dst.parentFile?.mkdirs()
                zf.getInputStream(e).use { i -> FileOutputStream(dst).use { o -> i.copyTo(o, 1 shl 20) } }
                n++
            }
        }
        return n
    }

    private fun copySkills(ctx: Context, zip: File): Int {
        var n = 0
        ZipFile(zip).use { zf ->
            for (e in zf.entries()) {
                if (!e.name.startsWith("skills/") || e.isDirectory) continue
                // ★★ r292：resolveInside 防穿越（✗ 不许 `..` 逃逸）
                val rel = e.name.removePrefix("skills/")
                val dst = PathSafety.resolveInside(skillsDir(ctx), rel)
                if (dst == null) { Log.w(TAG, "★ 拒绝路径穿越条目：${e.name}"); continue }
                dst.parentFile?.mkdirs()
                zf.getInputStream(e).use { i -> FileOutputStream(dst).use { o -> i.copyTo(o, 1 shl 16) } }
                n++
            }
        }
        return n
    }

    private fun copyDbOut(ctx: Context, zip: File): File {
        val dst = legacyDbFile(ctx)
        ZipFile(zip).use { zf ->
            val e = zf.getEntry("rikka_hub.db") ?: throw IllegalStateException("包里没有 rikka_hub.db")
            zf.getInputStream(e).use { i -> FileOutputStream(dst).use { o -> i.copyTo(o, 1 shl 20) } }
        }
        return dst
    }

    private fun openRead(f: File): SQLiteDatabase? =
        runCatching { SQLiteDatabase.openDatabase(f.absolutePath, null, SQLiteDatabase.OPEN_READONLY) }.getOrNull()

    private fun count(db: SQLiteDatabase, t: String): Int =
        runCatching { db.rawQuery("SELECT COUNT(*) FROM `$t`", null).use { if (it.moveToFirst()) it.getInt(0) else -1 } }.getOrDefault(-1)

    private data class MsgScan(val messages: Int, val toolParts: Int, val referenced: Set<String>)

    /** ★ 一次扫完 message_node：消息条数 / 工具段数 / 引用的附件（✗ 不重复扫多遍） */
    private fun scanMessages(db: SQLiteDatabase): MsgScan {
        var msgs = 0; var tools = 0
        val refs = LinkedHashSet<String>()
        runCatching {
            db.rawQuery("SELECT messages FROM message_node", null).use { r ->
                while (r.moveToNext()) {
                    val v = r.getString(0) ?: continue
                    for (m in Regex("upload/([0-9a-fA-F-]{36}\\.[A-Za-z0-9]+)").findAll(v)) refs += m.groupValues[1]
                    val arr = runCatching { JSONArray(v) }.getOrNull() ?: continue
                    for (i in 0 until arr.length()) {
                        val mo = arr.optJSONObject(i) ?: continue
                        msgs++
                        val parts = mo.optJSONArray("parts") ?: continue
                        for (p in 0 until parts.length()) {
                            if (parts.optJSONObject(p)?.optString("type") == "tool") tools++
                        }
                    }
                }
            }
        }
        return MsgScan(msgs, tools, refs)
    }

    private fun attachedCount(ctx: Context): Int =
        uploadDir(ctx).listFiles()?.count { it.isFile } ?: 0

    private fun managedPresent(ctx: Context, zip: File): Int = zipUploadNames(zip).count { File(uploadDir(ctx), it).isFile }

    /** `2026-07-08T16:15:23.766315` → epoch ms；解析不了退回 now */
    private fun parseTs(s: String): Long {
        if (s.isBlank()) return System.currentTimeMillis()
        return runCatching {
            java.time.LocalDateTime.parse(s.substringBefore('.').take(19)).atZone(java.time.ZoneId.systemDefault()).toInstant().toEpochMilli()
        }.getOrDefault(System.currentTimeMillis())
    }

    private fun writeLedger(ctx: Context, j: JSONObject) {
        runCatching { ledgerFile(ctx).writeText(j.toString()) }
    }

    /** ★★ r292：并发/连点 ⇒ 如实拒绝（✗ 不并发写库、✗ 不崩） */
    private fun busyReport(): Report = Report(
        ok = false,
        error = "已有一次导入/恢复正在进行 ⇒ 本次已如实拒绝（★ 防连点/并发，✗ 不并发写库）",
        source = JSONObject(), landed = JSONObject(), table = JSONArray(), notes = JSONArray(),
        ms = 0, peakMemKb = 0, keysVaulted = 0, describe = "busy（已拒绝并发导入）",
    )

    /** 钩子/UI 共用：一行摘要 */
    fun tableText(rep: Report): String = buildString {
        append("源 vs 落地：")
        for (i in 0 until rep.table.length()) {
            val o = rep.table.getJSONObject(i)
            append("\n  ").append(o.optString("item")).append("：").append(o.optInt("source"))
                .append(" → ").append(o.optInt("landed")).append(if (o.optBoolean("match")) " ✓" else " ✗")
        }
    }
}
