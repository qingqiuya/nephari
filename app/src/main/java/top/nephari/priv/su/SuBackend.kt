package top.nephari.priv.su

import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.priv.PrivilegeProtocol
import java.io.File

/**
 * ★★ 2026-11-27（su-inside-poc）：特权通道的**唯一后端** —— 进程内直接 `su`。
 *
 * 以前这层是自研 root helper（`helper/src/top/nephari/HelperMain.java`，2512 行，常驻
 * app_process + LocalSocket + token + HMAC 验签）。现在整个删掉：App 自己 `su -c`，
 * 沙盒 = `busybox unshare -m` + bind + chroot 的长命 shell。
 *
 * 白名单能力（**语义逐条对齐 HelperMain.dispatch 的对应 case 分支**，行为不变）：
 *   ping / id / info / align / version / cap.disk / cap.shell / cap.id /
 *   cap.pm.list_third_party / cap.pkg_count / cap.top / cap.chroot / cap.sandbox /
 *   host.exec / host.pkg.install / sandbox.tier / module
 *   · `align`（helper 自身热重启）在 su 后端下没有意义（没有常驻进程要对齐）⇒ 直接 ok("no-helper")
 *   · `exec(cmd, timeoutMs, extraBinds)` 走 [SandboxShell]，失败**绝不退回宿主**（沿用旧 helper 的硬口径）
 *
 * ★ 权限面（与 helper 侧对齐）：
 *   · 宿主面（host.exec / cap.*）：App 进程 `su -c` ⇒ uid 0，跑在 Android 上
 *   · 沙盒面：uid 0、独立 mount ns、/proc 自挂、/dev 自造；受限档用 rootfs 自带的 setpriv 摘能力
 *   · 沙盒网络：`Prefs.sandboxNetOn == false` ⇒ 起会话时加 `unshare -n`
 *   · 档位：`sandbox.tier` 写在 `<filesDir>/.su-sandbox-tier`，切换后**下一次会话**生效
 */
object SuBackend {
    const val TAG = "NephosSuback"
    const val VERSION = "nephari-su/1.0 (in-process su · no-helper)"

    /** 沿用旧 helper：单路输出上限 32KB */
    private const val EXEC_OUT_MAX = 32 * 1024
    private const val EXEC_MAX_TMO_MS = 600_000L
    private const val EXEC_DEFAULT_TMO_MS = 30_000L

    /** 沿用旧 helper.TIER_GUARD / TIER_TRUE（受限 root 默认 / 不受限 root 显式开） */
    const val TIER_GUARD = 0
    const val TIER_TRUE = 1

    private val lock = Any()
    private var filesDir: String = ""
    private var rootfs: String = ""
    private var hostShell: LineShell? = null
    private var sandbox: SandboxShell? = null
    private var sandboxKey: String = ""
    @Volatile private var tier: Int = TIER_GUARD
    @Volatile private var cleaned = false
    @Volatile var lastError: String = ""

    // ------------------------------------------------------------------
    // 初始化 / 探活
    // ------------------------------------------------------------------

    /** App 启动时调一次（幂等）：记路径、读档位、清老 helper 残渣 */
    fun init(filesDirPath: String) {
        synchronized(lock) {
            if (filesDir == filesDirPath && rootfs.isNotEmpty()) return
            filesDir = filesDirPath
            rootfs = File(filesDirPath, "rootfs").absolutePath
            tier = readTier()
            if (!cleaned) { cleaned = true; cleanupLegacy() }
        }
    }

    /** su 通道可用？（KernelSU/Magisk 授权 + 拿到的确实是 uid=0）—— 同步、有缓存 */
    fun available(): Boolean = SuShell.suAvailable()

    fun busybox(): String? = SuShell.busybox()

    fun rootfsDir(): String = rootfs

    /** 沙盒就绪：rootfs 在 + busybox 在 + su 可用 */
    fun sandboxReady(): Boolean =
        available() && rootfs.isNotEmpty() && File(rootfs).isDirectory && busybox() != null

    /**
     * ★ 幂等清理：老 helper 时代的残渣（只删自己的东西）
     *   · files/nephari-helper.dex       （自研 helper 的 dex）
     *   · files/helper-inst/             （helper 实例目录）
     *   · /data/adb/nephos（整个目录）   （旧落点；需要 root ⇒ 走 su）
     *   ★ 绝不碰 files/nephari-shell.dex —— 那是 adb 档的 shell 侧服务，还在用。
     */
    fun cleanupLegacy() {
        val removed = StringBuilder()
        runCatching {
            val dex = File(filesDir, "nephari-helper.dex")
            if (dex.exists()) { dex.delete(); removed.append("nephari-helper.dex ") }
            val inst = File(filesDir, "helper-inst")
            if (inst.exists()) { inst.deleteRecursively(); removed.append("helper-inst/ ") }
            val sock = File(filesDir, PrivilegeProtocol.SOCK_NAME)
            if (sock.exists()) { sock.delete(); removed.append("nephari.sock ") }
            val tok = File(filesDir, PrivilegeProtocol.TOKEN_NAME)
            if (tok.exists()) { tok.delete(); removed.append(".nephari_token ") }
        }
        // 旧落点 /data/adb/nephos：App 自己读不到（700 root）⇒ 让 root 通道删
        if (available()) runCatching {
            val r = SuShell.oneShot("[ -e /data/adb/nephos ] && rm -rf /data/adb/nephos && echo RM", 15_000)
            if (r.output.contains("RM")) removed.append("/data/adb/nephos ")
        }
        if (removed.isNotEmpty()) Log.i(TAG, "老 helper 残渣已清：$removed")
    }

    // ------------------------------------------------------------------
    // 档位（sandbox.tier）
    // ------------------------------------------------------------------

    private fun tierFile() = File(filesDir, ".su-sandbox-tier")

    private fun readTier(): Int = runCatching {
        val v = tierFile().readText().trim()
        if (v == "true" || v == "1") TIER_TRUE else TIER_GUARD
    }.getOrDefault(TIER_GUARD)

    fun tierName(): String =
        if (tier == TIER_TRUE) "true-root(不受限)" else "guard-root(受限：不碰分区/砖)"

    /** 沿用旧 helper.sandboxTierCmd */
    private fun sandboxTierCmd(arg: String?): PrivilegeProtocol.Response {
        val a = arg?.trim() ?: ""
        if (a.isEmpty() || a == "get") {
            val persisted = runCatching { tierFile().readText().trim() }.getOrDefault("")
            return PrivilegeProtocol.Response.ok(
                "tier=" + tierName() + " code=" + tier +
                    " persisted=" + (persisted.ifBlank { "(none→box)" }) +
                    " | 切法: sandbox.tier box | sandbox.tier true"
            )
        }
        if (a == "guard" || a == "box" || a == "0") {
            tier = TIER_GUARD
            runCatching { tierFile().writeText("guard") }
            Log.i(TAG, "档位 → GUARD（受限 root：uid0 · 有网 · 摘掉 sys_admin/mknod/sys_ptrace 等 6 项）")
            return PrivilegeProtocol.Response.ok("tier=guard（受限 root）已持久化；下一次 exec 生效")
        }
        if (a == "true" || a == "1" || a == "true-root") {
            tier = TIER_TRUE
            runCatching { tierFile().writeText("true") }
            Log.i(TAG, "!!! 档位 → TRUE（真 root · 不设防）!!!")
            return PrivilegeProtocol.Response.ok(
                "tier=true (1) 已持久化 —— ⚠️ 不设防档；下一次 exec 生效。关回去: sandbox.tier box"
            )
        }
        return PrivilegeProtocol.Response.fail("用法：sandbox.tier [get|box|true]")
    }

    // ------------------------------------------------------------------
    // 宿主 root 通道
    // ------------------------------------------------------------------

    /** 长命宿主 root shell（拿不到就退回每条 `su -c`） */
    private fun host(): LineShell? {
        synchronized(lock) {
            val cur = hostShell
            if (cur != null && !cur.dead) return cur
            runCatching { cur?.close() }
            val sh = LineShell(SuShell.suArgv(), "host")
            return if (sh.start()) { hostShell = sh; sh } else { lastError = sh.deadReason; null }
        }
    }

    /** 宿主面跑一条命令（长命会话优先；失败退回 oneShot） */
    fun hostRun(cmd: String, timeoutMs: Long = 30_000): SuShell.Result {
        val sh = host()
        if (sh != null) {
            val r = sh.exec(cmd, timeoutMs)
            if (!r.timeout && r.error.isEmpty()) return r
            if (!r.timeout) {   // 会话死了 ⇒ 重来一次 oneShot
                return SuShell.oneShot(cmd, timeoutMs)
            }
            return r
        }
        return SuShell.oneShot(cmd, timeoutMs)
    }

    /** 宿主面输出（沿用旧 helper.hostExecTimeout：超时杀 + 回显说明） */
    private fun hostExecTimeout(cmd: String, ms: Int): String {
        val r = SuShell.oneShot(cmd, ms.toLong())
        return if (r.timeout) r.output + "\n[超时 ${ms}ms，已杀]" else r.output
    }

    // ------------------------------------------------------------------
    // 能力分派（语义 = HelperMain.dispatch 的各 case）
    // ------------------------------------------------------------------

    fun call(cmd: String, arg: String = "", timeoutMs: Long = 15_000L): PrivilegeProtocol.Response {
        if (!available()) return PrivilegeProtocol.Response.fail(
            "su 通道不可用：拿不到 uid=0（KernelSU/Magisk 未放行本 App，或无 root）"
        )
        return try {
            when (cmd) {
                "ping" -> PrivilegeProtocol.Response.ok(
                    "pong $VERSION ops=open dex=(in-apk) rf=" + dirIdentity(rootfs)
                )
                "id" -> {
                    val r = hostRun("id; echo ---; cat /proc/self/attr/current 2>/dev/null", timeoutMs)
                    PrivilegeProtocol.Response.ok(
                        r.output.trim().replace("\n", " ").ifBlank { "uid=0 (root 会话)" }
                    )
                }
                "cap.id" -> {
                    val r = hostRun("id", timeoutMs)
                    PrivilegeProtocol.Response.ok(r.output.trim().replace("\n", " "))
                }
                "info", "cap.info" -> PrivilegeProtocol.Response.ok(
                    "version=$VERSION uid=" + android.os.Process.myUid() +
                        " su=" + (SuShell.suArgv().firstOrNull() ?: "?") +
                        " busybox=" + (busybox() ?: "none") +
                        " rf=" + dirIdentity(rootfs) + " tier=" + tierName()
                )
                "version" -> PrivilegeProtocol.Response.ok(
                    VERSION + " pid=" + android.os.Process.myPid() + " ops=open rf=" + dirIdentity(rootfs)
                )
                // ★ su 后端没有常驻进程要对齐 ⇒ 直接 ok（TierRouter / TestReceiver 的调用方不会崩）
                "align" -> PrivilegeProtocol.Response.ok("no-helper")
                "cap.disk" -> PrivilegeProtocol.Response.ok(hostExecTimeout("df -h | head -25", 15_000).trim())
                "cap.net_diag" -> PrivilegeProtocol.Response.ok(
                    hostExecTimeout("ip addr show | head -40; echo ---; ip route | head -20", 15_000).trim()
                )
                "cap.pkg_count" -> PrivilegeProtocol.Response.ok(
                    hostExecTimeout("pm list packages 2>/dev/null | wc -l", 15_000).trim()
                )
                "cap.pm.list_third_party" -> PrivilegeProtocol.Response.ok(
                    hostExecTimeout("pm list packages -3 2>/dev/null", 30_000).trim()
                )
                "cap.top" -> PrivilegeProtocol.Response.ok(
                    hostExecTimeout("top -n 1 -b 2>/dev/null | head -20", 15_000).trim()
                )
                // 通用执行（宿主 uid 0）；HelperMain 里没这条，语义照 adb 档的 cap.shell
                "cap.shell" -> PrivilegeProtocol.Response.ok(hostExecTimeout(arg, timeoutMs.toInt()))
                "host.exec" -> PrivilegeProtocol.Response.ok(hostExecTimeout(arg, 30_000))
                "host.pkg.install" -> hostPkgInstall(arg)
                "cap.chroot" -> PrivilegeProtocol.Response.ok(chrootStatus())
                "cap.sandbox" -> PrivilegeProtocol.Response.ok(sandboxReport())
                "sandbox.tier" -> sandboxTierCmd(arg)
                "module" -> module(arg)
                "admin.selftest" -> PrivilegeProtocol.Response.ok(
                    "admin-ok uid=" + android.os.Process.myUid() + " su=" + available()
                )
                // ★ 闸②③自测（ShellAnchorProvider 只用 adb 档，这里给个诚实答复）
                "cap.evil" -> PrivilegeProtocol.Response.fail("cap not allowed: cap.evil")
                else -> PrivilegeProtocol.Response.fail("unknown cap: $cmd")
            }
        } catch (e: Throwable) {
            PrivilegeProtocol.Response.fail("su 后端异常：" + e.javaClass.simpleName + ": " + e.message)
        }
    }

    /** 沿用旧 helper.module：`module {list|run <name> [args]|info <name>}`（名字白名单） */
    private fun module(arg: String): PrivilegeProtocol.Response {
        val parts = arg.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        if (parts.isEmpty()) return PrivilegeProtocol.Response.fail("usage: module {list|run <name> [args]|info <name>}")
        val base = File(filesDir, "helper-modules")   // 老 helper 的 modules 也随它一起没了
        when (parts[0]) {
            "list" -> {
                val ls = base.list()?.sorted().orEmpty()
                return PrivilegeProtocol.Response.ok(if (ls.isEmpty()) "(no modules)" else ls.joinToString("\n"))
            }
            "info" -> {
                if (parts.size < 2) return PrivilegeProtocol.Response.fail("usage: module info <name>")
                val f = File(base, parts[1] + "/module.prop")
                return if (f.exists()) PrivilegeProtocol.Response.ok(f.readText().trim())
                else PrivilegeProtocol.Response.fail("no module.prop for ${parts[1]}")
            }
            "run" -> {
                if (parts.size < 2) return PrivilegeProtocol.Response.fail("usage: module run <name> [args]")
                if (!Regex("^[A-Za-z0-9._-]{1,64}$").matches(parts[1]))
                    return PrivilegeProtocol.Response.fail("invalid module name")
                val sh = File(base, parts[1] + "/main.sh")
                if (!sh.exists()) return PrivilegeProtocol.Response.fail("module not found: ${parts[1]}")
                val cmd = (listOf("/system/bin/sh", sh.absolutePath) + parts.drop(2).take(10))
                    .joinToString(" ") { sq(it) }
                val r = hostRun(cmd, 30_000)
                return PrivilegeProtocol.Response.ok(r.output.trim())
            }
        }
        return PrivilegeProtocol.Response.fail("usage: module {list|run <name> [args]|info <name>}")
    }

    /**
     * ★ 沿用旧 helper.hostPkgInstall：**往沙盒 rootfs 装一个系统包**（申请动作）
     *   · 包名白名单字符（防注入）；非交互安装；超时 300s
     *   · `-o APT::Sandbox::User=root`：apt 降权到 _apt 后 Android 按 UID 控网 ⇒ 解析不了域名
     *   · 诚实：装上（`install ok installed`）才 ok
     */
    private fun hostPkgInstall(arg: String): PrivilegeProtocol.Response {
        val pkg = arg.trim()
        if (!Regex("^[A-Za-z0-9][A-Za-z0-9+._-]{0,63}$").matches(pkg))
            return PrivilegeProtocol.Response.fail("包名不合法（只允许字母数字 . + _ -）：$pkg")
        if (!sandboxReady())
            return PrivilegeProtocol.Response.fail("沙盒不可用：rootfs/busybox/su 未就绪（装包必须落到 rootfs）⇒ 拒绝")
        val apt = "apt-get -o APT::Sandbox::User=root"
        val inner = "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin; " +
            "export HOME=/root DEBIAN_FRONTEND=noninteractive TERM=dumb; " +
            "[ -f /etc/resolv.conf ] || echo \"nameserver 223.5.5.5\" > /etc/resolv.conf; " +
            "$apt update >>/tmp/nephari-pkg.log 2>&1; " +
            "$apt install -y --no-install-recommends $pkg 2>&1 | tail -30; " +
            "echo NEPHARI_DPKG=; dpkg-query -W -f=\"\\\${Status}\" $pkg 2>/dev/null; echo; " +
            "echo NEPHARI_WHICH=; command -v $pkg 2>/dev/null || echo \"(no bin)\""
        val t0 = System.currentTimeMillis()
        val r = exec(inner, 300_000L)
        val out = (r.out + (if (r.err.isNotBlank()) "\n" + r.err else "")).trim()
        val installed = out.contains("install ok installed")
        Log.i(TAG, "host.pkg.install $pkg ⇒ installed=$installed (${System.currentTimeMillis() - t0}ms)")
        return if (installed) PrivilegeProtocol.Response.ok(out)
        else PrivilegeProtocol.Response.fail("装包失败（未装上）：\n$out")
    }

    private fun dirIdentity(path: String): String = runCatching {
        val f = File(path)
        "${f.hashCode()}:${f.length()}"
    }.getOrDefault("0:0")

    /** 沿用旧 helper.chrootStatus 的字段（如实报我们能看出来的） */
    private fun chrootStatus(): String = buildString {
        val sb = sandbox
        val ok = rootfs.isNotEmpty() && File(rootfs).isDirectory
        append("chroot=").append(if (ok) "ok" else "degraded")
        append(" rf=").append(rootfs)
        append(" sandboxUid=0")
        append(" tier=").append(tierName())
        append(" devc=").append(if (ok) "minimal" else "none")
        append(" procmode=").append("hidepid(自挂)")
        append(" sdcard=不挂(碰不到)")
        append(" mode=chroot")
        append(" ns=").append(if (sb != null && sb.alive) "private" else "idle")
        append(" prop=private")
        append(" note=").append(if (ok) "进程内 chroot（unshare -m · 无 helper）" else "rootfs 未就绪")
        if (lastError.isNotBlank()) append(" lastErr=").append(lastError.take(120))
    }

    /** 沙盒自证清单（沿用旧 helper.sandboxReport 的字段骨架，只报真跑出来的） */
    private fun sandboxReport(): String = buildString {
        append("chroot=").append(if (sandboxReady()) "ok" else "degraded")
        append(" rf=").append(rootfs).append('\n')
        append("appUid=").append(android.os.Process.myUid())
        append(" appGid=").append(android.system.Os.getgid())
        append(" sandboxUid=0 tier=").append(tierName()).append('\n')
        val r = exec("id; echo ---; cat /proc/self/attr/current 2>/dev/null; echo ---; " +
            "awk '{print \$2}' /proc/mounts | tr '\\n' ','; echo; ls /dev | tr '\\n' ' '", 20_000)
        append(oneLine(r.out.ifBlank { r.err }))
    }

    private fun oneLine(s: String): String {
        var t = s.replace('\n', ' ').replace("\r", "").trim()
        while (t.contains("  ")) t = t.replace("  ", " ")
        return if (t.length > 400) t.substring(0, 400) + "…" else t
    }

    // ------------------------------------------------------------------
    // 沙盒 exec（唯一入口）
    // ------------------------------------------------------------------

    /**
     * 在沙盒里跑命令。
     *  @param extraBinds 文件进出口（工作区可写目录）—— 每条在 **chroot 建立前** 挂进 rootfs
     *  ★ 失败**绝不退回宿主**（沿用旧 helper 的硬口径：宁可报「沙盒不可用」）
     */
    fun exec(
        cmd: String,
        timeoutMs: Long = EXEC_DEFAULT_TMO_MS,
        extraBinds: List<top.nephari.data.WsBind> = emptyList(),
    ): PrivilegeProtocol.ExecResult {
        if (!available()) return PrivilegeProtocol.ExecResult(
            -1, "", "su 通道不可用：拿不到 uid=0（KernelSU/Magisk 未放行本 App，或无 root）", false, false
        )
        if (rootfs.isEmpty()) return PrivilegeProtocol.ExecResult(-1, "", "su 后端未初始化", false, false)
        if (!File(rootfs).isDirectory)
            return PrivilegeProtocol.ExecResult(-1, "", "沙盒不可用：rootfs 缺失（$rootfs）", false, false)
        val bb = busybox() ?: return PrivilegeProtocol.ExecResult(
            -1, "", "沙盒不可用：没找到 busybox（unshare 必须 busybox，toybox 切不断 mount 传播）", false, false
        )
        val binds = buildBinds(extraBinds)
        val netOff = runCatching { !top.nephari.Prefs.sandboxNetOn }.getOrDefault(false)
        val key = rootfs + "|" + tier + "|" + netOff + "|" +
            binds.joinToString(",") { it.host + ">" + it.guest + (if (it.ro) "ro" else "rw") }
        val tmo = timeoutMs.coerceIn(100L, EXEC_MAX_TMO_MS)

        val sh = synchronized(lock) {
            val cur = sandbox
            if (cur != null && key == sandboxKey && cur.alive) return@synchronized cur
            if (cur != null) { runCatching { cur.teardown() }; sandbox = null; sandboxKey = "" }
            val s = SandboxShell(
                rootfs = rootfs, filesDir = filesDir, binds = binds,
                guard = tier == TIER_GUARD, netOff = netOff, tagName = "sbx",
                scriptName = "su-sbx-start.sh",
            )
            if (!s.setup(bb)) {
                lastError = s.deadReason
                runCatching { s.teardown() }
                return PrivilegeProtocol.ExecResult(-1, "", "沙盒不可用：起不来（${s.deadReason}）", false, false)
            }
            sandbox = s; sandboxKey = key; s
        }

        // 沿用旧 helper.execOp 的 inner：显式 PATH/HOME/umask + cd（默认 /root，不存在退 /）
        val inner = "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin; " +
            "export HOME=/root; umask 0002; cd /root 2>/dev/null || cd /; " + cmd
        val r = sh.exec(inner, tmo)
        var out = r.output
        var truncated = false
        if (out.length > EXEC_OUT_MAX) { out = out.take(EXEC_OUT_MAX); truncated = true }
        // 会话死了 ⇒ 下次重建
        if (sh.alive.not()) synchronized(lock) { if (sandbox === sh) { sandbox = null; sandboxKey = "" } }
        val err = if (r.error.isNotEmpty()) r.error else ""
        val code = if (r.timeout) 124 else r.exitCode
        return PrivilegeProtocol.ExecResult(code, out, err, truncated, r.timeout)
    }

    /** 清单：Prefs.planJson()（设置页那批只读目录）＋ extraBinds（工作区可写） */
    private fun buildBinds(extraBinds: List<top.nephari.data.WsBind>): List<SandboxShell.MountBind> {
        val out = ArrayList<SandboxShell.MountBind>()
        // ① 设置页清单
        runCatching {
            val arr = JSONArray(top.nephari.Prefs.planJson())
            for (i in 0 until arr.length()) {
                val o: JSONObject = arr.optJSONObject(i) ?: continue
                val src = o.optString("src").ifBlank { continue }
                val name = o.optString("name", "root")
                val ro = o.optBoolean("ro", true)
                val dst = o.optString("dst")
                val guest = if (SandboxShell.safeDst(dst)) dst else "/mnt/phone/" + name.replace("/", "_")
                out.add(SandboxShell.MountBind(src, guest, ro, name))
            }
        }
        // ② 工作区可写目录（extraBinds；guest 也要过白名单，过不了退 /mnt/phone/<name>）
        extraBinds.forEach { b ->
            val name = b.host.trimEnd('/').substringAfterLast('/').ifBlank { "ws" }
            val guest = if (SandboxShell.safeDst(b.guest)) b.guest else "/mnt/phone/" + name
            out.add(SandboxShell.MountBind(b.host, guest, !b.rw, name))
        }
        return out
    }

    /** 关闭会话（App 退出 / 换档位时可用；不必须） */
    fun shutdown() {
        synchronized(lock) {
            runCatching { sandbox?.teardown() }
            sandbox = null; sandboxKey = ""
            runCatching { hostShell?.close() }
            hostShell = null
        }
    }

    private fun sq(s: String) = "'" + s.replace("'", "'\\''") + "'"
}
