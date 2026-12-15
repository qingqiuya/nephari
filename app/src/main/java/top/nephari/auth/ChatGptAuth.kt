package top.nephari.auth

import okhttp3.FormBody
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import top.nephari.security.SecretStore
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.PublicKey
import java.security.SecureRandom
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.RSAPublicKeySpec
import java.util.Base64
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.math.BigInteger

/**
 * ★★ r318（2026-10-17）：**Sign in with ChatGPT（套餐额度登录）** —— 从 home-agent 搬过来的那套。
 *
 * 依据（官方，逐条核过）：
 *   · 注册/登录：https://developers.openai.com/siwc/token-sharing-open-source/sign-in
 *   · 模型与推理：https://developers.openai.com/siwc/token-sharing-open-source/models-and-inference
 *   · 预览限制：https://developers.openai.com/siwc/token-sharing-open-source/preview-limitations
 *
 * ## 它到底是什么（别跟 API Key 混）
 * 这不是"用 ChatGPT 账号密码换 API Key"，而是 **OAuth 公开客户端 + PKCE**：
 *   `client_id=dynamic_agent_client` 首次注册 ⇒ 回调**发一个 `oaiapp_…` 的 client_id** 给你，
 *   之后用这个签发的 ID 走常规 OAuth。**不需要 client secret，也不需要申请 partner key。**
 *   ⇒ 拿到的是 `chatgpt.tokens.use.direct` 这个 scope 的 access token ——
 *     **走的是 ChatGPT 套餐额度**，按量计费的 API Key 一分不花。
 *
 * ## 硬性约束（官方原文，踩了就是失败）
 *  ① `redirect_uri` 必须是 **`http://127.0.0.1:<port>/auth/callback`** ——
 *     端口可变、**路径不能变**（`/callback` 不匹配）、**不能用 `localhost`**。
 *     ⇒ App 里就得自己起一个回环口的 HTTP 服务收这次回调。
 *  ② 每次授权都换新的 `state` / `nonce` / PKCE verifier。
 *  ③ ID token 必须验签（JWKS）+ 校验 iss/aud/exp/nonce，`sub` 才是账号身份。
 *  ④ 真正的判据是 **token 响应里的 scopes 含 `chatgpt.tokens.use.direct`** ——
 *     光有 ID token 不等于买到"可用套餐额度"。
 *  ⑤ 推理只走 **`POST https://api.openai.com/v1/responses`**，且每次请求必须
 *     `store=false` + `stream=true`（见 `engine/ChatGptClient.kt`）。
 *
 * ## 凭据放哪
 * **密钥保险柜**（`SecretStore`，Android Keystore AES-256-GCM），名字 `chatgpt_acct_<账号标签>`；
 * 主机 ID 单独一条 `chatgpt_host`。**✗ 不写日志、✗ 不进包、✗ 不进备份**（见 SecretStore 的保留名口径）。
 * ⇒ 换台机器/重装 App 都得**重新登录一次**（这是有意的：refresh token 是会轮换的长期凭据）。
 *
 * ⚠️ 与 home-agent 的差异（如实）：home-agent 是 CLI（`webbrowser.open` + 1455 端口常开）；
 *   这里是手机 App —— 起回环 ServerSocket、用系统浏览器打开授权页，回来时 App 自己收回调。
 */
object ChatGptAuth {

    /** 连接的「认证方式」标识（存进 `Connection.authKind`；空 = 传统 API Key） */
    const val KIND = "chatgpt"

    private const val ISSUER = "https://auth.openai.com"
    private const val AUTHORIZE = "$ISSUER/api/accounts/authorize"
    private const val TOKEN = "$ISSUER/api/accounts/oauth/token"
    private const val RESOURCE = "https://api.openai.com/v1"

    /** 身份 scope + 套餐 scope（一字不能少；少了拿不到 `chatgpt.tokens.use.direct`） */
    private const val SCOPES = "openid profile email offline_access resource.invoke chatgpt.tokens.use.direct"

    /** 判据④：有它才算"能用套餐额度" */
    const val PLAN_SCOPE = "chatgpt.tokens.use.direct"

    /** ★ refresh token 有效期（官方 token-reference：30 天；每次续期重算） */
    private const val REFRESH_LIFETIME_MS = 30L * 24 * 3600 * 1000

    /** 这些 refresh 错误码 = **没救了**（清 token、要求重登）；其余（网络/5xx）要保留凭据 */
    private val REFRESH_DEAD = setOf(
        "invalid_grant", "invalid_refresh_token", "token_expired",
        "refresh_token_expired", "refresh_token_invalidated", "refresh_token_reused",
    )

    /** 首次注册用的公开客户端 ID（★ 只能用于注册，**不能存下来当已签发的用**） */
    private const val DYNAMIC_CLIENT = "dynamic_agent_client"

    /** 授权页上显示给用户的应用名（官方要求：**用真实名字，各装机一致**） */
    private const val AGENT_NAME = "Nephari"

    /** 保险柜名（`chatgpt_` 前缀 ⇒ 保留名：不算业务 key、不入备份，见 SecretStore.isReserved） */
    private const val SEC_PREFIX = "chatgpt_acct_"
    private const val SEC_HOST = "chatgpt_host"

    /** 回环回调的默认端口（官方示例值；占了就换一个随机口，只有端口能变） */
    const val DEFAULT_PORT = 1455

    private val labelRe = Regex("[A-Za-z0-9_-]{1,64}")

    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(15, TimeUnit.SECONDS)
            .readTimeout(30, TimeUnit.SECONDS)
            .build()
    }

    /** ★ 同一时刻只允许一次登录（对话框关掉后登录线程还在等浏览器；再点一次会抢同一个回调口） */
    private val loggingIn = java.util.concurrent.atomic.AtomicBoolean(false)

    /** ★ 单测缝：续期请求的 transport（null = 真网络）。生产永远是 null。 */
    @Volatile internal var refreshTransport: ((String, Map<String, String>) -> JSONObject)? = null

    /** JWKS 缓存（10 分钟）；验签失败会强制刷一次（密钥轮换的兜底） */
    private val jwksAt = AtomicLong(0)
    @Volatile private var jwks: JSONObject? = null

    // ═══════════════════════ 数据结构 ═══════════════════════

    /** 一次登录的完整凭据（字段照官方 §5 的样例，另加本机用的 `expiresAt` 毫秒） */
    data class Cred(
        val email: String = "",
        val subject: String = "",
        val clientId: String = "",
        val idToken: String = "",
        val accessToken: String = "",
        val refreshToken: String = "",
        val tokenType: String = "Bearer",
        val scopes: List<String> = emptyList(),
        val expiresAt: Long = 0L,
        /**
         * ★★ r318：**refresh token 的到期时间**（毫秒）—— 官方 token-reference 写死：
         *   access 1 小时、**refresh 30 天**，每次成功续期再续 30 天。
         *   不记它的话，App 一个月没登录，界面还显示"已授权"（那就是撒谎）。
         */
        val refreshExpiresAt: Long = 0L,
        val hostId: String = "",
        val savedAt: Long = 0L,
    ) {
        /** 值一律不进 toString / 日志（只看得到"设了没有"） */
        override fun toString(): String =
            "Cred(email=$email, subject=" + (if (subject.isBlank()) "空" else "已设") +
                ", clientId=" + (if (clientId.isBlank()) "空" else "已设") +
                ", access=" + (if (accessToken.isBlank()) "空" else "已设") +
                ", refresh=" + (if (refreshToken.isBlank()) "空" else "已设") +
                ", scopes=$scopes, expiresAt=$expiresAt, refreshExpiresAt=$refreshExpiresAt)"
    }

    /** 失败口径：**只带人能看懂的句子**，不带 token / URL / 原始响应体 */
    class ChatGptException(
        message: String,
        val status: Int = 0,
        /** ★ OAuth/接口的机器可读错误码（如 `invalid_grant`）；空 = 没有 */
        val code: String = "",
    ) : Exception(message)

    // ═══════════════════════ 凭据读写 ═══════════════════════

    /** 已经登录过的账号标签（保险柜里有记录的） */
    fun accounts(): List<String> = runCatching {
        SecretStore.names().filter { it.startsWith(SEC_PREFIX) }
            .map { it.removePrefix(SEC_PREFIX) }.filter { it.isNotBlank() }.sorted()
    }.getOrDefault(emptyList())

    fun read(account: String): Cred? {
        val raw = runCatching { SecretStore.get(SEC_PREFIX + account.trim()) }.getOrDefault("")
        if (raw.isBlank()) return null
        return runCatching { credFromJson(JSONObject(raw)) }.getOrNull()
    }

    private fun save(account: String, c: Cred) {
        if (!SecretStore.put(SEC_PREFIX + account.trim(), credToJson(c).toString())) {
            throw ChatGptException("凭据写不进密钥保险柜（Keystore 不可用）—— 这次登录不能算成功")
        }
    }

    /**
     * 已登录且"现在就能用"：有 token、有套餐 scope，并且
     *   · access 还没过期，或
     *   · refresh 还在 30 天有效期内（能续）
     */
    fun available(account: String): Boolean = runCatching {
        val c = read(account) ?: return false
        if (c.accessToken.isBlank() || PLAN_SCOPE !in c.scopes) return false
        if (c.expiresAt > System.currentTimeMillis()) return true
        refreshAlive(c)
    }.getOrDefault(false)

    /** refresh token 还有效吗（`refreshExpiresAt == 0` = 老数据没记 ⇒ 当还有效，交给真请求去判） */
    fun refreshAlive(c: Cred): Boolean =
        c.refreshToken.isNotBlank() &&
            (c.refreshExpiresAt <= 0L || c.refreshExpiresAt > System.currentTimeMillis())

    /** 一行状态（UI/自检共用；✗ 不含任何 token） */
    fun statusLine(account: String): String {
        val c = read(account) ?: return "未登录"
        if (!available(account)) return "未登录或授权已失效"
        fun fmt(ms: Long) = if (ms > 0)
            java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.ROOT).format(java.util.Date(ms))
        else "未知"
        val exp = fmt(c.expiresAt)
        val rexp = if (c.refreshExpiresAt > 0) fmt(c.refreshExpiresAt) else "未记录"
        return (c.email.ifBlank { "（没拿到邮箱）" }) + " · 套餐权限已授予 · access 到期 " + exp +
            " · 登录有效期到 " + rexp + "（30 天没续就要重登）" +
            " · client_id " + c.clientId.take(12) + "…"
    }

    // ═══════════════════════ 登录（PKCE + 回环回调） ═══════════════════════

    /**
     * 走一遍 `Continue with ChatGPT`。
     *
     * ⚠️ **阻塞**（等浏览器回来，最多 `timeoutMs`）⇒ 调用方放 IO 线程。
     * @param open 把授权链接交给系统浏览器（App 里是 `Intent.ACTION_VIEW`；测试里可以截下来）
     * @return 登录好的凭据（已落保险柜）
     */
    fun login(
        account: String = "default",
        open: (String) -> Unit,
        timeoutMs: Long = 300_000,
        port: Int = DEFAULT_PORT,
        /** 可注入（单测用假网络；生产 = okhttp 真发） */
        transport: ((String, Map<String, String>) -> JSONObject)? = null,
        /** 可注入：跳过 ID token 联网验签（**只给单测**；生产必须真验） */
        verify: ((String, String, String) -> JSONObject)? = null,
    ): Cred {
        val label = account.trim()
        if (!labelRe.matches(label)) {
            throw ChatGptException("账号标签只能含字母、数字、下划线、连字符（1–64 位）")
        }
        if (!loggingIn.compareAndSet(false, true)) {
            throw ChatGptException("已经有一次 ChatGPT 登录在等浏览器 —— 等它结束（或超时）再来")
        }
        try {
            return doLogin(label, open, timeoutMs, port, transport, verify)
        } finally {
            loggingIn.set(false)
        }
    }

    private fun doLogin(
        label: String,
        open: (String) -> Unit,
        timeoutMs: Long,
        port: Int,
        transport: ((String, Map<String, String>) -> JSONObject)?,
        verify: ((String, String, String) -> JSONObject)?,
    ): Cred {
        val previous = read(label)
        val state = randToken()
        val nonce = randToken()
        val verifier = randToken()

        val server = bindLoopback(port)
        try {
            server.soTimeout = 1000
            val redirectUri = "http://127.0.0.1:${server.localPort}/auth/callback"

            val q = LinkedHashMap<String, String>()
            q["client_id"] = previous?.clientId?.takeIf { it.isNotBlank() } ?: DYNAMIC_CLIENT
            q["ext_agent_host_id"] = hostId()
            q["response_type"] = "code"
            q["redirect_uri"] = redirectUri
            q["scope"] = SCOPES
            q["resource"] = RESOURCE
            q["state"] = state
            q["nonce"] = nonce
            q["code_challenge_method"] = "S256"
            q["code_challenge"] = pkceChallenge(verifier)
            if (previous?.clientId.isNullOrBlank()) {
                // ★ 只在**首次注册**带应用名；之后重授权不再带（官方口径）
                q["agent_name_hint"] = AGENT_NAME
            } else {
                if (previous.idToken.isNotBlank()) q["id_token_hint"] = previous.idToken
                if (previous.email.isNotBlank()) q["login_hint"] = previous.email
            }
            val url = authorizeUrl(q)
            open(url)

            val params = awaitCallback(server, state, System.currentTimeMillis() + timeoutMs)
                ?: throw ChatGptException("等待 ChatGPT 授权超时（浏览器里那一步没走完）—— 可以再点一次登录")

            if (params["error"].orEmpty().isNotBlank()) {
                val e = params["error"].orEmpty()
                throw ChatGptException(
                    if (e == "access_denied") "授权被取消（浏览器里点了拒绝）" else "ChatGPT 授权未通过：$e",
                )
            }
            val issued = params["client_id"]?.takeIf { it.isNotBlank() }
                ?: previous?.clientId?.takeIf { it.isNotBlank() }
            if (issued == null || issued == DYNAMIC_CLIENT) {
                throw ChatGptException("登记没完成：回调里没带签发的 client_id（再登录一次）")
            }
            if (!previous?.clientId.isNullOrBlank() && previous.clientId != issued) {
                throw ChatGptException("回调给的 client_id 与这个账号已登记的不一致 —— 已拒绝（请换个账号标签）")
            }
            val code = params["code"]?.takeIf { it.isNotBlank() }
                ?: throw ChatGptException("回调里没有授权码（再登录一次）")

            val res = exchange(
                mapOf(
                    "grant_type" to "authorization_code",
                    "client_id" to issued,
                    "code" to code,
                    "code_verifier" to verifier,
                    "redirect_uri" to redirectUri,
                    "resource" to RESOURCE,
                ),
                transport,
            )
            val idToken = res.optString("id_token")
            if (idToken.isBlank()) throw ChatGptException("token 响应里没有 ID token —— 无法确认是哪个账号")
            val claims = verify?.invoke(idToken, issued, nonce) ?: verifyIdToken(idToken, issued, nonce)
            val sub = claims.optString("sub")
            if (sub.isBlank()) throw ChatGptException("ID token 里没有账号标识（sub）")
            if (!previous?.subject.isNullOrBlank() && previous.subject != sub) {
                throw ChatGptException("登录的是另一个 ChatGPT 账号 —— 请换一个账号标签（别覆盖原来的）")
            }

            val cred = merge(
                base = Cred(
                    email = claims.optString("email", previous?.email ?: ""),
                    subject = sub,
                    clientId = issued,
                    hostId = hostId(),
                ),
                res = res,
            )
            if (PLAN_SCOPE !in cred.scopes) {
                throw ChatGptException(
                    "登录成功，但没拿到「ChatGPT 套餐额度」权限 —— 浏览器授权时要勾上套餐一项（重来一次）",
                )
            }
            save(label, cred)
            return cred
        } finally {
            runCatching { server.close() }
        }
    }

    /**
     * 拿一个**现在能用**的 access token（过期就续）。
     *
     * ⚠️ 阻塞（续期要联网）⇒ 只在 IO 线程调用；**同一账号并发只续一次**（refresh token 会轮换，
     *   两边一起续 ⇒ 有一边必然被作废）。
     */
    fun accessToken(account: String): String {
        val label = account.trim().ifBlank { "default" }
        val c = read(label) ?: throw ChatGptException("还没登录 ChatGPT —— 去「提供商」页点「用 ChatGPT 登录」")
        if (c.accessToken.isBlank() || PLAN_SCOPE !in c.scopes) {
            throw ChatGptException("ChatGPT 授权已失效，请重新登录")
        }
        if (c.expiresAt > System.currentTimeMillis() + 60_000) return c.accessToken
        if (c.refreshToken.isBlank()) throw relogin(label, "ChatGPT 登录已过期")
        if (c.refreshExpiresAt in 1..System.currentTimeMillis()) {
            // ★ 30 天没续 ⇒ refresh 也死了，只能重登（以前这里会一直拿死 token 去撞）
            throw relogin(label, "ChatGPT 登录已超过 30 天没续期")
        }

        synchronized(lockFor(label)) {
            // 双检：可能别的线程刚续完
            val now = read(label) ?: c
            if (now.accessToken.isNotBlank() && now.expiresAt > System.currentTimeMillis() + 60_000) {
                return now.accessToken
            }
            val res = try {
                exchange(
                    mapOf(
                        "grant_type" to "refresh_token",
                        "client_id" to now.clientId,
                        "refresh_token" to now.refreshToken,
                        "resource" to RESOURCE,
                    ),
                    refreshTransport,
                )
            } catch (e: ChatGptException) {
                // ★★ 区分"没救了"和"暂时不行"：没救的清 token（保留身份信息），
                //   暂时的（网络/5xx）**保留凭据**等下次再试 —— 官方原文就这么要求。
                if (e.code in REFRESH_DEAD) {
                    save(label, now.copy(accessToken = "", refreshToken = "", scopes = emptyList(), expiresAt = 0L, refreshExpiresAt = 0L))
                    throw ChatGptException("ChatGPT 登录已失效（${e.code}）—— 请重新登录", status = e.status, code = e.code)
                }
                if (e.code == "invalid_client") {
                    throw ChatGptException("ChatGPT 客户端登记对不上（invalid_client）—— 这个账号标签要重新登录一次", status = e.status, code = e.code)
                }
                throw e
            }
            val fresh = merge(base = now, res = res)
            // ★ 就算套餐权限被撤回，轮换后的 token 也得落盘（否则本地那份 refresh token 已作废）
            save(label, fresh)
            if (PLAN_SCOPE !in fresh.scopes) {
                throw ChatGptException("ChatGPT 套餐权限已被撤回 —— 请重新登录授权")
            }
            return fresh.accessToken
        }
    }

    /** 统一口径：告诉人"要重登"，并把本地死 token 清掉（保留身份信息，重登不用再注册） */
    private fun relogin(label: String, why: String): ChatGptException {
        val c = runCatching { read(label) }.getOrNull()
        if (c != null) {
            runCatching {
                save(label, c.copy(accessToken = "", refreshToken = "", scopes = emptyList(), expiresAt = 0L, refreshExpiresAt = 0L))
            }
        }
        return ChatGptException("$why —— 请重新登录 ChatGPT（提供商 → 该连接 → 重新登录）", status = 401)
    }

    /** 从错误响应体里取**安全的机器可读码**（只认小写字母下划线；✗ 不回显原文） */
    internal fun errorCode(body: String): String {
        val c = runCatching {
            val e = JSONObject(body).opt("error")
            when (e) {
                is JSONObject -> e.optString("code")
                is String -> e
                else -> ""
            }
        }.getOrDefault("")
        return if (c.isNotBlank() && Regex("[a-z_]{1,100}").matches(c)) c else ""
    }

    /** 拉可用模型（ChatGPT 形状：`{"models":[{slug,display_name,visibility}]}`） */
    fun models(account: String): List<Pair<String, String>> {
        val body = request(
            "GET",
            RESOURCE + "/models",
            token = accessToken(account),
        )
        val arr = body.optJSONArray("models") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            if (o.optString("visibility") != "list") return@mapNotNull null
            val slug = o.optString("slug").takeIf { it.isNotBlank() } ?: return@mapNotNull null
            slug to o.optString("display_name", slug)
        }
    }

    /**
     * 退出登录。**先尽量远端撤销**，再清本地 token。
     * @return true = 远端撤销确认成功；false = 本地已清、远端没确认（照官方提示：去 ChatGPT 设置里断开）
     */
    fun logout(account: String): Boolean {
        val label = account.trim().ifBlank { "default" }
        val c = read(label) ?: return true
        var confirmed = true
        if (c.refreshToken.isNotBlank()) {
            confirmed = runCatching {
                val cfg = request("GET", "$ISSUER/.well-known/openid-configuration")
                val endpoint = cfg.optString("revocation_endpoint")
                val u = runCatching { URI(endpoint) }.getOrNull()
                if (u == null || u.scheme != "https" || u.host != "auth.openai.com") {
                    error("unexpected revocation endpoint")
                }
                request(
                    "POST", endpoint,
                    form = mapOf(
                        "token" to c.refreshToken,
                        "token_type_hint" to "refresh_token",
                        "client_id" to c.clientId,
                    ),
                )
                true
            }.getOrDefault(false)
        }
        // ★ 保留 client_id / subject / email / id_token：下次用同一个身份重登（不用再"注册"一遍）
        save(
            label,
            c.copy(accessToken = "", refreshToken = "", scopes = emptyList(), expiresAt = 0L),
        )
        return confirmed
    }

    /** 本机稳定标识（每次装机一个；官方要求同一台主机一直用同一个值） */
    fun hostId(): String {
        val cur = runCatching { SecretStore.get(SEC_HOST) }.getOrDefault("")
        if (cur.isNotBlank()) return cur
        val v = "urn:uuid:" + java.util.UUID.randomUUID().toString()
        SecretStore.put(SEC_HOST, v)
        return v
    }

    // ═══════════════════════ 内部：回调服务 ═══════════════════════

    private fun bindLoopback(port: Int): ServerSocket {
        val addr = InetAddress.getByName("127.0.0.1")
        // 先试官方示例端口，占了就换随机口（官方允许"只有端口可变"）
        return runCatching { ServerSocket(port, 8, addr) }
            .getOrElse { ServerSocket(0, 8, addr) }
    }

    /** 等浏览器回来一次；拿不到返回 null（超时） */
    internal fun awaitCallback(server: ServerSocket, state: String, deadline: Long): Map<String, String>? {
        while (System.currentTimeMillis() < deadline) {
            val sock = try {
                server.accept()
            } catch (_: SocketTimeoutException) {
                continue
            } catch (_: Exception) {
                return null
            }
            sock.use { s ->
                s.soTimeout = 3000
                val input = s.getInputStream()
                val reader = input.bufferedReader(Charsets.UTF_8)
                val requestLine = runCatching { reader.readLine() }.getOrNull() ?: continue
                // 头随便读掉（不读干净的话某些浏览器会等）
                while (true) {
                    val h = runCatching { reader.readLine() }.getOrNull() ?: break
                    if (h.isEmpty()) break
                }
                val target = requestLine.split(" ").getOrNull(1) ?: continue
                val path = target.substringBefore('?')
                val query = parseQuery(target.substringAfter('?', ""))
                val ok = path == "/auth/callback" && query["state"] == state &&
                    query.values.all { it.isNotEmpty() }
                val msg = if (ok) "授权完成，可以回到 Nephari 了。" else "这不是有效的回调（已忽略）。"
                val html = callbackPage(msg, ok)
                val out = s.getOutputStream()
                val body = html.toByteArray(Charsets.UTF_8)
                runCatching {
                    out.write(
                        ("HTTP/1.1 " + (if (ok) "200 OK" else "404 Not Found") + "\r\n" +
                            "Content-Type: text/html; charset=utf-8\r\n" +
                            "Content-Length: " + body.size + "\r\n" +
                            "Connection: close\r\n\r\n").toByteArray(Charsets.UTF_8),
                    )
                    out.write(body)
                    out.flush()
                }
                if (ok) return query
            }
        }
        return null
    }

    private fun callbackPage(msg: String, ok: Boolean): String {
        val color = if (ok) "#16a34a" else "#6b7280"
        return "<!doctype html><html lang=\"zh\"><head><meta charset=\"utf-8\">" +
            "<meta name=\"viewport\" content=\"width=device-width,initial-scale=1\">" +
            "<title>Nephari · ChatGPT</title></head>" +
            "<body style=\"font:15px/1.6 -apple-system,system-ui,sans-serif;padding:40px 24px;color:#111\">" +
            "<p style=\"font-size:18px;font-weight:600;color:$color\">" +
            (if (ok) "已授权" else "无效回调") + "</p><p>$msg</p>" +
            "<p style=\"color:#666;font-size:13px\">这个页面可以直接关掉。</p></body></html>"
    }

    // ═══════════════════════ 内部：纯函数（单测直接测这些） ═══════════════════════

    internal fun authorizeUrl(params: Map<String, String>): String =
        AUTHORIZE + "?" + params.entries.joinToString("&") { enc(it.key) + "=" + enc(it.value) }

    internal fun parseQuery(raw: String?): Map<String, String> {
        val s = raw ?: return emptyMap()
        if (s.isBlank()) return emptyMap()
        val out = LinkedHashMap<String, String>()
        s.split('&').forEach { pair ->
            if (pair.isBlank()) return@forEach
            val k = pair.substringBefore('=')
            val v = pair.substringAfter('=', "")
            val dk = runCatching { URLDecoder.decode(k, "UTF-8") }.getOrDefault(k)
            val dv = runCatching { URLDecoder.decode(v, "UTF-8") }.getOrDefault(v)
            // 同一个键出现多次 ⇒ 视为无效回调（官方要求每个参数只出现一次）
            if (out.containsKey(dk)) out[dk] = "" else out[dk] = dv
        }
        return out
    }

    /** PKCE S256：`base64url(sha256(verifier))`，**不带 padding** */
    internal fun pkceChallenge(verifier: String): String {
        val d = MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray(Charsets.US_ASCII))
        return b64url(d)
    }

    internal fun b64url(b: ByteArray): String =
        Base64.getUrlEncoder().withoutPadding().encodeToString(b)

    internal fun b64urlDecode(s: String): ByteArray =
        Base64.getUrlDecoder().decode(s.trim().replace("=", ""))

    private fun randToken(): String {
        val b = ByteArray(32)
        SecureRandom().nextBytes(b)
        return b64url(b)
    }

    private fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")

    // ═══════════════════════ 内部：HTTP / token ═══════════════════════

    private fun request(
        method: String,
        url: String,
        token: String? = null,
        form: Map<String, String>? = null,
    ): JSONObject {
        val b = Request.Builder().url(url)
        if (token != null) b.addHeader("Authorization", "Bearer $token")
        if (form != null) {
            val fb = FormBody.Builder()
            form.forEach { (k, v) -> fb.add(k, v) }
            b.post(fb.build())
        } else if (method == "POST") {
            b.post(FormBody.Builder().build())
        }
        return http.newCall(b.build()).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) {
                throw ChatGptException(httpError(resp.code, text), resp.code, errorCode(text))
            }
            if (text.isBlank()) JSONObject() else runCatching { JSONObject(text) }
                .getOrElse { throw ChatGptException("响应不是 JSON（HTTP ${resp.code}）", resp.code) }
        }
    }

    /** 错误文案：**只取错误码这类安全字段**（不把响应体原样回显，里面可能带 token） */
    internal fun httpError(code: Int, body: String): String {
        val hint = when (code) {
            400 -> "请求被拒（参数/授权码不对）"
            401 -> "授权无效（token 过期或被撤销）"
            403 -> "没有权限（套餐额度没开通）"
            429 -> "请求太频繁"
            else -> if (code >= 500) "服务端出错" else "请求失败"
        }
        val c = runCatching {
            val e = JSONObject(body).opt("error")
            when (e) {
                is JSONObject -> e.optString("code")
                is String -> e
                else -> ""
            }
        }.getOrDefault("")
        val safe = if (c.isNotBlank() && Regex("[a-z_]{1,100}").matches(c)) "：$c" else ""
        return "ChatGPT $hint（HTTP $code$safe）"
    }

    /** 表单换 token（可注入 transport 供单测） */
    private fun exchange(
        form: Map<String, String>,
        transport: ((String, Map<String, String>) -> JSONObject)? = null,
    ): JSONObject {
        if (transport != null) return transport(TOKEN, form)
        val body = FormBody.Builder()
        form.forEach { (k, v) -> body.add(k, v) }
        return http.newCall(
            Request.Builder().url(TOKEN).post(body.build()).build(),
        ).execute().use { resp ->
            val text = resp.body?.string().orEmpty()
            if (!resp.isSuccessful) throw ChatGptException(httpError(resp.code, text), resp.code)
            runCatching { JSONObject(text) }.getOrElse {
                throw ChatGptException("token 响应不是 JSON（HTTP ${resp.code}）", resp.code)
            }
        }
    }

    /** token 响应 → 凭据（**access/refresh/id 一起换**；refresh token 会轮换，旧的立刻作废） */
    private fun merge(base: Cred, res: JSONObject): Cred {
        val access = res.optString("access_token")
        if (access.isBlank()) throw ChatGptException("token 响应里没有 access_token")
        if (res.optString("token_type", "Bearer").lowercase() != "bearer") {
            throw ChatGptException("token 类型不是 Bearer")
        }
        val expiresIn = res.optDouble("expires_in", 0.0)
        if (expiresIn <= 0) throw ChatGptException("token 响应里没有有效期")
        val scopes = res.optString("scope")
            .takeIf { it.isNotBlank() }?.split(' ')?.filter { it.isNotBlank() }
            ?: base.scopes
        val nowMs = System.currentTimeMillis()
        val newRefresh = res.optString("refresh_token").ifBlank { base.refreshToken }
        // ★ 官方：refresh token 30 天；**每次成功续期都会给一个新的 30 天**
        val refreshExp = if (res.optString("refresh_token").isNotBlank() || base.refreshExpiresAt <= 0L) {
            nowMs + REFRESH_LIFETIME_MS
        } else {
            base.refreshExpiresAt
        }
        return base.copy(
            email = base.email,
            clientId = base.clientId,
            hostId = hostId(),
            idToken = res.optString("id_token").ifBlank { base.idToken },
            accessToken = access,
            refreshToken = newRefresh,
            tokenType = "Bearer",
            scopes = scopes,
            expiresAt = nowMs + (expiresIn * 1000).toLong(),
            refreshExpiresAt = refreshExp,
            savedAt = nowMs,
        )
    }

    // ═══════════════════════ 内部：ID token 验签 ═══════════════════════

    /**
     * 官方 §4：验签（JWKS）+ iss/aud/exp/nonce，`sub` 才是账号身份。
     * ⚠️ 这里**不轻信** `email` 之类未验字段 —— 但 email 是验签通过后才取的，够用。
     */
    internal fun verifyIdToken(idToken: String, clientId: String, nonce: String): JSONObject {
        val parts = idToken.split('.')
        if (parts.size != 3) throw ChatGptException("ID token 形状不对（不是三段式 JWT）")
        val header = runCatching { JSONObject(String(b64urlDecode(parts[0]), Charsets.UTF_8)) }
            .getOrElse { throw ChatGptException("ID token 头解析失败") }
        val claims = runCatching { JSONObject(String(b64urlDecode(parts[1]), Charsets.UTF_8)) }
            .getOrElse { throw ChatGptException("ID token 载荷解析失败") }
        if (header.optString("alg") != "RS256") throw ChatGptException("ID token 签名算法不是 RS256")
        val kid = header.optString("kid").takeIf { it.isNotBlank() }
        val sig = runCatching { b64urlDecode(parts[2]) }.getOrElse { throw ChatGptException("ID token 签名解不开") }
        val signed = (parts[0] + "." + parts[1]).toByteArray(Charsets.US_ASCII)

        var pub = runCatching { publicKey(kid) }.getOrNull()
        if (pub == null) {
            // 密钥轮换：强刷一次 JWKS
            jwks = null
            pub = publicKey(kid)
        }
        val ok = runCatching {
            val s = Signature.getInstance("SHA256withRSA")
            s.initVerify(pub)
            s.update(signed)
            s.verify(sig)
        }.getOrDefault(false)
        if (!ok) throw ChatGptException("ID token 验签失败（可能是中间人 / 已轮换的密钥）")

        if (claims.optString("iss") != ISSUER) throw ChatGptException("ID token 的签发方不是 auth.openai.com")
        val audOk = when (val aud = claims.opt("aud")) {
            is String -> aud == clientId
            is org.json.JSONArray -> (0 until aud.length()).any { aud.optString(it) == clientId }
            else -> false
        }
        if (!audOk) throw ChatGptException("ID token 的 aud 与 client_id 不一致")
        val exp = claims.optLong("exp", 0L) * 1000
        if (exp <= System.currentTimeMillis()) throw ChatGptException("ID token 已过期")
        if (claims.optString("nonce") != nonce) throw ChatGptException("ID token 的 nonce 对不上（不是这次登录）")
        if (claims.optString("sub").isBlank()) throw ChatGptException("ID token 里没有 sub")
        return claims
    }

    /** 按 kid 从 JWKS 取公钥（顺带校验发现文档：issuer 与 jwks 主机必须是 auth.openai.com） */
    private fun publicKey(kid: String?): PublicKey {
        val root = loadJwks()
        val keys = root.optJSONArray("keys") ?: throw ChatGptException("JWKS 里没有 keys")
        var fallback: PublicKey? = null
        for (i in 0 until keys.length()) {
            val k = keys.optJSONObject(i) ?: continue
            if (k.optString("kty") != "RSA") continue
            if (k.optString("use", "sig") != "sig") continue
            val n = runCatching { BigInteger(1, b64urlDecode(k.optString("n"))) }.getOrNull() ?: continue
            val e = runCatching { BigInteger(1, b64urlDecode(k.optString("e"))) }.getOrNull() ?: continue
            val pk = runCatching {
                java.security.KeyFactory.getInstance("RSA")
                    .generatePublic(RSAPublicKeySpec(n, e)) as RSAPublicKey
            }.getOrNull() ?: continue
            if (kid == null || k.optString("kid") == kid) return pk
            if (fallback == null) fallback = pk
        }
        // kid 对不上但只有一个 RSA key ⇒ 用它（官方轮换时新旧 kid 可能短暂并存）
        return fallback ?: throw ChatGptException("JWKS 里找不到对应的公钥")
    }

    private fun loadJwks(): JSONObject {
        jwks?.let { if (System.currentTimeMillis() - jwksAt.get() < 600_000) return it }
        synchronized(this) {
            jwks?.let { if (System.currentTimeMillis() - jwksAt.get() < 600_000) return it }
            val cfg = request("GET", "$ISSUER/.well-known/openid-configuration")
            if (cfg.optString("issuer") != ISSUER) {
                throw ChatGptException("身份发现文档的 issuer 不对（可能被劫持）")
            }
            val jwksUri = cfg.optString("jwks_uri")
            val u = runCatching { URI(jwksUri) }.getOrNull()
            if (u == null || u.scheme != "https" || u.host != "auth.openai.com") {
                throw ChatGptException("jwks_uri 不在 auth.openai.com 上（已拒绝）")
            }
            val body = request("GET", jwksUri)
            jwks = body
            jwksAt.set(System.currentTimeMillis())
            return body
        }
    }

    // ═══════════════════════ 内部：凭据 JSON ═══════════════════════

    internal fun credToJson(c: Cred): JSONObject = JSONObject().apply {
        put("email", c.email)
        put("issuer", ISSUER)
        put("subject", c.subject)
        put("client_id", c.clientId)
        put("ext_agent_host_id", c.hostId)
        put("id_token", c.idToken)
        put("access_token", c.accessToken)
        put("refresh_token", c.refreshToken)
        put("token_type", c.tokenType)
        put("expires_at", c.expiresAt)
        put("refresh_expires_at", c.refreshExpiresAt)
        put("saved_at", c.savedAt)
        put("scopes", org.json.JSONArray(c.scopes))
    }

    internal fun credFromJson(o: JSONObject): Cred = Cred(
        email = o.optString("email", ""),
        subject = o.optString("subject", ""),
        clientId = o.optString("client_id", ""),
        idToken = o.optString("id_token", ""),
        accessToken = o.optString("access_token", ""),
        refreshToken = o.optString("refresh_token", ""),
        tokenType = o.optString("token_type", "Bearer"),
        scopes = o.optJSONArray("scopes")?.let { a ->
            (0 until a.length()).mapNotNull { a.optString(it).takeIf { s -> s.isNotBlank() } }
        } ?: emptyList(),
        expiresAt = o.optLong("expires_at", 0L),
        refreshExpiresAt = o.optLong("refresh_expires_at", 0L),
        hostId = o.optString("ext_agent_host_id", ""),
        savedAt = o.optLong("saved_at", 0L),
    )

    private fun lockFor(account: String): Any =
        LOCKS.computeIfAbsent(account) { Any() }

    private val LOCKS = java.util.concurrent.ConcurrentHashMap<String, Any>()
}
