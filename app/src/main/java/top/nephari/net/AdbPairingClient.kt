package top.nephari.net

import android.content.Context
import android.os.Build
import android.util.Log
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.charset.StandardCharsets
import java.security.Principal
import java.security.PrivateKey
import java.security.SecureRandom
import java.security.cert.X509Certificate
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager
import java.net.Socket as JSocket

/**
 * ★★ r176（2026-09-27 作者）：**adb 无线调试「配对」腿** —— 无 root 机上的正路。
 *
 * 为什么要它（口径 `net/AdbClient.kt:32` 的 TODO + 内部设计文档）：
 *   无线 connect 口只收「设备**已信任**的客户端证书」。上一轮在神农实测：
 *     TCP ✓ → 明文 CNXN/STLS ✓ → TLS 1.3 握手 ✓ → 然后 `SSLV3_ALERT_CERTIFICATE_UNKNOWN`
 *     ⇒ **协议腿全好，只差「身份信任」**（App 的公钥不在设备无线钥匙库里）。
 *   配对就是拿这个信任的**唯一正路**（不动防火墙、不写 adb_keys、不用 adb root）。
 *
 * 协议（AOSP `packages/modules/adb/pairing_connection/` 那几个文件，逐条对照）：
 *   ① 端口：mDNS `_adb-tls-pairing._tcp`（设备侧「使用配对码配对设备」面板开着时才广播）
 *   ② TLS 1.3（**一上来就是 TLS**，不像 connect 口要先 CNXN/STLS）＋客户端证书 = 本 App 自持身份
 *   ③ 导出 TLS keying material（label `"adb-label\0"`，64B）—— 走 Conscrypt（系统自带，反射调，零依赖）
 *   ④ SPAKE2（[Spake2]，口令 = 6 位码 + 步骤③的 64B）→ 64B key material
 *   ⑤ HKDF-SHA256(info="adb pairing_auth aes-128-gcm key") → AES-128-GCM 会话密钥
 *   ⑥ 交换 PeerInfo（8192B 定长）：我们交**本 App 的 adb 公钥**（= 证书公钥，设备据此把证书记进信任账）
 *     设备的回包 type=1（device GUID）⇒ 成功。
 *
 * 红线：不引 BouncyCastle / 不引 Conscrypt-AAR / 零 native；不改设备防火墙；不写 adb_keys；不用 adb root。
 *       6 位码**不落盘**（只在内存里用一次）。
 */
object AdbPairingClient {

    private const val TAG = AdbKey.TAG

    /** 结果（如实：走没走通 / 卡在哪一步 / 为什么） */
    data class Result(
        val ok: Boolean,
        val message: String,
        val stage: String = "",
        val log: String = "",
        val ms: Long = 0L,
    )

    // ---- AOSP 配对协议常量（pairing_connection.cpp / tls_connection.cpp）----
    private const val TYPE_SPAKE2_MSG: Byte = 0
    private const val TYPE_PEER_INFO: Byte = 1
    private const val PEER_INFO_SIZE = 8192
    private const val TYPE_ADB_RSA_PUB_KEY: Byte = 0
    private const val TYPE_ADB_DEVICE_GUID: Byte = 1
    private const val EXPORTED_KEY_SIZE = 64
    /** AOSP tls_connection.cpp：kExportedKeyLabel[] = "adb-label\0"（含结尾 NUL，共 10 字符）—— 原样带 */
    private const val EXPORTED_KEY_LABEL = "adb-label\u0000"
    private const val AES_KEY_INFO = "adb pairing_auth aes-128-gcm key"
    private const val TLS_TIMEOUT_MS = 12_000
    /** 系统自带 Conscrypt（平台包名；`org.conscrypt.*` 在本机不存在 —— 实测） */
    private const val CLS_CONSCRYPT = "com.android.org.conscrypt.Conscrypt"

    // ==================== 端口发现 ====================

    /**
     * 发现**配对**端口（mDNS `_adb-tls-pairing._tcp`）。
     * ★ 正常情况：只有设备侧「使用配对码配对设备」那个面板开着时才广播 ⇒ 没开就是 null（如实报）。
     */
    fun discoverPairPort(ctx: Context, waitMs: Long = 8_000): Int? =
        AdbMdns.nsdPort(ctx, AdbMdns.TLS_PAIRING, waitMs)

    // ==================== 纯算法自检（不碰设备/不需要 6 位码） ====================

    /**
     * ① Conscrypt 导出密钥能力探针（反射）② SPAKE2 数值对拍（[Spake2.selfTest]）。
     * 这两条**不需要设备配合、不需要配对码** ⇒ 本轮就能真验。
     */
    fun probe(): String {
        val sb = StringBuilder()
        sb.append("导出密钥（TLS keying material）：").append(conscryptReport()).append('\n')
        sb.append("TLS 客户端身份：").append(AdbIdentityProbe()).append('\n')
        sb.append("SPAKE2 自检：\n").append(runCatching { Spake2.selfTest() }
            .getOrElse { "FAIL ${it.javaClass.simpleName}: ${it.message}" })
        return sb.toString()
    }

    /**
     * 导出密钥能力探针（★ 真机实测：**公开 SDK API 可用**，见下方 `exportKeyingMaterial` 的注释）。
     */
    private fun conscryptReport(): String {
        val sdk = Build.VERSION.SDK_INT
        val pub = if (sdk >= 31) "公开 SDK API 可用 ✓（android.net.ssl.SSLSockets.exportKeyingMaterial，since=31）"
                  else "本机 SDK=$sdk <31 ⇒ 无此公开口"
        val refl = runCatching {
            Class.forName(CLS_CONSCRYPT).getMethod(
                "exportKeyingMaterial",
                SSLSocket::class.java, String::class.java, ByteArray::class.java, Int::class.javaPrimitiveType,
            )
        }
        return "$pub ｜ 反射 Conscrypt 兜底=" + refl.fold({ "可用" }, { "不可用（" + it.javaClass.simpleName + "）" }) +
            " ｜ 实际用：" + conscryptNote
    }

    private fun AdbIdentityProbe(): String = runCatching {
        "证书 CN=" + AdbKey.certificate().subjectX500Principal.name +
            " ｜ 公钥指纹 " + AdbKey.fingerprint().take(23) + "…"
    }.getOrElse { "取不到（AdbKey.init 未调用？）：${it.javaClass.simpleName}" }

    // ==================== 配对主流程 ====================

    /**
     * 执行配对（阻塞，放后台线程）。
     * @param port 配对端口（先 [discoverPairPort]）
     * @param code 用户念出的 6 位码
     */
    fun pair(
        ctx: Context,
        port: Int,
        code: String,
        host: String? = null,
        log: (String) -> Unit = {},
    ): Result {
        val t0 = System.currentTimeMillis()
        val sb = StringBuilder()
        fun L(s: String) { Log.i(TAG, "pair| $s"); sb.append(s).append('\n'); log(s) }

        val codeTrim = code.trim()
        if (codeTrim.length != 6 || !codeTrim.all { it in '0'..'9' }) {
            return Result(false, "配对码要 6 位数字（现在填的是「$codeTrim」）", "code", sb.toString(), el(t0))
        }
        AdbKey.init(ctx)
        L("== 配对开始：端口 $port，App 身份 " + runCatching { AdbKey.fingerprint().take(17) }.getOrDefault("?") + "… ==")

        // 配对服务端可能只绑 wlan（不绑回环，或反过来）⇒ 逐个地址试（与 connect 口同法）
        val hosts = listOfNotNull(host, "127.0.0.1", "::1", AdbMdns.firstSiteLocalIp()).distinct().filter { it.isNotBlank() }
        var last: Result? = null
        for (h in hosts) {
            L("— 试地址 $h:$port —")
            val r = pairOnce(h, port, codeTrim, sb, t0, ::L)
            if (r.ok) {
                persist(ctx, port)
                L("✓ 配对成功 ⇒ 已记住（adb_paired=true，端口 $port）")
                return r.copy(log = sb.toString())
            }
            last = r
        }
        return (last ?: Result(false, "没有可用地址", "host", sb.toString(), el(t0))).copy(log = sb.toString())
    }

    private fun pairOnce(
        host: String, port: Int, code: String,
        sb: StringBuilder, t0: Long, L: (String) -> Unit,
    ): Result {
        var raw: Socket? = null
        try {
            raw = Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress(host, port), 4_000)
            }
            L("TCP 连上 $host:$port ⇒ 开始 TLS 1.3（一上来就是 TLS，配对口不走 CNXN/STLS）")
            val ssl = wrapTls(raw, host, port)
            ssl.soTimeout = TLS_TIMEOUT_MS
            ssl.startHandshake()
            L("TLS 握手完成：proto=${ssl.session.protocol} cipher=${ssl.session.cipherSuite}")

            // ③ 导出 TLS keying material（Conscrypt、反射、零依赖）
            val exported = exportKeyingMaterial(ssl, EXPORTED_KEY_LABEL, EXPORTED_KEY_SIZE)
            L("导出 keying material：${exported.size}B，sha256（前 8B）=" + exported.copyOf(8).toHex())

            // ④ SPAKE2（口令 = 6 位码 + 64B 导出）
            val pwd = code.toByteArray(StandardCharsets.US_ASCII) + exported
            val spake = Spake2.newClient()
            val myMsg = spake.generateMsg(pwd)

            val out: OutputStream = ssl.outputStream
            val ins: InputStream = ssl.inputStream
            writeFrame(out, TYPE_SPAKE2_MSG, myMsg)
            val theirMsg = readFrame(ins)
                ?: return Result(false, "配对超时：没收到对端的 SPAKE2 消息", "spake2", sb.toString(), el(t0))
            val keyMaterial = try {
                spake.processMsg(theirMsg, 64)
            } catch (t: Throwable) {
                return Result(false, "SPAKE2 失败（6 位码可能已经过期或不对）：${short(t)}", "spake2", sb.toString(), el(t0))
            }
            L("SPAKE2 完成，派生密钥 64B")

            // ⑤ HKDF-SHA256 → AES-128-GCM
            val aesKey = hkdfSha256(keyMaterial, AES_KEY_INFO.toByteArray(StandardCharsets.US_ASCII), 16)
            val enc = AesGcmBox(aesKey)
            val dec = AesGcmBox(aesKey)

            // ⑥ PeerInfo：本 App 的 adb 公钥（= 证书公钥，设备据此把证书记进信任账）
            val peerInfo = ByteArray(PEER_INFO_SIZE)
            peerInfo[0] = TYPE_ADB_RSA_PUB_KEY
            val pubLine = String(AdbKey.adbPublicKey(), StandardCharsets.US_ASCII)
                .trimEnd('\u0000').trim()
                .toByteArray(StandardCharsets.US_ASCII)
            System.arraycopy(pubLine, 0, peerInfo, 1, minOf(pubLine.size, PEER_INFO_SIZE - 2))
            L("交公钥（${pubLine.size}B，尾注=" + String(pubLine).substringAfterLast(' ') + "）")
            writeFrame(out, TYPE_PEER_INFO, enc.encrypt(peerInfo))

            val theirEnc = readFrame(ins)
                ?: return Result(false, "配对超时：没收到设备确认（可能码已过期）", "peer", sb.toString(), el(t0))
            val theirInfo = try {
                dec.decrypt(theirEnc)
            } catch (t: Throwable) {
                return Result(false, "配对失败：6 位码错误或已过期（解不开设备回包）", "peer", sb.toString(), el(t0))
            }
            if (theirInfo.isEmpty() || theirInfo[0] != TYPE_ADB_DEVICE_GUID) {
                return Result(false, "配对失败：设备回了意外响应（type=${theirInfo.firstOrNull()}）", "peer", sb.toString(), el(t0))
            }
            return Result(true, "配对成功 ⇒ 设备已把本 App 的证书记进信任账（之后走已配对通道即可）", "done", sb.toString(), el(t0))
        } catch (t: Throwable) {
            L("$host:$port 失败：" + chainOf(t))
            return Result(false, "${t.javaClass.simpleName}: ${t.message}", "tls", sb.toString(), el(t0))
        } finally {
            runCatching { raw?.close() }
        }
    }

    private fun persist(ctx: Context, port: Int) {
        runCatching {
            top.nephari.Prefs.adbPaired = true
            top.nephari.Prefs.adbPairPort = port
            top.nephari.Prefs.adbPairedAt = System.currentTimeMillis()
        }
    }

    // ==================== TLS（客户端证书 = 本 App 自持身份） ====================

    // ---------- ★★ 导出 TLS keying material：用**公开 SDK API**（不碰 hidden API / 不用反射） ----------
    //
    // 曲折如实记（省得下一个人再走一遍）：
    //   ① 按「反射系统 Conscrypt」写（`评估-adb无线配对-零依赖路线-20260926.md` 那条）⇒ 神农 Android 16 实测：
    //      · `org.conscrypt.Conscrypt` **类不存在**（ClassNotFoundException）
    //      · `com.android.org.conscrypt.Conscrypt.exportKeyingMaterial(SSLSocket,…)` 方法**在**（dexdump 原文：
    //        PUBLIC STATIC），但 **hiddenapi : 0x0002 (BLOCKED)** ⇒ getMethod 直接抛 NoSuchMethodException。
    //   ② 试 hidden API 豁免（元反射 `VMRuntime.setHiddenApiExemptions`）⇒ 本机**没这个方法**
    //      （`NoSuchMethodException: dalvik.system.VMRuntime.setHiddenApiExemptions [class [Ljava.lang.String;]`）⇒ 此路不通。
    //   ③ ★ 回头翻同一份 dex：`Landroid/net/ssl/SSLSockets;` 也有
    //      `exportKeyingMaterial(Ljavax/net/ssl/SSLSocket;Ljava/lang/String;[BI)[B`，
    //      flags = **0x0030 (SDK, CORE-PLATFORM-API, TEST-API)** ⇒ **它就是公开 SDK API**。
    //      `api-versions.xml` 原文：`<method name="exportKeyingMaterial(...)" since="31"/>`
    //   ⇒ 定案：**API 31+ 直接调 `android.net.ssl.SSLSockets.exportKeyingMaterial`** ——
    //      零反射、零 hidden API、零第三方依赖、零 native。AOSP 的 adbd 用的也是同一份 BoringSSL 导出。
    //   （API < 31 没有这个公开口 ⇒ 退回反射 Conscrypt；本机队全 ≥31，兜底只为如实退化。）

    @Volatile private var conscryptNote = "（未试）"

    private val reflectiveLock = Any()
    @Volatile private var reflectedExport: java.lang.reflect.Method? = null

    /** 兜底（仅 API<31 会走到）：反射 `com.android.org.conscrypt.Conscrypt`；被 hidden API 拦就是拿不到 */
    private fun reflectiveExport(): java.lang.reflect.Method? {
        reflectedExport?.let { return it }
        synchronized(reflectiveLock) {
            reflectedExport?.let { return it }
            val m = runCatching {
                Class.forName(CLS_CONSCRYPT).getMethod(
                    "exportKeyingMaterial",
                    SSLSocket::class.java, String::class.java, ByteArray::class.java, Int::class.javaPrimitiveType,
                )
            }.getOrNull()
            reflectedExport = m
            return m
        }
    }

    private fun wrapTls(raw: Socket, host: String, port: Int): SSLSocket {
        val km = object : X509ExtendedKeyManager() {
            private val alias = "nephari"
            // 证书是 RSA ⇒ 只在对方要 RSA 时才给证（同 connect 口口径，避免被按 EC 协商碰钉子）
            override fun getClientAliases(k: String?, i: Array<out Principal>?) =
                if (k == null || k.contains("RSA")) arrayOf(alias) else null
            override fun chooseClientAlias(k: Array<out String>?, i: Array<out Principal>?, s: JSocket?): String? =
                if (k == null || k.contains("RSA")) alias else null
            override fun getServerAliases(k: String, i: Array<out Principal>?) = null
            override fun chooseServerAlias(k: String?, i: Array<out Principal>?, s: JSocket?) = null
            override fun getCertificateChain(a: String?) = arrayOf(AdbKey.certificate())
            override fun getPrivateKey(a: String?): PrivateKey = AdbKey.privateKey()
        }
        // 配对服务端的证书是**设备现场自签**、临时生成 ⇒ 本来就不做链校验（身份靠 6 位码）：全放行
        val tm = object : X509ExtendedTrustManager() {
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, s: JSocket?) {}
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, e: javax.net.ssl.SSLEngine?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, s: JSocket?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, e: javax.net.ssl.SSLEngine?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        val ctx = SSLContext.getInstance("TLSv1.3")
        ctx.init(arrayOf(km), arrayOf(tm), SecureRandom())
        val s = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        s.enabledProtocols = arrayOf("TLSv1.3")     // adbd 配对服务端只收 TLS 1.3
        return s
    }

    /**
     * 导出 64B keying material（AOSP 的 adbd 用同一份 BoringSSL 导出 ⇒ 两端必须逐字节相等，配对才成立）。
     * API 31+ 走**公开 SDK**；更低才退回反射（详见上面那段注释）。
     */
    private fun exportKeyingMaterial(sock: SSLSocket, label: String, length: Int): ByteArray {
        if (Build.VERSION.SDK_INT >= 31) {
            conscryptNote = "公开 SDK API（android.net.ssl.SSLSockets，since=31）"
            @Suppress("NewApi")
            val r = android.net.ssl.SSLSockets.exportKeyingMaterial(sock, label, null, length)
                ?: throw IllegalStateException("公开 API 返回 null ⇒ keying material 导出失败")
            return r
        }
        conscryptNote = "API ${Build.VERSION.SDK_INT} < 31 ⇒ 退回反射 Conscrypt"
        val m = reflectiveExport()
            ?: throw IllegalStateException("API<31 且反射拿不到 Conscrypt.exportKeyingMaterial")
        return m.invoke(null, sock, label, null, length) as ByteArray
    }

    // ==================== 帧协议（AOSP PairingPacketHeader：version(1)+type(1)+len(4 BE)） ====================

    private fun writeFrame(out: OutputStream, type: Byte, payload: ByteArray) {
        val n = payload.size
        val hdr = byteArrayOf(1, type, (n ushr 24).toByte(), (n ushr 16).toByte(), (n ushr 8).toByte(), n.toByte())
        out.write(hdr); out.write(payload); out.flush()
    }

    private fun readFrame(ins: InputStream): ByteArray? {
        val hdr = ByteArray(6)
        var off = 0
        while (off < 6) {
            val r = ins.read(hdr, off, 6 - off)
            if (r < 0) return null
            off += r
        }
        if (hdr[0].toInt() != 1) return null
        val len = ((hdr[2].toLong() and 0xff) shl 24) or ((hdr[3].toLong() and 0xff) shl 16) or
                ((hdr[4].toLong() and 0xff) shl 8) or (hdr[5].toLong() and 0xff)
        if (len <= 0 || len > 2L * PEER_INFO_SIZE) return null
        val p = ByteArray(len.toInt())
        off = 0
        while (off < p.size) {
            val r = ins.read(p, off, p.size - off)
            if (r < 0) return null
            off += r
        }
        return p
    }

    // ==================== AES-128-GCM（BoringSSL 兼容：nonce = LE64 序号） ====================

    private class AesGcmBox(key: ByteArray) {
        private val key = key
        private var encSeq = 0L
        private var decSeq = 0L
        fun encrypt(data: ByteArray): ByteArray = doBox(data, true)
        fun decrypt(data: ByteArray): ByteArray = doBox(data, false)
        private fun doBox(data: ByteArray, enc: Boolean): ByteArray {
            val seq = if (enc) encSeq++ else decSeq++
            val nonce = ByteArray(12)
            for (i in 0 until 8) nonce[i] = (seq ushr (8 * i)).toByte()
            val c = Cipher.getInstance("AES/GCM/NoPadding")
            c.init(
                if (enc) Cipher.ENCRYPT_MODE else Cipher.DECRYPT_MODE,
                SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce),
            )
            return c.doFinal(data)
        }
    }

    /** HKDF-SHA256：extract(salt=zeros(32), ikm) + expand(info, 0x01) */
    private fun hkdfSha256(ikm: ByteArray, info: ByteArray, outLen: Int): ByteArray {
        val mac = Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(ByteArray(32), "HmacSHA256"))
        val prk = mac.doFinal(ikm)
        mac.init(SecretKeySpec(prk, "HmacSHA256"))
        mac.update(info); mac.update(1)
        return mac.doFinal().copyOf(outLen)
    }

    // ==================== 小工具 ====================

    private fun el(t0: Long) = System.currentTimeMillis() - t0

    private fun short(t: Throwable): String = t.message?.takeIf { it.isNotBlank() } ?: t.javaClass.simpleName

    private fun chainOf(t: Throwable): String =
        generateSequence(t as Throwable?) { it.cause }.take(5)
            .joinToString(" ← ") { "${it.javaClass.simpleName}: ${it.message}" }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
