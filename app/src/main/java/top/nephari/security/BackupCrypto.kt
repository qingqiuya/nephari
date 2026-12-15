package top.nephari.security

import org.json.JSONObject
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.PBEKeySpec
import javax.crypto.spec.SecretKeySpec

/**
 * ★★ r204（乙-13）：备份导出用的「口令派生」加密 —— 跨机可用那一层
 *
 * 依据：内部设计文档 §「密钥加密/解密方案」B/C/D
 *   ① PBKDF2-HMAC-SHA256：口令 ＋ **随机盐(16B)** ＋ 迭代 200k~600k ⇒ KEK(32B)
 *   ② AES-256-GCM（**随机 IV 12B**）
 *   ③ 信封：`{ kdf:"pbkdf2-sha256", iters:<n>, salt:<b64>, iv:<b64>, ct:<b64>, tag:<b64>, schema:1 }`
 *      ★ 盐/IV 明文存（可以）· ★ 口令**绝不存**
 *   ④ 解密：同法派生 ⇒ GCM 校验；★ tag 不过 = **口令错/被篡改** ⇒ 明确报错（✗ 不硬解、✗ 不回退默认值）
 *
 * ★ 与 [SecretStore] 的分工（§C）：
 *   · SecretStore（Keystore）= **平时存储**，绑设备、跨机解不开；
 *   · 本文件 = **搬家用**，跨机可解（口令只在内存里活一瞬，✗ 不落盘）
 *   ⇒ 「搬一次家，顺手把明文升级成加密」：老明文 key 导进来直接进保险柜。
 *
 * ★ 纪律（§D）：✗ 不打印 key（也不进命令行）；出问题如实报。
 *
 * ★ 为什么裸 JCE 能编过：PBKDF2WithHmacSHA256 / AES/GCM/NoPadding 都是
 *   Android API 26+ 与 JVM 自带的原语 —— **一行自造算法都没有**（同 `Q9` 口径）。
 */
object BackupCrypto {

    const val KDF = "pbkdf2-sha256"
    const val SCHEMA = 1

    /** 默认迭代：落在 200k~600k 之间（§B①）；写入信封，解密按信封里的值走 */
    const val DEFAULT_ITERS = 320_000
    const val MIN_ITERS = 200_000
    const val MAX_ITERS = 600_000

    private const val SALT_BYTES = 16
    private const val IV_BYTES = 12
    private const val TAG_BYTES = 16
    private const val KEY_BITS = 256

    /** 盐/IV 长度（单测/自证用） */
    const val SALT_LEN = SALT_BYTES
    const val IV_LEN = IV_BYTES

    private fun b64e(b: ByteArray): String = Base64.getEncoder().encodeToString(b)
    private fun b64d(s: String): ByteArray = Base64.getDecoder().decode(s)

    /** 随机盐（每次导出都换） */
    fun newSalt(): ByteArray = ByteArray(SALT_BYTES).also { SecureRandom().nextBytes(it) }

    /** 派生 KEK：PBKDF2-HMAC-SHA256（唯一实现，加密/解密共用） */
    fun deriveKey(pass: String, salt: ByteArray, iters: Int): SecretKey {
        val spec = PBEKeySpec(pass.toCharArray(), salt, iters, KEY_BITS)
        val raw = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256").generateSecret(spec).encoded
        return SecretKeySpec(raw, "AES")
    }

    /**
     * 加密明文 → 信封 JSON。口令为空 ⇒ 抛异常（调用点先判，别产出"空口令的加密"）。
     * @param iters 迭代（会被夹到 200k~600k）
     */
    fun encrypt(plain: String, pass: String, iters: Int = DEFAULT_ITERS): JSONObject {
        require(pass.isNotEmpty()) { "口令不能为空" }
        val n = iters.coerceIn(MIN_ITERS, MAX_ITERS)
        val salt = newSalt()
        val key = deriveKey(pass, salt, n)
        val c = Cipher.getInstance("AES/GCM/NoPadding")
        c.init(Cipher.ENCRYPT_MODE, key)          // ★ 随机 IV（系统生成，读回存盘）
        val iv = c.iv
        val out = c.doFinal(plain.toByteArray(Charsets.UTF_8))   // ct ‖ tag
        val ct = out.copyOfRange(0, out.size - TAG_BYTES)
        val tag = out.copyOfRange(out.size - TAG_BYTES, out.size)
        return JSONObject().apply {
            put("enc", true)
            put("kdf", KDF)
            put("iters", n)
            put("salt", b64e(salt))
            put("iv", b64e(iv))
            put("ct", b64e(ct))
            put("tag", b64e(tag))
            put("schema", SCHEMA)
        }
    }

    /**
     * 解密信封。**永不抛异常**（口径：口令错 ⇒ 返回 null，由调用点明确报错，✗ 不硬解）。
     * @return 明文；null = 口令错 / 被篡改 / 格式不认
     */
    fun decrypt(env: JSONObject, pass: String): String? {
        if (pass.isEmpty()) return null
        return runCatching {
            if (env.optString("kdf", KDF) != KDF) return null
            val iters = env.optInt("iters", DEFAULT_ITERS)
            val salt = b64d(env.getString("salt"))
            val iv = b64d(env.getString("iv"))
            val ct = b64d(env.getString("ct"))
            val tag = b64d(env.getString("tag"))
            val key = deriveKey(pass, salt, iters)
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(TAG_BYTES * 8, iv))
            String(c.doFinal(ct + tag), Charsets.UTF_8)
        }.getOrNull()
    }

    /** 这是不是一个「口令加密信封」 */
    fun isEnvelope(o: Any?): Boolean = o is JSONObject && o.optBoolean("enc", false) && o.has("ct")

    /** 缺哪些必需字段（校验/自证用；空 = 完整） */
    fun missingFields(env: JSONObject): List<String> =
        listOf("kdf", "iters", "salt", "iv", "ct", "tag").filter { !env.has(it) }
}
