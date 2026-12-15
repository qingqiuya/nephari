package top.nephari.priv.adb

import android.os.Bundle
import android.os.IBinder
import android.os.Parcel
import android.util.Log

/**
 * adb 档（shell / uid 2000）· App 侧通道状态 + 出站调用  v0.1（2026-09-26 作者）
 *
 * 方向：**shell 侧发起注册**（把它的 binder 通过锚点 ContentProvider 递进 App），
 *       之后 App 侧用 [call] 反向调 shell 的 binder 跑能力。
 *
 * 四闸（设计v1 §权限 / 机制调研 §4.9）落在两侧：
 *   ① 调用方身份闸  —— provider 收 register 时校验 callingUid == 2000（见 ShellAnchorProvider）
 *   ② 能力白名单    —— shell 侧 onTransact 只认 cap.id / cap.pm.list_third_party
 *   ③ 一次性 token  —— shell 侧校验每次调用带的 token
 *   ④ 管理类只许本 App 主进程 —— provider 的 admin.* 方法校验 uid/pid
 */
object ShellBinderHub {

    const val TAG = "NephariAdb"

    /** 锚点 provider authority（= `${applicationId}.shell`，对齐 Shizuku 的 `${applicationId}.shizuku` 式锚点） */
    const val AUTHORITY = "top.nephari.shell"

    /** binder 调用协议 */
    const val IFACE = "top.nephari.shell.binder"
    const val TX_CALL = 1

    /** 能力白名单（与 shell 侧保持一致 —— 「三处同步」纪律） */
    // ★ r168：加 `cap.shell` —— 通用执行（**就是 shell uid 2000**，与 su 档同一条链）
    val ALLOWED = setOf("cap.id", "cap.pm.list_third_party", "cap.shell")

    @Volatile var binder: IBinder? = null
        private set
    @Volatile var token: String? = null
        private set
    @Volatile var shellUid: Int = -1
        private set
    @Volatile var shellPid: Int = -1
        private set
    @Volatile var shellCtx: String? = null
        private set
    @Volatile var registeredAt: Long = 0L
        private set

    /** ★ 2026-09-26：本 App 进程内收到 register 的次数（= 「认领」次数；App 重启后从 0 开始） */
    @Volatile var registers: Int = 0
        private set
    /** ★ 助手 binder 死亡次数（linkToDeath 触发） */
    @Volatile var deathEvents: Int = 0
        private set
    @Volatile var lastDeathAt: Long = 0L
        private set

    @Volatile private var recipient: IBinder.DeathRecipient? = null

    val connected: Boolean get() = binder != null

    /** ★ 手上这把 binder 还活着吗（真正的「在不在」判据，见 AdbHelperWatch） */
    val alive: Boolean get() = binder?.isBinderAlive == true

    /**
     * 收到/更新 shell 递来的 binder。
     * ★ 2026-09-26：App 重启后 shell 会**重新 register**（linkToDeath + 心跳）⇒ 这里必须
     *   既支持「首次登记」也支持「重新认领」（重复登记 = 更新 + 重新挂死亡通知，不当异常）。
     */
    fun register(b: IBinder, tok: String, uid: Int, pid: Int, ctx: String?) {
        // 先摘掉上一把的死亡通知（可能是同一个对象，重复怪无妨）
        runCatching { recipient?.let { r -> binder?.unlinkToDeath(r, 0) } }
        binder = b
        token = tok
        shellUid = uid
        shellPid = pid
        shellCtx = ctx
        registeredAt = System.currentTimeMillis()
        registers++
        // ★ 补上「上一轮自己标了没加」的 linkToDeath：助手死了 App 立刻知道
        val r = IBinder.DeathRecipient {
            deathEvents++
            lastDeathAt = System.currentTimeMillis()
            binder = null
            token = null
            Log.w(TAG, "⚑ linkToDeath：助手 binder 死了（第 $deathEvents 次）⇒ 清状态")
            runCatching { AdbHelperWatch.onHelperDied() }
        }
        val linked = runCatching { b.linkToDeath(r, 0); true }.getOrDefault(false)
        recipient = if (linked) r else null
        Log.i(TAG, "App 侧收到 shell binder #$registers：uid=$uid pid=$pid ctx=$ctx " +
                "token.len=${tok.length} linkToDeath=$linked")
    }

    /** App 侧主动清空（验收/复原用） */
    fun clear() {
        runCatching { recipient?.let { r -> binder?.unlinkToDeath(r, 0) } }
        recipient = null; binder = null; token = null
    }

    fun statusLine(): String =
        if (!connected) "adb-shell: 未接入（没收到 binder）registers=$registers deaths=$deathEvents"
        else "adb-shell: 已接入#$registers alive=$alive uid=$shellUid pid=$shellPid ctx=$shellCtx " +
                "token.len=${token?.length ?: 0} deaths=$deathEvents"

    /**
     * 出站能力调用。
     * @param op 能力名（[ALLOWED] 里的）
     * @param tokenOverride 传一个错的 token 就能测「闸③」；null = 用正确 token
     * @param arg 能力参数（★ r168：`cap.shell` 的就是那条命令）
     * @return 回应形状 `code=.. ok=.. msg=.. data=..`（code 403 = 被闸拒）
     */
    fun call(op: String, tokenOverride: String? = null, arg: String = ""): String {
        val b = binder ?: return "code=-1 ok=false msg=no_binder（shell 还没注册）"
        val tok = tokenOverride ?: token ?: return "code=-1 ok=false msg=no_token"
        val data = Parcel.obtain()
        val reply = Parcel.obtain()
        return try {
            data.writeInterfaceToken(IFACE)
            data.writeString(tok)
            data.writeString(op)
            data.writeString(arg)        // ★ r168：与 ShellMain 的读取顺序一致
            b.transact(TX_CALL, data, reply, 0)
            reply.readException()
            @Suppress("DEPRECATION")
            val out: Bundle? = reply.readBundle(javaClass.classLoader)
            val code = out?.getInt("code", -1) ?: -1
            val ok = out?.getBoolean("ok", false) ?: false
            val msg = out?.getString("msg").orEmpty()
            val d = out?.getString("data").orEmpty()
            "code=$code ok=$ok msg=$msg data=${d.take(400)}"
        } catch (e: Exception) {
            "EX ${e.javaClass.simpleName}: ${e.message}"
        } finally {
            data.recycle()
            reply.recycle()
        }
    }
}
