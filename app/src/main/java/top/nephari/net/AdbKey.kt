package top.nephari.net

import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import android.util.Log
import java.math.BigInteger
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyPairGenerator
import java.security.KeyStore
import java.security.PrivateKey
import java.security.Signature
import java.security.cert.X509Certificate
import java.security.interfaces.RSAPublicKey

/**
 * adb 身份密钥（**App 自己持有**）  v0.1（2026-09-26 作者）
 *
 * 为什么要有它：无线调试的 connect 口走 **TLS 客户端证书**（证书公钥必须已在设备 adb_keys 里）；
 * 有线/TCP 口走 adb 的 **AUTH token 签名**。两条路都要「App 自己有一把 adb 密钥」。
 * 这是「App 自己点火」与「电脑 adb 手动点火」的分水岭。
 *
 * ★ 为什么用 AndroidKeyStore 而不是「软件生成 + BouncyCastle 造证书」（对照 Shizuku 的 AdbKey.kt）：
 *   AndroidKeyStore 在生成 RSA 密钥时会**自动配一张自签 X.509 证书** ⇒
 *   省掉 BouncyCastle 依赖（本仓依赖刻意最小）+ 省掉手搓 DER（易错）。
 *   密钥不可导出（uninstall 即销毁），比把 PKCS8 明文落盘更安全。
 *
 * ★ adb 公钥格式（`system/core/libcrypto_utils/android_pubkey.c`，照 Shizuku 的编码口径）：
 *   base64( uint32LE(modulus字节数/4) + uint32LE(n0inv) + modulus(小端) + rr(小端) + uint32LE(exponent) )
 *   + " <名字>\0"
 *
 * 红线：密钥永不外发、永不打印（只打印指纹/长度/别名）。
 */
object AdbKey {

    const val TAG = "NephariAdb"
    private const val KS_TYPE = "AndroidKeyStore"

    /**
     * ★★ 2026-09-26：别名升 **v2** —— 因为下面给密钥加了 `SIGNATURE_PADDING_RSA_PSS`。
     * Keystore 的 KeyGenParameterSpec **不可变**（已生成的 key 改不了 spec）⇒ 换名字重建。
     * 为什么要 PSS：无线 connect 口只收 **TLS 1.3**（实测 TLS 1.2 被回 `protocol version` 告警），
     * 而 TLS 1.3 的 `CertificateVerify` **强制 RSA-PSS**；只给 PKCS#1 的旧 key 会在
     * Conscrypt 里报 `RSA routines:OPENSSL_internal:internal error`（实测踩到）。
     */
    private const val ALIAS = "nephari_adb_key_v2"
    private const val ALIAS_LEGACY = "nephari_adb_key"

    private const val MODULUS_BYTES = 2048 / 8
    private const val MODULUS_WORDS = MODULUS_BYTES / 4
    private const val ADB_PUBKEY_SIZE = 524   // 4+4+256+256+4

    @Volatile private var cached: KeyStore.PrivateKeyEntry? = null

    // ---------------- 取/建密钥 ----------------

    @Volatile private var appCtx: android.content.Context? = null

    /**
     * ★ r152（2026-09-26）：初始化 App 上下文 —— 自此后 [privateKey]/[certificate]/[publicKey]/[sign]
     *   全部走 **AdbIdentity 的软件密钥**（原因见 AdbIdentity 顶部注释：Keystore 密钥
     *   签不出 Conscrypt 要的 TLS 1.3 PSS）。
     */
    fun init(ctx: android.content.Context) { appCtx = ctx.applicationContext }

    private fun id(): AdbIdentity.Id =
        AdbIdentity.get(appCtx?.filesDir ?: error("AdbKey.init(ctx) 未调用"))

    @Synchronized
    fun entry(): KeyStore.PrivateKeyEntry {
        cached?.let { return it }
        val ks = KeyStore.getInstance(KS_TYPE).apply { load(null) }
        // ★ 清掉 v1 别名（它的 spec 不含 PSS，TLS 1.3 用不了）
        if (ks.containsAlias(ALIAS_LEGACY)) {
            runCatching {
                ks.deleteEntry(ALIAS_LEGACY)
                Log.i(TAG, "AdbKey：已删除旧别名 $ALIAS_LEGACY（spec 不含 PSS）")
            }
        }
        if (!ks.containsAlias(ALIAS)) {
            Log.i(TAG, "AdbKey：生成 App 自持 adb 密钥（AndroidKeyStore，别名=$ALIAS，RSA-2048）")
            val kpg = KeyPairGenerator.getInstance(KeyProperties.KEY_ALGORITHM_RSA, KS_TYPE)
            kpg.initialize(
                KeyGenParameterSpec.Builder(
                    ALIAS,
                    KeyProperties.PURPOSE_SIGN or KeyProperties.PURPOSE_VERIFY
                )
                    .setKeySize(2048)
                    // ★ adb 的 AUTH 签名是 PKCS#1 v1.5 + **SHA-1**（`RSA_sign(NID_sha1,…)`）⇒ 必须放 SHA1
                    .setDigests(
                        KeyProperties.DIGEST_SHA1, KeyProperties.DIGEST_SHA256,
                        KeyProperties.DIGEST_SHA384, KeyProperties.DIGEST_SHA512,
                    )
                    // ★ 两种 padding 都要：
                    //   PKCS#1 v1.5 —— adb AUTH（SHA1withRSA）
                    //   RSA-PSS     —— TLS 1.3 的 CertificateVerify（rsa_pss_rsae_sha256）
                    .setSignaturePaddings(
                        KeyProperties.SIGNATURE_PADDING_RSA_PKCS1,
                        KeyProperties.SIGNATURE_PADDING_RSA_PSS,
                    )
                    .build()
            )
            kpg.generateKeyPair()
        }
        val e = ks.getEntry(ALIAS, null) as? KeyStore.PrivateKeyEntry
            ?: error("AndroidKeyStore 里取不到 $ALIAS")
        cached = e
        return e
    }

    fun privateKey(): PrivateKey = id().key

    /** 软件身份的自签证书（无线调试 TLS 客户端证书就用它） */
    fun certificate(): X509Certificate = id().cert

    fun publicKey(): RSAPublicKey = certificate().publicKey as RSAPublicKey

    // ---------------- 签名（AUTH token） ----------------

    /** SHA1withRSA = PKCS#1 v1.5 + SHA-1（与 adb 的 `RSA_sign(NID_sha1,…)` 等价） */
    fun sign(data: ByteArray): ByteArray =
        Signature.getInstance("SHA1withRSA").apply {
            initSign(privateKey())
            update(data)
        }.sign()

    /**
     * ★ 2026-09-26 诊断：这把 Keystore 密钥到底能做哪些签名？
     *   TLS 1.3 的 CertificateVerify 要 **RSA-PSS**；adb AUTH 要 **SHA1+PKCS#1 v1.5**。
     *   （真机现象：Conscrypt 起 TLS 时在 RSA 签名处报 `RSA routines:OPENSSL_internal:internal error`）
     */
    fun selfTestSignatures(): String {
        val data = "nephari-selftest".toByteArray()
        val algs = listOf(
            "SHA1withRSA", "SHA256withRSA",
            "SHA256withRSA/PSS", "SHA384withRSA/PSS", "SHA512withRSA/PSS", "RSASSA-PSS",
        )
        return algs.joinToString(" ｜ ") { alg ->
            val r = runCatching {
                Signature.getInstance(alg).apply { initSign(privateKey()); update(data) }.sign().size
            }
            "$alg=" + r.getOrElse { "FAIL(${it.javaClass.simpleName}: ${it.message})" }
        }
    }

    /** 公钥指纹（只印这个，不印密钥本体） */
    fun fingerprint(): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(publicKey().encoded)
            .joinToString(":") { "%02X".format(it) }

    // ---------------- adb 公钥编码 ----------------

    fun adbPublicKey(name: String = "nephari-onself"): ByteArray {
        val pub = publicKey()
        val r32 = BigInteger.ONE.shiftLeft(32)
        val modulus = pub.modulus
        val n0inv = modulus.remainder(r32).modInverse(r32).negate()
        val r = BigInteger.ONE.shiftLeft(MODULUS_BYTES * 8)
        val rr = r.modPow(BigInteger.TWO, modulus)

        val buf = ByteBuffer.allocate(ADB_PUBKEY_SIZE).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(MODULUS_WORDS)
        buf.putInt(n0inv.toInt())
        encodeLE32(modulus).forEach { buf.putInt(it) }
        encodeLE32(rr).forEach { buf.putInt(it) }
        buf.putInt(pub.publicExponent.toInt())

        val b64 = Base64.encodeToString(buf.array(), Base64.NO_WRAP)
        return (b64 + " $name\u0000").toByteArray(Charsets.UTF_8)
    }

    // ---------------- 导出一行公钥（给 root 侧助手写 adb_keys 用） -------------

    /**
     * 把 App 的 adb **公钥**（※ 只有公钥，私钥永不出 Keystore）写成一行文本，
     * 落在 `filesDir/adb.pubkey`，供 root 侧助手读走、追加进 `/data/misc/adb/adb_keys`。
     *
     * 为什么走文件：无线 connect 口走 TLS 客户端证书校验 ⇒ 证书公钥必须已在设备 adb_keys 里；
     * 而 App 进程 exec `su` 被拒（error=13）⇒ 由**已以 root 跑着的助手**代劳取走这行公钥。
     *
     * 行格式与 adb_keys 一致：`<base64> <name>`（**去掉尾部 NUL**）—— adb_keys 每行不带 NUL。
     */
    fun writePubkeyForRoot(ctx: android.content.Context): java.io.File {
        init(ctx)
        val line = String(adbPublicKey(), Charsets.UTF_8).trimEnd('\u0000', '\n')
        val f = java.io.File(ctx.filesDir, "adb.pubkey")
        f.writeText(line + "\n")
        f.setReadable(true, false)   // 公钥，给别的身份读没关系（私钥仍只在 TEE/Keystore）
        Log.i(TAG, "adb 公钥已导出（供 root 助手写 adb_keys）：${f.absolutePath} ｜ name=" +
                "${line.substringAfterLast(' ')} ｜ 指纹 ${fingerprint().take(17)}…")
        // ★ 2026-09-26 诊断：把这把密钥的签名能力一并落 log（TLS 1.3 要 PSS）
        Log.i(TAG, "AdbKey 签名能力自检 ⇒ " + selfTestSignatures())
        return f
    }

    /** 小端 32bit 字数组（尾部补零） —— 照 Shizuku `BigInteger.toAdbEncoded()` */
    private fun encodeLE32(v: BigInteger): IntArray {
        val out = IntArray(MODULUS_WORDS)
        val r32 = BigInteger.ONE.shiftLeft(32)
        var tmp = v.add(BigInteger.ZERO)
        for (i in 0 until MODULUS_WORDS) {
            val d = tmp.divideAndRemainder(r32)
            tmp = d[0]
            out[i] = d[1].toInt()
        }
        return out
    }
}
