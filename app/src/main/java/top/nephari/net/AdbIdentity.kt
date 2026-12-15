package top.nephari.net

import android.util.Log
import java.io.File
import java.math.BigInteger
import java.security.KeyFactory
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.Signature
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate
import java.security.spec.PKCS8EncodedKeySpec
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * ★★ 软件 adb 身份（r152 · 2026-09-26 作者）
 *
 * 为什么不用 AndroidKeyStore 了：
 *   无线 connect 口只收 **TLS 1.3**（实测 TLS 1.2 被服务端回 `protocol version` 告警），
 *   而 TLS 1.3 的 CertificateVerify 要 **RSA-PSS**。Conscrypt 拿 AndroidKeyStore 密钥去签时
 *   会在 RSA 处报 `OPENSSL_internal:internal error`（真机实测；同一把密钥用 JCE 直接
 *   `SHA256withRSA/PSS` 签是好的 ⇒ 是 Conscrypt 内部调用路径的问题，不是密钥规格）。
 *   换成**纯软件 RSA 密钥**（JCE 里可自由签 PSS）后，同环境标准 TLS 客户端已实证能过。
 *
 * 代价（如实记）：私钥落 App 私有目录（PKCS#8），不如 Keystore 保险 ——
 *   这是「无线自点火」能成立的前提；其它业务密钥仍走 Keystore。
 *
 * 证书：**自己手搓 DER 自签**（不引 BouncyCastle）—— 这套 builder 的字节已用 openssl
 *   校验可解析、并实测被 adbd 的 BoringSSL 接受（握手能完成）。
 *   （adb 只读证书里的公钥，不校签名链。）
 */
object AdbIdentity {

    data class Id(val key: PrivateKey, val cert: X509Certificate)

    private const val KEY_FILE = "adb-id.pk8"
    private const val CRT_FILE = "adb-id.der"

    @Volatile private var cached: Id? = null

    @Synchronized
    fun get(filesDir: File): Id {
        cached?.let { return it }
        val kf = File(filesDir, KEY_FILE)
        val cf = File(filesDir, CRT_FILE)
        var id: Id? = null
        if (kf.isFile && cf.isFile) {
            id = runCatching { load(kf, cf) }
                .onFailure { Log.w(AdbKey.TAG, "AdbIdentity：读旧身份失败，重建 ⇒ $it") }
                .getOrNull()
        }
        if (id == null) id = create(filesDir)
        cached = id
        return id
    }

    private fun load(kf: File, cf: File): Id {
        val priv = KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(kf.readBytes()))
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(cf.inputStream().buffered()) as X509Certificate
        return Id(priv, cert)
    }

    private fun create(filesDir: File): Id {
        val kp = KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()
        val der = selfSigned(kp)
        File(filesDir, KEY_FILE).apply { writeBytes(kp.private.encoded); setReadable(true, false) }
        File(filesDir, CRT_FILE).apply { writeBytes(der); setReadable(true, false) }
        val cert = CertificateFactory.getInstance("X.509")
            .generateCertificate(der.inputStream().buffered()) as X509Certificate
        Log.i(AdbKey.TAG, "AdbIdentity：已生成软件 adb 身份（RSA-2048 + 自签证书，DER ${der.size}B）")
        return Id(kp.private, cert)
    }

    // ---------------- 极简 DER（只够造一张自签证书） ----------------

    private fun tlv(tag: Int, body: ByteArray): ByteArray {
        val n = body.size
        val lb = when {
            n < 0x80 -> byteArrayOf(n.toByte())
            n < 0x100 -> byteArrayOf(0x81.toByte(), n.toByte())
            n < 0x10000 -> byteArrayOf(0x82.toByte(), (n ushr 8).toByte(), n.toByte())
            else -> byteArrayOf(0x83.toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
        }
        return byteArrayOf(tag.toByte()) + lb + body
    }

    private fun cat(vararg p: ByteArray): ByteArray {
        var n = 0
        for (x in p) n += x.size
        val out = ByteArray(n)
        var o = 0
        for (x in p) { x.copyInto(out, o); o += x.size }
        return out
    }

    private fun seq(vararg p: ByteArray) = tlv(0x30, cat(*p))
    private fun setOf(vararg p: ByteArray) = tlv(0x31, cat(*p))

    private fun integer(v: BigInteger): ByteArray {
        var b = v.toByteArray()
        if (b.size > 1 && b[0] == 0.toByte() && (b[1].toInt() and 0x80) == 0) b = b.copyOfRange(1, b.size)
        return tlv(0x02, b)
    }

    private fun utf8(s: String) = tlv(0x0C, s.toByteArray(Charsets.UTF_8))

    private val NULLV = byteArrayOf(0x05, 0x00)

    private fun utc(d: Date): ByteArray {
        val f = SimpleDateFormat("yyMMddHHmmss'Z'", Locale.US)
            .apply { timeZone = TimeZone.getTimeZone("UTC") }
        return tlv(0x17, f.format(d).toByteArray(Charsets.US_ASCII))
    }

    private val OID_SHA256_RSA = byteArrayOf(
        0x06, 0x09, 0x2A, 0x86.toByte(), 0x48, 0x86.toByte(), 0xF7.toByte(), 0x0D, 0x01, 0x01, 0x0B
    )
    private val OID_CN = byteArrayOf(0x06, 0x03, 0x55, 0x04, 0x03)

    private fun algId(oid: ByteArray) = seq(oid, NULLV)
    private fun rdn(cn: String) = seq(setOf(seq(OID_CN, utf8(cn))))

    /** 自签证书（v3 / CN=nephari / SHA256withRSA / 十年有效 / 无扩展） */
    fun selfSigned(kp: java.security.KeyPair, cn: String = "nephari"): ByteArray {
        val now = System.currentTimeMillis()
        val serial = BigInteger(63, SecureRandom()).add(BigInteger.ONE)
        val tbs = seq(
            tlv(0xA0, integer(BigInteger.valueOf(2))),                       // [0] version = v3
            integer(serial),
            algId(OID_SHA256_RSA),
            rdn(cn),
            seq(utc(Date(now - 86_400_000L)), utc(Date(now + 3650L * 86_400_000L))),
            rdn(cn),
            kp.public.encoded,                                               // X.509 SubjectPublicKeyInfo
        )
        val sig = Signature.getInstance("SHA256withRSA").apply {
            initSign(kp.private); update(tbs)
        }.sign()
        return seq(tbs, algId(OID_SHA256_RSA), tlv(0x03, cat(byteArrayOf(0), sig)))
    }
}
