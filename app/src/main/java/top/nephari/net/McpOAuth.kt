package top.nephari.net

import android.content.Context
import android.content.Intent
import android.net.Uri
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import top.nephari.security.SecretStore
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.TimeUnit

/**
 * ★★ 2026-10-17：**MCP 的 OAuth**（清单里最后一条）。
 *
 * 为什么需要它：越来越多远程 MCP 服务器要求授权 —— 未授权时回
 *   `401` + `WWW-Authenticate: Bearer resource_metadata="https://…/.well-known/oauth-protected-resource"`
 * 而我们原来只支持「无 / Bearer 手填 / 自定义头」⇒ 这类服务器根本接不上。
 *
 * 走的是 MCP 官方那套（2025-06 规范）：
 *   ① **发现**：从源站拿 `/.well-known/oauth-protected-resource`（或 401 头里的 resource_metadata）
 *      ⇒ `authorization_servers[0]` ⇒ 再拿 `/.well-known/oauth-authorization-server`
 *      ⇒ `authorization_endpoint` / `token_endpoint` / `registration_endpoint`
 *   ② **动态注册**：`POST registration_endpoint`（公开客户端 + PKCE，`token_endpoint_auth_method=none`）
 *   ③ **授权**：浏览器打开 `authorization_endpoint?response_type=code&code_challenge=…`，
 *      回调走本 App 的 `nephari://mcp/oauth`（见 [McpOAuthCallbackActivity]）
 *   ④ **换 token**：`POST token_endpoint`（`grant_type=authorization_code`）
 *   ⑤ **刷新**：401 时用 `refresh_token` 换一把新的，重试一次
 *
 * ★ 纪律：
 *   · token / verifier **只进密钥保险柜**（`mcp_oauth_<serverId>`），不写日志、不进导出包
 *   · 任何一步失败都**返回可读原因**（不含 token）
 *   · 回调 URI 用**自定义 scheme**（Android 上比回环端口可靠；不影响桌面端的 127.0.0.1 用法）
 */
object McpOAuth {

    const val REDIRECT_URI = "nephari://mcp/oauth"
    const val AUTH_OAUTH = "oauth"

    /** 一次授权流程里要跨 Activity 记住的东西（回调时用） */
    private data class Pending(
        val serverId: Long,
        val clientId: String,
        val verifier: String,
        val state: String,
        val tokenEndpoint: String,
        val redirectUri: String,
        val resource: String,
        val scope: String,
    )

    @Volatile private var pending: Pending? = null

    /** 最近一次授权的结果（UI 可显示；空串 = 没结果） */
    @Volatile var lastNote: String = ""
        private set

    private val http = okhttp3.OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(60, TimeUnit.SECONDS)
        .build()

    // ---------------- 存储 ----------------

    private fun key(serverId: Long) = "mcp_oauth_$serverId"

    fun load(serverId: Long): JSONObject? =
        runCatching { SecretStore.get(key(serverId)) }.getOrNull()
            ?.takeIf { it.isNotBlank() }
            ?.let { runCatching { JSONObject(it) }.getOrNull() }

    fun save(serverId: Long, obj: JSONObject) {
        runCatching { SecretStore.put(key(serverId), obj.toString()) }
    }

    fun clear(serverId: Long) {
        runCatching { SecretStore.remove(key(serverId)) }
        lastNote = "已清除授权"
    }

    /** 有没有可用授予（access 未过期，或有 refresh） */
    fun hasGrant(serverId: Long): Boolean {
        val o = load(serverId) ?: return false
        val acc = o.optString("access_token")
        val exp = o.optLong("expires_at", 0L)
        val ref = o.optString("refresh_token")
        return (acc.isNotBlank() && (exp == 0L || exp > System.currentTimeMillis())) || ref.isNotBlank()
    }

    /** 当前 access token（过期了也先给，让服务器回 401 再刷新） */
    fun accessToken(serverId: Long): String = load(serverId)?.optString("access_token").orEmpty()

    // ---------------- 发现 ----------------

    data class Meta(
        val authEndpoint: String,
        val tokenEndpoint: String,
        val registrationEndpoint: String,
        val resource: String,
        val scopes: String,
    )

    private fun originOf(u: String): String {
        val p = runCatching { java.net.URI(u) }.getOrNull() ?: return u
        val port = if (p.port > 0) ":${p.port}" else ""
        return "${p.scheme}://${p.host}$port"
    }

    private fun getJson(url: String): JSONObject? = runCatching {
        val req = okhttp3.Request.Builder().url(url)
            .addHeader("Accept", "application/json").get().build()
        http.newCall(req).execute().use { r -> if (!r.isSuccessful) null else JSONObject(r.body?.string().orEmpty()) }
    }.getOrNull()

    /**
     * 发现授权服务器。先按 RFC 9728 拿 protected-resource metadata；拿不到就退回源站 well-known。
     * @return 失败时抛异常（带可读原因）
     */
    fun discover(serverUrl: String): Meta {
        val origin = originOf(serverUrl)
        // ① protected resource metadata（RFC 9728）—— 有的服务器放在源站，有的指向别的域
        val prmUrls = listOf(
            "$origin/.well-known/oauth-protected-resource",
            "$origin/.well-known/oauth-protected-resource/",
        )
        var authServer = ""
        var resource = serverUrl
        var scopes = ""
        for (u in prmUrls) {
            val j = getJson(u) ?: continue
            resource = j.optString("resource", resource)
            scopes = j.optJSONArray("scopes_supported")?.let { a ->
                (0 until a.length()).joinToString(" ") { a.optString(it) }
            }.orEmpty()
            val asList = j.optJSONArray("authorization_servers")
            if (asList != null && asList.length() > 0) authServer = asList.optString(0)
            if (authServer.isNotBlank()) break
        }
        if (authServer.isBlank()) authServer = origin     // 退回：源站自己就是授权服务器
        // ② authorization server metadata（RFC 8414）
        val asOrigin = originOf(authServer)
        val asUrls = listOf(
            "$asOrigin/.well-known/oauth-authorization-server",
            "$asOrigin/.well-known/openid-configuration",
        )
        for (u in asUrls) {
            val j = getJson(u) ?: continue
            val a = j.optString("authorization_endpoint")
            val t = j.optString("token_endpoint")
            if (a.isBlank() || t.isBlank()) continue
            if (scopes.isBlank()) {
                scopes = j.optJSONArray("scopes_supported")?.let { arr ->
                    (0 until arr.length()).joinToString(" ") { arr.optString(it) }
                }.orEmpty()
            }
            return Meta(
                authEndpoint = a,
                tokenEndpoint = t,
                registrationEndpoint = j.optString("registration_endpoint"),
                resource = resource,
                scopes = scopes,
            )
        }
        throw IllegalStateException("发现失败：$asOrigin 没给出 authorization_endpoint / token_endpoint")
    }

    // ---------------- PKCE / 注册 ----------------

    private fun b64url(b: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    fun newVerifier(): String {
        val b = ByteArray(32); SecureRandom().nextBytes(b); return b64url(b)
    }

    fun challengeOf(verifier: String): String =
        b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII)))

    private fun postForm(url: String, form: Map<String, String>): JSONObject {
        val body = form.entries.joinToString("&") {
            "${java.net.URLEncoder.encode(it.key, "UTF-8")}=${java.net.URLEncoder.encode(it.value, "UTF-8")}"
        }
        val req = okhttp3.Request.Builder().url(url)
            .addHeader("Content-Type", "application/x-www-form-urlencoded")
            .addHeader("Accept", "application/json")
            .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
            .build()
        http.newCall(req).execute().use { r ->
            val s = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw IllegalStateException("HTTP ${r.code}：${s.take(300)}")
            return JSONObject(s)
        }
    }

    private fun register(meta: Meta): String {
        if (meta.registrationEndpoint.isBlank()) throw IllegalStateException("这家服务器不支持动态注册（没有 registration_endpoint）")
        val body = JSONObject().apply {
            put("client_name", "Nephari")
            put("redirect_uris", org.json.JSONArray().put(REDIRECT_URI))
            put("grant_types", org.json.JSONArray().put("authorization_code").put("refresh_token"))
            put("response_types", org.json.JSONArray().put("code"))
            put("token_endpoint_auth_method", "none")
        }.toString()
        val req = okhttp3.Request.Builder().url(meta.registrationEndpoint)
            .addHeader("Content-Type", "application/json")
            .post(body.toRequestBody("application/json".toMediaType()))
            .build()
        http.newCall(req).execute().use { r ->
            val s = r.body?.string().orEmpty()
            if (!r.isSuccessful) throw IllegalStateException("注册失败 HTTP ${r.code}：${s.take(300)}")
            val id = JSONObject(s).optString("client_id")
            if (id.isBlank()) throw IllegalStateException("注册失败：没返回 client_id")
            return id
        }
    }

    // ---------------- 对外：开始授权 ----------------

    /**
     * 开始授权：发现 → 注册 → 打开浏览器。
     * @return 浏览器授权页 URL（调用方 startActivity）
     */
    fun begin(ctx: Context, serverId: Long, serverUrl: String): String {
        val meta = discover(serverUrl)
        val clientId = register(meta)
        val verifier = newVerifier()
        val state = newVerifier().take(16)
        pending = Pending(
            serverId = serverId,
            clientId = clientId,
            verifier = verifier,
            state = state,
            tokenEndpoint = meta.tokenEndpoint,
            redirectUri = REDIRECT_URI,
            resource = meta.resource,
            scope = meta.scopes,
        )
        lastNote = "已注册客户端 ${clientId.take(12)}…，等待浏览器授权"
        val u = Uri.parse(meta.authEndpoint).buildUpon()
            .appendQueryParameter("response_type", "code")
            .appendQueryParameter("client_id", clientId)
            .appendQueryParameter("redirect_uri", REDIRECT_URI)
            .appendQueryParameter("state", state)
            .appendQueryParameter("code_challenge", challengeOf(verifier))
            .appendQueryParameter("code_challenge_method", "S256")
            .apply { if (meta.scopes.isNotBlank()) appendQueryParameter("scope", meta.scopes) }
            .build()
        return u.toString()
    }

    /** 回调 Activity 拿到 code 后调它：换 token 并存进保险柜 */
    fun complete(ctx: Context, code: String, state: String): String {
        val p = pending ?: return "没有进行中的授权（可能 App 被杀了，重来一次）"
        if (state != p.state) return "state 不匹配 —— 拒绝这次回调"
        return runCatching {
            val j = postForm(
                p.tokenEndpoint,
                mapOf(
                    "grant_type" to "authorization_code",
                    "code" to code,
                    "redirect_uri" to p.redirectUri,
                    "client_id" to p.clientId,
                    "code_verifier" to p.verifier,
                    "resource" to p.resource,
                ),
            )
            saveToken(p.serverId, j, p.clientId, p.tokenEndpoint, p.resource, p.scope)
            pending = null
            lastNote = "授权成功（access_expires_in=${j.optLong("expires_in", 0)}s）"
            lastNote
        }.getOrElse { e ->
            lastNote = "换 token 失败：${e.message}"
            lastNote
        }
    }

    private fun saveToken(
        serverId: Long,
        j: JSONObject,
        clientId: String,
        tokenEndpoint: String,
        resource: String,
        scope: String,
    ) {
        val exp = j.optLong("expires_in", 0L)
        val obj = JSONObject().apply {
            put("access_token", j.optString("access_token"))
            put("refresh_token", j.optString("refresh_token"))
            put("expires_at", if (exp > 0) System.currentTimeMillis() + exp * 1000 else 0L)
            put("client_id", clientId)
            put("token_endpoint", tokenEndpoint)
            put("resource", resource)
            put("scope", scope.ifBlank { j.optString("scope") })
        }
        save(serverId, obj)
    }

    /** 刷新（401 时由 [McpClient.onRefreshToken] 调）；成功返回新 access token */
    fun refresh(serverId: Long): String? {
        val o = load(serverId) ?: return null
        val ref = o.optString("refresh_token")
        val ep = o.optString("token_endpoint")
        val cid = o.optString("client_id")
        if (ref.isBlank() || ep.isBlank() || cid.isBlank()) return null
        return runCatching {
            val j = postForm(ep, mapOf("grant_type" to "refresh_token", "refresh_token" to ref, "client_id" to cid))
            saveToken(serverId, j, cid, ep, o.optString("resource"), o.optString("scope"))
            lastNote = "token 已刷新"
            j.optString("access_token")
        }.getOrElse { e ->
            lastNote = "刷新失败：${e.message}"
            null
        }
    }

    /** 在浏览器里打开授权页 */
    fun openBrowser(ctx: Context, url: String) {
        runCatching {
            ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            })
        }
    }
}
