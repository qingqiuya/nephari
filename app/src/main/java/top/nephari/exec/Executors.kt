package top.nephari.exec

import android.content.Context
import android.util.Log
import java.io.File
import java.security.MessageDigest

/**
 * 执行档 + 能力报告 + 裸装档执行体
 *
 * 依据 `02-架构-从壳到root执行力.md` §2.5：
 *   ★ 「三档都通过**同一个 `caps()`** 报告能力，工具清单按它过滤 ⇒ 同一份代码三种机器都能用；
 *      拿不到的能力，那个工具干脆不注册」
 *   ★ 沙盒自动升级：**裸装是 proot，有 root 是真 chroot**
 *
 * 本文件实现**最小权限档（裸装档）**：App 自身 uid + proot 模拟层 —— **零 root、零配对**。
 */

/** 三档：能力从少到多 */
enum class ExecTier(val label: String) {
    BARE("裸装档"),   // App 自身 uid + proot
    ADB("adb 档"),    // uid 2000 `shell`（无线调试配对 或 PC 辅助 `adb tcpip`）
    ROOT("root 档"),  // uid 0 + 真 chroot（helper 由 App 按需 su→app_process 起，✗ 不常驻）
}

/**
 * 能力位（工具按它过滤注册）。
 * ⚠️ 别把这里当"声明"用 —— 它要反映**实测到的当前状态**（`10` 号那套：声明不可信）。
 */
data class Caps(
    val tier: ExecTier,
    val canExec: Boolean,        // 能在 Linux 环境里跑命令
    val sandbox: String,         // "proot" / "chroot" / "none"
    val canChroot: Boolean,      // 真 chroot（只有 root 档）
    val systemTools: Boolean,    // pm / am / settings / appops / dumpsys 这批（adb 档 + root 档）
    val files: Boolean,          // 沙盒内能读写文件
    /**
     * ★ r12（规格《设计-权限与沙盒关联-20260926》§3/§6）：砂箱的“外面那些目录”是不是
     * **内核级只读**（`bind -o ro` / `remount,ro` —— 写下去是 EROFS，内核拦）。
     *   · root 档（真 chroot）：**是** ✓
     *   · adb 档 / 裸装档（proot）：**不是** —— 它们只是「根本不给写入口」
     *     （proot 里没把那个目录挂进来）⇒ 两者不可混为一谈，据实报。
     */
    val kernelRO: Boolean,
) {
    // ★ 2026-09-25：这是**给人看**的摘要 ⇒ 键名 / 布尔一律中文；
    //   值里的技术名词（proot / chroot / adb）保留原样 —— 翻了反而看不懂 ✗
    fun summary(): String =
        "档位=${tier.label} · 沙盒=$sandbox · 可用=${if (canExec) "是" else "否"} · " +
            "chroot=${if (canChroot) "是" else "否"} · 系统工具=${if (systemTools) "是" else "否"} · " +
            "内核级只读=${if (kernelRO) "是" else "否（只给写入口）"}"
}

object Executors {

    /**
     * 当前能力：**按实测探测**，不是按声明。
     * 顺序 = 从高到低（root → adb → 裸装），拿第一个可用的。
     * TODO：adb 档接入后插在中间（探测：能否连上 adbd 并过 AUTH）
     */
    fun caps(ctx: Context): Caps {
        // root 档（2026-11-27 起 = 进程内 su）：su 拿得到 uid=0 ⇒ 有真 chroot（不再有 helper/socket）
        val rootUp = top.nephari.priv.PrivilegeManager.available()
        if (rootUp) {
            // ★★ 2026-10-17（作者：合并成一个档、以真 root 为权限）：
            //   **su 通道可用 ⇒ 沙盒就走真 chroot**（uid 0 · 全能力 · 有网 · 绑工作区）；
            //   proot 只是 helper 不在时的兜底 —— 所以这里如实报 chroot。
            return Caps(ExecTier.ROOT, canExec = true, sandbox = "chroot",
                canChroot = true, systemTools = true, files = true, kernelRO = false)
        }
        // 裸装档：proot 就位 + rootfs 就位
        val bareUp = ProotExecutor.prootReady(ctx) && ProotExecutor.rootfsReady(ctx)
        if (bareUp) {
            return Caps(ExecTier.BARE, canExec = true, sandbox = "proot",
                canChroot = false, systemTools = false, files = true, kernelRO = false)  // ★ r12：proot 档只是「不给写入口」
        }
        return Caps(ExecTier.BARE, canExec = false, sandbox = "none",
            canChroot = false, systemTools = false, files = false, kernelRO = false)
    }

    /**
     * ★★ 四档现状一行行（规格 item 4：四档 × 能力矩阵；关掉的档 UI 会变灰）
     * 每档：用户放行？ / 运行时可用？ / 为什么
     */
    fun tierReport(ctx: Context): List<Triple<PrivTier, Boolean, String>> =
        PrivTier.entries.map { t ->
            val on = TierRouter.enabled(t)
            val (avail, why) = TierRouter.availability(ctx, t)
            val line = buildString {
                if (!on) append("用户已关掉（永不使用）")
                else if (avail) append("可用：$why")
                else append("不可用：$why")
            }
            Triple(t, on && avail, line)
        }
}

/**
 * 裸装档执行体：`proot -r <rootfs> -w / /bin/sh -c "<cmd>"`
 *
 * 实测（2026-09-24 · shennong · App uid 10308 等价环境）：
 *   `proot --version` → 5.4.1（process_vm / seccomp_filter 可用）
 *   `proot -r <rootfs> -w / /bin/sh -c "cat /etc/debian_version; uname -m; python3 -V"`
 *     → debian=12.15 / arch=aarch64 / Python 3.11.2 ✓
 * 静态二进制（statically linked）⇒ 不需要额外 .so、不需要 root、不需要配对。
 */
object ProotExecutor {

    data class ExecResult(val code: Int, val out: String, val err: String, val netNote: String = "")

    /** 与 assets 里那份一致（改名/换版本时同步改这里，并更新 内部设计文档） */
    const val PROOT_MD5 = "34d028fb9da2d78dc9f6f92116a0621d"
    private const val PROOT_ASSET = "proot-aarch64"

    /** 沙盒里的 PATH（不设 PATH 的话连 cat/uname 都找不到 —— 实测踩过） */
    private const val GUEST_PATH = "/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin"

    /**
     * proot 的真实路径。
     * ★ 必须优先 **native lib 目录**：Android 10+ 禁止 App（untrusted_app）从**可写数据目录** execve
     *   （实测：`runcon u:r:untrusted_app:s0 <filesDir>/proot` → Permission denied），
     *   而 `/data/app/<pkg>/lib/arm64/` 是 App 可执行的路径 —— 这也正是 Operit 把 proot
     *   做成 `liboperit_proot.so` 再软链的原因。
     */
    /** proot 的「跳板」loader —— ★ 必须从 **lib 目录**给（`PROOT_LOADER` 环境变量）
     *  没有它时：proot 自己起得来（lib 目录可执行），但它去 exec 沙盒里的程序会
     *  `execve("..."): Permission denied`（数据目录不可执行）—— 实测踩过。 */
    fun loaderFile(ctx: Context) = File(ctx.applicationInfo.nativeLibraryDir, "libproot_loader.so")

    fun prootFile(ctx: Context): File {
        val lib = File(ctx.applicationInfo.nativeLibraryDir, "libproot-exec.so")
        Log.i("NephosProot", "nativeLibraryDir=${ctx.applicationInfo.nativeLibraryDir} lib存在=${lib.exists()} 大小=${lib.length()} 可执行=${lib.canExecute()}")
        if (lib.exists() && lib.length() > 100_000) return lib
        Log.w("NephosProot", "lib 路径不可用 → 兜底 filesDir/proot")
        return File(ctx.filesDir, "proot")
    }
    fun rootfsDir(ctx: Context) = File(ctx.filesDir, "rootfs")
    fun rootfsReady(ctx: Context) = File(rootfsDir(ctx), "usr/bin/dpkg").exists()

    fun prootReady(ctx: Context): Boolean {
        val f = prootFile(ctx)
        // ⚠️ 不校验 md5：打包时 .so 可能被 strip（内容合法但哈希变了）；只做"在不在 + 够不够大"
        return f.exists() && f.length() > 100_000
    }

    /** 确保 proot 可用（正常情况下 native lib 目录里已经有了，无需拷贝） */
    fun ensureProot(ctx: Context): Boolean {
        if (prootReady(ctx)) return true
        // 兜底：从 assets 铺一份到自己目录（注意：数据目录**不可 exec**，仅作最后手段）
        return runCatching {
            val dst = File(ctx.filesDir, "proot")
            ctx.assets.open(PROOT_ASSET).use { ins -> dst.outputStream().use { ins.copyTo(it) } }
            dst.setExecutable(true, true)
            dst.length() > 100_000
        }.getOrDefault(false)
    }

    /**
     * 在裸装档里跑一条命令。**同步**（放 IO 线程）。
     * @param workInRootfs 工作目录（默认 /，即沙盒根）
     */
    fun run(ctx: Context, cmd: String, timeoutMs: Int = 30_000, workInRootfs: String = "/", extraEnv: Map<String, String> = emptyMap(), workDir: File? = null, guestCmd: String? = null, guestArgs: List<String> = emptyList(), netOff: Boolean = false, binds: List<top.nephari.data.WsBind> = emptyList()): ExecResult {
        if (!prootReady(ctx)) return ExecResult(-1, "", "proot 未就位（先 ensureProot）")
        if (!rootfsReady(ctx)) return ExecResult(-1, "", "rootfs 未展开（先装环境）")

        // ★★ r186：沙盒网络开关 —— 关 ⇒ 起沙盒前套一层 `unshare -n`（新 netns ⇒ 无网）。
        //   ⚠️ 裸装档是 App 自身 uid；建 netns 需 CAP_SYS_ADMIN ⇒ **多数机器建不了**：
        //      建不了就**如实报**（不假装已断网），并**照常跑**（不把沙盒一起弄坏）。
        val args = ArrayList<String>()
        var netNote = ""
        if (netOff) {
            if (canNetns()) args.addAll(listOf("/system/bin/unshare", "-n"))
            else netNote = "★ 沙盒网络=关，但当前档=**裸装（proot·App 自身 uid）**：" +
                "建不了网络命名空间（需 root/CAP_SYS_ADMIN）⇒ **本档网络隔离做不到**（如实报，未假装已断）。"
        }
        args.add(prootFile(ctx).absolutePath)
        args.addAll(listOf(
            "--root-id",          // 假 root（沙盒里看起来是 root，apt 之类更顺）
            "--link2symlink",     // 硬链接转软链（rootfs 里大量硬链接，Android 上更稳）
            "-r", rootfsDir(ctx).absolutePath,
            "-w", workInRootfs,
            "-b", "/dev", "-b", "/proc", "-b", "/sys",   // 挂宿主的内核接口（沙盒里要用）
        ))
        // ★★ r241（乙-52 · A11）：把「这套沙盒的目录」绑进来 —— 活动工作区白名单内的可写、其余只读。
        //   ⚠️ proot 的 `-b` **只有 rw**（无 ro 绑定）⇒ 「只读」靠**文件权限**落到目录上
        //     （`WorkspaceStore.syncWritePerms`：白名单外 chmod 去写位 ⇒ 写 = EACCES 明确报错）
        //   ⇒ 这里所有目录都 `-b`（看得见）；能不能写由权限定（内核级）。
        if (binds.isNotEmpty()) {
            binds.forEach { b -> if (b.host.isNotBlank() && b.guest.isNotBlank()) args.addAll(listOf("-b", b.host + ":" + b.guest)) }
        }
        args.addAll(listOf(
            "--kill-on-exit",
        ))
        // ★ guestCmd 非空时**直接**跑那个程序（不走 /bin/sh）—— 用于「静态探针」实验：
        //   分辨“墙在动态链接器”还是“墙在 proot 追踪本身”
        if (guestCmd != null) args.addAll(listOf(guestCmd) + guestArgs)
        else args.addAll(listOf("/bin/sh", "-c", "export PATH=$GUEST_PATH; $cmd"))
        val pb = ProcessBuilder(args)
        pb.redirectErrorStream(false)
        // ⚠️ 对照实验：把进程 cwd 设成 filesDir（我们用 --es cwd files 复现）；
        //    不设时继承 zygote 的 cwd（r43 的形态）。两者行为差很多，待定论。
        if (workDir != null) pb.directory(workDir)
        // ★ 实测（2026-09-24 · 以 App uid 10308）：不设 PROOT_TMP_DIR 会直接
        //   「proot error: can't create temporary file: Permission denied」
        //   —— 以 root 跑时看不出来（root 的 /tmp 可写），**只有保真跑 App uid 才暴露**
        val tmpDir = File(ctx.filesDir, "tmp").apply { mkdirs() }
        pb.environment()["PROOT_TMP_DIR"] = tmpDir.absolutePath
        pb.environment()["TMPDIR"] = tmpDir.absolutePath
        val loader = loaderFile(ctx)
        if (loader.exists()) pb.environment()["PROOT_LOADER"] = loader.absolutePath
        extraEnv.forEach { (k, v) -> pb.environment()[k] = v }   // ★ 调试用（如 PROOT_VERBOSE）
        // ⚠️ 曾经设过 PROOT_NO_SECCOMP=1（"兼容"）—— 那会强制 proot 走 ptrace 老路，
        //    而 App 域（untrusted_app）的 ptrace 可能被 seccomp 拦 ⇒ 实测表现为「proot权限拒绝」。
        //    现在**不设**它，让 proot 优先用自己的 process_vm/seccomp 加速。
        // ⚠️ 曾经这里有一行 `pb.environment().remove("PROOT_NO_SECCOMP")`（r39 调试遗留）：
        //    它在 extraEnv 之后执行 ⇒ **把调用方显式传进来的值也删掉了**（2026-09-24 用 probe5 实测抓到：
        //    TESTVAR 能进、PROOT_NO_SECCOMP 永远是“未设置”）
        //    ⇒ 之前所有“设了 PROOT_NO_SECCOMP=1 却没变化”的结论**全部作废**。
        //    现在：不主动设（= 默认），但**不覆盖调用方给的**。
        val p = try {
            pb.start()
        } catch (e: Throwable) {
            Log.e("NephosProot", "启动失败: ${e}", e)
            return ExecResult(-1, "", "[proot 启动失败] ${e.javaClass.simpleName}: ${e.message}")
        }
        Log.i("NephosProot", "已启动：$p")
        val out = StringBuilder(); val err = StringBuilder()
        val tOut = Thread { p.inputStream.bufferedReader().forEachLine { out.appendLine(it) } }
        val tErr = Thread { p.errorStream.bufferedReader().forEachLine { err.appendLine(it) } }
        tOut.start(); tErr.start()
        val finished = p.waitFor(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!finished) { p.destroyForcibly(); tOut.join(500); tErr.join(500); return ExecResult(-1, out.toString(), err.toString() + "\n[超时 ${timeoutMs}ms，已杀]", netNote) }
        tOut.join(1500); tErr.join(1500)
        Log.i("NephosProot", "rc=${p.exitValue()} out=${out.length}B err=${err.toString().take(300)}")
        return ExecResult(p.exitValue(), out.toString(), err.toString(), netNote)
    }

    /** ★★ r186：探一次能不能建网络命名空间（App uid 一般不行）—— 结果缓存 */
    private var netnsProbe: Boolean? = null
    fun canNetns(): Boolean {
        netnsProbe?.let { return it }
        val r = runCatching {
            val p = ProcessBuilder("/system/bin/unshare", "-n", "/system/bin/true")
                .redirectErrorStream(true).start()
            val ok = p.waitFor(3, java.util.concurrent.TimeUnit.SECONDS) && p.exitValue() == 0
            p.destroyForcibly()
            ok
        }.getOrDefault(false)
        netnsProbe = r
        return r
    }

    /**
     * proot 自身自检（不碰 rootfs）：`proot --version`。
     * 用来分辨「proot 二进制压根跑不起来」还是「跑得起来但沙盒里执行失败」。
     */
    fun selfTest(ctx: Context, timeoutMs: Int = 15_000): ExecResult {
        val p = try {
            ProcessBuilder(prootFile(ctx).absolutePath, "--version").start()
        } catch (e: Throwable) {
            Log.e("NephosProot", "selfTest 启动失败: $e", e)
            return ExecResult(-1, "", "[启动失败] ${e.javaClass.simpleName}: ${e.message}")
        }
        val out = StringBuilder(); val err = StringBuilder()
        val t1 = Thread { p.inputStream.bufferedReader().forEachLine { out.appendLine(it) } }
        val t2 = Thread { p.errorStream.bufferedReader().forEachLine { err.appendLine(it) } }
        t1.start(); t2.start()
        val fin = p.waitFor(timeoutMs.toLong(), java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!fin) { p.destroyForcibly(); t1.join(300); t2.join(300); return ExecResult(-1, out.toString(), err.toString() + "\n[超时]") }
        t1.join(800); t2.join(800)
        Log.i("NephosProot", "selfTest rc=${p.exitValue()} out=${out.toString().trim()} err=${err.toString().take(300)}")
        return ExecResult(p.exitValue(), out.toString(), err.toString())
    }

    private fun md5(f: File): String = runCatching {
        val d = MessageDigest.getInstance("MD5")
        f.inputStream().use { ins -> val buf = ByteArray(64 * 1024); while (true) { val n = ins.read(buf); if (n <= 0) break; d.update(buf, 0, n) } }
        d.digest().joinToString("") { "%02x".format(it) }
    }.getOrDefault("")
}
