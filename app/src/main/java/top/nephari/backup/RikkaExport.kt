package top.nephari.backup

import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.Prefs
import top.nephari.data.ConversationRepo
import top.nephari.data.ModelStore
import top.nephari.data.NephariDb
import top.nephari.data.PersonaStore
import top.nephari.data.SearchStore
import top.nephari.data.SlotRole
import top.nephari.data.WorkspaceStore
import top.nephari.memory.MemoryStore
import top.nephari.security.SecretStore
import java.io.File
import java.security.MessageDigest
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/**
 * ★★ 乙-17（r208 · 0.7.73-rikkaexport）：**外部备份包 ② 导出**（反方向）
 *
 * 口径（内部设计文档 §「外部备份包」）：
 *   · 把「我们的数据」写成 **外部认得的包**：`zip(settings.json + rikka_hub.db + upload/ + skills/)`
 *   · ★★ **明文护栏**：导出前**强确认** · ★ **默认不带 key**（要带再勾一次）· 文件名标 **`-plain`** · 提示**用完尽快删**
 *   · ★ **AGPL 纪律**：外部实现为 AGPL-3.0 ⇒ **只照字段/结构，✗ 未引用任何外部实现**（本文件全部自研）
 *   · ★ **诚实纪律**：搬不了的**如实列**（FTS5 / 思考段 / 共享 scope …），✗ 不假装全
 *
 * 同构库（17 表 · 照真包实测 schema 复刻，见 内部设计文档）：
 *   `ConversationEntity` · `message_node`（消息树；实测 **一 node 一条消息**）· `message_fts`(FTS5)
 *   `MemoryEntity` · `workspaces` · `managed_files` ＋ ⚠️ Room `room_master_table`（identity_hash）／`android_metadata`
 *
 * ★ key：一律走 [SecretStore]；默认**空串占位**（不带 key）；勾了带 ⇒ 才写明文 apiKey（**故文件名带 -plain**）。
 */
object RikkaExport {

    private const val TAG = "NephariRikkaExp"

    /** ★ 从真包 `rikka_hub.db` 实测：Room schema identity hash（外部会核它） */
    const val ROOM_IDENTITY_HASH = "049f05fd92fc292b92c652743f056693"
    /** Room DB version（真包 `PRAGMA user_version`） */
    const val DB_USER_VERSION = 25
    const val ANDROID_LOCALE = "zh_CN"

    /** 外部的 avatar 多态序列化名（真包实测）—— ✗ 不是抄代码，是**数据格式字段** */
    private const val AVATAR_IMAGE = "me.rerere.rikkahub.data.model.Avatar.Image"

    /** 包名前缀（清理时认它）＋ ★ 文件名必带 `-plain` */
    private const val PREFIX = "rikkahub-backup"
    const val PLAIN_TAG = "-plain"

    // =====================================================================================
    // 报告
    // =====================================================================================

    data class Report(
        val ok: Boolean,
        val error: String,
        val file: String,
        val bytes: Long,
        val path: String,
        val md5: String,
        /** 本次是否带了 key（★ 默认 false） */
        val withKeys: Boolean,
        /** 写进 settings.json 的**非空 apiKey 数**（不带 key ⇒ 0） */
        val keyCount: Int,
        /** 各表 / 目录行数 */
        val tables: JSONObject,
        /** 内容清单（人格/会话/消息/记忆/附件/连接/key/技能） */
        val counts: JSONObject,
        /** 如实说明 */
        val notes: JSONArray,
        val integrity: String,
        val ms: Long,
    ) {
        val plain: Boolean get() = true
    }

    // =====================================================================================
    // 入口（★ 护栏在门口）
    // =====================================================================================

    /**
     * 导出同构包。
     *
     * ★★ **护栏（硬）**：
     *   1. `confirmed` 必须为 `true` —— **强确认**（"这是明文、含 N 把 key，确认导出？"）。否则**直接拒**。
     *   2. `includeKeys` 默认为 `false` —— **默认不带 key**；要带**必须再显式勾一次**。
     *   3. 产出**文件名带 `-plain`**；返回里 `plain=true` —— 调用方据此提示「用完尽快删」。
     */
    fun export(ctx: Context, includeKeys: Boolean = false, confirmed: Boolean = false): Report {
        if (!confirmed) {
            return fail("✗ 拒绝导出：这是【明文】包 ⇒ 必须先强确认（confirmed=true）。未产出任何文件。")
        }
        val t0 = System.currentTimeMillis()
        return try {
            Prefs.init(ctx)
            MemoryStore.init(ctx)
            ConversationRepo.init(ctx)
            PersonaStore.init(ctx)          // 连带 WorkspaceStore
            ModelStore.ensureInit(ctx)
            runCatching { SearchStore.init(ctx) }
            SecretStore.init(ctx)

            val notes = JSONArray()

            // ---------- 1) 源数据 ----------
            val personas = PersonaStore.list()
            val workspaces = WorkspaceStore.list()
            val convs = ConversationRepo.listAll()
            val memories = MemoryStore.listAll(100_000, includeArchived = true)
            val conns = ModelStore.connections()

            // 附件：从消息 attachments / 人格头像收集文件名 → 只收真存在的
            val attachments = LinkedHashSet<String>()

            // ---------- 2) 映射：我们的 id → 外部的 uuid ----------
            val wsUuid = HashMap<Long, String>()
            workspaces.forEach { wsUuid[it.id] = uuid() }

            val personaUuid = HashMap<Long, String>()
            val assistantOfPersona = LinkedHashMap<Long, JSONObject>()
            val usedUuids = HashSet<String>()
            personas.forEach { p ->
                val extras = runCatching { JSONObject(p.extras) }.getOrNull() ?: JSONObject()
                var id = extras.optString("id")
                if (id.isBlank() || !usedUuids.add(id)) { id = uuid(); usedUuids.add(id) }
                personaUuid[p.id] = id
                assistantOfPersona[p.id] = extras.put("id", id)
            }

            // 连接 → provider uuid；模型 → model uuid
            val providerUuid = HashMap<String, String>()
            val modelUuid = HashMap<String, String>()   // "connId|modelId" → uuid
            conns.forEach { c ->
                providerUuid[c.id] = uuid()
                c.models.forEach { m -> modelUuid[c.id + "|" + m.modelId] = uuid() }
            }
            fun modelUuidOfRef(ref: String): String? {
                if (ref.isBlank()) return null
                conns.forEach { c -> c.models.forEach { m -> if (m.modelId == ref) return modelUuid[c.id + "|" + m.modelId] } }
                return null
            }
            fun mainModelUuid(): String? {
                val r = ModelStore.refOf(SlotRole.MAIN) ?: return null
                return modelUuid[r.connectionId + "|" + r.modelId]
            }
            val mainUuid = mainModelUuid()

            // ---------- 3) settings.json ----------
            val settings = buildSettings(
                personas, assistantOfPersona, personaUuid, wsUuid, attachments,
                conns, providerUuid, modelUuid, mainUuid, includeKeys, notes,
            )

            // ---------- 4) 消息树 / 会话 / 记忆 / 附件映射 ----------
            val nodes = JSONArray()
            val convRows = JSONArray()
            var msgRows = 0
            var isoMsgObjects = 0
            var toolParts = 0

            val ourDb = NephariDb(ctx).readableDatabase
            for (c in convs) {
                // ★ 会话 uuid 只生成一次 ⇒ 消息树的 conversation_id 与 ConversationEntity.id **必须一致**（外键）
                val cid = convIdString(c.id)
                val msgs = readMessages(ourDb, c.id)
                msgRows += msgs.size
                val build = buildNodes(cid, msgs, attachments)
                for (i in 0 until build.nodes.length()) nodes.put(build.nodes.getJSONObject(i))
                isoMsgObjects += build.isoObjects
                toolParts += build.toolParts

                val aid = assistantForConv(ourDb, c.id, personaUuid)
                convRows.put(JSONObject().apply {
                    put("id", cid)
                    put("assistant_id", aid)
                    put("title", c.title)
                    put("create_at", c.updatedAt)      // 只有 updatedAt ⇒ 两项都用它（如实）
                    put("update_at", c.updatedAt)
                })
            }

            // 记忆：owner → persona uuid；0 / 共享 ⇒ "__global__"（外部无 scope 概念）
            val memRows = JSONArray()
            memories.forEach { m ->
                val aid = personaUuid[m.owner] ?: "__global__"
                memRows.put(JSONObject().apply { put("assistant_id", aid); put("content", m.content) })
            }

            // 附件文件清单：★ 收 upload/ 下**全部**文件（附件＋头像都在这；与 managed_files 一一对应）
            val files = (uploadDir(ctx).listFiles()?.filter { it.isFile } ?: emptyList()).sortedBy { it.name }
            attachments.forEach { name ->
                if (!File(uploadDir(ctx), name).isFile) notes.put("· 附件 `$name` 被引用但文件不在 ⇒ 未打进包（如实）")
            }

            // ---------- 5) 建同构 DB ----------
            val dbFile = File(ctx.cacheDir, "rikka-export.db")
            runCatching { dbFile.delete() }
            val dbr = buildDb(dbFile, convRows, nodes, memRows, workspaces, wsUuid, files)
            val integrity = dbr.integrity

            // ---------- 6) 打包 ----------
            val name = "$PREFIX-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + PLAIN_TAG + ".zip"
            val out = File(BackupManager.localDir(ctx), name)
            ZipOutputStream(out.outputStream().buffered()).use { zos ->
                zos.putNextEntry(ZipEntry("settings.json"))
                zos.write(settings.toString(2).toByteArray(Charsets.UTF_8)); zos.closeEntry()
                zos.putNextEntry(ZipEntry("rikka_hub.db"))
                zos.write(dbFile.readBytes()); zos.closeEntry()
                files.forEach { f ->
                    zos.putNextEntry(ZipEntry("upload/" + f.name))
                    zos.write(f.readBytes()); zos.closeEntry()
                }
                val skills = copyOurSkills(ctx, zos)
                if (skills > 0) notes.put("· 技能：$skills 个文件已打进 `skills/`")
                else notes.put("· 技能：我们没有技能系统 ⇒ 包内 `skills/` 为空（如实）")
            }
            runCatching { dbFile.delete() }

            val counts = JSONObject().apply {
                put("人格(assistants)", personas.size)
                put("模型连接(providers)", conns.size)
                put("会话(ConversationEntity)", convs.size)
                put("消息(展开)", isoMsgObjects)
                put("工具段(tool parts)", toolParts)
                put("消息(我们库行数)", msgRows)
                put("记忆(MemoryEntity)", memories.size)
                put("工作区(workspaces)", workspaces.size)
                put("附件(managed_files)", files.size)
                put("key(非空)", settingsKeyCount(settings))
                put("技能(skills)", skillCount(ctx))
            }
            val tables = JSONObject().apply {
                put("ConversationEntity", convs.size)
                put("message_node", nodes.length())
                put("message_fts", if (dbr.ftsCreated) nodes.length() else -1)
                put("MemoryEntity", memories.size)
                put("workspaces", workspaces.size)
                put("managed_files", files.size)
                put("GenMediaEntity", 0); put("favorites", 0); put("conversation_folder", 0)
                put("room_master_table", 1); put("android_metadata", 1)
                put("upload/", files.size); put("skills/", skillCount(ctx))
            }

            // ---------- 7) 如实说明 ----------
            notes.put("· ★★ 这是 **RikkaHub 同构包（明文）**：文件名带 `$PLAIN_TAG`。**里面所有内容/凭据都不加密，用完请尽快删除！**")
            if (includeKeys) notes.put("· ★ key：**带了** ${settingsKeyCount(settings)} 把（明文 apiKey 直接写进 settings.json —— RikkaHub 只认明文）")
            else notes.put("· ★ key：**默认不带**（apiKey 全为空串占位）—— 要带请在导出前勾「带上密钥」并再确认一次")
            notes.put("· 消息树：RikkaHub 用 `message_node`(树) + `message_fts`(FTS5)；我们的**工具结果独立成行**模型 ⇒ 导成 assistant 消息的 `part(type=tool)`（读回能拆回 tool 行，条数对得上）")
            if (dbr.ftsCreated) notes.put("· FTS5 索引：★ 已建 `message_fts` 并灌入索引（文本 = 节点正文 + 标题；`tokenize='simple'`，与真包同）")
            else notes.put("· ★ **FTS5 未建**（如实）：**Android 系统 SQLite 不带 FTS5 模块**（实测 `no such module: fts5`）⇒ 未建 `message_fts`。RikkaHub 侧恢复后**全文搜索需自行重建索引**；**其余 16 表齐全**。✗ 不假造（用普通表冒充 vtable 会让 `MATCH` 报错）")
            notes.put("· FTS5 索引文本 = 该节点消息正文 + 标题；`tokenize='simple'`（与真包同）")
            notes.put("· 未搬的源表：`GenMediaEntity` / `favorites` / `conversation_folder` —— 我们**本来就没有**对应结构 ⇒ 出表但不填（与真包一样是 0 行）")
            notes.put("· 记忆 **scope / 共享关系**在 RikkaHub 格式里**没有位置** ⇒ 只带 `assistant_id`(归属)＋正文；★ 共享台账（share:x）**不进同构包**（我们的**原生包**才带）。要完整搬共享关系请用原生包")
            // ★★ r210（乙-19）：用户档案 —— 如实：同构包**不带它**（外部架构里没有这个位置；✗ 不加旁路文件）
            notes.put("· ★ 用户档案（名字/称呼/头像/简介/自定义条目）：**不带** —— RikkaHub 的库里**没有这个位置**（只有 assistant 的 name/avatar），⇒ **放不了就丢**（✗ 不加旁路文件）。档案要随包走请用**原生包**（它带）")
            notes.put("· 思考段（reasoning）**会进包**（写成 `part(type=reasoning)`）；附件写成 `part(type=image/document)`")
            notes.put("· `room_master_table.identity_hash` 照真包填 `$ROOM_IDENTITY_HASH`（RikkaHub 靠它验库身份）；★ 若对方 App 版本变了，该 hash 会不匹配 ⇒ 可能被拒（如实记）")
            notes.put("· 会话 `create_at`：我们库里只存了 `updated_at` ⇒ `create_at` 用同一个值（如实，✗ 不编造）")

            val md5 = md5Of(out)
            val rep = Report(
                ok = true, error = "", file = name, bytes = out.length(), path = out.absolutePath, md5 = md5,
                withKeys = includeKeys, keyCount = settingsKeyCount(settings),
                tables = tables, counts = counts, notes = notes, integrity = integrity,
                ms = System.currentTimeMillis() - t0,
            )
            Log.i(TAG, "导出同构包 ✓ $name ${out.length()}B（带 key=$includeKeys · key ${rep.keyCount} 把 · ${rep.ms}ms · integrity=$integrity）")
            runCatching { File(ctx.filesDir, "last-rikkaexport.json").writeText(reportJson(rep).toString(2)) }
            rep
        } catch (e: Exception) {
            Log.e(TAG, "导出同构包失败", e)
            fail("导出失败：${e.message}")
        }
    }

    private fun fail(msg: String): Report = Report(
        ok = false, error = msg, file = "", bytes = 0, path = "", md5 = "",
        withKeys = false, keyCount = 0, tables = JSONObject(), counts = JSONObject(),
        notes = JSONArray(), integrity = "", ms = 0,
    )

    // =====================================================================================
    // settings.json（★ 照字段映射，✗ 不抄代码）
    // =====================================================================================

    private fun buildSettings(
        personas: List<top.nephari.data.Persona>,
        assistantOfPersona: Map<Long, JSONObject>,
        personaUuid: Map<Long, String>,
        wsUuid: Map<Long, String>,
        attachments: MutableSet<String>,
        conns: List<top.nephari.data.Connection>,
        providerUuid: Map<String, String>,
        modelUuid: Map<String, String>,
        mainUuid: String?,
        includeKeys: Boolean,
        notes: JSONArray,
    ): JSONObject {
        val assistants = JSONArray()
        for (p in personas) {
            val a = assistantOfPersona[p.id] ?: JSONObject()
            a.put("id", personaUuid[p.id] ?: uuid())
            a.put("name", p.name)
            a.put("chatModelId", modelRefUuid(p.modelRef, conns, modelUuid) ?: mainUuid ?: "")
            a.put("systemPrompt", p.systemPrompt)
            a.put("workspaceId", wsUuid[p.workspaceId] ?: "")
            a.put("tags", runCatching { JSONArray(p.tags) }.getOrElse { JSONArray() })
            a.put("avatar", avatarObj(p.avatar, attachments))
            // 缺的键补默认（外部的 kotlinx 反序列化需要这些字段在场）
            fillAssistantDefaults(a)
            assistants.put(a)
        }

        val providers = JSONArray()
        conns.forEach { c ->
            val models = JSONArray()
            c.models.forEach { m ->
                models.put(JSONObject().apply {
                    put("id", modelUuid[c.id + "|" + m.modelId] ?: uuid())
                    put("modelId", m.modelId)
                    put("displayName", m.modelId)
                    put("type", "CHAT")
                    put("inputModalities", JSONArray().put("TEXT"))
                })
            }
            val key = if (includeKeys) runCatching { SecretStore.get(SecretStore.connKey(c.id)) }.getOrDefault("") else ""
            providers.put(JSONObject().apply {
                put("type", providerType(c.baseUrl))
                put("id", providerUuid[c.id] ?: uuid())
                put("enabled", true)
                put("name", c.name.ifBlank { c.vendor.ifBlank { "连接" } })
                put("models", models)
                // ★ 乙-23 修①：外部的 BalanceOption 是【非空对象】（它自己永远写成对象，从不写 null）
                //   写 null ⇒ 反序列化当场抛 JsonDecodingException。本机无余额配置 ⇒ 填它的默认值（按源有再说）。
                put("balanceOption", JSONObject().apply {
                    put("enabled", false)
                    put("apiPath", "/credits")
                    put("resultPath", "data.total_usage")
                })
                put("apiKey", key)
                put("baseUrl", c.baseUrl)
                put("chatCompletionsPath", "/chat/completions")
                put("useResponseApi", false)
                put("includeHistoryReasoning", false)
                put("responsesPath", "/responses")
            })
        }

        // TTS：把我们选中的那家写一条
        val ttsProviders = JSONArray()
        val vid = Prefs.ttsVendorId
        if (vid.isNotBlank() && vid != "system") {
            val tKey = if (includeKeys) runCatching { Prefs.ttsKey(vid) }.getOrDefault("") else ""
            ttsProviders.put(JSONObject().apply {
                put("type", vid)
                put("id", uuid())
                put("name", vid)
                put("apiKey", tKey)
                put("baseUrl", Prefs.ttsBase(vid))
                put("model", Prefs.ttsModel(vid))
                put("voice", Prefs.ttsVoice(vid))
            })
        }

        // 搜索：把启用/已配的那家写一条
        val searchServices = JSONArray()
        runCatching {
            SearchStore.all().forEach { sp ->
                val sKey = if (includeKeys) runCatching { SearchStore.effectiveKey(sp) }.getOrDefault("") else ""
                searchServices.put(JSONObject().apply {
                    put("type", sp.kind)
                    put("id", uuid())
                    put("apiKey", sKey)
                    put("summary", sp.enabled)
                })
            }
        }
        if (searchServices.length() == 0) notes.put("· 搜索：本机没有可导的搜索服务 ⇒ `searchServices` 为空")

        return JSONObject().apply {
            put("dynamicColor", false)
            put("themeId", "ocean")
            put("customThemes", JSONArray())
            put("developerMode", false)
            put("displaySetting", JSONObject())
            put("networkSetting", JSONObject())
            put("favoriteModels", JSONArray())
            put("chatModelId", mainUuid ?: "")
            put("fastModelId", mainUuid ?: "")
            put("fastModelReasoningLevel", "auto")
            put("imageGenerationModelId", mainUuid ?: "")
            put("titlePrompt", "")
            put("translateModeId", mainUuid ?: "")
            put("translatePrompt", "")
            put("translateThinkingBudget", -1)
            put("enableSuggestion", false)
            put("suggestionPrompt", "")
            put("ocrModelId", modelRefUuid(ModelStore.refOf(SlotRole.VISION)?.modelId ?: "", conns, modelUuid) ?: mainUuid ?: "")
            put("ocrPrompt", "")
            put("compressModelId", modelRefUuid(ModelStore.refOf(SlotRole.COMPRESS)?.modelId ?: "", conns, modelUuid) ?: mainUuid ?: "")
            put("compressPrompt", "")
            put("assistantId", assistants.optJSONObject(0)?.optString("id") ?: "")
            put("providers", providers)
            put("assistants", assistants)
            put("assistantTags", JSONArray())
            put("searchServices", searchServices)
            put("searchCommonOptions", JSONObject().apply { put("resultSize", 10) })
            put("searchServiceSelected", 0)
            put("mcpServers", JSONArray())
            put("webDavConfig", JSONObject())
            put("s3Config", JSONObject())
            put("ttsProviders", ttsProviders)
            put("selectedTTSProviderId", ttsProviders.optJSONObject(0)?.optString("id") ?: "")
            put("defaultTTSPlaybackSpeed", 1.0)
            put("asrProviders", JSONArray())
            // ★ 乙-23 修②：selectedASRProviderId 类型是【可空 Uuid】⇒ 空串 "" 会被 UuidSerializer 拒；无就用 null。
            put("selectedASRProviderId", JSONObject.NULL)
            put("modeInjections", JSONArray())
            put("lorebooks", JSONArray())
            put("quickMessages", JSONArray())
            put("webServerEnabled", false)
            put("webServerPort", 8080)
            put("webServerJwtEnabled", false)
            put("webServerAccessPassword", "")
            put("webServerLocalhostOnly", true)
            put("backupReminderConfig", JSONObject().apply { put("enabled", false); put("intervalDays", 1); put("lastBackupTime", 0) })
            put("launchCount", 0)
            put("sponsorAlertDismissedAt", 0)
        }
    }

    private fun modelRefUuid(ref: String, conns: List<top.nephari.data.Connection>, modelUuid: Map<String, String>): String? {
        if (ref.isBlank()) return null
        conns.forEach { c -> c.models.forEach { m -> if (m.modelId == ref) return modelUuid[c.id + "|" + m.modelId] } }
        return null
    }

    /** 从 baseUrl 猜 provider type（外部用 openai/claude/google 三类；不知道 ⇒ openai 兜底） */
    private fun providerType(baseUrl: String): String {
        val h = runCatching { java.net.URI(baseUrl.trim()).host ?: "" }.getOrDefault("").lowercase()
        return when {
            h.contains("anthropic") || h.contains("claude") -> "claude"
            h.contains("googleapis") || h.contains("generativelanguage") -> "google"
            else -> "openai"
        }
    }

    private fun avatarObj(path: String, attachments: MutableSet<String>): JSONObject {
        val url = if (path.isNotBlank()) {
            val name = path.substringAfterLast('/')
            if (name.isNotBlank()) attachments.add(name)
            "file:///data/user/0/me.rerere.rikkahub/files/upload/$name"
        } else ""
        return JSONObject().apply { put("type", AVATAR_IMAGE); put("url", url) }
    }

    private fun fillAssistantDefaults(a: JSONObject) {
        fun d(k: String, v: Any?) { if (!a.has(k) || a.isNull(k)) a.put(k, v ?: JSONObject.NULL) }
        d("useAssistantAvatar", true)
        d("temperature", JSONObject.NULL)
        d("topP", JSONObject.NULL)
        d("contextMessageLimit", 512)
        d("streamOutput", true)
        d("enableMemory", true)
        d("useGlobalMemory", false)
        d("enableRecentChatsReference", false)
        d("messageTemplate", "{{ message }}")
        d("presetMessages", JSONArray())
        d("quickMessageIds", JSONArray())
        d("regexes", JSONArray())
        d("reasoningLevel", "auto")
        d("maxTokens", JSONObject.NULL)
        d("customHeaders", JSONArray())
        d("customBodies", JSONArray())
        d("mcpServers", JSONArray())
        d("localTools", JSONArray())
        d("enableWebSearch", false)
        d("background", JSONObject.NULL)
        d("backgroundOpacity", 1.0)
        d("useGradientBackground", false)
        d("modeInjectionIds", JSONArray())
        d("lorebookIds", JSONArray())
        d("enabledSkills", JSONArray())
        d("enableTimeReminder", false)
        d("timeReminderIntervalMinutes", 60)
        d("allowConversationSystemPrompt", true)
        d("allowConversationPromptInjection", true)
    }

    // =====================================================================================
    // 消息树 / 会话
    // =====================================================================================

    private data class RawMsg(
        val id: Long, val seq: Long, val role: String, val content: String,
        val toolCalls: String?, val toolCallId: String?, val toolName: String?, val cmd: String?,
        val reasoning: String?, val attachments: String?, val createdAt: Long,
    )

    private fun readMessages(db: SQLiteDatabase, convId: Long): List<RawMsg> {
        val out = ArrayList<RawMsg>()
        runCatching {
            db.rawQuery(
                "SELECT id,seq,role,content,tool_calls,tool_call_id,tool_name,cmd,reasoning,attachments,created_at " +
                    "FROM messages WHERE conv_id=? ORDER BY seq ASC",
                arrayOf(convId.toString()),
            ).use { r ->
                while (r.moveToNext()) out += RawMsg(
                    r.getLong(0), r.getLong(1), r.getString(2) ?: "user", r.getString(3) ?: "",
                    r.getString(4), r.getString(5), r.getString(6), r.getString(7),
                    r.getString(8), r.getString(9), r.getLong(10),
                )
            }
        }
        return out
    }

    private class BuiltNodes(val nodes: JSONArray, val isoObjects: Int, val toolParts: Int)

    /**
     * ★ 我们的消息（扁平、工具结果独立成行）⇒ 外部消息树。
     *   实测：真包 `message_node` **一 node 一条消息**、`node_index` 递增 ⇒ 一一对应。
     *   · assistant 行 + 其下 tool 行 ⇒ **一条** assistant 消息（parts：reasoning / text / tool）
     *   · 这样读回时 assistant(1) + tool(N) 与源行数一一对上（条数不丢不增）
     */
    private fun buildNodes(cid: String, msgs: List<RawMsg>, attachments: MutableSet<String>): BuiltNodes {
        val nodes = JSONArray()
        var idx = 0
        var iso = 0
        var tools = 0
        var lastParts: JSONArray? = null
        var lastCreated = 0L

        fun push(node: JSONObject) { nodes.put(node) }

        for (m in msgs) {
            when (m.role) {
                "tool" -> {
                    val host = lastParts
                    if (host != null) {
                        host.put(toolPart(m)); tools++
                    } else {
                        // 前面没有 assistant ⇒ 自造一条承载（少见；保持 1:1）
                        val parts = JSONArray().apply { put(toolPart(m)) }
                        tools++
                        push(node(cid, idx++, msg(assistantMsgId(), "assistant", parts, m.createdAt)))
                        iso++; lastParts = parts; lastCreated = m.createdAt
                    }
                }
                "assistant" -> {
                    val parts = JSONArray()
                    if (!m.reasoning.isNullOrBlank()) parts.put(reasonPart(m.reasoning, m.createdAt))
                    if (m.content.isNotBlank()) parts.put(textPart(m.content))
                    collectAttachParts(m.attachments, attachments).forEach { parts.put(it) }
                    push(node(cid, idx++, msg(assistantMsgId(), "assistant", parts, m.createdAt)))
                    iso++; lastParts = parts; lastCreated = m.createdAt
                }
                else -> { // user / system
                    val parts = JSONArray()
                    if (m.content.isNotBlank()) parts.put(textPart(m.content))
                    collectAttachParts(m.attachments, attachments).forEach { parts.put(it) }
                    push(node(cid, idx++, msg(uuid(), m.role.ifBlank { "user" }, parts, m.createdAt)))
                    iso++; lastParts = null; lastCreated = m.createdAt
                }
            }
        }
        return BuiltNodes(nodes, iso, tools)
    }

    private fun assistantForConv(db: SQLiteDatabase, convId: Long, personaUuid: Map<Long, String>): String {
        val pid = runCatching {
            db.rawQuery("SELECT persona_id FROM conversations WHERE id=?", arrayOf(convId.toString()))
                .use { if (it.moveToFirst()) it.getLong(0) else 0L }
        }.getOrDefault(0L)
        return personaUuid[pid] ?: "__global__"
    }

    private fun node(cid: String, index: Int, message: JSONObject): JSONObject = JSONObject().apply {
        put("id", uuid())
        put("conversation_id", cid)
        put("node_index", index)
        put("messages", JSONArray().put(message))
        put("select_index", 0)
    }

    // 会话 uuid：由 buildNodes 调用者在外层 put 的 conversation_id 需与 convRows 的 id 一致。
    // ⇒ 这里用一个「按 convId 稳定」的映射（同一会话内一致即可；跨表一致由调用点保证）。
    private val convIdMap = HashMap<Long, String>()
    private fun convIdString(convId: Long): String = convIdMap.getOrPut(convId) { uuid() }

    private fun assistantMsgId(): String = uuid()

    private fun msg(id: String, role: String, parts: JSONArray, createdAt: Long): JSONObject = JSONObject().apply {
        put("id", id)
        put("role", role)
        put("parts", parts)
        put("annotations", JSONArray())
        put("createdAt", ts(createdAt))
        put("finishedAt", JSONObject.NULL)
        put("modelId", JSONObject.NULL)
        put("usage", JSONObject.NULL)
        put("translation", JSONObject.NULL)
    }

    private fun textPart(text: String): JSONObject =
        JSONObject().apply { put("type", "text"); put("text", text); put("metadata", JSONObject.NULL) }

    private fun reasonPart(reasoning: String, createdAt: Long): JSONObject = JSONObject().apply {
        put("type", "reasoning"); put("reasoning", reasoning)
        // ★ 乙-23 修③：Reasoning 的 createdAt/finishedAt 是 kotlin.time.Instant ⇒ 必须带时区偏移。
        //   用**按 UTC 换算**的 ISO-8601（…Z），✗ 不能把本地时间贴个 Z（会显示「思考了 -28274 秒」）。
        //   我们没存 finishedAt ⇒ 如实填成与 createdAt 同时刻（时长 0）。
        val t = tsInstant(createdAt)
        put("createdAt", t); put("finishedAt", t); put("metadata", JSONObject.NULL)
    }

    private fun toolPart(m: RawMsg): JSONObject = JSONObject().apply {
        put("type", "tool")
        put("toolCallId", m.toolCallId ?: "")
        put("toolName", m.toolName ?: "")
        put("input", m.cmd ?: "")
        put("output", JSONArray().put(JSONObject().apply { put("type", "text"); put("text", m.content) }))
    }

    private fun collectAttachParts(json: String?, into: MutableSet<String>): List<JSONObject> {
        if (json.isNullOrBlank()) return emptyList()
        val arr = runCatching { JSONArray(json) }.getOrNull() ?: return emptyList()
        val out = ArrayList<JSONObject>()
        for (i in 0 until arr.length()) {
            val name = arr.optString(i).takeIf { it.isNotBlank() } ?: continue
            into.add(name)
            val ext = name.substringAfterLast('.', "").lowercase()
            val type = if (ext in listOf("png", "jpg", "jpeg", "webp", "gif", "bmp")) "image" else "document"
            out += JSONObject().apply {
                put("type", type)
                put("url", "file:///data/user/0/me.rerere.rikkahub/files/upload/$name")
                put("metadata", JSONObject.NULL)
            }
        }
        return out
    }

    // =====================================================================================
    // 同构 DB
    // =====================================================================================

    private val DDL = listOf(
        // ⚠️ `android_metadata`：Android 的 SQLiteDatabase **打开时会自动建**（带默认 locale）⇒ 这里✗不能建，稍后只改写它
        "CREATE TABLE `ConversationEntity` (`id` TEXT NOT NULL, `assistant_id` TEXT NOT NULL, `title` TEXT NOT NULL, `nodes` TEXT NOT NULL, `create_at` INTEGER NOT NULL, `update_at` INTEGER NOT NULL, `suggestions` TEXT NOT NULL DEFAULT '[]', `is_pinned` INTEGER NOT NULL DEFAULT 0, `custom_system_prompt` TEXT NOT NULL DEFAULT '', `mode_injection_ids` TEXT NOT NULL DEFAULT '[]', `lorebook_ids` TEXT NOT NULL DEFAULT '[]', `workspace_cwd` TEXT NOT NULL DEFAULT '', `folder_id` TEXT NOT NULL DEFAULT '', PRIMARY KEY(`id`))",
        "CREATE TABLE `MemoryEntity` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `assistant_id` TEXT NOT NULL, `content` TEXT NOT NULL)",
        "CREATE TABLE `GenMediaEntity` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `path` TEXT NOT NULL, `model_id` TEXT NOT NULL, `prompt` TEXT NOT NULL, `create_at` INTEGER NOT NULL, `type` TEXT NOT NULL DEFAULT 'image_generation', `source_paths` TEXT)",
        "CREATE TABLE `message_node` (`id` TEXT NOT NULL, `conversation_id` TEXT NOT NULL, `node_index` INTEGER NOT NULL, `messages` TEXT NOT NULL, `select_index` INTEGER NOT NULL, PRIMARY KEY(`id`), FOREIGN KEY(`conversation_id`) REFERENCES `ConversationEntity`(`id`) ON UPDATE NO ACTION ON DELETE CASCADE )",
        "CREATE TABLE `managed_files` (`id` INTEGER PRIMARY KEY AUTOINCREMENT NOT NULL, `folder` TEXT NOT NULL, `relative_path` TEXT NOT NULL, `display_name` TEXT NOT NULL, `mime_type` TEXT NOT NULL, `size_bytes` INTEGER NOT NULL, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL)",
        "CREATE TABLE `favorites` (`id` TEXT NOT NULL, `type` TEXT NOT NULL, `ref_key` TEXT NOT NULL, `ref_json` TEXT NOT NULL, `snapshot_json` TEXT NOT NULL, `meta_json` TEXT, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        "CREATE TABLE room_master_table (id INTEGER PRIMARY KEY, identity_hash TEXT)",
        "CREATE TABLE `workspaces` (`id` TEXT NOT NULL, `name` TEXT NOT NULL, `root` TEXT NOT NULL, `shell_status` TEXT NOT NULL, `created_at` INTEGER NOT NULL, `updated_at` INTEGER NOT NULL, `last_access_at` INTEGER, `tool_approvals` TEXT NOT NULL DEFAULT '{}', `shell_compatibility_mode` INTEGER NOT NULL DEFAULT 0, PRIMARY KEY(`id`))",
        "CREATE TABLE `conversation_folder` (`id` TEXT NOT NULL, `assistant_id` TEXT NOT NULL, `name` TEXT NOT NULL, `sort_index` INTEGER NOT NULL DEFAULT 0, `create_at` INTEGER NOT NULL, PRIMARY KEY(`id`))",
        "CREATE INDEX `index_message_node_conversation_id` ON `message_node` (`conversation_id`)",
        "CREATE UNIQUE INDEX `index_managed_files_relative_path` ON `managed_files` (`relative_path`)",
        "CREATE INDEX `index_managed_files_folder` ON `managed_files` (`folder`)",
        "CREATE UNIQUE INDEX `index_favorites_ref_key` ON `favorites` (`ref_key`)",
        "CREATE INDEX `index_favorites_type` ON `favorites` (`type`)",
        "CREATE INDEX `index_favorites_created_at` ON `favorites` (`created_at`)",
        "CREATE UNIQUE INDEX `index_workspaces_root` ON `workspaces` (`root`)",
        "CREATE INDEX `index_workspaces_updated_at` ON `workspaces` (`updated_at`)",
        "CREATE INDEX `index_conversation_folder_assistant_id` ON `conversation_folder` (`assistant_id`)",
    )

    /**
     * ★ FTS5 全文索引表（照真包）。
     *   ⚠️ **平台事实**：Android 系统 SQLite（`android.database.sqlite`）**不带 FTS5 模块**
     *   （实测 `no such module: fts5`）—— 外部是自己打包的 SQLite 才能建 FTS5。
     *   ⇒ ★ **尽力建；建不了不假造，如实记**（用普通表冒充 vtable 会让 `MATCH` 报错，更糟）。
     */
    private const val FTS_DDL =
        "CREATE VIRTUAL TABLE message_fts USING fts5(text, node_id UNINDEXED, message_id UNINDEXED, conversation_id UNINDEXED, title UNINDEXED, update_at UNINDEXED, tokenize='simple')"

    private class DbResult(val integrity: String, val ftsCreated: Boolean)

    /** 建同构库 ⇒ `PRAGMA integrity_check` 原文 ＋ FTS5 是否建成 */
    private fun buildDb(
        file: File,
        convs: JSONArray,
        nodes: JSONArray,
        mems: JSONArray,
        workspaces: List<top.nephari.data.Workspace>,
        wsUuid: Map<Long, String>,
        files: List<File>,
    ): DbResult {
        val db = SQLiteDatabase.openOrCreateDatabase(file, null)
        try {
            DDL.forEach { db.execSQL(it) }
            val ftsOk = runCatching { db.execSQL(FTS_DDL) }.isSuccess

            // 会话
            for (i in 0 until convs.length()) {
                val c = convs.getJSONObject(i)
                db.execSQL(
                    "INSERT INTO `ConversationEntity`(id,assistant_id,title,nodes,create_at,update_at,suggestions,is_pinned,custom_system_prompt,mode_injection_ids,lorebook_ids,workspace_cwd,folder_id) VALUES(?,?,?,'[]',?,?,'[]',0,'','[]','[]','','')",
                    arrayOf<Any?>(c.optString("id"), c.optString("assistant_id"), c.optString("title"), c.optLong("create_at"), c.optLong("update_at")),
                )
            }
            // 消息树 + FTS
            for (i in 0 until nodes.length()) {
                val n = nodes.getJSONObject(i)
                db.execSQL(
                    "INSERT INTO `message_node`(id,conversation_id,node_index,messages,select_index) VALUES(?,?,?,?,?)",
                    arrayOf<Any?>(n.optString("id"), n.optString("conversation_id"), n.optInt("node_index"), n.optString("messages"), n.optInt("select_index")),
                )
                val arr = runCatching { JSONArray(n.optString("messages")) }.getOrNull()
                val m0 = arr?.optJSONObject(0)
                val mid = m0?.optString("id") ?: ""
                val text = collectText(m0)
                if (ftsOk) {
                    db.execSQL(
                        "INSERT INTO message_fts(text,node_id,message_id,conversation_id,title,update_at) VALUES(?,?,?,?,?,?)",
                        arrayOf<Any?>(text, n.optString("id"), mid, n.optString("conversation_id"), "", System.currentTimeMillis()),
                    )
                }
            }
            // 记忆
            for (i in 0 until mems.length()) {
                val m = mems.getJSONObject(i)
                db.execSQL("INSERT INTO `MemoryEntity`(assistant_id,content) VALUES(?,?)", arrayOf<Any?>(m.optString("assistant_id"), m.optString("content")))
            }
            // 工作区
            workspaces.forEach { w ->
                val id = wsUuid[w.id] ?: uuid()
                db.execSQL(
                    "INSERT INTO `workspaces`(id,name,root,shell_status,created_at,updated_at,last_access_at,tool_approvals,shell_compatibility_mode) VALUES(?,?,?,'READY',?,?,NULL,'{}',0)",
                    arrayOf<Any?>(id, w.name, id, w.createdAt, w.createdAt),
                )
            }
            // 附件映射
            files.forEach { f ->
                db.execSQL(
                    "INSERT INTO `managed_files`(folder,relative_path,display_name,mime_type,size_bytes,created_at,updated_at) VALUES('upload',?,?,?,?,?,?)",
                    arrayOf<Any?>("upload/" + f.name, f.name, mimeOf(f.name), f.length(), f.lastModified(), f.lastModified()),
                )
            }
            // Room 元数据（★ 外部靠 identity_hash 验库身份）
            db.execSQL("INSERT INTO room_master_table(id,identity_hash) VALUES(42,?)", arrayOf<Any?>(ROOM_IDENTITY_HASH))
            // ⚠️ android_metadata 已被系统建好（默认 en_US）⇒ 清掉改成 zh_CN（与真包一致）
            runCatching {
                db.execSQL("DELETE FROM android_metadata")
                db.execSQL("INSERT INTO android_metadata(locale) VALUES(?)", arrayOf<Any?>(ANDROID_LOCALE))
            }
            db.version = DB_USER_VERSION

            val ic = runCatching {
                db.rawQuery("PRAGMA integrity_check", null).use { if (it.moveToFirst()) it.getString(0) else "（无输出）" }
            }.getOrDefault("（检查失败）")
            return DbResult(ic, ftsOk)
        } finally {
            runCatching { db.close() }
        }
    }

    private fun collectText(m: JSONObject?): String {
        if (m == null) return ""
        val sb = StringBuilder()
        val parts = m.optJSONArray("parts") ?: return ""
        for (i in 0 until parts.length()) {
            val p = parts.optJSONObject(i) ?: continue
            when (p.optString("type")) {
                "text" -> sb.append(p.optString("text")).append('\n')
                "reasoning" -> sb.append(p.optString("reasoning")).append('\n')
                "tool" -> sb.append(p.optString("input")).append('\n').append(p.optString("output")).append('\n')
            }
        }
        return sb.toString().trim()
    }

    // =====================================================================================
    // 技能 / 清理 / 工具
    // =====================================================================================

    private fun skillsRoot(ctx: Context) = File(ctx.filesDir, "skills")

    private fun skillCount(ctx: Context): Int =
        skillsRoot(ctx).takeIf { it.isDirectory }?.walkTopDown()?.count { it.isFile } ?: 0

    private fun copyOurSkills(ctx: Context, zos: ZipOutputStream): Int {
        val root = skillsRoot(ctx)
        if (!root.isDirectory) return 0
        var n = 0
        root.walkTopDown().filter { it.isFile }.take(500).forEach { f ->
            runCatching {
                val rel = f.relativeTo(root).path.replace('\\', '/')
                zos.putNextEntry(ZipEntry("skills/$rel"))
                zos.write(f.readBytes()); zos.closeEntry(); n++
            }
        }
        return n
    }

    /** ★ 清测试用的同构包（`rikkahub-backup-*-plain.zip`）；✗ 不动用户其它文件 */
    fun cleanup(ctx: Context): String {
        var n = 0
        BackupManager.localDir(ctx).listFiles { f -> f.isFile && f.name.startsWith(PREFIX) && f.name.endsWith(PLAIN_TAG + ".zip") }
            ?.forEach { if (runCatching { it.delete() }.getOrDefault(false)) n++ }
        runCatching { File(ctx.cacheDir, "rikka-export.db").delete() }
        val s = "已清同构包 $n 份（$PREFIX-*$PLAIN_TAG.zip）"
        Log.i(TAG, s)
        return s
    }

    fun reportJson(rep: Report): JSONObject = JSONObject().apply {
        put("ok", rep.ok); put("error", rep.error)
        put("file", rep.file); put("bytes", rep.bytes); put("path", rep.path); put("md5", rep.md5)
        put("plain", true); put("withKeys", rep.withKeys); put("keyCount", rep.keyCount)
        put("tables", rep.tables); put("counts", rep.counts); put("notes", rep.notes)
        put("integrity", rep.integrity); put("ms", rep.ms)
    }

    /** ★ 人话摘要：给 UI 用（导出成功后提示「用完尽快删」） */
    fun describe(rep: Report): String = if (!rep.ok) "导出失败：${rep.error}" else buildString {
        append("已导出 **明文同构包**：`").append(rep.file).append("`（").append(rep.bytes).append(" B）\n")
        append("人格 ").append(rep.counts.optInt("人格(assistants)"))
        append(" · 会话 ").append(rep.counts.optInt("会话(ConversationEntity)"))
        append(" · 消息 ").append(rep.counts.optInt("消息(展开)"))
        append(" · 记忆 ").append(rep.counts.optInt("记忆(MemoryEntity)"))
        append(" · 工作区 ").append(rep.counts.optInt("工作区(workspaces)"))
        append(" · 附件 ").append(rep.counts.optInt("附件(managed_files)"))
        append("\nkey：").append(if (rep.withKeys) "★ 带了 ${rep.keyCount} 把（明文！）" else "未带（默认，apiKey 空占位）")
        append("\nDB 完整性：").append(rep.integrity)
        append("\n⚠️ **这是明文包（文件名带 `-plain`）——用完请尽快删除！**")
    }

    // =====================================================================================
    // 小工具
    // =====================================================================================

    private fun uploadDir(ctx: Context) = File(File(ctx.filesDir, "rikka"), "upload").apply { mkdirs() }

    private fun settingsKeyCount(settings: JSONObject): Int {
        var n = 0
        fun count(a: JSONArray?) { if (a == null) return; for (i in 0 until a.length()) if (a.optJSONObject(i)?.optString("apiKey").orEmpty().isNotBlank()) n++ }
        count(settings.optJSONArray("providers"))
        count(settings.optJSONArray("ttsProviders"))
        count(settings.optJSONArray("asrProviders"))
        count(settings.optJSONArray("searchServices"))
        return n
    }

    private fun mimeOf(name: String): String = when (name.substringAfterLast('.', "").lowercase()) {
        "png" -> "image/png"; "jpg", "jpeg" -> "image/jpeg"; "webp" -> "image/webp"; "gif" -> "image/gif"
        "txt" -> "text/plain"; "md" -> "text/markdown"; "json" -> "application/json"; "pdf" -> "application/pdf"
        else -> "application/octet-stream"
    }

    private fun ts(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS", Locale.US).format(Date(if (ms > 0) ms else System.currentTimeMillis()))

    /**
     * ★ 乙-23 修③：外部格式 `kotlin.time.Instant` 用（Reasoning 段的时间戳）。
     *   ⇒ 输出**带偏移**的 ISO-8601；这里按 **UTC** 换算（epoch ms → UTC …Z），✗ 不是本地时间贴 Z。
     */
    private fun tsInstant(ms: Long): String {
        val sdf = SimpleDateFormat("yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", Locale.US)
        sdf.timeZone = TimeZone.getTimeZone("UTC")
        return sdf.format(Date(if (ms > 0) ms else System.currentTimeMillis()))
    }

    private fun uuid(): String = UUID.randomUUID().toString()

    private fun md5Of(f: File): String = runCatching {
        MessageDigest.getInstance("MD5").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
    }.getOrDefault("")
}
