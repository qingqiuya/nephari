package top.nephari.net

import java.io.EOFException
import java.io.InputStream
import java.io.OutputStream
import android.util.Log
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.KeyFactory
import java.security.KeyPair
import java.security.KeyPairGenerator
import java.security.PrivateKey
import java.security.Signature
import java.security.interfaces.RSAPublicKey
import java.security.spec.PKCS8EncodedKeySpec
import java.util.zip.CRC32

/**
 * 最小 adb 客户端（2026-09-24 · 依据 `取源码-adb协议-20260924.md`）
 *
 * 来源：AOSP `packages/modules/adb`（**Apache-2.0**）+ `adb/protocol.txt`
 * 目标：只做三块（按协议事实表给的最少实现顺序）
 *   ① 24 字节头编解码（6×u32 小端，`magic = command ^ 0xffffffff`）
 *   ② CNXN + AUTH（TOKEN/SIGNATURE/RSAPUBLICKEY）
 *   ③ OPEN(`shell,v2,...:`) / OKAY / WRTE / CLSE 流 —— ★ **只有 v2 拿得到退出码**
 *
 * ★ 为什么要 v2：`shell:` / `shell,raw:` / `shell,pty:` **都拿不到退出码**；
 *   v2 每包 = 1B id + 4B 小端长度；id 1=stdout、2=stderr、3=exit（1 字节码，信号死 = 0x80|sig）
 *
 * TODO（下一步）：配对（TLS + SPAKE2 + 6 位码，端口经 mDNS `_adb-tls-pairing._tcp` 广播）、
 *                 sync（push/pull 的 8 字节帧）。本文件先把「已配对过」的通道打通。
 */
class AdbClient(
    private val host: String = "127.0.0.1",
    private val port: Int,
) {

    data class ExecResult(val code: Int, val stdout: String, val stderr: String)
    class AdbException(msg: String) : Exception(msg)

    companion object {
        const val TAG = "NephariAdb"
        // —— 命令字（get_unaligned 小端 4 字节的 ASCII）——
        private const val A_CNXN = 0x4e584e43   // "CNXN"
        private const val A_AUTH = 0x48545541   // "AUTH"
        private const val A_OPEN = 0x4e45504f   // "OPEN"
        private const val A_OKAY = 0x59414b4f   // "OKAY"
        private const val A_CLSE = 0x45534c43   // "CLSE"
        private const val A_WRTE = 0x45545257   // "WRTE"
        private const val A_STLS = 0x534c5453   // "STLS"（无线口要求升级 TLS 的命令）

        private const val A_STLS_VERSION = 0x01000000
        private const val AUTH_TOKEN = 1
        private const val AUTH_SIGNATURE = 2
        private const val AUTH_RSAPUBLICKEY = 3

        private const val VERSION = 0x01000001
        private const val MAXDATA = 256 * 1024

        /** ★ 2026-09-26：等「允许 USB 调试吗」授权框的可读超时（实测 73s 才点 ⇒ 拉到 180s） */
        const val AUTH_WAIT_MS_DEFAULT = 180_000

        /** 我们的 banner：声明支持 shell v2（★ 退出码要靠它） */
        private const val BANNER = "host::features=shell_v2,cmd,stat_v2,apex"

        // —— shell v2 流 id ——
        private const val V2_STDIN = 0
        private const val V2_STDOUT = 1
        private const val V2_STDERR = 2
        private const val V2_EXIT = 3
    }

    private var sock: Socket? = null
    private var ins: InputStream? = null
    private var outs: OutputStream? = null

    // ---------------- ① 24 字节头 ----------------

    private fun cmdBytes(cmd: Int): ByteArray = ByteBuffer.allocate(24)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt(cmd).putInt(0).putInt(0).putInt(0).putInt(0).putInt(cmd xor -0x1)
        .array()

    private fun header(cmd: Int, a0: Int, a1: Int, payload: ByteArray): ByteArray {
        val crc = CRC32().apply { update(payload) }.value.toInt()
        return ByteBuffer.allocate(24).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(cmd).putInt(a0).putInt(a1).putInt(payload.size).putInt(crc).putInt(cmd xor -0x1)
            .array()
    }

    private class Msg(val cmd: Int, val a0: Int, val a1: Int, val payload: ByteArray)

    private fun writeMsg(cmd: Int, a0: Int, a1: Int, payload: ByteArray) {
        val o = outs ?: throw AdbException("未连接")
        o.write(header(cmd, a0, a1, payload))
        if (payload.isNotEmpty()) o.write(payload)
        o.flush()
    }

    private fun readMsg(): Msg {
        val i = ins ?: throw AdbException("未连接")
        val h = ByteArray(24)
        var got = 0
        while (got < 24) {
            val r = i.read(h, got, 24 - got)
            if (r < 0) throw EOFException("连接被关闭（读到 ${got} 字节头）")
            got += r
        }
        val b = ByteBuffer.wrap(h).order(ByteOrder.LITTLE_ENDIAN)
        val cmd = b.int; val a0 = b.int; val a1 = b.int; val len = b.int
        val crc = b.int; val magic = b.int
        if ((cmd xor -0x1) != magic) throw AdbException("magic 不匹配（%08x）".format(magic))
        if (len < 0 || len > MAXDATA) throw AdbException("payload 长度异常：$len")
        val p = ByteArray(len)
        var g = 0
        while (g < len) {
            val r = i.read(p, g, len - g)
            if (r < 0) throw EOFException("连接被关闭（读到 $g/$len 字节 payload）")
            g += r
        }
        // 校验 crc（0 表示发送方未计算）
        if (crc != 0) {
            val want = CRC32().apply { update(p) }.value.toInt()
            if (want != crc) throw AdbException("payload crc 不匹配")
        }
        return Msg(cmd, a0, a1, p)
    }

    // ---------------- ② 连接 + 认证 ----------------

    /**
     * 连上已配对的 adbd（自己建明文 TCP）。
     * @param key RSA 私钥（已配对过的那把）；签名用 [SHA1withRSA]（对应 adb 的 `RSA_sign(NID_sha1,…)`）
     */
    fun connect(keys: KeyPair, timeoutMs: Int = 8000) {
        val key: PrivateKey = keys.private
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(host, port), timeoutMs)
        sock = s; ins = s.getInputStream(); outs = s.getOutputStream()
        handshake({ data -> Signature.getInstance("SHA1withRSA").apply { initSign(key); update(data) }.sign() },
            { encodeAdbPublicKey(keys.public as? RSAPublicKey) })
    }

    /**
     * ★ 2026-09-26 加：挂到**已经连好的 socket**（明文 TCP 或 TLS 都用它）——
     *   「App 自己点火」时 socket 是调用方建的（无线那条还要先包一层 TLS）。
     */
    fun attach(s: Socket) {
        sock = s; ins = s.getInputStream(); outs = s.getOutputStream()
    }

    /**
     * ★ 2026-09-26 加：认证握手（身份由调用方给 —— 密钥在 AndroidKeyStore 里，AdbClient 不持有）。
     * @param signer  AUTH token ⇒ 签名（PKCS#1 v1.5 + SHA-1）
     * @param pubKey  设备要公钥时给的那份（adb 公钥格式，尾部带 \0）
     */
    fun connectWithSigner(
        signer: (ByteArray) -> ByteArray,
        pubKey: () -> ByteArray = { AdbKey.adbPublicKey() },
        sendCnxn: Boolean = true,
        authWaitMs: Int = AUTH_WAIT_MS_DEFAULT,
    ) = handshake(signer, pubKey, sendCnxn, authWaitMs)

    /**
     * ★★ 2026-09-26 加（真机抓包实证）：**无线口的「明文先行」握手**。
     *
     * 无线 connect 口（`_adb-tls-connect._tcp` / `service.adb.tls.port`）**不是「一上来就 TLS」**：
     * 必须先发明文 `CNXN`，设备会用 `STLS` 命令要求升级，客户端回一个 `STLS`，**之后才做 TLS 握手**。
     * 少了这三步，adbd **一个字节都不回**、直接 `FIN/RST`
     * （实测：openssl 直连 TLS、App 直连 TLS 都被当场关；native adb 正是走 CNXN→STLS→TLS 才通）。
     *
     * @return true = 设备要求 TLS 升级（收到 STLS）；false = 设备直接给了 CNXN banner（该口不需要 TLS）
     */
    fun sendStlsUpgrade(): Boolean {
        writeMsg(A_CNXN, VERSION, MAXDATA, BANNER.toByteArray(Charsets.UTF_8))
        val m = readMsg()
        return when (m.cmd) {
            A_STLS -> {
                Log.i(TAG, "设备要求 STLS 升级（arg0=%08x）⇒ 回 STLS".format(m.a0))
                // 空载荷 ⇒ crc=0、magic=cmd^0xffffffff —— 与 native 抓包逐字节一致
                writeMsg(A_STLS, A_STLS_VERSION, 0, ByteArray(0))
                true
            }
            A_CNXN -> {
                Log.i(TAG, "设备直接回 CNXN banner ⇒ 该口不需要 TLS 升级")
                false
            }
            else -> throw AdbException("明文握手收到意外命令：%08x".format(m.cmd))
        }
    }

    /**
     * CNXN + AUTH 握手。
     *
     * ★ 2026-09-26 真机修正：**不能「签个名就完事」** ——
     *   设备对陌生 key 的处理是「先要求签名 → 验不过 → 找 framework 弹「允许 USB 调试吗」」；
     *   而触发弹框的诱因是**客户端把公钥交给它**（`AUTH_RSAPUBLICKEY`，即 `adbd_auth_confirm_key`）。
     *   旧版只试 3 轮、60ms 就抛错 ⇒ 弹框还没来得及出来就放弃了（实测踩到）。
     *   现在照官方 host 客户端的节奏：第 1 个 TOKEN 交签名；第 2 个 TOKEN 交**公钥**（触发弹框）；
     *   之后继续按 TOKEN 交签名（用户点「确定」后这一步就能过）。
     *   读超时放宽到 60s —— 等人点框。
     */
    private fun handshake(signer: (ByteArray) -> ByteArray, pubKey: () -> ByteArray, sendCnxn: Boolean = true,
                          authWaitMs: Int = AUTH_WAIT_MS_DEFAULT) {
        val i = ins ?: throw AdbException("未 attach socket")
        // ★ 2026-09-26：等授权框的超时**拉长**（实测人从框弹出到去点中间要 73s，旧的 60s 不够）
        if (sock !== null) runCatching { sock!!.soTimeout = authWaitMs }
        // ★ 无线 TLS 路：明文那份 CNXN 已经发过（sendStlsUpgrade），TLS 里**不再重发** ——
        //   设备会在 TLS 建好后自己把 CNXN banner 送过来（真机实证）。
        if (sendCnxn) writeMsg(A_CNXN, VERSION, MAXDATA, BANNER.toByteArray(Charsets.UTF_8))

        var tokenSeen = 0
        var pubSent = false
        while (true) {
            val m = readMsg()
            when (m.cmd) {
                A_CNXN -> return                                   // 通了
                A_AUTH -> when (m.a0) {
                    AUTH_TOKEN -> {
                        tokenSeen++
                        if (tokenSeen == 1) {
                            // 第一轮：先试签名（已授权过 / 证书已被信任的话一次就过）
                            writeMsg(A_AUTH, AUTH_SIGNATURE, 0, signer(m.payload))
                        } else if (!pubSent) {
                            // 签名没过 ⇒ 交公钥，让设备弹「允许 USB 调试吗」
                            val pub = pubKey()
                            Log.i(TAG, "★ AUTH：已把公钥交给设备 ⇒ 设备侧应弹「允许 USB 调试吗」；" +
                                    "请点一下屏幕（等下最多 ${authWaitMs / 1000} 秒）")
                            writeMsg(A_AUTH, AUTH_RSAPUBLICKEY, 0, pub)
                            pubSent = true
                        } else {
                            // 用户已点「确定」⇒ 再签一次就该过
                            writeMsg(A_AUTH, AUTH_SIGNATURE, 0, signer(m.payload))
                        }
                    }
                    AUTH_SIGNATURE, AUTH_RSAPUBLICKEY -> {
                        // 设备主动要公钥
                        writeMsg(A_AUTH, AUTH_RSAPUBLICKEY, 0, pubKey())
                        pubSent = true
                    }
                    else -> throw AdbException("未知 AUTH 子类型：${m.a0}")
                }
                else -> throw AdbException("认证阶段收到意外命令：%08x".format(m.cmd))
            }
        }
    }

    /** 生成一把新的 adb 密钥对（2048 RSA）——首次配对用；配对后要持久化私钥 */
    fun newKeyPair(): KeyPair =
        KeyPairGenerator.getInstance("RSA").apply { initialize(2048) }.generateKeyPair()

    fun loadPrivateKey(pkcs8: ByteArray): PrivateKey =
        KeyFactory.getInstance("RSA").generatePrivate(PKCS8EncodedKeySpec(pkcs8))

    /**
     * adb 公钥格式（AUTH type 3 的 payload）：
     *   base64( uint32LE(n长度) + n + uint32LE(e长度) + e ) + " adbkey\0"
     */
    private fun encodeAdbPublicKey(pub: RSAPublicKey?): ByteArray {
        if (pub == null) throw AdbException("公钥编码需要 RSAPublicKey")
        val n = pub.modulus.toByteArray().let { if (it.isNotEmpty() && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        val e = pub.publicExponent.toByteArray().let { if (it.isNotEmpty() && it[0] == 0.toByte()) it.copyOfRange(1, it.size) else it }
        val buf = ByteBuffer.allocate(4 + n.size + 4 + e.size).order(ByteOrder.LITTLE_ENDIAN)
        buf.putInt(n.size); buf.put(n); buf.putInt(e.size); buf.put(e)
        val b64 = android.util.Base64.encodeToString(buf.array(), android.util.Base64.NO_WRAP)
        return (b64 + " adbkey\u0000").toByteArray(Charsets.UTF_8)
    }

    // ---------------- ③ shell,v2（★ 拿退出码） ----------------

    /**
     * ★ 2026-09-26 修：**每条命令分一个递增的 local-id**（AOSP host 也是这么分配的）。
     *   旧版恒用 local-id=1 且从不回 CLSE ⇒ 上一条没收尾的流会跟新流撞车。
     */
    private val nextLocalId = java.util.concurrent.atomic.AtomicInteger(1)

    /**
     * 跑一条 shell 命令，拿回 stdout/stderr/退出码。
     * ★ 走 `shell,v2,raw:` —— v2 才拿得到退出码；`raw`(不开 pty) 才有独立 stderr。
     *   ⚠️ 不能用 `pty`：adbd 在 pty 会话收尾时会连**进程组**一起清掉
     *   （真机日志 `libc: kill: send 9 to pid -<pgid>`）⇒ 我们后台 setsid 起的助手会当场被杀。
     */
    fun shellV2(cmd: String, timeoutMs: Int = 30_000): ExecResult {
        connectOnlyIfNeeded()
        val myId = nextLocalId.getAndIncrement()
        val arg = "shell,v2,raw:$cmd"
        writeMsg(A_OPEN, myId, 0, arg.toByteArray(Charsets.UTF_8))

        val out = StringBuilder(); val err = StringBuilder()
        var exit = -1
        val deadline = System.currentTimeMillis() + timeoutMs
        val savedSoTimeout = runCatching { sock?.soTimeout }.getOrNull()
        runCatching { sock?.soTimeout = timeoutMs }
        try {
            while (System.currentTimeMillis() < deadline) {
                val m = try { readMsg() } catch (e: java.net.SocketTimeoutException) { break }
                // ★ 只认自己这条流（对面回填的我方 id 在 arg1）；别的流的残留包只 ack、不解析
                if (m.a1 != myId) {
                    if (m.cmd == A_WRTE) runCatching { writeMsg(A_OKAY, m.a1, m.a0, ByteArray(0)) }
                    continue
                }
                when (m.cmd) {
                    A_WRTE -> {
                        parseV2(m.payload, out, err) { exit = it }
                        writeMsg(A_OKAY, m.a1, m.a0, ByteArray(0))     // 确认（ack）
                    }
                    A_OKAY -> Unit                                     // 对方 ack 我们的 OPEN
                    A_CLSE -> {
                        runCatching { writeMsg(A_CLSE, m.a1, m.a0, ByteArray(0)) }  // ★ 回 CLSE 收尾
                        break
                    }
                    else -> Unit
                }
            }
        } finally {
            runCatching { if (savedSoTimeout != null) sock?.soTimeout = savedSoTimeout }
        }
        // ★ 2026-09-26 修正：**不能每条命令都 close()**（close 的是整条连接）——
        //   同一条 adb 连接上要跑多条命令（pidof / md5sum / 推 dex / 起助手）⇒
        //   收尾留给调用方（AdbLauncher 最后 close）。旧版在这里 close，第二条命令就“未连接”了（实测踩到）。
        return ExecResult(exit, out.toString(), err.toString())
    }

    /** v2 包：1B id + 4B LE 长度 + 数据（同一个 WRTE 里可能串多包） */
    private fun parseV2(p: ByteArray, out: StringBuilder, err: StringBuilder, onExit: (Int) -> Unit) {
        var i = 0
        while (i + 5 <= p.size) {
            val id = p[i].toInt() and 0xFF
            val len = ByteBuffer.wrap(p, i + 1, 4).order(ByteOrder.LITTLE_ENDIAN).int
            i += 5
            if (len < 0 || i + len > p.size) break
            val data = String(p, i, len, Charsets.UTF_8)
            i += len
            when (id) {
                V2_STDOUT -> out.append(data)
                V2_STDERR -> err.append(data)
                V2_EXIT -> {
                    val b = if (len > 0) p[i - len].toInt() and 0xFF else 0
                    onExit(b)
                }
                V2_STDIN -> Unit
            }
        }
    }

    private fun connectOnlyIfNeeded() {
        if (sock?.isConnected != true) throw AdbException("连接已断开（或未 attach socket）")
    }

    fun close() {
        runCatching { sock?.close() }
        sock = null; ins = null; outs = null
    }
}
