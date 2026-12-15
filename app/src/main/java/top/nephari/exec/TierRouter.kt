package top.nephari.exec

import android.content.Context
import android.util.Log
import org.json.JSONObject
import top.nephari.Prefs
import top.nephari.a11y.A11yExecutor
import top.nephari.priv.DoExecutor
import top.nephari.priv.PrivilegeManager
import top.nephari.priv.adb.ShellBinderHub
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * ★★ 挑档 + 逐档降级 + 留一行日志（规格：内部设计文档）
 *
 * 一句话：**用户按“档”授权 ✓ · 系统按“动作”挑路 ✓**
 *
 *   · 管理类动作 ⇒ 管理员 ✓ → su → adb → 明说 ✗
 *   · 操作类动作 ⇒ su → adb → 明说 ✗（管理员没眼睛没手，不在链上）
 *   · 每格失败**往下滚** ✓；全过程**留一行日志**（哪档做的 / 为什么降级）✓
 *   · 用户**关掉的档 ⇒ 永不使用** ✓（[Prefs.tierEnabled]）
 *   · 【自动】关 ⇒ **只试首选档、不降级**（失败就如实报）
 *   · 都不行 ⇒ **如实返回“没权限”** ✗ —— **不许静默假装成功** ✗
 *
 * ★ 沙盒不许直接够到任何档：沙盒只能发 [hostActions] 里的**语义化动作**，
 *   由 App 侧（本路由器）按动作类型挑档执行（结构性隔离见 helper r12：socket 不接进沙盒）。
 */
object TierRouter {

    const val TAG = "NephariTier"
    private const val LOG_FILE = "tier-router.log"

    // ★★ 乙-4：当前调用上下文（host.exec 对账用）——「谁调的 / 怎么批的」
    private val byHold = ThreadLocal<String>()
    private val apprHold = ThreadLocal<String>()

    data class Outcome(
        /** 成没成 */
        val ok: Boolean,
        /** 真正干成这活的档；都不行 = null（无障碍不属于档 ⇒ 这时用 [via]） */
        val tier: PrivTier?,
        /** 给人/模型看的文本 */
        val detail: String,
        /** ★ 一行日志（哪档做的 / 为什么降级） */
        val trace: String,
        /** ★★ r175：真正干成这活的【执行器】（无障碍执行器等，不属于四档时用它；null ⇒ 看 [tier]） */
        val via: String? = null,
        /** ★★ r193（乙-2）：本次是「许可·每次问 ⇒ 出了内联确认卡」（不阻塞）—— detail 就是待确认标记 */
        val askPending: Boolean = false,
    )

    /** ★ 给界面/报告用的一行“谁干的” */
    fun doneBy(o: Outcome): String = o.via ?: o.tier?.label ?: "无档可用"

    // ---------------- 用户层：放行 / 自动 ----------------

    /** ★ 用户关掉的档 ⇒ **永不使用** */
    fun enabled(t: PrivTier): Boolean = Prefs.tierEnabled(t)

    /** 【自动】开关（默认开）：自动挑“最合适且可用”的那档 */
    fun auto(): Boolean = Prefs.tierAuto

    /** 档位的**运行时可用性**（≠ 用户是否放行） */
    fun availability(ctx: Context, t: PrivTier): Pair<Boolean, String> = when (t) {
        PrivTier.SU ->
            // ★★ 2026-11-27（su-inside-poc）：可用性判据改成 **SuBackend.available()**（进程内 su 真拿到 uid=0），
            //   不再等 helper 的 socket/state —— 勾上开关 + root 放行 = 可用
            when {
                !Prefs.rootGranted -> false to "su 档未启用（用户未勾选）"
                PrivilegeManager.available() -> true to "su 通道可用（uid 0 · 进程内直接 su）"
                else -> false to "su 通道不可用（无 root / KernelSU 未放行本 App）"
            }
        PrivTier.ADMIN ->
            if (DoExecutor.isDeviceOwner(ctx)) true to "本 App 是 DeviceOwner"
            else false to "本 App 不是 DeviceOwner"
        PrivTier.ADB ->
            if (ShellBinderHub.connected) true to "shell 通道已接入"
            else false to "shell 通道未接入"
        PrivTier.APP -> true to "无特权档（如实报）"
    }

    /** “当前实际会用哪档”的一眼话（给界面显示 —— 规格：界面**必须显示**实际用哪档 ✓） */
    fun currentLine(ctx: Context): String {
        val chain = TierChain.chain(ActionKind.MGMT)
        val usable = chain.filter { enabled(it) && availability(ctx, it).first }
        val first = chain.firstOrNull { enabled(it) && availability(ctx, it).first }
        return if (first == null) "当前实际用哪档：**没有可用档**（动作会如实报“没权限”）" +
            "｜链=${chain.joinToString("→") { it.short }}"
        else "当前实际用哪档：**${first.short}**（管理类首选）｜可用=${usable.joinToString("/") { it.short }}" +
            if (!auto()) "｜★自动=关（只试首选，不降级）" else ""
    }

    // ---------------- 主入口：挑档 + 降级 ----------------

    /**
     * @param action 语义化动作名（见 [hostActions]）
     * @param kind   动作类型（决定走哪张表）；默认按动作名推（[CapsTable.kindOf]）
     * @param payload 参数（各动作自定义，`|` 分隔，见 [hostActions]）
     */
    fun run(
        ctx: Context,
        action: String,
        payload: String = "",
        kind: ActionKind = CapsTable.kindOf(action),
        by: String = "model",
    ): Outcome {
        // ★★ 乙-4：把「谁调的 / 怎么批的」记进本线程（host.exec 对账要写这两项）
        byHold.set(by)
        apprHold.remove()
        // ★★ 许可判口 = 【唯一路由】（口径 20:27）：**所有宿主动作只从这进** ✗ 无旁路 ✓
        // ★★ 乙-1（2026-09-27）：许可判定**拦在「挑档」之前**（先判允不允许，再挑用哪档）——
        //   三层（全局默认 / 按能力位 / 一次授权终身免验证）⇒ 见 [Perms]。
        val v = Perms.gate(action, payload, by)
        apprHold.set(v.kind.cn)   // ★★ 乙-4：对账里的「谁批的」= by ＋ 判定类别
        // ★★ r193（乙-2）：许可「每次问」⇒ **不阻塞地出内联确认卡**（照 §5/§6 判据2）
        //   ① 在聊天路径上（[AskBus.currentConvId] 有值）且有卡 UI ⇒ 返回**待确认标记**：
        //      本次调用**立即返回**、不阻塞（用户可先继续聊）；卡上「允许」⇒ remember＋执行、「跳过」⇒ ASK_SKIPPED
        //   ② 不在聊天路径上（如钩子 by=hook）⇒ 保持旧口径（allow=false，如实暂不执行）—— ✗ 别乱发卡
        if (v.kind == PermVerdict.Kind.ASK_PENDING &&
            top.nephari.tools.AskBus.currentConvId != null && top.nephari.tools.AskBus.hitlReady
        ) {
            val mark = top.nephari.tools.AskBus.pendingPermission(
                action, payload, v.slot?.id ?: "", v.target, v.hash ?: "", v.detail,
            )
            val tr = emit("action=$action kind=${kind.label} by=$by 许可=**待确认（已出内联卡·不阻塞）**（${v.kind.cn}）" +
                " | ${v.detail}" + (v.hash?.let { " ｜ 目标=${v.target.ifBlank { "(无)" }} hash=" + it } ?: ""))
            return Outcome(false, null, mark, tr, askPending = true)
        }
        if (!v.allow) {
            val tr = emit("action=$action kind=${kind.label} by=$by 许可=**拒**（${v.kind.cn}） | ${v.detail}" +
                (v.hash?.let { " ｜ 目标=${v.target.ifBlank { "(无)" }} hash=" + it } ?: ""))
            return Outcome(false, null, v.detail, tr)
        }
        // ★ 放行（自动 / 记忆 / 每次问·允许）：把判定原文也留进 trace（有痕 ✓ 含谁调的 by）
        val permNote = "by=$by 许可=**放行**（${v.kind.cn}）" +
            (v.slot?.let { " ｜ 位=${it.id}" } ?: "") +
            (v.hash?.let { " hash=" + it } ?: "")
        // ★ 答过一次「每次问」⇒ 当场记住（记【能力位 ＋ 归一化后的目标哈希】，✗ 不只留可执行名）
        if (v.kind == PermVerdict.Kind.ASK_ALLOWED && v.slot != null && v.hash != null) {
            Perms.remember(v.slot, v.target, v.hash, action, "ok=待执行", by)
        }
        // ★★ r175：`ui.*` 动作域（眼睛和手）—— 链 = **无障碍 → su → adb → 如实说没权限**
        if (isUiAction(action)) return runUiAction(ctx, action, payload, permNote)
        val full = TierChain.chain(kind)
        val chain = if (auto()) full else full.take(1)   // 自动=关 ⇒ 只用首选档，不降级
        val steps = ArrayList<String>()
        var lastFail = "（没试成）"

        for ((i, t) in chain.withIndex()) {
            if (!enabled(t)) { steps.add("${t.short}：跳过（用户已关掉）"); continue }
            val (avail, why) = availability(ctx, t)
            if (!avail) { steps.add("${t.short}：不可用（$why）"); lastFail = why; continue }
            val r = tryTier(ctx, t, action, kind, payload)
            if (r.ok) {
                steps.add("${t.short}：✓ ${r.detail}")
                val trace = header(action, kind, full, steps, permNote) + " ⇒ 由【${t.short}】档完成"
                return Outcome(true, t, r.detail, emit(trace))
            }
            lastFail = r.detail
            steps.add("${t.short}：✗ ${r.detail}" + if (i < chain.size - 1) " ⇒ 往下滚" else "")
        }

        val trace = header(action, kind, full, steps, permNote) + " ⇒ **都不行 ✗**（如实报，不假装成功）"
        // ★★ 口径 21:10：默认全关时模型会碰壁 ⇒ **必须给可读提示**（别只丢底层错误 ✗）
        val anyClosed = steps.any { it.contains("用户已关掉") }
        val hint = if (anyClosed)
            "\n★ 有档处于【关】：请到 **设置 → 权限（四档）** 里打开对应开关（打开一次长期有效；随时可关，关掉立即失效）"
        else ""
        return Outcome(false, null, "没权限/做不到：$lastFail（${kind.label}动作，四档都不成）$hint", emit(trace))
    }

    /**
     * ★★ r277（权限页「显式通道」）：**显式指定档位**跑一个宿主动作（✗ 不自动降级）。
     *   用途：无障碍 / 助手「**用 adb 打开**」「**用 root 打开**」两颗手动按钮 —— 用户自己选通道，
     *   ✗ 不再靠自动链替他决定。
     *   ★ 仍走**唯一判口** `Perms.gate`（✗ 无旁路）；该档**用户关着 / 不可用（未授权·未点火·未连接）**
     *     ⇒ **如实返回原因**（✗ 不静默、✗ 不假装成功）。
     */
    fun runOnTier(
        ctx: Context,
        tier: PrivTier,
        action: String,
        payload: String = "",
        by: String = "user",
    ): Outcome {
        byHold.set(by)
        apprHold.remove()
        val kind = CapsTable.kindOf(action)
        val v = Perms.gate(action, payload, by)
        apprHold.set(v.kind.cn)
        if (!v.allow) {
            val tr = emit("action=$action 指定档=${tier.short} 许可=**拒**（${v.kind.cn}） | ${v.detail}")
            return Outcome(false, null, "许可未放行：${v.detail}", tr)
        }
        if (!enabled(tier)) {
            val tr = emit("action=$action 指定档=${tier.short} **用户已关掉这档**")
            return Outcome(false, null, "${tier.short} 档：用户已关掉 —— 去权限页把该档打开", tr)
        }
        val (avail, why) = availability(ctx, tier)
        if (!avail) {
            val tr = emit("action=$action 指定档=${tier.short} **不可用**（$why）")
            return Outcome(false, null, "${tier.short} 档：不可用（$why）", tr)
        }
        val r = tryTier(ctx, tier, action, kind, payload)
        val tr = emit(
            "action=$action kind=${kind.label} by=$by **显式指定档=${tier.short}** ⇒ " +
                (if (r.ok) "✓ ${r.detail}" else "✗ ${r.detail}"),
        )
        return Outcome(r.ok, if (r.ok) tier else null, r.detail, tr)
    }

    private fun header(
        a: String, k: ActionKind, full: List<PrivTier>, steps: List<String>,
        permNote: String = "",
    ): String =
        "action=$a kind=${k.label} " + permNote +
            " 链=${full.joinToString("→") { it.short }}" +
            (if (!auto()) "（自动=关：只试首选）" else "") +
            " | " + steps.joinToString(" ; ")

    // ==================== ★★ r175 · `ui.*` 动作域（眼睛和手） ====================
    //  口径：内部设计文档 §6.3
    //    · 链：无障碍（**最前**：最省事、不需 root/连接） → su → adb → 如实说没权限
    //    · 许可：走**同一道唯一判口**（能力位 `ui_actions`，★ 默认**每次问**）⇒ 无旁路

    private val UI_ACTIONS = setOf("ui.dump", "ui.click", "ui.setText", "ui.gesture", "ui.scroll")
    fun isUiAction(action: String): Boolean = action in UI_ACTIONS

    private fun runUiAction(ctx: Context, action: String, payload: String, permNote: String = ""): Outcome {
        val kind = ActionKind.OPS
        val full = TierChain.chain(kind)
        val steps = ArrayList<String>()
        var lastFail = "（没试成）"

        // ① ★ 无障碍放最前（服务在系统启用列表里 ⇒ 先试它）
        if (A11yExecutor.isEnabled(ctx)) {
            val r = A11yExecutor.run(ctx, action, payload)
            if (r.ok) {
                steps.add("无障碍：✓ ${r.detail}")
                val trace = "action=$action kind=${kind.label} $permNote 链=无障碍→" +
                    full.joinToString("→") { it.short } + " | " + steps.joinToString(" ; ") +
                    " ⇒ 由【无障碍执行器】完成"
                return Outcome(true, null, r.detail, emit(trace), "无障碍执行器")
            }
            lastFail = r.detail
            steps.add("无障碍：✗ ${r.detail} ⇒ 往下滚")
        } else {
            steps.add("无障碍：${A11yExecutor.statusLine(ctx)}（本 App 无障碍未启用）⇒ 往下滚")
        }

        // ② 操作类档链（su → adb → app）
        val chain = if (auto()) full else full.take(1)
        for ((i, t) in chain.withIndex()) {
            if (!enabled(t)) { steps.add("${t.short}：跳过（用户已关掉）"); continue }
            val (avail, why) = availability(ctx, t)
            if (!avail) { steps.add("${t.short}：不可用（$why）"); lastFail = why; continue }
            val r = tryTier(ctx, t, action, kind, payload)
            if (r.ok) {
                steps.add("${t.short}：✓ ${r.detail}")
                val trace = "action=$action kind=${kind.label} $permNote 链=无障碍→" +
                    full.joinToString("→") { it.short } + " | " + steps.joinToString(" ; ") +
                    " ⇒ 由【${t.short}】档完成"
                return Outcome(true, t, r.detail, emit(trace))
            }
            lastFail = r.detail
            steps.add("${t.short}：✗ ${r.detail}" + if (i < chain.size - 1) " ⇒ 往下滚" else "")
        }
        val trace = "action=$action kind=${kind.label} $permNote 链=无障碍→" +
            full.joinToString("→") { it.short } + " | " + steps.joinToString(" ; ") +
            " ⇒ **都不行 ✗**（如实报，不假装成功）"
        val anyClosed = steps.any { it.contains("用户已关掉") }
        val hint = if (anyClosed)
            "\n★ 有档处于【关】：到 **设置 → 权限（四档）** 打开对应开关（打开一次长期有效；随时可关）" else ""
        return Outcome(false, null,
            "没权限/做不到：$lastFail（${kind.label}动作：无障碍 → su → adb 都不成）$hint", emit(trace))
    }

    /** su 档跑 ui 动作：uiautomator dump + App 侧解析 + input（老实做法） */
    private fun suUi(action: String, payload: String): DoExecutor.R {
        if (!PrivilegeManager.available()) return DoExecutor.R(false, "su 通道不可用")
        val r = UiShell.run(action, payload, "su", UiShell.Runner { cmd ->
            val x = PrivilegeManager.hostExec(cmd)
            x.ok to (x.data ?: x.error ?: "")
        })
        return DoExecutor.R(r.ok, r.detail)
    }

    /** adb 档跑 ui 动作（shell / uid 2000） */
    private fun adbUi(action: String, payload: String): DoExecutor.R {
        if (!ShellBinderHub.connected) return DoExecutor.R(false, "shell 通道未接入")
        val r = UiShell.run(action, payload, "adb", UiShell.Runner { cmd ->
            val out = ShellBinderHub.call("cap.shell", null, cmd)
            out.contains("ok=true") to out.substringAfter("data=", "").trim()
        })
        return DoExecutor.R(r.ok, r.detail)
    }

    // ---------------- 每档具体怎么执行 ----------------

    private fun tryTier(ctx: Context, t: PrivTier, action: String, kind: ActionKind, payload: String): DoExecutor.R =
        when (t) {
            // ★ app 档 = “无特权”档 ⇒ 动作**如实返回“没权限”**，不许假装成功
            PrivTier.APP -> DoExecutor.R(false, "app 档没有特权（如实返回“没权限”）")
            // ★★ r172：文件三件套**管理员档做不到**（没文件 API）—— 如实在描述里写清，链里也不放它
            // ★★ r175：ui 动作管理员档同样做不到（**没眼睛没手**）
            PrivTier.ADMIN -> when {
                isUiAction(action) ->
                    DoExecutor.R(false, "管理员档**没眼睛没手**（无截屏/输入 API）⇒ ui 动作走 无障碍→su→adb")
                isFsAction(action) ->
                    DoExecutor.R(false, "管理员档**没有文件 API**（做不到读/写/删文件）⇒ 这类动作走 su→adb")
                else -> viaAdmin(ctx, action, kind, payload)
            }
            PrivTier.SU -> when {
                isUiAction(action) -> suUi(action, payload)
                isFsAction(action) -> suFs(action, payload)
                else -> viaSu(ctx, action, kind, payload)
            }
            PrivTier.ADB -> when {
                isUiAction(action) -> adbUi(action, payload)
                isFsAction(action) -> adbFs(action, payload)
                else -> viaAdb(ctx, action, kind, payload)
            }
        }

    // ==================== ★★ r172 · 文件进出口三件套（读 / 写 / 删）====================
    //  口径（设计档「文件进出口」那一节 + 作者 21:16）：
    //    · 读 ⇒ 优先“挂进沙盒只读”；写 / 删 ⇒ **只走 host.*** ✓（沙盒里**没有可写挂载**）
    //    · 三个动作**同一口径**：一律走【唯一判口】(run 的口) ⇒ 未授权一律**判口直接拒** ✓
    //    · 开关**分设**：`read_file` / `write_file` / `delete_file`（各自默认关 ✓）
    //    · 哪档能做（照 caps 表）：**su ✓ ／ adb ✓（普通文件）／ 管理员 ✗ ／ app ✗**；
    //      ★ 读【受保护目录】(如 /data/misc/adb) **只有 su** ✓

    /** 读：一次最多回这么多字节（超出只回前段 + 报总大小） */
    private const val FS_READ_MAX = 65_536
    /** 文本回显上限（给模型看的正文别灌爆上下文） */
    private const val FS_TEXT_MAX = 16_384
    /** 写：单次最多这么多字节 */
    private const val FS_WRITE_MAX = 32_768

    private fun isFsAction(action: String): Boolean =
        action == "host.fs.read" || action == "host.fs.write" || action == "host.fs.delete"

    private fun shq(s: String): String = "'" + s.replace("'", "'\\''") + "'"

    /** build：语义动作 + 参数 ⇒ (手机侧路径, 一条命令)。参数不合规 ⇒ err 非空。 */
    private class FsCmd(val path: String, val cmd: String, val err: String?)

    private fun buildFs(action: String, payload: String): FsCmd {
        when (action) {
            "host.fs.read" -> {
                val p = hostPath(payload) ?: return FsCmd("", "", "路径未标域或为空（路径类必须 `host:<绝对路径>` ⇒ 不裸传）")
                val q = shq(p)
                val cmd = "[ -e $q ] || { echo NEPHARI_NOENT; exit 4; }; " +
                    "[ -f $q ] || { echo NEPHARI_NOTFILE; exit 5; }; " +
                    "sz=\$(stat -c %s $q 2>/dev/null || echo 0); " +
                    "md=\$(md5sum $q 2>/dev/null | cut -d' ' -f1); " +
                    "echo \"NEPHARI_SIZE=\$sz\"; echo \"NEPHARI_MD5=\$md\"; " +
                    "head -c $FS_READ_MAX $q | base64"
                return FsCmd(p, cmd, null)
            }
            "host.fs.write" -> {
                val nl = payload.indexOf('\n')
                val pathPart = if (nl >= 0) payload.substring(0, nl) else payload
                val content = if (nl >= 0) payload.substring(nl + 1) else ""
                val p = hostPath(pathPart) ?: return FsCmd("", "", "路径未标域或为空（路径类必须 `host:<绝对路径>` ⇒ 不裸传）")
                val bytes = content.toByteArray(Charsets.UTF_8)
                if (bytes.size > FS_WRITE_MAX)
                    return FsCmd(p, "", "内容 ${bytes.size} B 超过单次上限 $FS_WRITE_MAX B ⇒ 请分批写，或改用通用口 host.exec")
                // ★ 内容走 base64（**不经过 shell 变量** ⇒ 内容里的引号/换行/中文都不会破坏命令）
                val b64 = android.util.Base64.encodeToString(bytes, android.util.Base64.NO_WRAP)
                val parent = p.substringBeforeLast('/', "")
                val cmd = (if (parent.isNotEmpty()) "mkdir -p " + shq(parent) + "; " else "") +
                    "echo " + shq(b64) + " | base64 -d > " + shq(p) + " && " +
                    "echo \"NEPHARI_WROTE=\$(wc -c < " + shq(p) + ")\" && md5sum " + shq(p)
                return FsCmd(p, cmd, null)
            }
            "host.fs.delete" -> {
                val p = hostPath(payload) ?: return FsCmd("", "", "路径未标域或为空（路径类必须 `host:<绝对路径>` ⇒ 不裸传）")
                val q = shq(p)
                // ★ 只删【文件】—— 目录会**明说拒绝**（避免“以为删个文件、其实拆了个目录”✗）
                val cmd = "if [ ! -e $q ]; then echo NEPHARI_NOENT; " +
                    "elif [ -d $q ]; then echo NEPHARI_ISDIR; " +
                    "else rm -f -- $q && echo NEPHARI_DELETED; fi"
                return FsCmd(p, cmd, null)
            }
        }
        return FsCmd("", "", "不认识的宿主文件动作：$action")
    }

    /**
     * ★★ 乙-6（r197）：`host.pkg.install` ⇒ 经 helper（uid 0）往沙盒 rootfs 装系统包。
     *   ・沙盒自己（proot·App uid）装不了系统包 ⇒ 走这条【申请动作】（许可已在唯一判口判过）
     *   ・包名白名单字符（防注入）—— 不合规 ⇒ 如实拒
     */
    private fun suPkgInstall(payload: String): DoExecutor.R {
        if (!PrivilegeManager.available()) return DoExecutor.R(false, "su 通道不可用")
        val pkg = payload.trim().substringAfterLast(':').trim()
        if (!Regex("^[A-Za-z0-9][A-Za-z0-9+._-]{0,63}$").matches(pkg))
            return DoExecutor.R(false, "包名不合法：'$pkg'（只允许字母数字 . + _ -）")
        val r = PrivilegeManager.call("host.pkg.install", pkg, 330_000L)   // ★ r197：apt 会跑几十秒 ⇒ 读超时给足（330s）
        return DoExecutor.R(r.ok,
            if (r.ok) "已装入沙盒 rootfs：$pkg\n" + (r.data ?: "").trim().take(600)
            else "装包失败（su 后端）：${r.error ?: ""}")
    }

    /** su 档（uid 0）执行文件动作 */    private fun suFs(action: String, payload: String): DoExecutor.R {
        if (!PrivilegeManager.available()) return DoExecutor.R(false, "su 通道不可用")
        val fs = buildFs(action, payload)
        if (fs.err != null) return DoExecutor.R(false, fs.err!!)
        val r = PrivilegeManager.hostExec(fs.cmd)
        if (!r.ok) return DoExecutor.R(false, "读/写/删失败（su 档 host.exec）：${r.error ?: ""}")
        return parseFs(action, fs.path, r.data ?: "")
    }

    /** adb 档（shell / uid 2000）执行文件动作 —— ★ 普通文件可读写；受保护目录会如实报失败 */
    private fun adbFs(action: String, payload: String): DoExecutor.R {
        if (!ShellBinderHub.connected) return DoExecutor.R(false, "shell 通道未接入")
        val fs = buildFs(action, payload)
        if (fs.err != null) return DoExecutor.R(false, fs.err!!)
        val out = ShellBinderHub.call("cap.shell", null, fs.cmd)
        val data = out.substringAfter("data=", "").trim()
        if (!out.contains("ok=true")) return DoExecutor.R(false, "adb 档（shell）失败：$out")
        return parseFs(action, fs.path, data)
    }

    /** 解析文件动作的输出 —— 文本回正文；二进制**只给摘要**（不塞上下文 ✗） */
    private fun parseFs(action: String, p: String, raw: String): DoExecutor.R {
        when (action) {
            "host.fs.read" -> {
                if (raw.contains("NEPHARI_NOENT")) return DoExecutor.R(false, "文件不存在：$p")
                if (raw.contains("NEPHARI_NOTFILE")) return DoExecutor.R(false, "不是普通文件（目录/设备？）：$p")
                val size = Regex("NEPHARI_SIZE=(\\d+)").find(raw)?.groupValues?.get(1)?.toLongOrNull() ?: -1L
                val md5 = Regex("NEPHARI_MD5=([0-9a-fA-F]+)").find(raw)?.groupValues?.get(1) ?: "?"
                val b64 = raw.substringAfterLast("NEPHARI_MD5=").substringAfter('\n').trim()
                    .replace(Regex("\\s"), "")
                val bytes = runCatching {
                    android.util.Base64.decode(b64, android.util.Base64.DEFAULT)
                }.getOrElse { ByteArray(0) }
                val binary = looksBinary(bytes)
                val head = "path：$p\n大小：$size B ｜ md5：$md5\n"
                if (binary) {
                    val hex = bytes.take(16).joinToString(" ") { "%02x".format(it) }
                    return DoExecutor.R(true, head +
                        "★ 二进制文件 ⇒ **不把内容塞进上下文** ✗ —— 摘要：前 16 字节 = $hex\n" +
                        "要处理它请用 sandbox_exec（把所在目录授权给沙盒后只读挂载），或用 host.exec 走工具")
                }
                val text = runCatching { String(bytes, Charsets.UTF_8) }.getOrDefault("")
                val shown = if (text.length > FS_TEXT_MAX) text.take(FS_TEXT_MAX) + "\n…（正文已截断到 $FS_TEXT_MAX 字符）" else text
                val over = if (size > FS_READ_MAX) "\n★ 文件比单次上限大（$FS_READ_MAX B）⇒ 只回了前 $FS_READ_MAX 字节" else ""
                return DoExecutor.R(true, head + "内容：\n" + shown + over)
            }
            "host.fs.write" -> {
                val n = Regex("NEPHARI_WROTE=(\\d+)").find(raw)?.groupValues?.get(1)
                    ?: return DoExecutor.R(false, "写入未确认：$raw")
                val md5 = Regex("([0-9a-fA-F]{32})\\s+\\S+").find(raw)?.groupValues?.get(1) ?: "?"
                return DoExecutor.R(true, "已写入 $p（$n B，md5 $md5）—— ★ 这是【手机上的真文件】（不是沙盒里的那份）")
            }
            "host.fs.delete" -> {
                if (raw.contains("NEPHARI_NOENT")) return DoExecutor.R(false, "文件不存在（没删）：$p")
                if (raw.contains("NEPHARI_ISDIR")) return DoExecutor.R(false, "$p 是**目录** ⇒ 本动作只删文件（目录明说拒绝）✗")
                if (raw.contains("NEPHARI_DELETED")) return DoExecutor.R(true, "已删除 $p —— ★ 这是【手机上的真文件】，删了就真没了（沙盒重解也回不来）")
                return DoExecutor.R(false, "删除未确认：$raw")
            }
        }
        return DoExecutor.R(false, "未知文件动作：$action")
    }

    /** 二进制判定：含 NUL，或非文本字节占比 > 30% ⇒ 二进制 */
    private fun looksBinary(b: ByteArray): Boolean {
        if (b.isEmpty()) return false
        if (b.any { it == 0.toByte() }) return true
        var bad = 0
        for (x in b) {
            val c = x.toInt() and 0xFF
            if (c < 0x09 || (c in 0x0E..0x1F) || c == 0x7F) bad++
        }
        return bad * 100 / b.size > 30
    }

    private fun viaAdmin(ctx: Context, action: String, kind: ActionKind, payload: String): DoExecutor.R {
        if (kind == ActionKind.OPS)
            return DoExecutor.R(false, "管理员档**没眼睛没手**（无截屏/输入 API）⇒ 这类动作不该走这档")
        if (!DoExecutor.isDeviceOwner(ctx)) return DoExecutor.R(false, "本 App 不是 DeviceOwner")
        return when (action) {
            "host.install" -> DoExecutor.install(ctx, payload)
            "host.uninstall" -> DoExecutor.uninstall(ctx, payload)
            "host.hide" -> DoExecutor.setHidden(ctx, f(payload, 0), f(payload, 1, "true").toBoolean())
            "host.grant" -> DoExecutor.setPermissionGrantState(ctx, f(payload, 0), f(payload, 1), true)
            "host.revoke" -> DoExecutor.setPermissionGrantState(ctx, f(payload, 0), f(payload, 1), false)
            "host.camera" -> DoExecutor.setCameraDisabled(ctx, f(payload, 0, "off") != "off")
            "host.keyguard" -> DoExecutor.setKeyguardDisabled(ctx, f(payload, 0, "off") != "off")
            "host.settings.put" ->
                DoExecutor.setSetting(ctx, f(payload, 0), f(payload, 1), f(payload, 2))
            "host.exec", "host.PHONE_ROOT_EXEC" ->
                DoExecutor.R(false, "通用口是**真·整机 root**（su/adb 那条），管理员档做不了（⇒ 往下滚）")
            // ★★ 乙-6（r197）：装沙盒系统包 = 要 helper 以 root 进 rootfs（管理员档没这条）
            "host.pkg.install" ->
                DoExecutor.R(false, "管理员档装不了沙盒里的系统包（要 helper 以 root 进 rootfs）⇒ 往下滚")
            else -> DoExecutor.R(false, "管理员档不认识这个动作：$action（⇒ 往下滚）")
        }
    }

    /** su（root）档：经助手 `host.exec`（uid 0，跑在 Android 上） */
    private fun viaSu(ctx: Context, action: String, kind: ActionKind, payload: String): DoExecutor.R {
        if (!PrivilegeManager.available())
            return DoExecutor.R(false, "su 通道不可用")
        // ★★ 乙-6（r197）：往沙盒 rootfs 装系统包 = **申请动作**（helper 以 root 装；有许可、有痕迹）
        if (action == "host.pkg.install") return suPkgInstall(payload)
        // ★★ 乙-4：通用口 host.exec ⇒ 走**可对账**那条路（留 时刻/命令/退出码/耗时/谁批的）
        if (action == "host.exec" || action == "host.PHONE_ROOT_EXEC")
            return runHostExec(payload, PrivTier.SU)
        val cmd = androidCmd(action, payload)
            ?: return DoExecutor.R(false, when (action) {
                // ★ r170：设备策略类 = 管理员(DeviceOwner)专属 API —— su/adb 真没这条命令，**如实说**（别拿“参数未标域”含糊过去 ✗）
                "host.camera", "host.keyguard" ->
                    "设备策略类（禁用相机 / 锁屏）是**管理员(DeviceOwner)专属 API** ⇒ su / adb 没对应命令，本档做不到（如实报，不假装成功）"
                else -> if (payload.isNotBlank() && !payload.startsWith("host:") && !payload.startsWith("confirm:"))
                    "参数未标域或本档不可执行（路径类必须 `host:<绝对路径>` ⇒ 不裸传）✗"
                else "su 档没有对应命令"
            })
        val r = PrivilegeManager.hostExec(cmd)
        return DoExecutor.R(r.ok, if (r.ok) "host.exec('$cmd') ⇒ ${(r.data ?: "").trim().take(200)}" else "host.exec 失败：${r.error}")
    }

    /**
     * adb（shell / uid 2000）档。
     * ★ 现状如实：通道只有**白名单里的两个只读能力**（cap.id / cap.pm.list_third_party）；
     *   通用执行（`AdbClient.shellV2`）在点火路径里是**短连接**、没留常驻口 ⇒ 这里如实报“未接入”，
     *   **不假装成功** ✗。
     */
    private fun viaAdb(ctx: Context, action: String, kind: ActionKind, payload: String): DoExecutor.R {
        if (!ShellBinderHub.connected) return DoExecutor.R(false, "shell 通道未接入")
        // ★★ 乙-4：通用口 host.exec ⇒ 走**可对账**那条路
        if (action == "host.exec" || action == "host.PHONE_ROOT_EXEC")
            return runHostExec(payload, PrivTier.ADB)
        val cap = when (action) {
            "host.adb.id" -> "cap.id"
            "host.adb.list" -> "cap.pm.list_third_party"
            // ★★ 乙-6（r197）：装沙盒系统包要写 App 私有 rootfs（uid2000 进不去）⇒ adb 档做不到
            "host.pkg.install" -> return DoExecutor.R(false, "adb 档（uid 2000）写不进 App 私有 rootfs ⇒ 装不了沙盒系统包（如实报）")
            // ★ r168：通用口走 adb 助手（与 su 档**同一条链**，只是助手身份不同：uid 2000 / u:r:shell:s0）
            "host.exec", "host.PHONE_ROOT_EXEC" -> "cap.shell"
            else -> null
        } ?: return DoExecutor.R(false, "adb 档通用执行**未接入**（白名单：cap.id / cap.pm.list_third_party / cap.shell）")
        val out = ShellBinderHub.call(cap, null, payload)
        return DoExecutor.R(out.contains("ok=true"), "adb($cap) ⇒ $out")
    }

    /**
     * 语义动作 → 一条 Android 命令（su / adb 那条链用）
     * ★ 宿主域**永远没有“通用 rm / 任意命令”**这种动作 ✗ —— 全语义化 ✓。
     * 唯一例外 = 那个【通用口】，名字自带警示 + **要求显式二次确认**（`confirm:` 前缀）
     * ＋状态可见（见 [hostActions] / ping / boot.log）。
     */
    private fun androidCmd(action: String, payload: String): String? = when (action) {
        "host.settings.put" -> "settings put ${f(payload, 0)} ${f(payload, 1)} ${f(payload, 2)}"
        "host.settings.get" -> "settings get ${f(payload, 0)} ${f(payload, 1)}"
        "host.app.start" -> "am start -n $payload"
        "host.app.stop" -> "am force-stop $payload"
        "host.ui.dump" -> "uiautomator dump && echo /sdcard/window_dump.xml"
        // ★★ r175：adb 自开 / 自关无障碍（**走 adb 档 / su 档**）
        //   底层 = `settings put secure enabled_accessibility_services <pkg>/<Svc>` ＋ `accessibility_enabled 1`
        //   （shell / uid2000 天然持 WRITE_SECURE_SETTINGS；写前先把已有服务**保留**，不整体覆盖 ✗）
        "host.a11y.enable" -> a11ySvcCmd(true)
        "host.a11y.disable" -> a11ySvcCmd(false)
        // ★ 路径类参数**必须标域**（`host:` 前缀）—— 参数不许跨域裸传 ✗（沙盒的 /data ≠ 手机的 /data）
        "host.install" -> hostPath(payload)?.let { "pm install -r '$it'" }
        "host.uninstall" -> "pm uninstall $payload"
        "host.hide" -> "pm ${if (f(payload, 1, "true").toBoolean()) "hide" else "unhide"} ${f(payload, 0)}"
        "host.grant" -> "pm grant ${f(payload, 0)} ${f(payload, 1)}"
        "host.revoke" -> "pm revoke ${f(payload, 0)} ${f(payload, 1)}"
        // ★ 路径类参数：空 = 用默认；非空但**没标域** ⇒ 拒（不静默用默认）✗
        "host.screencap" -> when {
            payload.isBlank() -> "screencap -p /sdcard/nephari_shot.png"
            hostPath(payload) != null -> "screencap -p " + hostPath(payload)
            else -> null
        }
        "host.input" -> "input $payload"
        "host.dumpsys" -> "dumpsys $payload"
        // ★★ 通用口 = 【真·整机 root】`host.PHONE_ROOT_EXEC`（口径 20:09：**别为了安全把 root 阉掉** ✗）
        //   开了就是**真·整机 root**（改系统 / 塞开机脚本 / 装东西 都能干）—— **不半吊子** ✗；
        //   但：默认**不开** ✓ ＋ **显式开** ✓ ＋ **状态可见** ✓ ＋ **每条有记录** ✓ ＋ **能一键收回** ✓。
        // ★ 通用口（口径：危险动作 ⇒ 默认关 + 显式开 + 可见 + 有记录 + 可收回）；
        //   `host.PHONE_ROOT_EXEC` 是旧名，一并接受。
        // ★★ 通用口 = 【真·整机 root】`host.PHONE_ROOT_EXEC`（口径 20:09：**别为了安全把 root 阀掉** ✗）
        //   开了就是**真·整机 root**（改系统 / 塞开机脚本 / 装东西 都能干）—— **不半吊子** ✗；
        //   但：默认**不开** ✓ ＋ **显式开** ✓ ＋ **状态可见** ✓ ＋ **每条有记录** ✓ ＋ **能一键收回** ✓。
        // ★★ 乙-1（2026-09-27）：许可已在【唯一判口】（run 的口 → [Perms]）里判过 ⇒ 这里不再重复查开关，
        //   否则「每次问·允许」/「记忆放行」会被这层错杀。不能到这里的调用 = 判口已经拒了。
        // ★ 通用口（口径：危险动作 ⇒ 默认关 + 显式开 + 可见 + 有记录 + 可收回）；
        //   `host.PHONE_ROOT_EXEC` 是旧名，一并接受。
        "host.exec", "host.PHONE_ROOT_EXEC" -> payload.trim().ifBlank { null }
        // 设备策略类 = DO 专属 API（su 没命令；实测 dpm/cmd device_policy 都没有这类）
        "host.camera", "host.keyguard" -> null
        else -> null
    }

    /**
     * ★★ r175：一条命令把本 App 的无障碍服务加进 / 摘出系统启用列表。
     *   · 开：`cur` 里没有本服务 ⇒ 追加（**保留其它无障碍服务** ✗ 不整体覆盖）；再置 `accessibility_enabled 1`
     *   · 关：把本服务从 `cur` 里删掉
     *   · 最后回显两个键的当前值（供 App 侧核对）
     */
    private fun a11ySvcCmd(on: Boolean): String {
        val svc = "top.nephari/top.nephari.a11y.NephariA11yService"
        return if (on) buildString {
            append("svc=").append(svc).append("; ")
            append("cur=\$(settings get secure enabled_accessibility_services 2>/dev/null); ")
            append("[ \"\$cur\" = \"null\" ] && cur=\"\"; ")
            append("case \":\$cur:\" in *\":\$svc:\"*) : ;; *) cur=\"\${cur:+\$cur:}\$svc\" ;; esac; ")
            append("settings put secure enabled_accessibility_services \"\$cur\"; ")
            append("settings put secure accessibility_enabled 1; ")
            append("echo NEPHARI_A11Y_SVC=\$(settings get secure enabled_accessibility_services); ")
            append("echo NEPHARI_A11Y_ON=\$(settings get secure accessibility_enabled)")
        } else buildString {
            append("svc=").append(svc).append("; ")
            append("cur=\$(settings get secure enabled_accessibility_services 2>/dev/null); ")
            append("[ \"\$cur\" = \"null\" ] && cur=\"\"; ")
            append("new=\$(echo \":\$cur:\" | sed \"s|:\$svc:||; s|^:||; s|:\$||\"); ")
            append("settings put secure enabled_accessibility_services \"\$new\"; ")
            append("echo NEPHARI_A11Y_SVC=\$(settings get secure enabled_accessibility_services)")
        }
    }

    /** ★ 路径类参数必须标域（`host:<绝对路径>`）；没标 ⇒ 拒（不裸传）✗ */
    private fun hostPath(payload: String): String? =
        payload.trim().takeIf { it.startsWith(HOST_TAG) }?.removePrefix(HOST_TAG)?.trim()?.ifBlank { null }

    private const val HOST_TAG = "host:"

    /**
     * ★★ 乙-1（2026-09-27）：许可模型已抽到 [Perms]（三层 ＋ 记忆表）；本处保留旧入口只为**兼容**：
     *   · 旧 `DANGEROUS_ACTIONS` / [permissionGate] 已删（判口统一走 [Perms.gate]，在 [run] 的口）
     *   · 旧 `Prefs.dangerGranted` 现在**派生自** [Perms]（见 Prefs）⇒ 老的开关/UI 行为不变
     */

    /** ★ 通用口开关（默认关）；状态与调用次数要**可见** ✓（★ 派生自 [Perms]，不再单独存储） */
    fun phoneRootEnabled(): Boolean = Perms.effective(PermSlot.SYS_EXEC) == PermState.AUTO
    fun phoneRootLine(): String {
        val st = Perms.effective(PermSlot.SYS_EXEC)
        return "通用口 host.exec = **" + st.label + "**（" + Perms.sourceOf(PermSlot.SYS_EXEC) + "" +
            if (st == PermState.AUTO) "；真·整机 root；已调用 ${phoneRootCalls} 次）"
            else "；具名动作覆盖不到时请设「自动」或本次答「允许」）"
    }
    @Volatile var phoneRootCalls: Int = 0
        private set
    fun bumpPhoneRootCalls() { phoneRootCalls++ }

    private fun f(payload: String, i: Int, def: String = ""): String =
        payload.split('|').getOrNull(i)?.takeIf { it.isNotBlank() } ?: def

    // ==================== ★★ 乙-4 · 通用口 host.exec 的「可对账」执行 ====================
    //  口径（本棒 ②）：它是许可表里的 `host_exec`（**默认禁止**）；授权后按用户设的（自动 / 每次问）走。
    //  ★ 跑完**必须可对账**：留一条可读记录 = 时刻 / 命令 / 退出码 / 耗时 / 谁批的。
    //  ★★ host.exec **永不进沙盒**：只有宿主动作链（su / adb 档）能走到这里；
    //     沙盒只能发语义化动作（host.* 那几条）—— 与 `sandbox_exec` 物理分家（见 ToolRegistry 跨域闸）。

    private const val EXEC_AUDIT = "host-exec-audit.jsonl"
    private const val EXEC_AUDIT_KEEP = 100

    private val RC_RE = Regex("__NEPHARI_RC=(-?\\d+)")

    /** 把命令包一层，跑完回显它自己的退出码（✗ 不改命令语义；只在末尾追加两行） */
    private fun wrapWithRc(cmd: String): String =
        cmd + "\n__nephari_rc=\$?; echo \"__NEPHARI_RC=\$__nephari_rc\""

    /** 从输出里剥出退出码标记（返回 rc + 去掉标记后的正文） */
    private fun stripRc(raw: String): Pair<Int?, String> {
        val rc = RC_RE.find(raw)?.groupValues?.get(1)?.toIntOrNull()
        val clean = raw.lines().filterNot { it.trim().startsWith("__NEPHARI_RC=") }
            .joinToString("\n").trim()
        return rc to clean
    }

    /** 一条 host.exec 对账记录（时刻 / 命令 / 退出码 / 耗时 / 谁批的） */
    data class ExecAudit(
        val at: Long, val cmd: String, val rc: Int, val ms: Long,
        val who: String, val by: String, val tier: String, val ok: Boolean,
    ) {
        fun oneLine(): String =
            "[" + SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(Date(at)) + "] " +
                "host.exec：「" + cmd.replace("\n", " ⏎ ") + "」｜退出码=" + (if (rc >= 0) rc.toString() else "?") +
                " · 耗时=" + ms + "ms · 谁批的=" + who + " · 档=" + tier + " · " + (if (ok) "成功" else "失败")
    }

    private fun readExecAudits(): List<ExecAudit> {
        val ctx = appCtx ?: return emptyList()
        val f = File(ctx.filesDir, EXEC_AUDIT)
        if (!f.exists()) return emptyList()
        return runCatching {
            f.readLines().mapNotNull { ln ->
                runCatching {
                    val o = JSONObject(ln)
                    ExecAudit(o.optLong("at"), o.optString("cmd"), o.optInt("rc", -1),
                        o.optLong("ms"), o.optString("who"), o.optString("by"),
                        o.optString("tier"), o.optBoolean("ok"))
                }.getOrNull()
            }
        }.getOrDefault(emptyList())
    }

    /** 最近 n 条（新在前） */
    fun execAudits(n: Int = 20): List<ExecAudit> = readExecAudits().takeLast(n).reversed()

    /** 给界面/钩子的可读对账文本（最近 n 条，新在前） */
    fun execAuditText(n: Int = 20): String {
        val list = execAudits(n)
        if (list.isEmpty()) return "(还没有 host.exec 记录)"
        return list.joinToString("\n") { it.oneLine() }
    }

    fun clearExecAudit() { appCtx?.let { runCatching { File(it.filesDir, EXEC_AUDIT).delete() } } }

    private fun appendExecAudit(a: ExecAudit) {
        val ctx = appCtx ?: return
        runCatching {
            val f = File(ctx.filesDir, EXEC_AUDIT)
            f.appendText(JSONObject().apply {
                put("at", a.at); put("cmd", a.cmd); put("rc", a.rc); put("ms", a.ms)
                put("who", a.who); put("by", a.by); put("tier", a.tier); put("ok", a.ok)
            }.toString() + "\n")
            val lines = f.readLines()
            if (lines.size > EXEC_AUDIT_KEEP)
                f.writeText(lines.takeLast(EXEC_AUDIT_KEEP).joinToString("\n") + "\n")
        }
    }

    /**
     * 通用口（真·整机 root）—— **可对账**地跑一条命令。
     *  ★ 许可闸已在 [run] 的口判过（未授权到不了这里）；这里只管「跑 + 记账」。
     */
    private fun runHostExec(payload: String, tier: PrivTier): DoExecutor.R {
        if (payload.isBlank()) return DoExecutor.R(false, "空命令")
        // ★★ 2026-10-17：受限 root 的宿主侧闸门（防砖）—— 不受限档会直接放行
        RootGuard.check(payload)?.let { return DoExecutor.R(false, it) }
        val (avail, why) = when (tier) {
            PrivTier.SU -> PrivilegeManager.available() to "su 通道不可用"
            PrivTier.ADB -> ShellBinderHub.connected to "shell 通道未接入"
            else -> false to "该档做不了通用口"
        }
        if (!avail) return DoExecutor.R(false, why)
        bumpPhoneRootCalls()   // 计数（状态可见）
        val wrapped = wrapWithRc(payload)
        val t0 = System.currentTimeMillis()
        val raw: String
        val transportOk: Boolean
        when (tier) {
            PrivTier.SU -> {
                val r = PrivilegeManager.hostExec(wrapped)
                transportOk = r.ok
                raw = (r.data ?: "") + (if (!r.ok) "host.exec failed: " + (r.error ?: "") else "")
            }
            PrivTier.ADB -> {
                val out = ShellBinderHub.call("cap.shell", null, wrapped)
                transportOk = out.contains("ok=true")
                raw = out.substringAfter("data=", "").trim().ifBlank { out }
            }
            else -> return DoExecutor.R(false, "该档做不了通用口：$tier")
        }
        val ms = System.currentTimeMillis() - t0
        val (rc, clean) = stripRc(raw)
        val who = (byHold.get() ?: "?") + "（" + (apprHold.get() ?: "?") + "）"
        appendExecAudit(ExecAudit(System.currentTimeMillis(), payload, rc ?: -1, ms, who,
            byHold.get() ?: "?", tier.short, transportOk))
        val head = "★ 刚跑了一条 host.exec：「" + payload.replace("\n", " ⏎ ") + "」\n" +
            "  档=" + tier.short + " · 退出码=" + (rc ?: "?") + " · 耗时=" + ms + "ms · 谁批的=" + who
        val tail = if (clean.isBlank()) "(无输出)" else clean.take(4000)
        return DoExecutor.R(transportOk, head + "\n--- 输出 ---\n" + tail)
    }

    // ---------------- 日志（一行） ----------------

    private fun emit(trace: String): String {
        Log.i(TAG, trace)
        runCatching {
            val ctx = appCtx ?: return@runCatching
            val ts = SimpleDateFormat("MM-dd HH:mm:ss", Locale.ROOT).format(Date())
            File(ctx.filesDir, LOG_FILE).appendText("$ts $trace\n")
        }
        return trace
    }

    @Volatile private var appCtx: Context? = null
    fun init(ctx: Context) {
        appCtx = ctx.applicationContext
        Perms.init(ctx)   // ★★ 乙-1：许可模型（三层 ＋ 记忆表）的存储就绪
    }

    /** 读最近 N 行路由日志（验收要“贴日志”） */
    fun tail(n: Int = 40): String {
        val ctx = appCtx ?: return "(未初始化)"
        val f = File(ctx.filesDir, LOG_FILE)
        if (!f.exists()) return "(暂无路由日志)"
        return f.readLines().takeLast(n).joinToString("\n")
    }

    /** 清空路由日志（验收前清一次，看到的就都是本轮的） */
    fun clearLog() { appCtx?.let { runCatching { File(it.filesDir, LOG_FILE).delete() } } }

    // ---------------- 沙盒可见的语义化动作清单 ----------------

    /**
     * ★ 沙盒能发的**语义化动作**（`host.*`）—— 沙盒**永远不能** `run_shell`（规格 §1.2）。
     * 键 = 动作名，值 = 参数格式（`|` 分隔）。
     */
    val hostActions: Map<String, String> = linkedMapOf(
        "host.settings.put" to "ns|key|value（管理类：管理员仅白名单键 → su → adb）",
        "host.settings.get" to "ns|key（操作类：su → adb）",
        "host.app.start" to "pkg/act（操作类：su → adb）",
        "host.app.stop" to "pkg（操作类：su → adb）",
        "host.ui.dump" to "无参（操作类：su → adb）",
        "host.install" to "host:<apkPath>（管理类：管理员 → su → adb）★ 路径必须标域",
        "host.uninstall" to "pkg（管理类）",
        "host.hide" to "pkg|true|false（管理类）",
        "host.grant" to "pkg|perm（管理类）",
        "host.revoke" to "pkg|perm（管理类）",
        "host.camera" to "on|off（管理类 · DO 专属）",
        "host.keyguard" to "on|off（管理类 · DO 专属）",
        "host.screencap" to "host:<outPath>（操作类：su → adb；★ 管理员做不到）",
        "host.input" to "input 参数（操作类）",
        "host.dumpsys" to "dumpsys 参数（操作类）",
        // ★★ r172：文件进出口三件套（读 / 写 / 删）—— 与 delete_file **口径统一**
        //   哪档能做（照 caps 表）：su ✓ ／ adb ✓（普通文件）／ 管理员 ✗（没文件 API）／ app ✗
        //   ★ 读【受保护目录】（如 /data/misc/adb）**只有 su** ✓
        "host.fs.read" to "host:<绝对路径>（操作类：su → adb；★ 读【受保护目录】只有 su；限制 64 KiB、二进制只给摘要；★ 危险动作⇒默认关）",
        "host.fs.write" to "host:<绝对路径>\\n<内容>（操作类：su → adb；★ 管理员/app 做不到；单次 ≤32 KiB；★ 危险动作⇒默认关）",
        "host.fs.delete" to "host:<绝对路径>（操作类：su → adb；★ 只删文件，目录明拒；★ 危险动作⇒默认关）",
        // ★★ r175：`ui.*` 动作域（眼睛和手）—— 链 = **无障碍 → su → adb → 如实说没权限**
        //   ★ 乙-4：许可 = 许可表里的 `ui_actions`（★ 默认**每次问**：碰屏幕＝碰隐私 ⇒ 保守但能用）
        "ui.dump" to "无参（ui 域：**无障碍 → su → adb**；读当前窗口节点树；★ 许可默认【每次问】）",
        "ui.click" to "选择器 JSON：{text|contains|id|desc|xy:[x,y]}（ui 域：无障碍 → su → adb；★ 许可默认【每次问】）",
        "ui.setText" to "{<选择器>, value:\"要输入的文字\"}（ui 域：无障碍 → su → adb；★ 中文只有无障碍做得到；★ 许可默认【每次问】）",
        "ui.gesture" to "{op:tap|long|swipe, x,y | x1,y1,x2,y2, ms}（ui 域：无障碍 → su → adb；★ 许可默认【每次问】）",
        "ui.scroll" to "{dir:forward|backward, 可选<选择器>}（ui 域：无障碍 → su → adb；★ 许可默认【每次问】）",
        "host.a11y.enable" to "无参（★ 无障碍**档**的开关动作：settings put secure enabled_accessibility_services ＋ accessibility_enabled 1；走 su → adb；由「无障碍执行器」那块管，不是许可条目）",
        "host.a11y.disable" to "无参（把本 App 无障碍从启用列表里摘掉；走 su → adb；属无障碍**档**的开关动作）",
        "host.exec" to "★【通用口 · 真·整机 root】payload = 一条命令；**默认【禁止】**（未授权一律如实拒）；开启后按用户设的（自动 / 每次问）走；★ 跑完**可对账**（时刻/命令/退出码/耗时/谁批的；旧名 host.PHONE_ROOT_EXEC）",
    )
}
