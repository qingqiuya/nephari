package top.nephari.data

import android.content.ContentValues
import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.security.SecretStore

/**
 * ★★ r236（乙-47）：**MCP 服务器**库（外部 MCP 服务器 —— HTTP/SSE 型「远程」端）。
 *
 * 设计口径（任务卡 · 现状核对后落地）：
 *   · ✗ **不做 stdio 型**（手机 App 上 stdio 不现实）⇒ 只做 **HTTP/SSE 型**（远程 MCP 服务器）
 *   · 字段：名称 · 地址（URL）· 认证（可选：Bearer Token / Header）· 备注 · 启用开关
 *   · 连接与发现：`initialize` ＋ `tools/list` ⇒ 列出可用工具（名称/描述/参数 schema）
 *   · ★ 状态可视：已连接 / 连接失败（**把失败原因存下来显示** ⇒ ✗ 不静默）
 *   · ★ **凭据只走 Keystore 保险柜**（[SecretStore]，名 = `mcp_token_<id>`）—— 本表 ✗ 不落明文
 *   · ★ 只连用户**显式添加**的服务器；✗ 不内置任何；地址显示在 UI（便于核对）
 *
 * 持久化：落 `mcp_servers` 表（✗ 无内存态）⇒ 杀进程重启仍在 ✓；随备份走（新增 `mcpServers` 键，加法式）。
 */
object McpRepo {

    private var helper: NephariDb? = null

    fun init(ctx: Context) {
        if (helper == null) helper = NephariDb(ctx)
        runCatching { SecretStore.init(ctx) }
    }

    private fun db() = helper!!.writableDatabase

    /** 认证方式 */
    const val AUTH_NONE = "none"
    const val AUTH_BEARER = "bearer"
    const val AUTH_HEADER = "header"
    /** ★ 2026-10-17（MCP OAuth）：自动授权（发现 → 动态注册 → 浏览器 → 回调换 token） */
    const val AUTH_OAUTH = "oauth"

    /** 传输：auto（先 streamable 再 SSE，实现里统一 POST+SSE 解析）/ streamable / sse */
    const val TP_AUTO = "auto"

    /** 一条 MCP 服务器配置（★ 不含 token 明文 —— token 在保险柜里） */
    data class Server(
        val id: Long,
        val name: String,
        val url: String,
        val authKind: String,
        val authHeader: String,
        val note: String,
        val enabled: Boolean,
        val transport: String,
        val toolsJson: String,
        val status: String,
        val statusDetail: String,
        val lastOkAt: Long,
        val createdAt: Long,
        val updatedAt: Long,
    ) {
        val connected: Boolean get() = status == "connected"
        fun tools(): List<Tool> = McpRepo.parseTools(toolsJson)
    }

    /** 一个 MCP 工具（从 tools/list 缓存解析出来） */
    data class Tool(
        val name: String,
        val description: String,
        val inputSchema: String,   // JSON 原文（object）
    )

    /** 保险柜里的 token 名（与 id 绑定；✗ 不进 mcp_servers 表） */
    fun tokenKey(id: Long) = "mcp_token_$id"

    // ---------------- CRUD ----------------

    fun list(): List<Server> {
        val out = mutableListOf<Server>()
        db().rawQuery(
            "SELECT id,name,url,auth_kind,auth_header,note,enabled,transport,tools_json,status,status_detail," +
                "last_ok_at,created_at,updated_at FROM mcp_servers ORDER BY id ASC",
            null,
        ).use { r ->
            while (r.moveToNext()) {
                out += Server(
                    r.getLong(0), r.getString(1) ?: "", r.getString(2) ?: "",
                    r.getString(3) ?: AUTH_NONE, r.getString(4) ?: "", r.getString(5) ?: "",
                    r.getInt(6) != 0, r.getString(7) ?: TP_AUTO, r.getString(8) ?: "",
                    r.getString(9) ?: "idle", r.getString(10) ?: "", r.getLong(11),
                    r.getLong(12), r.getLong(13),
                )
            }
        }
        return out
    }

    fun get(id: Long): Server? = list().firstOrNull { it.id == id }

    fun count(): Int = db().rawQuery("SELECT COUNT(*) FROM mcp_servers", null)
        .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun enabledCount(): Int = db().rawQuery("SELECT COUNT(*) FROM mcp_servers WHERE enabled=1", null)
        .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** 新建（名称空则给默认名）。★ token 走保险柜（不落表）。⇒ 返回新 id */
    fun create(
        name: String,
        url: String,
        authKind: String = AUTH_NONE,
        authHeader: String = "",
        note: String = "",
        enabled: Boolean = true,
        transport: String = TP_AUTO,
        token: String = "",
    ): Long {
        val now = System.currentTimeMillis()
        val id = db().insert("mcp_servers", null, ContentValues().apply {
            put("name", name.trim().ifBlank { "未命名 MCP" })
            put("url", url.trim())
            put("auth_kind", normAuth(authKind))
            put("auth_header", authHeader.trim())
            put("note", note.trim())
            put("enabled", if (enabled) 1 else 0)
            put("transport", transport.trim().ifBlank { TP_AUTO })
            put("tools_json", "")
            put("status", "idle")
            put("status_detail", "")
            put("last_ok_at", 0L)
            put("created_at", now)
            put("updated_at", now)
        })
        if (token.isNotBlank()) SecretStore.put(tokenKey(id), token)
        return id
    }

    /** 整体覆盖（调用方传全量字段）。★ token 非空才写（空 = 不动老 token） */
    fun update(
        id: Long,
        name: String,
        url: String,
        authKind: String,
        authHeader: String,
        note: String,
        enabled: Boolean,
        transport: String,
        token: String = "",
    ): Int {
        val n = db().update("mcp_servers", ContentValues().apply {
            put("name", name.trim().ifBlank { "未命名 MCP" })
            put("url", url.trim())
            put("auth_kind", normAuth(authKind))
            put("auth_header", authHeader.trim())
            put("note", note.trim())
            put("enabled", if (enabled) 1 else 0)
            put("transport", transport.trim().ifBlank { TP_AUTO })
            put("updated_at", System.currentTimeMillis())
        }, "id=?", arrayOf(id.toString()))
        if (token.isNotBlank()) SecretStore.put(tokenKey(id), token)
        return n
    }

    /** 清 token（用户点「清除 token」时用） */
    fun clearToken(id: Long) = SecretStore.remove(tokenKey(id))

    /** 有没有存 token（只用「有没有」判据，✗ 不回显明文给 UI） */
    fun hasToken(id: Long): Boolean = SecretStore.get(tokenKey(id)).isNotEmpty()

    fun setEnabled(id: Long, on: Boolean): Int = db().update(
        "mcp_servers",
        ContentValues().apply { put("enabled", if (on) 1 else 0); put("updated_at", System.currentTimeMillis()) },
        "id=?", arrayOf(id.toString()),
    )

    /** 删除（连同保险柜里的 token 一起清 —— ✗ 不留孤儿密文） */
    fun delete(id: Long): Int {
        SecretStore.remove(tokenKey(id))
        // ★ 2026-10-17（MCP OAuth）：手填 token 与 OAuth 授予一起清 —— 别在保险柜里留孤儿
        runCatching { top.nephari.net.McpOAuth.clear(id) }
        return db().delete("mcp_servers", "id=?", arrayOf(id.toString()))
    }

    // ---------------- 连接结果落库（状态可视） ----------------

    /** 连接成功：缓存 tools/list ＋ 状态置 connected */
    fun markConnected(id: Long, toolsJson: String) {
        db().update("mcp_servers", ContentValues().apply {
            put("tools_json", toolsJson)
            put("status", "connected")
            put("status_detail", "")
            put("last_ok_at", System.currentTimeMillis())
            put("updated_at", System.currentTimeMillis())
        }, "id=?", arrayOf(id.toString()))
    }

    /** 连接失败：★ **把失败原因存下来**（✗ 不静默） */
    fun markFailed(id: Long, detail: String) {
        db().update("mcp_servers", ContentValues().apply {
            put("status", "failed")
            put("status_detail", detail.take(500))
            put("updated_at", System.currentTimeMillis())
        }, "id=?", arrayOf(id.toString()))
    }

    fun setStatus(id: Long, status: String, detail: String) {
        db().update("mcp_servers", ContentValues().apply {
            put("status", status)
            put("status_detail", detail.take(500))
            put("updated_at", System.currentTimeMillis())
        }, "id=?", arrayOf(id.toString()))
    }

    // ---------------- 给工具链用 ----------------

    /** 所有「启用 + 已连接」服务器上的工具（供 ToolRegistry 生成声明 / 派发校验） */
    fun enabledTools(): List<Triple<Server, Tool, String>> {
        val out = mutableListOf<Triple<Server, Tool, String>>()
        list().filter { it.enabled }.forEach { s ->
            s.tools().forEach { t -> out += Triple(s, t, exposedName(s.id, t.name)) }
        }
        return out
    }

    /** 暴露给模型的工具名：`mcp__<sid>__<tool>`（★ OpenAI/DeepSeek function name 只允许 a-zA-Z0-9_-） */
    fun exposedName(serverId: Long, toolName: String): String =
        "mcp__${serverId}__" + sanitize(toolName)

    fun sanitize(s: String): String = s.map { if (it.isLetterOrDigit() || it == '_' || it == '-') it else '_' }.joinToString("")

    /** 反解：`mcp__12__get_weather` ⇒ (12, "get_weather") —— 匹配回**原始**工具名 */
    fun parseExposedName(exposed: String): Pair<Long, String>? {
        if (!exposed.startsWith("mcp__")) return null
        val rest = exposed.removePrefix("mcp__")
        val sid = rest.substringBefore("__").toLongOrNull() ?: return null
        val safe = rest.substringAfter("__", "")
        val server = get(sid) ?: return null
        val real = server.tools().firstOrNull { sanitize(it.name) == safe }?.name ?: safe
        return sid to real
    }

    /** 状态行（给设置页副标题 / 钩子用） */
    fun line(): String {
        val all = list()
        if (all.isEmpty()) return "未添加（可接任意 HTTP/SSE 型 MCP 服务器）"
        val on = all.count { it.enabled }
        val conn = all.count { it.connected }
        val bad = all.count { it.status == "failed" }
        val tools = all.filter { it.enabled }.sumOf { it.tools().size }
        return "${all.size} 个服务器 · 启用 $on · 已连接 $conn" +
            (if (bad > 0) " · 失败 $bad" else "") + " · 工具 $tools"
    }

    /** 测试收尾：删掉名字里含 marker 的服务器 */
    fun clearByNameMarker(marker: String): Int {
        var n = 0
        list().filter { it.name.contains(marker) }.forEach { n += delete(it.id) }
        return n
    }

    // ---------------- 序列化（备份用 —— ★ 不含 token） ----------------

    /** 备份导出用：全部服务器（★ **不含 token**；token 在混淆加密的 keys 信封里另走） */
    fun toJson(): JSONArray = JSONArray().apply {
        list().forEach { s ->
            put(JSONObject().apply {
                put("id", s.id); put("name", s.name); put("url", s.url)
                put("authKind", s.authKind); put("authHeader", s.authHeader); put("note", s.note)
                put("enabled", s.enabled); put("transport", s.transport)
                put("toolsJson", s.toolsJson); put("status", s.status); put("statusDetail", s.statusDetail)
                put("lastOkAt", s.lastOkAt); put("createdAt", s.createdAt); put("updatedAt", s.updatedAt)
            })
        }
    }

    /** 备份还原用：整体替换（★ **保留原 id** —— token 名 = `mcp_token_<id>` 靠它对应，✗ 不能让自增走位） */
    fun replaceAll(arr: JSONArray) {
        db().delete("mcp_servers", null, null)
        var maxId = 0L
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optLong("id", 0L)
            if (id > maxId) maxId = id
            db().insert("mcp_servers", null, ContentValues().apply {
                // ★ 显式写回原 id（否则 AUTOINCREMENT 继续 +1 ⇒ id 漂移 ⇒ 与保险柜里的 mcp_token_<id> 错位）
                if (id > 0) put("id", id)
                put("name", o.optString("name", "未命名 MCP"))
                put("url", o.optString("url"))
                put("auth_kind", normAuth(o.optString("authKind", AUTH_NONE)))
                put("auth_header", o.optString("authHeader"))
                put("note", o.optString("note"))
                put("enabled", if (o.optBoolean("enabled", true)) 1 else 0)
                put("transport", o.optString("transport", TP_AUTO))
                put("tools_json", o.optString("toolsJson"))
                put("status", o.optString("status", "idle"))
                put("status_detail", o.optString("statusDetail"))
                put("last_ok_at", o.optLong("lastOkAt"))
                put("created_at", o.optLong("createdAt", System.currentTimeMillis()))
                put("updated_at", o.optLong("updatedAt", System.currentTimeMillis()))
            })
        }
        // ★ 把自增计数器对齐到当前最大 id（否则下次新建会跳到旧的高位，徒增漂移机会）
        runCatching {
            db().execSQL("DELETE FROM sqlite_sequence WHERE name='mcp_servers'")
            if (maxId > 0) db().execSQL("INSERT INTO sqlite_sequence(name,seq) VALUES('mcp_servers',$maxId)")
        }
    }

    // ---------------- 内部 ----------------

    private fun normAuth(k: String): String = when (k.trim().lowercase()) {
        AUTH_BEARER, "token", "bearer_token" -> AUTH_BEARER
        AUTH_HEADER, "hdr" -> AUTH_HEADER
        AUTH_OAUTH, "auto" -> AUTH_OAUTH
        else -> AUTH_NONE
    }

    /** tools_json（数组）→ 工具列表；坏 JSON ⇒ 空（✗ 不抛） */
    fun parseTools(toolsJson: String): List<Tool> {
        if (toolsJson.isBlank()) return emptyList()
        val arr = runCatching { JSONArray(toolsJson) }.getOrNull() ?: return emptyList()
        val out = mutableListOf<Tool>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val schema = o.optJSONObject("inputSchema") ?: JSONObject().put("type", "object").put("properties", JSONObject())
            out += Tool(
                name = o.optString("name"),
                description = o.optString("description"),
                inputSchema = schema.toString(),
            )
        }
        return out
    }
}
