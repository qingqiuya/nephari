package top.nephari.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * ★ G4：**搜索服务槽位表**
 *   口径：`未完成总览` G4 + **评审 2026-09-24 19:24（两个维度）** + 作者 19:39/20:18
 *
 * 评审：「每家别只标"能不能用"，标两个维度」——
 *   ① **返回形态**：原始结果（[SHAPE_RETRIEVAL] 检索派，可溯源）vs 成品答案（[SHAPE_ANSWER] 答案派）
 *   ② **能不能跟模型连接共用 key**（[shareKeyConn]）
 *   ⇒ Agent 默认走检索派；排序：博查 → 智谱 → 秘塔。
 *
 * 作者 20:18：**认证不让人选** ——
 *   「**不配置密码就是没有密码，配置密码了就按密码**」
 *   ⇒ 一律**自动判定**（见 [resolveAuth]）：
 *     · 用户名 + 密码都填了 ⇒ Basic（自建 SearXNG 挂 nginx `auth_basic` 那种）
 *     · 只填了 key/token    ⇒ Bearer
 *     · 都没填              ⇒ 免认证（不带认证头）
 */
object SearchStore {

    private lateinit var sp: SharedPreferences

    // ---- 请求形状（怎么问）----
    const val KIND_BOCHA = "bocha"       // POST {base} + JSON 体
    const val KIND_SEARXNG = "searxng"   // GET {base}/search?q=…&format=json
    const val KIND_ZHIPU = "zhipu"        // POST + `{search_engine, search_query}` ⇒ search_result[]
    const val KIND_METASO = "metaso"      // POST + `{q, scope, size, includeSummary}` ⇒ webpages[]
    // ★★ 2026-11-29（作者：「搜索端点不太全」）：补上外面那几家常用 API（形状照 pi-web-access 的实现抄的）
    const val KIND_TAVILY = "tavily"      // POST {base}/search ＋ Bearer ⇒ results[]
    const val KIND_BRAVE = "brave"        // GET  {base}?q=&count= ＋ X-Subscription-Token ⇒ web.results[]
    const val KIND_SERPER = "serper"      // POST {base} ＋ X-API-KEY ⇒ organic[]
    const val KIND_EXA = "exa"            // POST {base} ＋ x-api-key ⇒ results[]
    const val KIND_JINA = "jina"          // GET  s.jina.ai/?q= ＋ Bearer ⇒ data[]
    const val KIND_PPLX = "pplx"          // POST /chat/completions ＋ Bearer ⇒ 成品答案（答案派）

    // ---- 返回形态（给什么）----
    const val SHAPE_RETRIEVAL = "retrieval"
    const val SHAPE_ANSWER = "answer"

    // ---- 自动判定出来的认证方式（★ 不让用户选）----
    const val AUTH_NONE = "none"
    const val AUTH_BEARER = "bearer"
    const val AUTH_BASIC = "basic"

    /** ★ 已废弃条目（作者要"清理干净"）：写回时**真删**，不是藏起来 */
    private val RETIRED = setOf("bing", "mysearch", "metatest", "authtest")

    data class Provider(
        val id: String,
        val label: String,
        val base: String,
        /** bearer 时=token；**basic 时=密码** */
        val key: String = "",
        val enabled: Boolean = false,
        val kind: String = KIND_SEARXNG,
        val shape: String = SHAPE_RETRIEVAL,
        /** 共用哪个**模型连接**的 key（空 = 用自己的） */
        val shareKeyConn: String = "",
        /** Basic 认证的用户名（**留空即"没有密码"** ⇒ 不带认证头） */
        val user: String = "",
    ) {
        /**
         * ★ Q9：`key` 是机密（bearer token / basic 密码）——
         *   **data class 自动生成的 `toString()` 会把它原样打出来**。显式覆盖成脱敏版。
         */
        override fun toString(): String =
            "Provider(id=$id, label=$label, base=$base, " +
                "key=" + (if (key.isBlank()) "空" else "已设(******)") +
                ", enabled=$enabled, kind=$kind, shape=$shape, shareKeyConn=$shareKeyConn, user=$user)"
    }

    val PRESETS: List<Provider> = listOf(
        // ★ 作者 21:14：**同时只能启用一家**，而且**默认一家都不启用**（要用自己去设置里挑一家打开）
        Provider("bocha", "博查（Bocha）", "https://api.bochaai.com/v1/web-search", "", false, KIND_BOCHA, SHAPE_RETRIEVAL),
        Provider("zhipu", "智谱（官方口径）", "https://open.bigmodel.cn/api/paas/v4/web_search", "", false, KIND_ZHIPU, SHAPE_RETRIEVAL),
        Provider("metaso", "秘塔（RikkaHub 口径）", "https://metaso.cn/api/v1/search", "", false, KIND_METASO, SHAPE_RETRIEVAL),
        Provider("searxng", "SearXNG（自建）", "", "", false, KIND_SEARXNG, SHAPE_RETRIEVAL),
    )

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("nephari_search", Context.MODE_PRIVATE)
        top.nephari.security.SecretStore.init(ctx)   // ★ Q9：key 的存取要保险柜就绪
    }

    private fun fromJson(o: JSONObject, fb: Provider?): Provider = Provider(
        id = o.optString("id"),
        // 预设的显示名/地址/形状**以代码为准**（不然旧存储里的名字会一直盖住新的）
        label = fb?.label ?: o.optString("label").ifBlank { o.optString("id") },
        base = o.optString("base").ifBlank { fb?.base ?: "" },
        key = decodeKey(o.optString("id"), o.optString("key")),
        enabled = o.optBoolean("enabled", fb?.enabled ?: false),
        kind = if (fb != null) fb.kind else o.optString("kind").ifBlank { KIND_SEARXNG },
        shape = if (fb != null) fb.shape else o.optString("shape").ifBlank { SHAPE_RETRIEVAL },
        shareKeyConn = o.optString("shareKeyConn"),
        user = o.optString("user"),
    )

    fun all(): List<Provider> {
        if (!::sp.isInitialized) return PRESETS
        val raw = sp.getString("providers", null) ?: return PRESETS
        val stored = runCatching { JSONArray(raw) }.getOrNull() ?: return PRESETS
        val byId = mutableMapOf<String, JSONObject>()
        for (i in 0 until stored.length()) {
            val o = stored.optJSONObject(i) ?: continue
            if (o.optString("id") in RETIRED) continue
            byId[o.optString("id")] = o
        }
        val preset = PRESETS.map { p -> byId[p.id]?.let { fromJson(it, p) } ?: p }
        val custom = byId.keys.filter { id -> PRESETS.none { it.id == id } }
            .mapNotNull { id -> byId[id]?.let { fromJson(it, null) } }
        val merged = preset + custom
        if (byId.size != stored.length()) save(merged)   // 有已删条目 ⇒ 写回干净的一份
        return merged
    }

    fun save(list: List<Provider>) {
        if (!::sp.isInitialized) return
        val arr = JSONArray()
        list.filterNot { it.id in RETIRED }.forEach { p ->
            // ★★ Q9：`key` **不进这个 JSON** —— 它以前是 nephari_search.xml 里的**明文**。
            //   JSON 里只留空串占位（结构一字不改），真值进密钥保险柜
            putSearchKey(p.id, p.key)
            arr.put(JSONObject().apply {
                put("id", p.id); put("label", p.label); put("base", p.base)
                put("key", ""); put("enabled", p.enabled); put("kind", p.kind)
                put("shape", p.shape); put("shareKeyConn", p.shareKeyConn); put("user", p.user)
            })
        }
        // ★ 用 commit()（同步）：否则紧接着的"能不能读回来"检查会读到旧值，探针就成假警报了
        sp.edit().putString("providers", arr.toString()).commit()
    }

    /** ★ Q9：把一家的 key/密码放进保险柜（空 = 删）；值没变就不重写 */
    private fun putSearchKey(id: String, key: String) {
        if (id.isBlank()) return
        val name = top.nephari.security.SecretStore.searchKey(id)
        if (key.isBlank()) {
            if (top.nephari.security.SecretStore.get(name).isNotBlank()) top.nephari.security.SecretStore.remove(name)
            return
        }
        if (top.nephari.security.SecretStore.get(name) != key) top.nephari.security.SecretStore.put(name, key)
    }

    /**
     * ★ Q9：取一家的 key —— **保险柜优先**。
     * **兜底**：保险柜里没有（= 迁移还没跑到这儿）⇒ 用 JSON 里那份**老明文**；
     *   已经是密文的则不当 key 用（交给迁移）。
     */
    private fun decodeKey(id: String, storedField: String): String {
        val v = top.nephari.security.SecretStore.get(top.nephari.security.SecretStore.searchKey(id))
        if (v.isNotBlank()) return v
        return if (top.nephari.security.SecretStore.isEncrypted(storedField)) "" else storedField
    }

    fun upsert(p: Provider) {
        val cur = all().toMutableList()
        val i = cur.indexOfFirst { it.id == p.id }
        if (i >= 0) cur[i] = p else cur += p
        // ★ 作者 21:14：**同时只能启用一家** —— 启用谁，就把别人全关掉（单选用）
        if (p.enabled) {
            for (j in cur.indices) {
                if (cur[j].id != p.id && cur[j].enabled) cur[j] = cur[j].copy(enabled = false)
            }
        }
        save(cur)
    }

    /** 只覆盖非空字段（留空 = 不动，避免把 key 误清）；[clearCreds]=true 时**显式清空** key/user/base（恢复"未配置"） */
    fun patch(
        id: String, base: String?, key: String?, enabled: Boolean?,
        label: String? = null, kind: String? = null, shape: String? = null,
        shareKeyConn: String? = null, user: String? = null, clearCreds: Boolean = false,
    ) {
        val cur = all().firstOrNull { it.id == id }
            ?: PRESETS.firstOrNull { it.id == id }
            ?: Provider(id, id, "", "", false, kind ?: KIND_SEARXNG)
        upsert(
            cur.copy(
                label = label?.takeIf { it.isNotBlank() } ?: cur.label,
                base = if (clearCreds) "" else base?.takeIf { it.isNotBlank() } ?: cur.base,
                key = if (clearCreds) "" else key?.takeIf { it.isNotBlank() } ?: cur.key,
                enabled = enabled ?: cur.enabled,
                kind = kind?.takeIf { it.isNotBlank() } ?: cur.kind,
                shape = shape?.takeIf { it.isNotBlank() } ?: cur.shape,
                shareKeyConn = shareKeyConn ?: cur.shareKeyConn,
                user = if (clearCreds) "" else user?.takeIf { it.isNotBlank() } ?: cur.user,
            )
        )
    }

    /** ★★ r279（B8）：全部关掉（选「不用」）⇒ 搜索不启用（`selected()` 返回 null） */
    fun selectNone() {
        save(all().map { it.copy(enabled = false) })
    }

    fun remove(id: String) {
        save(all().filterNot { it.id == id })
        // ★ Q9：这家没了 ⇒ 它那把 key 也别留在保险柜里
        top.nephari.security.SecretStore.remove(top.nephari.security.SecretStore.searchKey(id))
    }

    /** ★ 通用选项：结果数量（默认 10） */
    var resultCount: Int
        get() = if (!::sp.isInitialized) 10 else sp.getInt("count", 10).coerceIn(1, 50)
        set(v) { if (::sp.isInitialized) sp.edit().putInt("count", v.coerceIn(1, 50)).apply() }

    /** 实际用的 key/密码：自己的优先，否则借共用模型连接的 key */
    fun effectiveKey(p: Provider): String {
        if (p.key.isNotBlank()) return p.key
        if (p.shareKeyConn.isBlank()) return ""
        return ModelStore.connections().firstOrNull { it.id == p.shareKeyConn }?.apiKey.orEmpty()
    }

    /**
     * ★★ **自动判定认证方式**（作者 20:18：「不配置密码就是没有密码，配置密码了就按密码」）
     *   · 用户名 + 密码 ⇒ [AUTH_BASIC]
     *   · 只有 key/token ⇒ [AUTH_BEARER]
     *   · 都没有 ⇒ [AUTH_NONE]（不带认证头）
     */
    fun resolveAuth(p: Provider): String {
        val k = effectiveKey(p)
        return when {
            p.user.isNotBlank() && k.isNotBlank() -> AUTH_BASIC
            k.isNotBlank() -> AUTH_BEARER
            else -> AUTH_NONE
        }
    }

    /**
     * ★★ ③（作者 2026-09-25 19:09）：**当前选中的那一家**（**单选** —— 同时只能启用一家）
     *   · 选中 = 唯一搜索来源；**没选中 ⇒ null ⇒ 搜索不启用**（调用方必须明说，**不许猜**）
     *   · 「不是按顺序轮着试」：这里只会有 0 或 1 家
     */
    fun selected(): Provider? = all().firstOrNull { it.enabled }

    /** ★ ③：选中的那家**且真能用**（有地址；云端还要有自己的或共用的 key）—— 否则 null */
    fun selectedUsable(): Provider? = selected()?.takeIf { p ->
        p.base.isNotBlank() && (p.kind == KIND_SEARXNG || effectiveKey(p).isNotBlank())
    }

    /** ★ ③：未选中时给模型 / 用户的一句人话（**不许静默失败**、**不许猜一家**） */
    fun disabledHint(): String = "搜索未启用（请先在设置里选一家）"

    /**
     * ★★ 2026-11-29（作者：「搜索端点也配置几个」）：**搜索源地址预置**。
     *
     * 口径：只放**本 App 支持的四种请求形状**（见 [KIND_*]）——多宽一点地址但形状不对的家
     * （Tavily / Brave / Exa / Serper…）一律不放：填进去只会 4xx，不如当场说清楚。
     * 地址都去过官方文档：博查 `api.bocha.cn/v1/web-search`、智谱 `open.bigmodel.cn/api/paas/v4/web_search`、
     * 秘塔 `POST /api/v1/search`。SearXNG 给自建占位与一个公共实例（公共实例很多禁了 json）。
     */
    data class SearchPreset(
        val key: String,
        val label: String,
        val base: String,
        val kind: String,
        val shape: String = SHAPE_RETRIEVAL,
        /** true = 必需 key/token（否则免认证） */
        val needKey: Boolean = true,
        val note: String = "",
    )

    val SEARCH_PRESETS: List<SearchPreset> = listOf(
        SearchPreset(
            key = "bocha", label = "博查", base = "https://api.bocha.cn/v1/web-search",
            kind = KIND_BOCHA, note = "国内直连 · 按量计费 · 中文结果与摘要质量好",
        ),
        SearchPreset(
            key = "zhipu", label = "智谱 Web 搜索", base = "https://open.bigmodel.cn/api/paas/v4/web_search",
            kind = KIND_ZHIPU, note = "国内直连 · 可与智谱模型连接共用同一把 key（下面「共用模型 key」选它）",
        ),
        SearchPreset(
            key = "metaso", label = "秘塔", base = "https://metaso.cn/api/v1/search",
            kind = KIND_METASO, note = "国内直连 · 按量计费",
        ),
        SearchPreset(
            key = "searxng-self", label = "自建 SearXNG", base = "http://127.0.0.1:8080",
            kind = KIND_SEARXNG, needKey = false,
            note = "换成你自己实例的地址；实例的 settings.yml 要允许 json 格式，否则 /search 会报 403",
        ),
        SearchPreset(
            key = "tavily", label = "Tavily", base = "https://api.tavily.com/search",
            kind = KIND_TAVILY, note = "海外 · 专给 AI 的检索 API，免费额度小 · 需要外网出口",
        ),
        SearchPreset(
            key = "brave", label = "Brave Search", base = "https://api.search.brave.com/res/v1/web/search",
            kind = KIND_BRAVE, note = "海外 · 独立索引，不依赖 Google/Bing · 需要外网出口",
        ),
        SearchPreset(
            key = "serper", label = "Serper（Google 结果）", base = "https://google.serper.dev/search",
            kind = KIND_SERPER, note = "海外 · 转的是 Google 结果，按次计费 · 需要外网出口",
        ),
        SearchPreset(
            key = "exa", label = "Exa", base = "https://api.exa.ai/search",
            kind = KIND_EXA, note = "海外 · 语义检索派，返回正文片段 · 需要外网出口",
        ),
        SearchPreset(
            key = "jina", label = "Jina Search", base = "https://s.jina.ai/",
            kind = KIND_JINA, note = "海外 · 按页返回，免费额度够日常用 · 需要外网出口",
        ),
        SearchPreset(
            key = "pplx", label = "Perplexity", base = "https://api.perplexity.ai/chat/completions",
            kind = KIND_PPLX, shape = SHAPE_ANSWER,
            note = "海外 · 答案派：直接给整合回答（省 token，但不可逐条溯源）",
        ),
        SearchPreset(
            key = "searxng-pub", label = "公共 SearXNG", base = "https://searx.be",
            kind = KIND_SEARXNG, needKey = false,
            note = "不用 key，但很多公共实例禁了 json 格式，可能直接 403 —— 失败时换自建",
        ),
    )

    /** 当前地址是不是预置里的（UI 显示那句实话用） */
    fun searchPresetOf(base: String): SearchPreset? {
        val b = base.trim().trimEnd('/')
        if (b.isBlank()) return null
        return SEARCH_PRESETS.firstOrNull { it.base.trimEnd('/').equals(b, ignoreCase = true) }
    }

    /**
     * 可用的家 —— ★ ③ 起改成**单选**：只有「选中的那一家」会出现在这里；
     *   **未选中 / 选中但没配好 ⇒ 空**（调用方据「空」判不可用并说清原因）。
     *   （函数名与签名不变 —— 只是语义从「按顺序轮着试」收敛成「就用选中的那一家」。）
     */
    fun usable(): List<Provider> = listOfNotNull(selectedUsable())

    /** 给人看的认证描述（UI 用；★ 不回显密钥本体） */
    fun authLabel(p: Provider): String = when (resolveAuth(p)) {
        AUTH_BASIC -> "用户名+密码（${p.user}）"
        AUTH_BEARER -> "Bearer key"
        else -> "免认证"
    }

    /** 给人看的请求形状描述（四种，别都写成"博查形状"） */
    fun kindLabel(p: Provider): String = when (p.kind) {
        KIND_SEARXNG -> "SearXNG 形状"
        KIND_ZHIPU -> "智谱形状"
        KIND_METASO -> "秘塔形状"
        KIND_TAVILY -> "Tavily 形状"
        KIND_BRAVE -> "Brave 形状"
        KIND_SERPER -> "Serper 形状"
        KIND_EXA -> "Exa 形状"
        KIND_JINA -> "Jina 形状"
        KIND_PPLX -> "Perplexity 形状"
        else -> "博查形状"
    }
}
