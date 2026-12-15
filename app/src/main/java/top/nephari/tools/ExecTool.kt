package top.nephari.tools

import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.util.concurrent.TimeUnit
import android.content.Context
import android.util.Log
import top.nephari.exec.ProotExecutor
import top.nephari.priv.PrivilegeManager

/**
 * exec 工具 —— 跑一条命令
 *
 * ★ 依据开工单 §四，「反 Operit」两条在这里落地：
 *   1. 每条命令 **硬超时 30s**：到点 destroyForcibly + 明确回报 timeout（绝不干等）
 *   2. 输出 **预览 8000 字符**：超出部分 **完整落盘**（`filesDir/toolout/`），附提示让模型用
 *      `tool_output_read` 翻页读 —— ★ r322 改的：以前是直接砍掉，后半段信息就没了
 * （另两条在 helper 侧：独立进程 + 每会话独立，见 AgentEngine 的 Session）
 *
 * ★★ 2026-09-26 口径（作者 20:04 · 最要紧的一条）：「**沙盒 exec** 与 **宿主 exec** 永不共用一条路」✗✗
 *   灾难模型：“以为在沙盒里 `rm -rf` ⇒ 实际把**手机**文件删了”
 *   ⇒ 本类**只跑沙盒**（helper 真 chroot / proot），**绝不落到宿主** ✗；
 *     宿主域只走 `host.*` 语义动作（tools/HostShell → exec/TierRouter）。
 *   ⇒ ★ 删掉了老那个 `su -c` 兜底 —— 那正是“沙盒 exec 落到宿主执行”的隐患 ✗
 *   ⇒ ★ **不许**写“一个 exec 函数、按域选参数”那种东西 ✗
 *
 * 执行体（**都在沙盒里**）：
 *   · helper READY ⇒ 真 chroot（uid=root，但**只看得见沙盒的文件系统视图**）
 *   · 否则 ⇒ proot（App uid）
 *   · 都没有 ⇒ **如实报“沙盒不可用”** ✗（**不许**改跑手机）
 */
object ExecTool {

    const val TIMEOUT_SEC = 30L
    /** ★★ r322：预览上限 = [ToolOutputs.PREVIEW_CHARS]（超长的完整内容落盘，见 [spillOrClip]） */
    const val MAX_CHARS = ToolOutputs.PREVIEW_CHARS
    const val MAX_LINES = 200

    /**
     * ★★ 乙-6（r197）：沙盒执行**统一走 proot**（App uid ⇒ 天生非特权 ＋ 天生有网）。
     *   chroot 那条路（helper 真 chroot / uid0）**保留、默认不走** —— 本开关 = **回退开关**：
     *   置 true ⇒ 切回 helper 真 chroot（见 内部设计文档 「回退」一节）。
     */
    @Volatile var sandboxViaChroot: Boolean = false

    data class Result(
        val cmd: String,
        val exitCode: Int,
        val output: String,
        val timedOut: Boolean,
        val ms: Long,
    ) {
        fun asToolContent(): String = buildString {
            append("cmd: ").append(cmd).append('\n')
            if (timedOut) append("status: TIMEOUT after ${TIMEOUT_SEC}s（已强制终止）\n")
            else append("exit: ").append(exitCode).append('\n')
            append("output:\n").append(output)
        }
    }

    private var appCtx: Context? = null
    /** ★ 2026-11-27：给 SandboxTools 之类"没有 ctx 参数"的地方用（init 过就有值） */
    fun contextOrNull(): Context? = appCtx
    /** ★★ r241：当前沙盒 = 当前人格的工作区（没指定 ⇒ 默认工作区） */
    fun activeWorkspaceId(): Long = runCatching {
        val p = top.nephari.data.PersonaStore.active()
        val wid = p?.workspaceId ?: 0L
        if (wid > 0 && top.nephari.data.WorkspaceStore.byId(wid) != null) wid
        else top.nephari.data.WorkspaceStore.ensureDefault()
    }.getOrDefault(0L)

    fun init(ctx: Context) { appCtx = ctx }

    fun run(rawCmd: String): Result {
        val cmd = rawCmd.trim()
        val t0 = System.currentTimeMillis()
        // ★★ r186：沙盒网络开关（默认开）—— 关 ⇒ 起沙盒时带 `unshare -n`（新 netns ⇒ 无网）
        val netOff = !top.nephari.Prefs.sandboxNetOn
        val netTag = if (netOff)
            "\n【沙盒网络=关】本次沙盒带 unshare -n（新 network namespace）⇒ 沙盒内无网（apt/curl 失败要如实报）。"
        else ""

        // ---- 沙盒域：**proot 优先**（r197）；proot 不就位则**自动回退 helper 真 chroot**（r199 回归修复）----
        val ctx = appCtx
        // ★★ 乙-21（r212）：沙盒**每次启动前**重写 resolv.conf（当前网络 DNS，v4/v6 都取）。
        //   起因：resolv.conf 原来只在 provision 时写一次 ⇒ 换网 / 重启 / rootfs 重解后就“没有或过期”
        //   ⇒ 沙盒里 `curl` 报 `Could not resolve host`（不是网络不通）。失败只记日志，**不拦命令**。
        if (ctx != null) runCatching { top.nephari.bootstrap.SandboxNet.refresh(ctx) }
        // ★★ 2026-11-27（su-inside-poc）：特权通道 = 进程内 su（没有 helper 了）
        val suReady = PrivilegeManager.available()
        val prootReady = ctx != null && ProotExecutor.prootReady(ctx) && ProotExecutor.rootfsReady(ctx)
        Log.i("NephosExec", "域=沙盒；su=$suReady prootReady=$prootReady（lib+rootfs）强制chroot=$sandboxViaChroot")

        // ★★ 回归修复（r199 · 依据现场 16:21 平板报「沙盒不可用」）：
        //   r197 把「沙盒一律 proot」写死 ⇒ **root 档也只剩 proot 一条路**；
        //   而 r197 之前 root 档靠 **helper 真 chroot**（不依赖 App 侧 proot/rootfs）。
        //   ⇒ 一旦 proot/rootfs 有一瞬不就位（刚 install -r 完、首启 rootfs 尚在解、lib 被清…），
        //     整条沙盒就报「不可用」，**连在线的 root 助手都不用** —— 这就是那条回归。
        //   ⇒ 现在：proot 就位 ⇒ 走 proot；不就位但助手在线 ⇒ **自动退回 helper chroot**
        //     （仍是沙盒域，仍 confine 在 rootfs 内，**不碰手机**）；两者都无 ⇒ 才如实报「不可用」。
        //   ⚠️ chroot 回退是**降级路**：**无网**（实测 curl=000 / DNS 失败）—— 只作 proot 不就位时的保底。
        //     ★★ r318 更正（2026-10-17 真机实测）：沙盒内是 **uid=0**（r314 v5 起改回盒中 root），
        //        隔离不靠降 uid，靠`--bounding-set` 摘能力（CapEff=0x31b494cfff）＋ hidepid 的 procfs
        //        ＋ 独立 mount ns ＋ no-new-privs；实测 `/proc/1` **根本不可见**（`/proc/1/root` 摸不到宿主根）。

        // ★★ 2026-10-17（作者：合并成一个档、以真 root 为权限）——**chroot 优先**：
        //   helper 在线 ⇒ 真 chroot（uid 0 · 全能力 · 有网 · 绑工作区）；
        //   helper 不在 ⇒ 才退回 proot（假 root、有网、也绑工作区）；两者都无 ⇒ 如实报不可用。
        val useChroot = suReady
        if (useChroot) {
            val wsId0 = activeWorkspaceId()
            val binds0 = runCatching {
                top.nephari.data.WorkspaceStore.syncWritePerms(wsId0)
                top.nephari.data.WorkspaceStore.bindsFor(wsId0)
            }.getOrDefault(emptyList())
            val wsNote0 = runCatching {
                val w = top.nephari.data.WorkspaceStore.byId(wsId0)
                "\n【沙盒工作区=#" + wsId0 + " " + (w?.name ?: "?") + " ｜ " +
                    top.nephari.data.WorkspaceStore.writeListLine(wsId0) + "】"
            }.getOrDefault("")
            val r = PrivilegeManager.exec(cmd, TIMEOUT_SEC * 1000L, extraBinds = binds0)
            val text0 = buildString {
                if (r.out.isNotEmpty()) append(r.out.trimEnd())
                if (r.err.isNotEmpty()) { if (isNotEmpty()) append('\n'); append("stderr: ").append(r.err.trimEnd()) }
            }.trim()
            // ★★ r322：超长输出**落盘**（不再把后半段砍掉）—— 拿不到 Context 时退回老截断，见 [spillOrClip]
            val clipped0 = spillOrClip(ctx, "exec", text0)
            return Result(
                cmd, r.code, clipped0 + netTag +
                    "\n【沙盒执行体=进程内 chroot（unshare -m · 受限 root，tier 可在权限页切 · 绑工作区）】" + wsNote0,
                r.timedOut, System.currentTimeMillis() - t0,
            )
        }
        if (prootReady) {
            // ★★ r241（乙-52 · A11）：沙盒 = 【当前工作区】那套 ⇒ 各自绑自己的可写目录
            //   · 活动工作区白名单内的目录 ⇒ 可写；其余已知沙盒目录 ⇒ **只读**（chmod 去写位）
            //   · 越权写 ⇒ 内核 EACCES ⇒ 明确报错（✗ 不静默）
            val wsId = activeWorkspaceId()
            val binds = runCatching { top.nephari.data.WorkspaceStore.syncWritePerms(wsId); top.nephari.data.WorkspaceStore.bindsFor(wsId) }.getOrDefault(emptyList())
            val wsNote = runCatching {
                val w = top.nephari.data.WorkspaceStore.byId(wsId)
                "\n【沙盒工作区=#" + wsId + " " + (w?.name ?: "?") + " ｜ " + top.nephari.data.WorkspaceStore.writeListLine(wsId) + "】"
            }.getOrDefault("")
            val r = ProotExecutor.run(ctx!!, cmd, (TIMEOUT_SEC * 1000L).toInt(), netOff = netOff, binds = binds)
            val text = buildString {
                if (r.out.isNotEmpty()) append(r.out.trimEnd())
                if (r.err.isNotEmpty()) { if (isNotEmpty()) append('\n'); append("stderr: ").append(r.err.trimEnd()) }
            }.trim()
            // ★★ r322：同上 —— 完整内容落盘到 `filesDir/toolout/`，模型拿到预览 + 翻页提示
            val clipped = spillOrClip(ctx, "exec", text)
            return Result(cmd, r.code, clipped + netTag + (if (r.netNote.isNotEmpty()) "\n" + r.netNote else "") + wsNote, false, System.currentTimeMillis() - t0)
        }

        // ★★ 沙盒都没有 ⇒ **如实报** ✗ —— 绝不落到宿主执行（这是那条灾难的根源）
        Log.w("NephosExec", "沙盒不可用（su=$suReady proot=$prootReady）⇒ 如实报，不退宿主")
        return Result(cmd, -1,
            "沙盒不可用 ⇒ **本条未执行**（诊断：su 通道=$suReady · proot/rootfs 就绪=$prootReady）—— " +
                "★ 这是【沙盒域】工具，**不会**改到手机；要动手机请用宿主域动作（host_*）。",
            false, System.currentTimeMillis() - t0)
    }

    /**
     * ★★ r322：超长输出 ⇒ **落盘 + 预览提示**（[ToolOutputs.spill]）；短输出原样返回。
     *
     * ★ 三种“不落盘”都保持**老行为**（`take(MAX_CHARS)` + 「…（已截断）」），理由都写在这儿：
     *   ① `text.length <= MAX_CHARS` ⇒ 本来就不长，没必要占一个文件（也省清理配额）
     *   ② `ctx == null` ⇒ **没有 App 上下文**（init 没跑到 / 非 App 进程里直接调）：没有 `filesDir` 可写；
     *      这里不猜路径、不写别处 —— 宁可截断，也不往来源不明的位置丢文件
     *   ③ 落盘本身失败（磁盘满 / 权限变）⇒ `ToolOutputs.spill` 内部已兜住，返回的仍是带「…（已截断）」的预览
     */
    private fun spillOrClip(ctx: Context?, tool: String, text: String): String {
        if (text.length <= MAX_CHARS) return text
        val c = ctx ?: return text.take(MAX_CHARS) + "\n…（已截断）"
        return ToolOutputs.spill(File(c.filesDir, ToolOutputs.DIR_NAME), tool, text).preview
    }

    /** 给模型的工具声明（OpenAI 兼容） */
    fun declaration() = org.json.JSONArray().put(
        org.json.JSONObject().apply {
            put("type", "function")
            put("function", org.json.JSONObject().apply {
                put("name", "exec")
                put("description", "在本机执行一条 shell 命令并返回输出。硬超时 ${TIMEOUT_SEC}s。")
                put("parameters", org.json.JSONObject().apply {
                    put("type", "object")
                    put("properties", org.json.JSONObject().apply {
                        put("command", org.json.JSONObject().apply {
                            put("type", "string"); put("description", "要执行的 shell 命令")
                        })
                    })
                    put("required", org.json.JSONArray().put("command"))
                })
            })
        }
    )
}
