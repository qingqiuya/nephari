package top.nephari.priv.adb

import android.content.Context
import android.os.Binder
import android.os.Parcel
import android.util.Log
import top.nephari.net.AdbLauncher

/**
 * App 侧的「助手存活锚点」binder —— 只给 shell 侧 linkToDeath 用，用来感知 **App 进程**死活。
 *
 * ★ 纪律：**它不接受任何调用**（onTransact 一律 false）。拿到它的身份（shell）调不动 App 任何东西，
 *   它的唯一作用是「App 进程死了 ⇒ 持有方收到 binderDied」⇒ 触发重新认领。
 *   这样「常驻」不会让权限面变宽（四闸/白名单一字未动）。
 */
class AppWatcherBinder : Binder() {
    override fun onTransact(code: Int, data: Parcel, reply: Parcel?, flags: Int): Boolean = false
}

/**
 * adb 档 · App 侧「探测 / 认领 / 看护」  v1.0（2026-09-26 作者）
 *
 * 本轮要证的一件事：**App 先探测；助手在 ⇒ 直接复用（不点火、不弹框）；不在 ⇒ 才点火**。
 *
 * 探测判据为什么选 **binder**（三选一的结论，真机约束逼出来的）：
 *   · 进程判据（扫 /proc）：本 ROM `proc … hidepid=invisible` ⇒ App（u0_aN）**看不见 uid 2000 的进程** ✗
 *   · socket 判据：/data/local/tmp 归 shell、App 进不去；sdcard 是 FUSE、挂不了 unix socket ✗
 *   · **binder 判据**（本条）：助手把 binder 递进 App，App 手上握着活 binder + linkToDeath ⇒ **最稳** ✓
 *     —— App 重启后手上没有 binder，就靠「助手侧感知 App 死亡 ⇒ 立刻重新认领」把 binder 送回来；
 *        探测 = 在宽限窗内等这次认领（通常 < 1s，不是整窗口干等）。
 *
 * 认领（item 2）：shell 侧 `linkToDeath(App 锚点)` + 周期心跳 ⇒ App 一重启就重新 register（**不重新点火**）。
 * 看护（item 3）：App 侧前台服务 [AdbHelperService] 跑 [startWatchdog]；无 root 机重新拉起会弹授权框
 *   （这一步仍需人点 / 或宿主侧脚本代劳 —— 见简报「上限」）。有 root 机由 root 看门狗负责（另验）。
 */
object AdbHelperWatch {
    const val TAG = "NephariAdb"

    @Volatile private var app: Context? = null
    @Volatile private var watchdog: Thread? = null
    @Volatile var watchdogOn: Boolean = false; private set

    /** 验收计数（本 App 进程内） */
    @Volatile var ignites: Int = 0; private set      // ★ 点火次数（认领成功时不该增长）
    @Volatile var probes: Int = 0; private set
    @Volatile var probeHits: Int = 0; private set

    /** 探测宽限窗：等「重新认领」的最大时长（正常远小于它） */
    @Volatile var probeWaitMs: Long = 4_000

    fun init(c: Context) {
        if (app == null) app = c.applicationContext
        // ★ 2026-09-26：点火要用 App 自持 adb 密钥 ⇒ 这里一并把 AdbKey 的上下文补上
        //   （旧路径由 MainActivity/写公钥那步 init；广播冷启动这条路径没有 ⇒ 实测报过 "AdbKey.init(ctx) 未调用"）
        runCatching { top.nephari.net.AdbKey.init(c) }
    }

    // ---------------- 探测（item 1） ----------------

    /**
     * 「助手在不在」—— 在 ⇒ true 且**不点火**。
     * 快路：手上就有活着的 binder（`ShellBinderHub.alive`）。
     * 慢路：等一次重新认领（App 重启后由 shell 侧 linkToDeath 触发，通常 < 1s）。
     */
    fun probe(waitMs: Long = probeWaitMs): Boolean {
        probes++
        if (ShellBinderHub.alive) { probeHits++; return true }
        val before = ShellBinderHub.registers
        val deadline = System.currentTimeMillis() + waitMs
        while (System.currentTimeMillis() < deadline) {
            if (ShellBinderHub.alive) { probeHits++; return true }
            if (ShellBinderHub.registers != before && ShellBinderHub.alive) { probeHits++; return true }
            try { Thread.sleep(100) } catch (e: InterruptedException) { return ShellBinderHub.alive }
        }
        return ShellBinderHub.alive
    }

    /** shell 侧 binder 死亡（App 侧 linkToDeath 回调）：只记一笔，重新拉起交给看护 / 下次探测 */
    fun onHelperDied() {
        Log.w(TAG, "看护：助手 binder 死了 ⇒ 清状态；下次 ensure/看护会重新拉起")
    }

    // ---------------- 确保可用（核心入口） ----------------

    data class EnsureResult(
        val ok: Boolean,
        val reused: Boolean,   // true = 复用了已有助手（**没点火**）
        val how: String,       // "reuse" / "wireless" / "wired" …
        val detail: String,
        val ms: Long,
        val log: String,
    )

    /**
     * 先探测；在 ⇒ 复用；不在 ⇒ 点火。
     * ★ 点火按顺序试两条路（无 root 机上**有线/TCP 是能过授权框的那条**；无线那条需 adb_keys/配对）：
     *   preferWireless=true ⇒ 先无线（快失败）⇒ 不成再走有线；false ⇒ 直接有线。
     */
    fun ensure(preferWireless: Boolean = true, waitMs: Long = probeWaitMs): EnsureResult {
        val t0 = System.currentTimeMillis()
        if (probe(waitMs)) {
            val s = "探测命中：助手已在（uid=${ShellBinderHub.shellUid} pid=${ShellBinderHub.shellPid} " +
                    "registers=${ShellBinderHub.registers}）⇒ 本轮不点火"
            Log.i(TAG, s)
            return EnsureResult(true, true, "reuse", s, System.currentTimeMillis() - t0, s)
        }
        val c = app ?: return EnsureResult(false, false, "noctx", "AdbHelperWatch.init(ctx) 没调", 0, "")
        ignites++
        Log.i(TAG, "探测未命中 ⇒ 点火（本进程第 $ignites 次）；无 root 机会弹「允许 USB 调试吗」")
        val order = if (preferWireless) listOf(true, false) else listOf(false, true)
        var last: AdbLauncher.Result? = null
        for (wireless in order) {
            val r = if (wireless) AdbLauncher.igniteWireless(c) else AdbLauncher.igniteWired(c)
            if (r.ok) return EnsureResult(true, false, r.how, r.detail, r.ms, r.log)
            Log.w(TAG, "点火（${r.how}）没成：stage=${r.stage} ${r.detail} ⇒ 换下一条路")
            last = r
        }
        return EnsureResult(false, false, last?.how ?: "-", last?.detail ?: "两条路都不成",
            last?.ms ?: 0, last?.log ?: "")
    }

    // ---------------- 看护（item 3 · 无 root 机） ----------------

    fun startWatchdog(periodMs: Long = 8_000) {
        if (watchdog?.isAlive == true) { Log.i(TAG, "看护循环已在跑"); return }
        if (app == null) { Log.w(TAG, "看护：App 上下文没初始化"); return }
        watchdogOn = true
        watchdog = Thread {
            Log.i(TAG, "== adb 助手看护启动（每 ${periodMs}ms 探一次；在 ⇒ 不点火）==")
            var backoff = periodMs
            while (!Thread.currentThread().isInterrupted) {
                try {
                    if (probe(3_000)) backoff = periodMs
                    else {
                        Log.w(TAG, "看护：探测未命中 ⇒ 重新拉起（无 root 机需点一下授权框）")
                        val r = ensure()
                        if (!r.ok) {
                            backoff = (backoff * 2).coerceAtMost(120_000)
                            Log.w(TAG, "看护：拉起未成（${r.detail}）⇒ 退避 ${backoff}ms")
                        } else backoff = periodMs
                    }
                } catch (t: Throwable) { Log.w(TAG, "看护循环异常：$t") }
                try { Thread.sleep(backoff) } catch (e: InterruptedException) { return@Thread }
            }
        }.apply { isDaemon = true; name = "adb-helper-watch"; start() }
    }

    fun stopWatchdog() { watchdogOn = false; watchdog?.interrupt(); watchdog = null; Log.i(TAG, "看护循环已停") }

    fun statusLine(): String =
        "watchdog=$watchdogOn ignites=$ignites probes=$probes hits=$probeHits " +
                "registers=${ShellBinderHub.registers} deaths=${ShellBinderHub.deathEvents} ｜ ${ShellBinderHub.statusLine()}"
}
