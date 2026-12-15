package top.nephari.net

import android.content.Context
import android.os.Build
import android.util.Log
import top.nephari.priv.adb.ShellBinderHub
import java.io.File
import java.net.InetSocketAddress
import java.net.Socket
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.util.concurrent.atomic.AtomicBoolean
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLEngine
import javax.net.ssl.SSLSocket
import javax.net.ssl.X509ExtendedKeyManager
import javax.net.ssl.X509ExtendedTrustManager
import java.net.Socket as JSocket
import java.security.Principal
import java.security.PrivateKey

/**
 * ★ adb 档「App 自己点火」—— AdbLauncher  v1.0（2026-09-26 作者）
 *
 * 设计档口径（内部设计文档 §6 / `取源码-shizuku-adb档机制-20260924.md`）：
 *   两条路（root / adb）→ 同一套助手协议；差别收敛到 **Launcher 一个抽象**。
 *   `RootLauncher(libsu)` ↔ **`AdbLauncher(adb 协议)`** ← 就是本文件。
 *
 * 与上一轮（r147）的分水岭：
 *   r147 = 「**电脑侧** adb 手动起 ShellMain」 ✗
 *   本轮 = 「**App 自己**（进程内）连 adbd → 自己把 ShellMain 起起来」 ✓
 *
 * 两条子路：
 *   · **有线/TCP**：`127.0.0.1:<service.adb.tcp.port>`（默认 5555，adbd 走 `adb tcpip` 才听）
 *     —— 首次会触发**设备侧「允许 USB 调试吗」授权框**（实测有，见 chat/笔记），点确定即可入 adb_keys
 *   · **无线**：mDNS/`/proc/net` 找 `_adb-tls-connect._tcp` 口
 *     → **先明文 `CNXN` ⇒ 收设备 `STLS` ⇒ 回 `STLS`** → **TLS 1.3（App 自持证书）** → AUTH → 同上
 *     （★ 2026-09-26 真机抓包定性：本口不是「一上来就 TLS」；缺了 CNXN/STLS 这三步，
 *      adbd 一个字节不回、直接 FIN/RST —— 这就是之前无线一直不通的真因）
 *
 * 红线：不 exec 任意命令（只跑「推 dex + 起 ShellMain」这一条固定脚本）；
 *       助手能力仍由 shell 侧白名单（cap.id / cap.pm.list_third_party）+ 四闸把关；不开网络端口。
 */
object AdbLauncher {

    private const val TAG = AdbKey.TAG

    /** shell 侧 runner 的落点（与 r147 一致，别改：dex 的 CLASSPATH 契约） */
    const val DEX_REMOTE = "/data/local/tmp/nephari-shell.dex"
    /** ★ 2026-09-26：等「允许 USB 调试吗」授权框的超时（实测 73s 才点 ⇒ 拉到 180s） */
    const val AUTH_WAIT_MS = 180_000
    const val SHELL_MAIN = "top.nephari.shell.ShellMain"
    const val ASSET_DEX = "nephari-shell.dex"

    data class Result(
        val ok: Boolean,
        val how: String,          // "wired" / "wireless"
        val stage: String,        // 走到哪一步：discover/connect/auth/push/launch/binder
        val detail: String,
        val ms: Long,
        val log: String,
    )

    private val busy = AtomicBoolean(false)

    // ---------------- 对外入口 ----------------

    /**
     * 无线自点火（主路）：App 自己发现端口 + 自己建 TLS + 自己起助手。
     * 阻塞，放后台线程。
     */
    fun igniteWireless(ctx: Context, timeoutMs: Long = 30_000L): Result {
        val t0 = System.currentTimeMillis()
        val sb = StringBuilder()
        fun log(s: String) { Log.i(TAG, "wireless| $s"); sb.append(s).append('\n') }

        if (!busy.compareAndSet(false, true)) {
            return Result(false, "wireless", "busy", "上一次点火还没结束", 0, "busy")
        }
        try {
            log("== 无线自点火开始（App 自己，不靠电脑 adb）==")
            log("本 App 身份 uid=${android.os.Process.myUid()} pid=${android.os.Process.myPid()}")
            log("adb 密钥：alias=${AdbKey.fingerprint().take(23)}…（AndroidKeyStore，App 自持）")

            // ① 发现端口：NSD 优先；不行就 /proc/net 的 LISTEN 候选逐个试
            val nsd = AdbMdns.nsdPort(ctx, AdbMdns.TLS_CONNECT, 6_000)
            val candidates: List<Int> = if (nsd != null) {
                log("NSD 发现 adbd 无线口 = $nsd（`_adb-tls-connect._tcp`）")
                listOf(nsd)
            } else {
                val ls = AdbMdns.listenPorts()
                log("NSD 没给答案 ⇒ 退到 /proc/net LISTEN 候选 ${ls.size} 个：$ls")
                ls
            }
            if (candidates.isEmpty()) {
                return Result(false, "wireless", "discover", "没发现任何候选端口", System.currentTimeMillis() - t0, sb.toString())
            }

            // ② 逐个试：TLS（App 自持证书）+ AUTH 能过的那一个就是 adbd
            for (p in candidates) {
                val r = tryTlsAndAuth(ctx, p, timeoutMs, ::log)
                if (r == null) { log("端口 $p：TLS/AUTH 没通过"); continue }
                log("端口 $p：TLS+AUTH 通过 ✓")
                return finish(ctx, r, "wireless", t0, sb, p)
            }
            return Result(false, "wireless", "connect", "候选端口都不通（TLS/AUTH 没过）", System.currentTimeMillis() - t0, sb.toString())
        } catch (t: Throwable) {
            Log.w(TAG, "无线点火异常：$t", t)
            return Result(false, "wireless", "exception", "${t.javaClass.simpleName}: ${t.message}", System.currentTimeMillis() - t0, sb.toString())
        } finally {
            busy.set(false)
        }
    }

    /**
     * 有线/TCP 自点火：`adb tcpip <port>` 之后 adbd 会在本机 TCP 上听；
     * App 连 127.0.0.1:<port>，首次会弹设备侧授权框。
     */
    fun igniteWired(ctx: Context, port: Int = 5555, timeoutMs: Long = 30_000L): Result {
        val t0 = System.currentTimeMillis()
        val sb = StringBuilder()
        fun log(s: String) { Log.i(TAG, "wired| $s"); sb.append(s).append('\n') }
        if (!busy.compareAndSet(false, true)) {
            return Result(false, "wired", "busy", "上一次点火还没结束", 0, "busy")
        }
        try {
            log("== 有线/TCP 自点火（127.0.0.1:$port）==")
            log("adb 密钥指纹 ${AdbKey.fingerprint()}")
            val sock = Socket().apply {
                tcpNoDelay = true
                connect(InetSocketAddress("127.0.0.1", port), 5_000)
            }
            val client = AdbClient("127.0.0.1", port)
            client.attach(sock)
            log("TCP 已连上 127.0.0.1:$port（明文 adb 协议）")
            client.connectWithSigner({ AdbKey.sign(it) }, authWaitMs = AUTH_WAIT_MS)
            log("CNXN 完成（AUTH 已过；首次会由设备侧弹「允许 USB 调试吗」）")
            return finishWithClient(ctx, client, "wired", t0, sb, port)
        } catch (t: Throwable) {
            Log.w(TAG, "有线点火异常：$t", t)
            return Result(false, "wired", "exception", "${t.javaClass.simpleName}: ${t.message}", System.currentTimeMillis() - t0, sb.toString())
        } finally {
            busy.set(false)
        }
    }

    /**
     * 常驻自愈/看护的兼容入口（★ 2026-09-26：已挪到 [top.nephari.priv.adb.AdbHelperWatch]，
     * 本方法只做转发 —— 看护现在**先探测**，在就不点火）。调用方建议直接起
     * [top.nephari.priv.adb.AdbHelperService]。
     */
    fun startAutoRetry(ctx: Context, periodMs: Long = 8_000L) {
        top.nephari.priv.adb.AdbHelperWatch.init(ctx)
        top.nephari.priv.adb.AdbHelperWatch.startWatchdog(periodMs)
    }

    fun stopAutoRetry() { top.nephari.priv.adb.AdbHelperWatch.stopWatchdog() }

    // ---------------- 内部：TLS + AUTH ----------------

    /** 经过 TLS 建连 + adb AUTH；失败返回 null（候选端口试错用） */
    private fun tryTlsAndAuth(ctx: Context, port: Int, timeoutMs: Long, log: (String) -> Unit): AdbClient? {
        val hosts = listOf("127.0.0.1", AdbMdns.firstSiteLocalIp()).filterNotNull().distinct()
        for (h in hosts) {
            var raw: Socket? = null
            try {
                raw = Socket().apply {
                    tcpNoDelay = true
                    connect(InetSocketAddress(h, port), 3_000)
                }
                // ★★ 2026-09-26 修（真机抓包实证）：本口**不是**「一上来就 TLS」。
                //   必须先走 adb 明文握手：发 CNXN → 设备回 STLS → 回 STLS，**之后**才做 TLS。
                //   少这三步，adbd 一个字节都不回、直接 FIN/RST（openssl 与 App 都栽在这）。
                val plain = AdbClient(h, port)
                plain.attach(raw)
                val needTls = plain.sendStlsUpgrade()
                log("TCP $h:$port 连上 ⇒ 明文 CNXN 握手完成（设备回 STLS）")
                if (!needTls) {
                    log("该口不需要 TLS ⇒ 直接明文会话")
                    plain.connectWithSigner({ AdbKey.sign(it) }, sendCnxn = false, authWaitMs = AUTH_WAIT_MS)
                    log("CNXN/AUTH 通过 ✓（明文）")
                    return plain
                }
                log("开始起 TLS 1.3 客户端证书握手")
                val ssl = wrapTls(raw, h, port)
                ssl.soTimeout = timeoutMs.toInt()
                ssl.startHandshake()
                log("TLS 握手完成（App 自持证书：${AdbKey.fingerprint().take(17)}…）")

                val client = AdbClient(h, port)
                client.attach(ssl)
                // ★ TLS 内**不再重发 CNXN**（明文那份已发；设备会在 TLS 里回 CNXN banner）
                client.connectWithSigner({ AdbKey.sign(it) }, sendCnxn = false, authWaitMs = AUTH_WAIT_MS)
                log("CNXN/AUTH 通过 ✓")
                return client
            } catch (t: Throwable) {
                log("$h:$port 失败：${chainOf(t)}")
                runCatching { raw?.close() }
            }
        }
        return null
    }

    /** 异常因果链（诊断用：TLS 失败时把底层 cause 一并打出来） */
    private fun chainOf(t: Throwable): String =
        generateSequence(t as Throwable?) { it.cause }
            .take(6)
            .joinToString(" ← ") { "${it.javaClass.simpleName}: ${it.message}" }

    private fun wrapTls(raw: Socket, host: String, port: Int): SSLSocket {
        val km = object : X509ExtendedKeyManager() {
            private val alias = "nephari"
            // ★ 2026-09-26：只在对方要 RSA 时才给证（本证书是 RSA；
            //   之前无条件返回，容易被按 EC 协商，白白碰钉子）
            override fun getClientAliases(k: String?, i: Array<out Principal>?) =
                if (k == null || k.contains("RSA")) arrayOf(alias) else null
            override fun chooseClientAlias(k: Array<out String>?, i: Array<out Principal>?, s: JSocket?): String? {
                val ok = k == null || k.contains("RSA")
                Log.i(TAG, "TLS 客户端选证：keyTypes=${k?.joinToString(",")} issuers=${i?.size ?: 0} ⇒ ${if (ok) alias else "null"}")
                return if (ok) alias else null
            }
            override fun getServerAliases(k: String, i: Array<out Principal>?) = null
            override fun chooseServerAlias(k: String?, i: Array<out Principal>?, s: JSocket?) = null
            override fun getCertificateChain(a: String?) = arrayOf(AdbKey.certificate())
            override fun getPrivateKey(a: String?): PrivateKey = AdbKey.privateKey()
        }
        val tm = object : X509ExtendedTrustManager() {
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, s: JSocket?) {}
            override fun checkClientTrusted(c: Array<out X509Certificate>?, a: String?, e: SSLEngine?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, s: JSocket?) {}
            override fun checkServerTrusted(c: Array<out X509Certificate>?, a: String?, e: SSLEngine?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }
        // ★ 2026-09-26 本轮试过 TLS 1.2（假设：TLS 1.3 的 CertificateVerify 强制 RSA-PSS，
        //   而本 App 的 adb 密钥在 AndroidKeyStore 里只许 `SIGNATURE_PADDING_RSA_PKCS1`），
        //   **仍未通过**（与本文件原设计 1.3 同样表现）⇒ 已改回 1.3。
        //   事后定性：那次失败与 TLS 版本无关（尚未进 TLS 就被关）；TLS 1.3 本身是好的
        //   （同环境标准 TLS 客户端 + 已授权证书能握手成功）。
        val ctx = SSLContext.getInstance("TLSv1.3")
        ctx.init(arrayOf(km), arrayOf(tm), SecureRandom())
        val s = ctx.socketFactory.createSocket(raw, host, port, true) as SSLSocket
        s.enabledProtocols = arrayOf("TLSv1.3")
        return s
    }

    // ---------------- 内部：推 dex + 起助手 + 等 binder ----------------

    private fun finish(ctx: Context, client: AdbClient, how: String, t0: Long, sb: StringBuilder, port: Int): Result =
        finishWithClient(ctx, client, how, t0, sb, port)

    private fun finishWithClient(ctx: Context, client: AdbClient, how: String, t0: Long, sb: StringBuilder, port: Int): Result {
        fun log(s: String) { Log.i(TAG, "$how| $s"); sb.append(s).append('\n') }
        try {
            // ① 助手探测（通过已有 adb 连接看一眼：只用于日志判据）
            val running = client.shellV2("pidof nephari_shell 2>/dev/null || true", 8_000)
            log("pidof nephari_shell ⇒ '${running.stdout.trim()}'")
            if (running.stdout.trim().isNotEmpty()) {
                log("⚠️ 助手已存在（pidof 非空）——正常路径应在探测阶段就复用，不该走到点火")
            }
            // ② 推 dex（base64，避免实现 adb sync；dex ~13KB）
            val dex = ctx.assets.open(ASSET_DEX).use { it.readBytes() }
            val md5 = md5hex(dex)
            log("assets/$ASSET_DEX md5=$md5 size=${dex.size}")
            val remoteMd5 = client.shellV2("md5sum $DEX_REMOTE 2>/dev/null | cut -d' ' -f1", 8_000).stdout.trim()
            if (remoteMd5 != md5) {
                log("远端 md5=$remoteMd5 ⇒ 重新投递 dex")
                val b64 = android.util.Base64.encodeToString(dex, android.util.Base64.NO_WRAP)
                // ★ 2026-09-26 修：先 `rm -f` —— 上一版投完 `chmod 400`（只读），`> 文件` 截断会被拒
                //   （实测原文：`/system/bin/sh: can't create /data/local/tmp/nephari-shell.dex: Permission denied`）。
                val push = client.shellV2(
                    "rm -f $DEX_REMOTE; echo '$b64' | base64 -d > $DEX_REMOTE && chmod 400 $DEX_REMOTE && " +
                            "md5sum $DEX_REMOTE", 30_000)
                log("投递：code=${push.code} out=${push.stdout.trim()} err=${push.stderr.trim()}")
                val gotMd5 = push.stdout.trim().split(Regex("\\s+")).firstOrNull()
                if (gotMd5 != md5) {
                    log("⚠️ 投递后 md5 不符（期望 $md5 / 实际 $gotMd5）⇒ 停手，别起一只坏 dex")
                    val r = Result(false, how, "push", "dex 投递后 md5 不符：$gotMd5",
                        System.currentTimeMillis() - t0, sb.toString())
                    dump(ctx, r)
                    return r
                }
                log("投递后 md5 一致 ✓（$gotMd5）")
            } else {
                log("远端 dex 已是同一份（md5 一致）⇒ 跳过投递")
            }

            // ③ 起 ShellMain（detach：本命令要立刻返回，助手自己 Looper.loop 活着）
            val launch = "CLASSPATH=$DEX_REMOTE setsid /system/bin/app_process /system/bin " +
                    "--nice-name=nephari_shell $SHELL_MAIN </dev/null >/dev/null 2>&1 & echo launched=\$!"
            val lr = client.shellV2(launch, 15_000)
            log("起助手：code=${lr.code} out='${lr.stdout.trim()}' err='${lr.stderr.trim()}'")

            // ④ 等 binder 递进 App（ShellAnchorProvider 收到 register）
            val deadline = System.currentTimeMillis() + 15_000
            while (System.currentTimeMillis() < deadline) {
                if (ShellBinderHub.connected) {
                    log("✓ shell binder 已递进 App：${ShellBinderHub.statusLine()}")
                    val r = Result(true, how, "binder", "通道已通（端口 $port）", System.currentTimeMillis() - t0, sb.toString())
                    dump(ctx, r)
                    return r
                }
                Thread.sleep(300)
            }
            val ps = client.shellV2("ps -A -o PID,UID,NAME | grep nephari_shell || true", 8_000)
            log("等 binder 超时；ps ⇒ '${ps.stdout.trim()}'")
            val r = Result(false, how, "binder", "助手起了但 binder 没到（看 logcat NephariAdb）", System.currentTimeMillis() - t0, sb.toString())
            dump(ctx, r)
            return r
        } catch (t: Throwable) {
            Log.w(TAG, "$how 点火异常：$t", t)
            val r = Result(false, how, "exception", "${t.javaClass.simpleName}: ${t.message}", System.currentTimeMillis() - t0, sb.toString())
            dump(ctx, r)
            return r
        } finally {
            runCatching { client.close() }
        }
    }

    private fun dump(ctx: Context, r: Result) {
        runCatching {
            val f = File(ctx.filesDir, "adb-launch.log")
            f.appendText("\n==== ${java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.ROOT).format(java.util.Date())} " +
                    "ok=${r.ok} how=${r.how} stage=${r.stage} ms=${r.ms}\n${r.log}")
        }
    }

    private fun md5hex(b: ByteArray): String =
        java.security.MessageDigest.getInstance("MD5").digest(b).joinToString("") { "%02x".format(it) }
}
