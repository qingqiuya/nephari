package top.nephari.priv.su

import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.nio.charset.StandardCharsets
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

/**
 * 宿主 root 通道 PoC —— 在 App 进程内直接 `su`（不引 libsu / 不引任何第三方库，只用 ProcessBuilder）。
 *
 * 证明目标 1：Kotlin 里能持久地以 uid 0 在宿主上跑命令、拿输出、有超时、不卡死。
 *   (a) 长命 su 会话：起一次 `su`，往 stdin 写命令 + 哨兵行，读 stdout 直到哨兵行 = 一条命令完成。
 *   (b) 每条命令一次 `su -c "<cmd>"`。
 *   附带两者单条命令延迟对比（各跑 5 条取中位数）。
 *
 * 哨兵行协议（处理命令边界）：
 *   每条命令追加一行 `echo "__NEPH_SU_END_<seq>_$?"`；读到以该前缀开头的行即命令结束，
 *   前缀之后到行尾的数字 = 上一条命令的退出码。shell 是 sh，`$?` 由其展开。
 */
object SuShell {
    const val TAG = "NephosSuPoc"
    internal val counter = AtomicLong(0)

    /** 单条命令结果 */
    data class Result(
        val exitCode: Int,
        val output: String,
        val timeout: Boolean,
        val error: String = "",
    )

    /**
     * su 二进制候选（沿用旧 helperLauncher 的兜底顺序）。
     * ★ 为什么需要：未获 KernelSU 授予时 `/system/bin/su` 对 App 不可见（ENOENT），
     *   只有 PATH 里的 `su` 会以 EACCES 如实失败；授予后三者都可见。
     */
    private val suCandidates = listOf("su", "/system/bin/su", "/system/xbin/su")

    @Volatile private var suBin: String? = null
    @Volatile private var suChecked = false

    /** 解析可用的 su 路径（首次调用时逐个试 `su -c id`，结果缓存） */
    fun resolveSu(): String? {
        if (suChecked) return suBin
        synchronized(this) {
            if (suChecked) return suBin
            for (bin in suCandidates) {
                val r = try {
                    val p = ProcessBuilder(bin, "-c", "id").redirectErrorStream(true).start()
                    val out = readStream(p, 10_000).let { p.waitFor(8, TimeUnit.SECONDS); it }
                    Result(if (p.isAlive) -1 else runCatching { p.exitValue() }.getOrDefault(-1), out, p.isAlive)
                } catch (e: Throwable) {
                    Result(-1, "", false, e.javaClass.simpleName + ": " + e.message)
                }
                Log.i(TAG, "resolveSu 试 $bin → rc=${r.exitCode} ${if (r.error.isNotBlank()) r.error else r.output.trim().take(60)}")
                if (r.exitCode == 0 && r.output.contains("uid=0")) {
                    suBin = bin
                    break
                }
            }
            suChecked = true
            return suBin
        }
    }

    /** 探测 su 是否可用（KernelSU / Magisk）：能 exec 且拿到的确实是 uid=0 */
    fun suAvailable(): Boolean = resolveSu() != null

    /**
     * 清掉上一次的探测缓存 —— 用户刚在 KernelSU/Magisk 里放行后必须重探，
     * 否则失败结果会一直挂着（2026-12-06：勾选 Root 前先 reset，别让缓存骗人）。
     */
    fun resetProbe() {
        synchronized(this) {
            suBin = null
            suChecked = false
        }
    }

    /**
     * 探测 busybox 路径（沿用旧 helper.busyboxPath 顺序：ksu → magisk → xbin）。
     * ★ App 自己是 untrusted_app，`/data/adb` 是 700 root ⇒ 直接 File.exists() 永远 false；
     *   所以先试本进程可读的路径，再让 **root 通道**代查（command -v / test -x）。
     */
    fun busybox(): String? {
        // ★ 2026-11-27 真机修正（thyme / Magisk-Kitsune）：老写法只把 ksu 路径当兜底，
        //   Magisk 机上 busybox 在 /data/adb/magisk/busybox ⇒ 兜底路径不存在 ⇒ 沙盒起不来。
        //   改成让 root 通道**逐个 test -x**，别再猜一个路径。
        val fixed = listOf("/system/xbin/busybox", "/system/bin/busybox")
        for (p in fixed) if (File(p).exists() && File(p).canExecute()) return p
        if (suAvailable().not()) return null
        val probe = oneShot(
            "for p in /data/adb/ksu/bin/busybox /data/adb/magisk/busybox /system/xbin/busybox /system/bin/busybox; " +
                "do [ -x \$p ] && { echo \$p; break; }; done; command -v busybox",
            10_000,
        )
        return probe.output.trim().lineSequence().firstOrNull { it.startsWith("/") }
    }

    /** 供 LineShell 用的 argv 前缀（解析不到就退回 "su"，让错误如实暴露） */
    fun suArgv(): List<String> = listOf(resolveSu() ?: "su")

    /** (b) 每条命令一次 `su -c` */
    fun oneShot(cmd: String, timeoutMs: Long = 30_000): Result {
        val bin = resolveSu() ?: return Result(-1, "", false, "no-su")
        val p = try {
            ProcessBuilder(bin, "-c", cmd).redirectErrorStream(true).start()
        } catch (e: Throwable) {
            return Result(-1, "", false, e.javaClass.simpleName + ": " + e.message)
        }
        val out = readStream(p, timeoutMs)
        // ★ 先等进程真退出再取 rc：KernelSU 的 su 会 fork 子进程，
        //   子进程关 stdout（读到 EOF）时父 su 可能还活着 ⇒ 只看 isAlive 会把 rc 误判成 -1
        val done = try { p.waitFor(2, TimeUnit.SECONDS) } catch (e: Throwable) { false }
        if (!done) p.destroyForcibly()
        val rc = try { if (done) p.exitValue() else -1 } catch (e: Throwable) { -1 }
        return Result(rc, out, !done)
    }

    /** 读进程输出到 EOF，超时返回已读到的部分（超时不在这里杀进程，由调用方决定） */
    private fun readStream(p: Process, timeoutMs: Long): String {
        val sb = StringBuilder()
        val t = Thread {
            try {
                val r = BufferedReader(InputStreamReader(p.inputStream, StandardCharsets.UTF_8))
                var l: String? = r.readLine()
                while (l != null) {
                    synchronized(sb) { sb.append(l).append('\n') }
                    l = r.readLine()
                }
            } catch (e: Throwable) { /* 流关闭 */ }
        }.apply { isDaemon = true; name = "nephari-su-once" }
        t.start()
        t.join(timeoutMs)
        return synchronized(sb) { sb.toString() }
    }

    // ------------------------------------------------------------------
    // 延迟对比
    // ------------------------------------------------------------------
    /** 中位数（偶数个取偏右，与 HelperMain 口径一致） */
    fun median(xs: List<Long>): Long = xs.sorted()[xs.size / 2]

    fun benchOneShot(rounds: Int = 5, cmd: String = "id"): List<Long> = (1..rounds).map {
        val t0 = System.nanoTime()
        oneShot(cmd, 15_000)
        (System.nanoTime() - t0) / 1_000_000L
    }

    fun benchPersistent(shell: LineShell, rounds: Int = 5, cmd: String = "id"): List<Long> =
        (1..rounds).map {
            val t0 = System.nanoTime()
            shell.exec(cmd, 15_000)
            (System.nanoTime() - t0) / 1_000_000L
        }
}

/**
 * 长命 shell 会话：一个进程 + 往 stdin 写命令、逐行读 stdout，哨兵行定命令边界。
 * 供「宿主 root 通道（长命 su）」与「沙盒通道（unshare+chroot 后的长命 sh）」共用。
 */
class LineShell(
    private val argv: List<String>,
    private val tag: String,
) {
    private var proc: Process? = null
    private var stdin: java.io.OutputStream? = null
    private val queue = LinkedBlockingQueue<String>()
    private var reader: Thread? = null
    /** ★★ 2026-11-27：**同一会话上的 exec 必须串行** —— 两个线程同时 exec 会互相吃掉对方的哨兵行，
     *  输出串台（真机踩过：冻结后恢复的两个广播并发 ⇒ 输出里漏出 `__NEPH_SU_END_5_0`，`wc -l` 的结果跑到下一次） */
    private val execLock = java.util.concurrent.locks.ReentrantLock()
    @Volatile var dead = false
    @Volatile var deadReason = ""

    fun start(): Boolean {
        return try {
            val p = ProcessBuilder(argv).redirectErrorStream(true).start()
            proc = p
            stdin = p.outputStream
            reader = Thread {
                try {
                    val r = BufferedReader(InputStreamReader(p.inputStream, StandardCharsets.UTF_8))
                    var l: String? = r.readLine()
                    while (l != null) { queue.offer(l); l = r.readLine() }
                } catch (e: Throwable) { /* 流关闭 */ }
                dead = true
                deadReason = "reader-eof"
            }.apply { isDaemon = true; name = "nephari-$tag-reader" }
            reader!!.start()
            val probe = exec("echo __NEPH_PROBE_OK__", 8000)
            val ok = probe.output.contains("__NEPH_PROBE_OK__") && !probe.timeout
            if (!ok) { dead = true; deadReason = "probe-fail: " + probe.error.ifBlank { "no-echo" } }
            Log.i(SuShell.TAG, "LineShell[$tag] start → ${if (ok) "OK" else "FAIL($deadReason)"}")
            ok
        } catch (e: Throwable) {
            dead = true
            deadReason = e.javaClass.simpleName + ": " + e.message
            Log.i(SuShell.TAG, "LineShell[$tag] start EX → $deadReason")
            false
        }
    }

    /** 发一条命令，读输出到哨兵行；返回退出码 + 输出。超时返回 timeout=true（不杀会话）。 */
    fun exec(cmd: String, timeoutMs: Long): SuShell.Result {
        val p = proc ?: return SuShell.Result(-1, "", false, "not-started")
        val in_ = stdin ?: return SuShell.Result(-1, "", false, "no-stdin")
        if (dead) return SuShell.Result(-1, "", false, "dead: $deadReason")
        // ★ 串行化（见 execLock 注释）；上一轮超时留下的残行先丢掉，别串台
        execLock.lock()
        try {
            queue.clear()
            return execLocked(p, in_, cmd, timeoutMs)
        } finally {
            execLock.unlock()
        }
    }

    private fun execLocked(p: Process, in_: java.io.OutputStream, cmd: String, timeoutMs: Long): SuShell.Result {
        val seq = SuShell.counter.incrementAndGet()
        val sentinel = "__NEPH_SU_END_${seq}_"
        try {
            // ★ 先一个裸 `echo` 补一个换行：上一条命令的输出若不以换行结尾，
            //   哨兵行会黏在它尾巴上（真机踩过：`tr '\n' ' '` 之后 miss）⇒ 边界就丢了
            val payload = cmd + "\necho\necho \"" + sentinel + "\$?\"\n"
            synchronized(in_) {
                in_.write(payload.toByteArray(StandardCharsets.UTF_8))
                in_.flush()
            }
        } catch (e: Throwable) {
            dead = true
            return SuShell.Result(-1, "", false, "write-fail: " + e.message)
        }
        val out = StringBuilder()
        val deadline = System.currentTimeMillis() + timeoutMs
        var timedOut = false
        while (true) {
            val remain = deadline - System.currentTimeMillis()
            if (remain <= 0) { timedOut = true; break }
            val l = queue.poll(remain, TimeUnit.MILLISECONDS) ?: run { timedOut = true; break }
            if (l.startsWith(sentinel)) {
                val rc = l.substring(sentinel.length).trim().toIntOrNull() ?: -1
                return SuShell.Result(rc, out.toString(), false)
            }
            out.append(l).append('\n')
        }
        return SuShell.Result(-1, out.toString(), timedOut)
    }

    fun close() {
        try {
            val in_ = stdin
            if (in_ != null) synchronized(in_) {
                in_.write("exit\n".toByteArray(StandardCharsets.UTF_8)); in_.flush()
            }
        } catch (e: Throwable) { /* ignore */ }
        try { proc?.destroy() } catch (e: Throwable) { /* ignore */ }
        Thread.sleep(250)
        try { proc?.destroyForcibly() } catch (e: Throwable) { /* ignore */ }
    }
}
