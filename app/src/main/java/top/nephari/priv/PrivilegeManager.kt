package top.nephari.priv

import android.content.Context
import top.nephari.priv.su.SuBackend
import top.nephari.priv.su.SuShell

// ============================================================
// 特权通道 · 门面（App 侧唯一闸 + 状态机）  v0.5（2026-11-27 · su-inside-poc）
// ============================================================
// 三层顺序（红线 3：能力不许绕过审批）：
//   模块/界面 → （宿主权限审批）→ PrivilegeManager(白名单) → SuBackend（进程内 su）→ 宿主/沙盒
//
// ★★ 2026-11-27：自研 root helper（helper/ · HelperMain · LocalSocket · token · HMAC 验签）
//   整个删掉。现在只有一条路：**App 进程内直接 `su`**。
//   · 上层 68 个调用点的 API 一行没动：call / exec / refresh / state / startHelper
//   · `startHelper()` 语义改成「确保 su 会话可用」（成功即 READY）
//   · `PrivilegeProtocol` 的 Response / ExecResult 保留（上层还在用）
// ============================================================

object PrivilegeManager {

    /**
     * 能力白名单（与 [SuBackend.call] 的 case 分支保持一致 —— “三处同步”纪律的第 2 处）。
     */
    private val ALLOWED = setOf(
        "ping", "id", "version", "info", "align", "cap.info",
        "cap.net_diag", "cap.disk", "cap.pkg_count", "cap.top",
        "cap.chroot", "cap.sandbox", "cap.shell", "cap.pm.list_third_party",
        "sandbox.tier",
        "module",
        "host.exec",            // 宿主面（Android）执行：pm/am/settings 这批不在沙盒里跑
        "host.pkg.install",     // 以 root 往沙盒 rootfs 装系统包（申请动作）
    )

    enum class State { UNKNOWN, NO_HELPER, STARTING, READY, ERROR }

    /** `startHelper()` 的返回（原 HelperLauncher.Result 的替身 —— 上层只用到这几个字段） */
    data class Result(val ok: Boolean, val output: String, val ms: Long)

    @Volatile var state: State = State.UNKNOWN
        private set

    @Volatile var lastError: String? = null
        private set

    private var appContext: Context? = null

    fun init(context: Context) {
        val ctx = context.applicationContext
        if (appContext == null) {
            appContext = ctx
            SuBackend.init(ctx.filesDir.absolutePath)
        }
        Thread { refresh() }.start()
    }

    fun isAllowed(cmd: String): Boolean = cmd in ALLOWED

    /** ★ su 通道现在可用吗（同步、有缓存）—— 档位判定的唯一依据 */
    fun available(): Boolean = SuBackend.available()

    /** 沙盒（rootfs + busybox + su）就绪吗 */
    fun sandboxReady(): Boolean = SuBackend.sandboxReady()

    /** 探活（不点火）：su 拿得到 uid=0 = READY */
    fun refresh() {
        state = if (SuBackend.available()) State.READY else State.NO_HELPER
    }

    /**
     * ★ 语义变化（2026-11-27）：不再「点火 helper」，而是 **确保 su 会话可用**。
     *   成功 ⇒ state = READY；失败 ⇒ NO_HELPER + lastError 写清原因。
     *   阻塞，须在后台线程调用。
     */
    fun startHelper(timeoutMs: Long = 20_000L): Result {
        val t0 = System.currentTimeMillis()
        state = State.STARTING
        // ★ 2026-12-06：用户刚在 KernelSU 里放行时，旧的失败缓存会让这里一直「拿不到 uid=0」
        //   ⇒ 每次显式启动都重探一次（su -c id 本来就要验授权）
        SuShell.resetProbe()
        val ok = SuBackend.available()
        val out = if (ok) {
            val id = SuShell.oneShot("id", 10_000)
            "su 通道就绪：" + id.output.trim().replace("\n", " ") +
                "\nbusybox=" + (SuBackend.busybox() ?: "none") +
                "\nrootfs=" + SuBackend.rootfsDir() +
                "\ntier=" + SuBackend.tierName()
        } else {
            "su 不可用：拿不到 uid=0 —— " +
                "① 在 KernelSU / Magisk 里放行本 App；② 无 root 则走 adb 档"
        }
        state = if (ok) State.READY else State.NO_HELPER
        lastError = if (ok) null else out
        return Result(ok, out, System.currentTimeMillis() - t0)
    }

    fun stopClient() {
        SuBackend.shutdown()
        state = State.NO_HELPER
    }

    /** 能力调用（唯一入口；白名单外的直接拒） */
    fun call(cmd: String, arg: String = "", timeoutMs: Long = 15_000L): PrivilegeProtocol.Response {
        if (!isAllowed(cmd)) return PrivilegeProtocol.Response.fail("cap not allowed: $cmd")
        val r = SuBackend.call(cmd, arg, timeoutMs)
        if (r.isSuccess) state = State.READY
        return r
    }

    /**
     * 执行命令（走沙盒：unshare + chroot + bind；**失败绝不退回宿主**）。
     * @param extraBinds 工作区可写目录（宿主 → 客人），chroot 建立前挂好
     */
    fun exec(
        cmd: String,
        timeoutMs: Long = 30_000L,
        extraBinds: List<top.nephari.data.WsBind> = emptyList(),
    ): PrivilegeProtocol.ExecResult = SuBackend.exec(cmd, timeoutMs, extraBinds)

    /** 便捷：沙盒状态一眼看（chroot= / ns= / prop= / tier=） */
    fun chrootStatus(): PrivilegeProtocol.Response = call("cap.chroot")

    /** 宿主面执行（Android 命令）—— su 档下经 root 会话；沙盒外的活 */
    fun hostExec(cmd: String): PrivilegeProtocol.Response = call("host.exec", cmd)

    /** 现状（给 UI 显示）：只剩 su 后端 + rootfs，socket/token/dex 都没有了 */
    fun paths(): Map<String, String> {
        val ctx = appContext ?: return emptyMap()
        return mapOf(
            "filesDir" to ctx.filesDir.absolutePath,
            "rootfs" to SuBackend.rootfsDir(),
            "busybox" to (SuBackend.busybox() ?: "none"),
            "channel" to "进程内 su（无 helper / 无 socket / 无 dex）",
        )
    }
}
