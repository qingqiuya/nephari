package top.nephari.security

import android.content.Context
import android.content.SharedPreferences
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import java.security.KeyStore
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec

/**
 * ★★ 密钥保险柜（`Q9` 存储层）—— 2026-09-25 作者
 *
 * ## 方案：Android Keystore（AES-256-GCM）+ 密文落在专用 sp 文件 `nephari_secrets.xml`
 *
 * ### 为什么**不**用 `androidx.security:security-crypto`（EncryptedSharedPreferences）
 * 不是"懒得引"，是**这个库已经被官方废弃了**。androidx 官方发布说明原文：
 *   · `security-crypto:1.1.0-alpha07`（2025-04-09）API Changes：
 *     *"Deprecated all APIs in favour of existing platform APIs and **direct use of Android Keystore**."*
 *   · `security-crypto:1.1.0-beta01`（2025-06-04）同一句
 *   ⇒ **1.1.0 stable（2025-07-30）是"带着全部 API 已废弃"发出来的**，官方给的替代方案正是
 *     **直接用 Android Keystore**。所以这里照官方替代口径做：
 *     **只用平台密码学原语（`AndroidKeyStore` + `AES/GCM/NoPadding`），一行自造算法都没有。**
 *   附带好处：少背 `tink-android`（~1.5MB）一个依赖 —— 与本工程"依赖刻意保持最小"一致。
 *
 * ### 四条配套（`Q9` 原文）落在哪
 *  ① **不落明文盘**：只有 [put] 落盘，落的永远是 `enc:v1:` 密文；明文只在内存里活到加密那一瞬
 *  ② **不进日志**：本文件**全程不调用 Log**，也**不把任何值拼进字符串**（只有名字与成功/失败）
 *  ③ **key 只存一处**：一把 key = 保险柜里一个名字；迁移成功后老位置那份**真删**
 *  ④ **导出/备份默认不带 key**：Keystore 私钥**不可导出、永不离开设备**；
 *     且 manifest 的备份规则（`res/xml/backup_rules.xml` / `data_extraction_rules.xml`）把相关文件排除
 *
 * ### ★ 兜底口径：「绝不丢 key」
 *  · **先写保险柜、再回读校验**（[putVerified]），校验一模一样才去删老明文
 *  · 迁移里任何一步失败（加密失败 / 回读不一致 / 落盘失败）⇒ **老明文原样留着**，一个字都不动
 *  · [available] 为假（Keystore 不可用）⇒ 迁移**一项都不动**
 *  · [get] 解不开一律返回空串，**绝不抛异常**（绝不把密码学失败甩到 UI 上）
 *  · ★ [put] **永不退化成明文写盘**：加不出来就不写（宁可这次没存上，也不留个明文坑）
 *
 * ### 密文格式（留了换算法的升级位）
 *  `enc:v1:<base64(iv ‖ ciphertext)>`，`iv` = 12 字节（每次随机，Keystore 强制不复用）
 */
object SecretStore {

    // ---------------- 常量 ----------------

    /** 保险柜文件（app 私有目录；**单独一个文件** ⇒ 备份规则能精确排除它） */
    const val VAULT_FILE = "nephari_secrets"

    /** 密文前缀 + 版本：值以此开头 = 已加密（幂等判据就靠它） */
    const val PFX = "enc:v1:"

    // 老位置（迁移来源）
    const val LEGACY_AGENT = "agent"
    const val LEGACY_MODELS = "models"
    const val LEGACY_SEARCH = "nephari_search"

    /** 主模型 key / 云端 embedding key 的保险柜名（与老 sp 键名同名 ⇒ 换一把只改一个地方） */
    const val K_API_KEY = "api_key"
    const val K_EMBED_KEY = "embed_key"

    /** 岗位 key 名（`key_<role>`，与老 sp 键名同名） */
    fun roleKey(role: String) = "key_" + role.lowercase()

    /** 模型连接 key 名（老版躺在 `models.xml` 的 connections JSON `apiKey` 字段里） */
    fun connKey(id: String) = "conn_$id"

    /** 搜索服务 key 名（老版躺在 `nephari_search.xml` 的 providers JSON `key` 字段里） */
    fun searchKey(id: String) = "search_$id"

    /** ★★ r198（乙-7）：多家 TTS 的 key（每家一把，名字 = `tts_key_<家id>`） */
    fun ttsKey(vendorId: String) = "tts_key_" + vendorId.lowercase()

    /**
     * ★★ r209（乙-18）：**保留名 / 非业务密钥** —— 本机自用的口令，不算用户业务 key。
     *
     * 现状只有一条：【自动备份口令】`bk_auto_pass`（App 内自动备份到点自用；✗ 用户看不到也用不到）。
     *   · 它和业务 key（模型/搜索/TTS/连接）**不是一类东西** ⇒ 列表里要**单列**，✗ 不能混进业务 key 计数；
     *   · ★ 所以 `snapshot()`（备份导出用）**默认不打包保留名** —— 免得「key 3 把」里混着一个自动口令，
     *     也免得还原到别的机器时**悄悄改掉那台机器的自动备份口令**。
     *   · 名字本身不泄露任何值（`bk_` 前缀一看就不是业务 key）。
     */
    const val K_AUTO_PASS = "bk_auto_pass"

    /** ★★ beta 0.3.x：WebDAV 口令（本机自用，**不进备份包** —— 备份要 PUT 到远端，口令跟着包走等于把钥匙一起寄出去） */
    const val K_WEBDAV_PASS = "bk_webdav_pass"

    private val RESERVED = setOf(K_AUTO_PASS, K_WEBDAV_PASS)

    /**
     * ★★ r318：**登录凭据**（ChatGPT 套餐的 OAuth token）—— 名字前缀。
     *   为什么也算保留名：
     *     · 它不是"用户配的 key"，混进「业务 key 3 把」里只会让人看不懂（值是一坨 JSON）；
     *     · 里面有 **refresh token**（长期、可换新 token）⇒ **✗ 不进备份包**
     *       （丢了重新登录一次就有；跟着备份包到处跑反而多一处泄露面）。
     *   ⚠️ 与"本机自用口令"分开报（[loginNames] / [reservedNames]）—— 语义不同，别混着数。
     */
    const val LOGIN_PREFIX = "chatgpt_"

    /** 是不是保留名（非业务密钥） */
    fun isReserved(name: String): Boolean {
        val n = name.trim()
        return n in RESERVED || n.startsWith(LOGIN_PREFIX)
    }

    /** ★ r318：本机的登录凭据名（ChatGPT 套餐那类；只给名字，不给值） */
    fun loginNames(): List<String> = names().filter { it.startsWith(LOGIN_PREFIX) }

    /** ★ 业务 key 名（用户配的模型/搜索/TTS/连接 key）—— **不含**保留名 */
    fun businessNames(): List<String> = names().filterNot { isReserved(it) }

    /**
     * ★ 本机自用口令名（如自动备份口令）—— **单列**，供 UI/自检与业务 key 分开呈现。
     * ★ r318：**不含登录凭据**（它们由 [loginNames] 单列；两处都算会把条数算重）
     */
    fun reservedNames(): List<String> =
        names().filter { !it.startsWith(LOGIN_PREFIX) && isReserved(it) }

    private const val KEYSTORE = "AndroidKeyStore"
    private const val ALIAS = "nephari.secret.v1"
    private const val TRANSFORM = "AES/GCM/NoPadding"
    private const val TAG_BITS = 128
    private const val IV_BYTES = 12

    // ---------------- 两条可注入的缝（生产 = Keystore + sp；单测 = 假实现）----------------
    //   为什么留缝：没有真机也要能**真跑**一遍"写入后 dump sp"和"迁移"（判据 2/3），
    //   所以把「密码学」和「存储」抽成两个小接口，单测里换成 JCE+AES-GCM（算法/格式与生产一致）
    //   和内存 Map（= 假 sp）。生产路径一行不变。

    internal interface Sealer {
        /** 每次加密自带随机 IV；null = 失败 */
        fun seal(plain: ByteArray): ByteArray?
        /** null = 解不开 */
        fun open(blob: ByteArray): ByteArray?
        /** 保险柜可用？（能拿到/生成 Keystore 密钥） */
        fun probe(): Boolean
    }

    internal interface KV {
        fun get(k: String): String?
        /** v = null ⇒ 删；@return 是否**真的落盘**了 */
        fun put(k: String, v: String?): Boolean
        /** ★★ r204：盘上现有的键名（备份导出时**枚举密钥名**用；只给名字不给值） */
        fun keys(): List<String>
    }

    private class SpKV(private val sp: SharedPreferences) : KV {
        override fun get(k: String): String? = sp.getString(k, null)
        override fun put(k: String, v: String?): Boolean {
            val e = sp.edit()
            if (v == null) e.remove(k) else e.putString(k, v)
            // ★ commit（同步）而不是 apply：迁移要"确认写进去了"才敢删老明文
            return e.commit()
        }
        override fun keys(): List<String> = runCatching { sp.all.keys.toList() }.getOrDefault(emptyList())
    }

    private var vault: KV? = null
    private var agentKv: KV? = null
    private var modelsKv: KV? = null
    private var searchKv: KV? = null
    private var sealer: Sealer? = null
    private var degradedFlag = false

    /**
     * 解密结果的**进程内**缓存。
     * 为什么要：Keystore 解密是一次 binder 调用（~0.2–2ms），而 `Prefs.apiKey` 这种读
     * 会跟着 Compose 重组反复取（设置页每敲一个字都重组一次）⇒ 不缓存就是"每敲一下敲一次 Keystore"。
     * ★ 缓存里是明文，但**只在内存**（发请求时它本来也得在内存里），落盘永远是密文。
     * ★ `put` 只**失效**不填缓存 —— 因为迁移的回读校验([putVerified])必须真解一次，
     *   不能变成"写完后读自己的缓存"（那就成了自己证明自己）。
     */
    private val cache = java.util.concurrent.ConcurrentHashMap<String, String>()

    // ---------------- 生命周期 ----------------

    /**
     * 幂等：第一次进来铺保险柜并**跑一次迁移**；之后每次调用直接返回。
     * ★ `Prefs.init` / `ModelStore.init` / `SearchStore.init` 都会调它 ⇒ 谁先 init 都不怕。
     */
    fun init(ctx: Context) {
        if (vault != null) return
        val app = ctx.applicationContext
        vault = SpKV(app.getSharedPreferences(VAULT_FILE, Context.MODE_PRIVATE))
        agentKv = SpKV(app.getSharedPreferences(LEGACY_AGENT, Context.MODE_PRIVATE))
        modelsKv = SpKV(app.getSharedPreferences(LEGACY_MODELS, Context.MODE_PRIVATE))
        searchKv = SpKV(app.getSharedPreferences(LEGACY_SEARCH, Context.MODE_PRIVATE))
        sealer = KeystoreSealer()
        migrateLegacy()          // ★ 首次启动自动搬（幂等，见下）
    }

    /** 单测入口：把两条缝换成假实现 */
    internal fun installForTest(v: KV, a: KV, m: KV, s: KV, se: Sealer) {
        vault = v; agentKv = a; modelsKv = m; searchKv = s; sealer = se
        degradedFlag = false; cache.clear()
    }

    // ---------------- 读写（保险柜本体）----------------

    /** 保险柜可用？（Keystore 拿不到密钥 = 不可用 ⇒ 迁移不碰任何东西） */
    fun available(): Boolean = runCatching { sealer?.probe() == true }.getOrDefault(false)

    /**
     * 取一个密钥。**永不抛异常**。
     *  · 没存过 / 明文残留 / 解不开（密钥被系统作废等）⇒ 一律返回空串
     */
    fun get(name: String): String {
        val n = name.trim()
        if (n.isEmpty()) return ""
        cache[n]?.let { return it }
        val stored = runCatching { vault?.get(n) }.getOrNull() ?: return ""
        if (stored.isEmpty()) return ""
        if (!stored.startsWith(PFX)) return ""      // ★ 明文残留不当密钥用（迁移负责处理它）
        val raw = runCatching { Base64.getDecoder().decode(stored.substring(PFX.length)) }.getOrNull() ?: return ""
        val plain = runCatching { sealer?.open(raw) }.getOrNull() ?: return ""
        val s = runCatching { String(plain, Charsets.UTF_8) }.getOrDefault("")
        if (s.isNotEmpty()) cache[n] = s                // 解开了才缓存（空值本就不该存在）
        return s
    }

    /**
     * 写一个密钥（空 = 删）。
     * ★ **绝不退化成明文**：加不出来就返回 false 且**什么都不写**。
     * @return 是否已落到盘上
     */
    fun put(name: String, value: String): Boolean {
        val v = vault ?: return false
        val n = name.trim()
        if (n.isEmpty()) return false
        cache.remove(n)                       // ★ 先失效（回读校验要真解一次，见 cache 说明）
        if (value.isBlank()) return runCatching { v.put(n, null) }.getOrDefault(false)
        val enc = runCatching { seal(value) }.getOrNull()
        if (enc == null) { degradedFlag = true; return false }
        return runCatching { v.put(n, enc) }.getOrDefault(false)
    }

    fun remove(name: String) {
        val n = name.trim()
        cache.remove(n)
        runCatching { vault?.put(n, null) }
    }

    /**
     * ★★ r318（2026-10-17）：**有密文、但解不开** —— 与「从来没设过」是**两回事**，界面必须分开说。
     *
     * 典型场景：**卸载重装 / 换签名** ⇒ Android Keystore 里那把密钥没了（Keystore 私钥不随备份走），
     *   老密文还躺在 `nephari_secrets.xml` 里 ⇒ [get] 一律返回空串。
     * 用户看到「Key 未设置」会以为自己没填过 —— 更可能是"填过、但被重装弄丢了"。
     *
     * 判据：盘上有 `enc:v1:` 开头的值，而 [get] 读不出来（且保险柜本身可用）。
     * ✗ 不抛异常；保险柜不可用（Keystore 整个坏掉）也算 broken（那更需要提示）。
     */
    fun broken(name: String): Boolean {
        val n = name.trim()
        if (n.isEmpty()) return false
        if (get(n).isNotEmpty()) return false
        val stored = runCatching { vault?.get(n) }.getOrNull() ?: return false
        return stored.startsWith(PFX)
    }

    /** 值是否已是本方案的密文（迁移幂等判据） */
    fun isEncrypted(v: String) = v.startsWith(PFX)

    // ---------------- ★★ r204（乙-13）：备份导出/导入用的全量口（★ 只在内存，✗ 不落临时文件）----------------

    /**
     * 保险柜里**所有**存着的密钥名（只给名字）。备份导出时据此逐把取明文。
     * ★ 只列**本方案密文**（`enc:v1:` 前缀）的名字 —— 明文残留不当密钥（与 [get] 同口径）。
     */
    fun names(): List<String> = runCatching {
        vault?.keys()?.filter { k ->
            val v = vault?.get(k)
            !v.isNullOrEmpty() && v.startsWith(PFX)
        } ?: emptyList()
    }.getOrDefault(emptyList())

    /**
     * ★★ 备份导出用：把保险柜里的**业务密钥**取成 名→明文（★ **只在内存里活一瞬**，由调用点
     *   立刻用口令信封加密；✗ 绝不写盘、✗ 绝不进日志、✗ 绝不进命令行）。
     *
     * ★ r209：**默认不含保留名**（自动备份口令等本机自用口令，见 [K_AUTO_PASS]）——
     *   它们不是业务 key，不入包、不混计数；真要一起带请显式 `includeReserved = true`。
     */
    fun snapshot(includeReserved: Boolean = false): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        names().forEach { n ->
            if (!includeReserved && isReserved(n)) return@forEach
            val v = get(n)
            if (v.isNotEmpty()) out[n] = v
        }
        return out
    }

    /**
     * ★★ 备份还原用：批量写回（明文只进内存，落盘永远是密文 —— 本机 Keystore 重加密）。
     * @return 成功落盘的条数
     */
    fun importAll(map: Map<String, String>): Int {
        var n = 0
        map.forEach { (k, v) -> if (k.isNotBlank() && v.isNotBlank() && put(k, v)) n++ }
        return n
    }

    /** 是否出现过"想写但没写成"（保险柜降级）—— 给将来 UI 提示留的口子，本文件不打日志 */
    fun degraded() = degradedFlag

    // ---------------- 加密 ----------------

    private fun seal(plain: String): String? {
        val bytes = sealer?.seal(plain.toByteArray(Charsets.UTF_8)) ?: return null
        return PFX + Base64.getEncoder().withoutPadding().encodeToString(bytes)
    }

    // ---------------- ★ 迁移（老明文 → 保险柜）----------------

    /**
     * 老版明文 → 保险柜。**幂等**（跑一百遍结果一样）、**失败绝不丢 key**。
     *
     * 三个来源（老位置）：
     *  ① `agent.xml`  ：`api_key` / `embed_key` / `key_<role>`
     *  ② `models.xml` ：`connections` JSON 里每条连接的 `apiKey` 字段
     *  ③ `nephari_search.xml`：`providers` JSON 里每家的 `key` 字段
     *
     * 每一处都是同一套动作：
     *   `加密 → 写保险柜 → **回读校验** → 一模一样才删老明文`
     * 任何一步不成立 ⇒ 这一项**原地不动**（老明文继续可用），下次启动再试。
     */
    fun migrateLegacy() {
        val agent = agentKv ?: return
        val models = modelsKv ?: return
        val search = searchKv ?: return
        if (!available()) return                     // ★ Keystore 不可用 ⇒ 一项都不动

        // ① agent.xml（主 key / 云端 embedding key / 各岗位 key）
        for (k in agentSecretNames()) moveKey(agent, k)

        // ② models.xml：连接表（JSON 结构不变，只把那一个字段清空）
        migrateJson(models, "connections", "apiKey") { id -> connKey(id) }

        // ③ nephari_search.xml：搜索服务表
        migrateJson(search, "providers", "key") { id -> searchKey(id) }
    }

    private fun agentSecretNames(): List<String> = buildList {
        add(K_API_KEY); add(K_EMBED_KEY)
        top.nephari.ModelRole.entries.forEach { add(roleKey(it.name)) }
    }

    /** 老位置是"一个键一个值"的情形：搬 + 删老明文 */
    private fun moveKey(sp: KV, name: String) {
        val cur = runCatching { sp.get(name) }.getOrNull() ?: return
        if (cur.isEmpty() || isEncrypted(cur)) return            // 空 / 已是密文 ⇒ 幂等跳过
        if (!putVerified(name, cur)) return                       // ✗ ⇒ 老明文原样留着
        sp.put(name, null)                                        // ✓ 才删
    }

    /**
     * 老位置是"JSON 数组里的一个字段"的情形（连接表 / 搜索表）。
     * 结构与字段名**都不动**，只是把那个字段的值搬去保险柜、原地留空串。
     */
    private fun migrateJson(sp: KV, arrayKey: String, field: String, vaultName: (String) -> String) {
        val raw = runCatching { sp.get(arrayKey) }.getOrNull() ?: return
        if (raw.isBlank()) return
        val arr = runCatching { org.json.JSONArray(raw) }.getOrNull() ?: return
        var changed = false
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id")
            if (id.isBlank()) continue
            val cur = o.optString(field)
            if (cur.isEmpty() || isEncrypted(cur)) continue        // 幂等跳过
            if (!putVerified(vaultName(id), cur)) continue          // ✗ ⇒ 这条不动
            o.put(field, "")                                        // ✓ 老位置清空
            changed = true
        }
        if (changed) sp.put(arrayKey, arr.toString())
    }

    /**
     * ★★ 写 + **回读校验**：只有"读回来和原来一模一样"才算搬成功。
     *   （这是"绝不丢 key"的落点：不校验就等于把老明文删了换一个可能解不开的密文）
     */
    private fun putVerified(name: String, plain: String): Boolean {
        if (!put(name, plain)) return false
        return get(name) == plain
    }

    // ---------------- 生产用 Sealer：Android Keystore ----------------

    private class KeystoreSealer : Sealer {

        @Volatile private var cached: SecretKey? = null

        /** Keystore 里的密钥（没有就生成一把，别名固定；**私钥永不出 TEE/Keystore**） */
        private fun key(): SecretKey {
            cached?.let { return it }
            synchronized(this) {
                cached?.let { return it }
                val ks = KeyStore.getInstance(KEYSTORE).apply { load(null) }
                val existing = (ks.getEntry(ALIAS, null) as? KeyStore.SecretKeyEntry)?.secretKey
                val k = existing ?: KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, KEYSTORE).apply {
                    init(
                        KeyGenParameterSpec.Builder(
                            ALIAS,
                            KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
                        )
                            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                            .setKeySize(256)
                            // ★ 强制"每次加密一个新 IV"（重复 IV 在 GCM 下是致命的，交给系统把关）
                            .setRandomizedEncryptionRequired(true)
                            .build()
                    )
                }.generateKey()
                cached = k
                return k
            }
        }

        override fun probe(): Boolean = runCatching { key(); true }.getOrDefault(false)

        override fun seal(plain: ByteArray): ByteArray? = runCatching {
            // ★★ r198 修正：这种 key 是「强制随机 IV」（setRandomizedEncryptionRequired 默认 true）
            //   ⇒ **不能自己传 IV**（传了 keystore2 报 CALLER_NONCE_PROHIBITED，写保险柜必失败）；
            //   由系统在 init 时生成，再读 `cipher.iv` 带出来存盘（解密时照常把 IV 传回去）
            val c = Cipher.getInstance(TRANSFORM)
            c.init(Cipher.ENCRYPT_MODE, key())
            val iv = c.iv
            iv + c.doFinal(plain)
        }.getOrNull()

        override fun open(blob: ByteArray): ByteArray? =
            if (blob.size <= IV_BYTES) null else runCatching {
                val c = Cipher.getInstance(TRANSFORM)
                c.init(Cipher.DECRYPT_MODE, key(), GCMParameterSpec(TAG_BITS, blob.copyOfRange(0, IV_BYTES)))
                c.doFinal(blob.copyOfRange(IV_BYTES, blob.size))
            }.getOrNull()
    }
}
