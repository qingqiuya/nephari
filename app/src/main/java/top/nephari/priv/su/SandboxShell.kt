package top.nephari.priv.su

import android.util.Log
import java.io.File

/**
 * 沙盒通道 —— 一个长命 root shell，只在建立时做一次：
 *   `busybox unshare -m [--propagation private]` → bind 挂载 → `chroot <rootfs>` → 跑 `/bin/sh`。
 * 之后往这个 shell 发的命令都在 chroot 内部执行（uid 0、看到 Debian rootfs）。
 *
 * 挂载计划【沿用】helper/src/top/nephari/HelperMain.java（不自己发明）：
 *   · /proc   自挂真 procfs（不 bind 宿主 /proc）—— hidepid=2 → invisible → plain 兜底
 *   · /dev    自造 tmpfs + mknod 最小设备集（null/zero/random/urandom/tty），不 bind 宿主 /dev
 *   · /sys    bind 宿主（只读内核接口，HelperMain 保留）
 *   · /system bind 宿主 + remount,ro（HelperMain 的白名单 CHROOT_BINDS 之一）
 *   · /work   自引用 bind（rootfs/work 成为独立可写挂载点）
 *   · /data   rootfs 自带时 bind 空目录遮掉（r7 语义）
 *   · 文件进出口（mount_plan / extraBinds）：每条在 **chroot 之前** 挂到 rootfs 里的客人路径，
 *     ro ⇒ bind 后再 remount,bind,ro（内核级只读，沿用 buildMountScript）
 *   · /sdcard 不挂进沙盒（设计上碰不到手机文件）
 *
 * 干净拆除：unshare -m 进独立 mount ns，挂载随进程树消亡被内核自动清掉。
 */
class SandboxShell(
    private val rootfs: String,
    private val filesDir: String,
    /** 文件进出口：宿主路径 → 客人路径（每条在 chroot 前挂好） */
    private val binds: List<MountBind> = emptyList(),
    /** true = 受限 root（setpriv 摘能力）；false = 不受限 root */
    private val guard: Boolean = false,
    /** true ⇒ unshare -n（沙盒无网） */
    private val netOff: Boolean = false,
    private val tagName: String = "poc",
    private val scriptName: String = "su-poc-start-sandbox.sh",
) {
    /** 一条文件进出口绑定 */
    data class MountBind(val host: String, val guest: String, val ro: Boolean, val name: String = "")

    companion object {
        const val TAG = "NephosSbPoc"
        /** 沿用旧 helper.SANDBOX_DEVICES */
        private val DEVICES = listOf(
            "null c 1 3 666", "zero c 1 5 666", "random c 1 8 666",
            "urandom c 1 9 666", "tty c 5 0 666",
        )
        /** 沿用旧 helper.GUARD_DROP_CAPS（每项自带 `-` 前缀；setpriv 要求） */
        const val GUARD_DROP_CAPS =
            "-sys_admin,-sys_rawio,-sys_module,-sys_boot,-mknod,-sys_ptrace"
        /** 沿用旧 helper.SANDBOX_SETPRIV */
        const val SANDBOX_SETPRIV = "/usr/bin/setpriv"
        /** 沿用旧 helper.safeDst：客人侧挂载点白名单 */
        fun safeDst(d: String?): Boolean {
            if (d.isNullOrEmpty()) return false
            if (!d.startsWith("/") || d.contains("..") || d.contains("//")) return false
            return d == "/work" || d.startsWith("/work/") || d.startsWith("/mnt/") || d.startsWith("/tmp/")
        }
        /** 沿用旧 helper.resolveSrc：/sdcard → /data/media/0（root ns 里真能看见的那份） */
        fun resolveSrc(p: String?): String? {
            if (p == null) return null
            if (p == "/sdcard") return "/data/media/0"
            if (p.startsWith("/sdcard/")) return "/data/media/0" + p.substring("/sdcard".length)
            if (p == "/storage/emulated/0") return "/data/media/0"
            if (p.startsWith("/storage/emulated/0/"))
                return "/data/media/0" + p.substring("/storage/emulated/0".length)
            return p
        }
    }

    private var shell: LineShell? = null
    private var startScript: File? = null
    @Volatile var lastSetupNote = ""

    val alive: Boolean get() = shell?.let { !it.dead } == true
    val deadReason: String get() = shell?.deadReason ?: lastSetupNote

    /** setpriv 在不在 rootfs 里（受限档要用它；不在 ⇒ 如实降级并记 note） */
    private fun setprivPresent(): Boolean = File(rootfs + SANDBOX_SETPRIV).exists()

    /**
     * 建立沙盒 shell：写启动脚本 → `su -c 'busybox unshare -m [-n] --propagation private sh <script>'`
     * ★ 2026-11-27：真机踩到「冷启动第一次探活超时（MIUI 把 cached 进程冻过一下）⇒ 报沙盒不可用」，
     *   所以**失败重试一次**（仍是新 mount ns，不残留）。
     */
    fun setup(busybox: String): Boolean {
        if (setupOnce(busybox)) return true
        Log.i(TAG, "首次起沙盒失败（$lastSetupNote）⇒ 重试一次")
        runCatching { shell?.close() }
        shell = null
        return setupOnce(busybox)
    }

    private fun setupOnce(busybox: String): Boolean {
        val rf = rootfs
        if (!File(rf).isDirectory) {
            lastSetupNote = "rootfs 缺失: $rf"
            Log.i(TAG, lastSetupNote)
            return false
        }
        val useSetpriv = guard && setprivPresent()
        if (guard && !useSetpriv) lastSetupNote = "rootfs 里没有 $SANDBOX_SETPRIV ⇒ 受限档退化为不裁能力"
        val script = File(filesDir, scriptName)
        script.writeText(buildLaunchScript(busybox, rf, useSetpriv))
        script.setExecutable(true)
        startScript = script

        val launch = "$busybox unshare -m " + (if (netOff) "-n " else "") +
            "--propagation private /system/bin/sh ${script.absolutePath}"
        // ★ su 二进制走 SuShell 解析（未授予 root 时 /system/bin/su 不可见，PATH 里的 su 也会 EACCES）
        val sh = LineShell(SuShell.suArgv() + listOf("-c", launch), tagName.lowercase())
        if (!sh.start()) {
            lastSetupNote = "沙盒 shell 起不来: ${sh.deadReason}"
            Log.i(TAG, lastSetupNote)
            return false
        }
        shell = sh
        // 自检：确认已在 chroot 内且 uid=0
        val probe = sh.exec("echo SB_READY; id; uname -a", 10_000)
        Log.i(TAG, "沙盒探活($tagName): " + probe.output.trim().replace('\n', ' '))
        val ok = probe.output.contains("SB_READY")
        if (!ok) lastSetupNote = "探活失败: ${probe.error}"
        return ok
    }

    /** 往沙盒 shell 发命令（在 chroot 内执行） */
    fun exec(cmd: String, timeoutMs: Long): SuShell.Result {
        val sh = shell ?: return SuShell.Result(-1, "", false, "not-setup")
        return sh.exec(cmd, timeoutMs)
    }

    /** 沙盒内 mountinfo 条数（拆除前证据） */
    fun mountInfoCount(): String = exec("cat /proc/self/mountinfo | wc -l", 10_000).output.trim()

    /**
     * 干净拆除：杀会话 → 独立 mount ns 消亡 → 内核自动清挂载。
     * @return true = 宿主无残留
     */
    fun teardown(): Boolean {
        val sh = shell ?: return true
        val before = mountInfoCount()
        sh.close()
        shell = null
        Thread.sleep(300)
        val left = SuShell.oneShot(
            "cat /proc/self/mountinfo | grep -c '${rootfs}' || true", 10_000
        )
        val leftN = left.output.trim()
        Log.i(TAG, "teardown($tagName): 沙盒内挂载条数=$before, 宿主残留(rootfs)=$leftN")
        startScript?.delete()
        return leftN == "0" || leftN.isEmpty()
    }

    private fun buildLaunchScript(busybox: String, rf: String, useSetpriv: Boolean): String {
        val sb = StringBuilder()
        sb.append("#!/system/bin/sh\n")
        sb.append("export PATH=/system/bin:/system/xbin:/sbin:/vendor/bin\n")
        sb.append("RF=").append(shq(rf)).append("\n")
        sb.append("BB=").append(shq(busybox)).append("\n")
        sb.append("mkdir -p \$RF/proc \$RF/dev \$RF/sys \$RF/system \$RF/work\n")
        // /proc 自挂（沿用旧 helper：hidepid=2 → invisible → plain 兜底）
        sb.append("mount -t proc -o hidepid=2 proc \$RF/proc 2>/dev/null")
        sb.append(" || mount -t proc -o hidepid=invisible proc \$RF/proc 2>/dev/null")
        sb.append(" || mount -t proc proc \$RF/proc 2>/dev/null\n")
        // /dev 自造最小集（不 bind 宿主 /dev）
        sb.append("mount -t tmpfs -o mode=0755 tmpfs \$RF/dev 2>/dev/null\n")
        for (spec in DEVICES) {
            val f = spec.split(" ")
            sb.append("[ -e \$RF/dev/${f[0]} ] || mknod \$RF/dev/${f[0]} ${f[1]} ${f[2]} ${f[3]}\n")
            sb.append("chmod ${f[4]} \$RF/dev/${f[0]}\n")
        }
        // /sys bind（只读内核接口）
        sb.append("mount -o bind /sys \$RF/sys 2>/dev/null\n")
        // /system bind + remount,ro
        sb.append("mount -o bind /system \$RF/system 2>/dev/null\n")
        sb.append("mount -o remount,ro \$RF/system 2>/dev/null\n")
        // /work 自引用 bind（沿用 CHROOT_BINDS 的 <PLACEHOLDER_WORK>）
        sb.append("mount -o bind \$RF/work \$RF/work 2>/dev/null\n")
        // rootfs 自带 /data 则遮空（沿用旧实现）
        sb.append("if [ -e \$RF/data ]; then mkdir -p \$RF/.empty-data; mount -o bind \$RF/.empty-data \$RF/data 2>/dev/null; fi\n")
        // ---------------- 文件进出口：chroot 之前按清单挂（ro ⇒ remount,bind,ro） ----------------
        for (b in binds) {
            val src = resolveSrc(b.host) ?: continue
            val dst = rf + b.guest
            sb.append("mkdir -p ").append(shq(dst)).append("\n")
            sb.append("\$BB mount --bind ").append(shq(src)).append(" ").append(shq(dst)).append("\n")
            if (b.ro) sb.append("\$BB mount -o remount,bind,ro ").append(shq(dst)).append(" 2>/dev/null\n")
        }
        // 进 chroot 跑 /bin/sh（保持长命，stdin 连着）
        // ★ PATH 必须显式给（沿用旧 helper.GPATH）：进程继承的是 Android 的 PATH
        //   （/product/bin:/apex/…），chroot 进 Debian 后那些目录不存在 ⇒ 不设的话
        //   `id`/`ls`/`uname` 全是 `not found`（真机上踩过）。用 sh 自身包一层，不依赖 env。
        val inner = "export PATH=/usr/local/sbin:/usr/local/bin:/usr/sbin:/usr/bin:/sbin:/bin; " +
            "export HOME=/root; umask 0002; cd /; exec /bin/sh"
        sb.append("exec chroot \$RF ")
        if (useSetpriv) {
            // ★ 顺序：先 chroot（要 CAP_SYS_CHROOT）→ 再 setpriv（裁完就没那个能力了）
            sb.append("$SANDBOX_SETPRIV --bounding-set=").append(GUARD_DROP_CAPS)
            sb.append(" --inh-caps=-all --ambient-caps=-all --no-new-privs")
            sb.append(" --reuid=0 --regid=").append(android.system.Os.getgid()).append(" --clear-groups -- ")
        }
        sb.append("/bin/sh -c ").append(shq(inner)).append("\n")
        return sb.toString()
    }

    private fun shq(s: String) = "'" + s.replace("'", "'\\''") + "'"
}
