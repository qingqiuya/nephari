package top.nephari.bootstrap

import android.content.Context
import android.util.Log
import org.tukaani.xz.XZInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.attribute.BasicFileAttributes
import java.security.MessageDigest
import top.nephari.priv.PrivilegeManager

// ============================================================
// 运行环境自举（作者 2026-09-23 · r4）
// ============================================================
// 目标：**装一个 APK 就有 Debian 沙盒**（不再靠 adb push）。
//
//   assets/debian-rootfs.tar.xz   112M   → filesDir/rootfs              （Debian 13.7 trixie arm64 · 第一阶段形态）
//   ★★ 2026-11-27：不再铺 nephari-helper.dex（自研 root helper 已删，特权通道 = 进程内直接 su）
//
// 解包三段（都是 App 自己的 uid，**不需要 root**）：
//   ① assets 拷到 filesDir/.env-tmp/rootfs.tar.xz
//   ② XZInputStream 解成 .env-tmp/rootfs.tar
//   ③ /system/bin/tar -xf → filesDir/rootfs（归档根即 rootfs，见 §1）
// 之后第二阶段（dpkg 装 191 个包）走**助手沙盒**（root），所以要在助手 READY 时才能跑。
//
// ★ 参考实现：Operit 把 ubuntu tar.xz 放 assets（62M）、运行时下载 ubuntu-base；
//   我们取 Operit 那条（离线开箱即用）。
// ============================================================

object EnvInstaller {

    private const val TAG = "NephariEnv"

    const val ROOTFS_ASSET = "debian-rootfs.tar.xz"
    private const val STAGE2_FLAG = ".stage2-done"

    /** ★ r187：资产版本标记。
     *  · 值 = 资产版本号（如 `13.7-sbxtools-r187-20260927`）
     *  · ★ **不能带点开头**：AAPT 打包 assets 时会**丢掉以 `.` 开头的文件**（实测 `.nephari-asset-version` 根本不在 APK 里）
     *  · 两处同名同值：**assets/`<本名>`**（资产侧声明）与 **rootfs 里的 `<本名>`**（归档里带的）
     *  · 用途：`adb install -r` 保留旧数据时，靠它发现「资产换了」⇒ 清旧 rootfs 重解
     *    （旧判据只看 `usr/bin/dpkg` ⇒ 老设备永远复用旧解包） */
    const val ASSET_VERSION_FILE = "nephari-asset-version"

    // 最小可用用户数据库（沙盒里是假 root，uid 0）—— 2026-09-24 补：
    //   stage-1 的 base-passwd 没被配置 ⇒ 资产里没 /etc/passwd、/etc/group
    //   症状：沙盒里 `whoami` 报 cannot find name for user ID 0，`ls -l` 用户名也碎
    private const val MIN_PASSWD =
        "root:x:0:0:root:/root:/bin/sh\n" +
        "daemon:x:1:1:daemon:/usr/sbin:/usr/sbin/nologin\n" +
        "bin:x:2:2:bin:/bin:/usr/sbin/nologin\n" +
        "sys:x:3:3:sys:/dev:/usr/sbin/nologin\n" +
        "nobody:x:65534:65534:nobody:/nonexistent:/usr/sbin/nologin\n"
    private const val MIN_GROUP =
        "root:x:0:\n" +
        "daemon:x:1:\n" +
        "bin:x:2:\n" +
        "sys:x:3:\n" +
        "nogroup:x:65534:\n"
    private const val MIN_SHADOW =
        "root:*:19000:0:99999:7:::\n" +
        "daemon:*:19000:0:99999:7:::\n" +
        "bin:*:19000:0:99999:7:::\n" +
        "sys:*:19000:0:99999:7:::\n" +
        "nobody:*:19000:0:99999:7:::\n"

    /** 给 UI 看的状态（每次更新都写日志，方便 adb logcat 盯） */
    @Volatile var busy: Boolean = false
        private set
    @Volatile var text: String = "未检查"
        private set
    @Volatile var percent: Int = -1
        private set

    private fun set(t: String, p: Int = -1) {
        text = t
        percent = p
        Log.i(TAG, "STATE $t ${if (p >= 0) "($p%)" else ""}")
    }

    // ---------------- 路径 ----------------
    fun rootfsDir(ctx: Context) = File(ctx.filesDir, "rootfs")

    /** 「素材已展开」判据：**dpkg 在 ＋ 资产版本一致**。
     *  ★ 别用 python3：第一阶段 rootfs 里 python3 还没配出来（要等第二阶段 dpkg），
     *    拿它当判据会「反复重解包」+ 开机脚本卡住不点火。
     *  ★ r187：只认 dpkg 会让「install -r 保留数据」的老设备**永远复用旧解包**
     *    （实测：10S 停在 12.15 无 python3，换 13.7 资产也不生效）
     *    ⇒ 加资产版本比对：不一致 = 未就绪 ⇒ 触发「清旧 + 重解」。 */
    fun rootfsReady(ctx: Context): Boolean {
        val rf = rootfsDir(ctx)
        if (!File(rf, "usr/bin/dpkg").exists()) return false
        // ★★ 乙-21（r212）：还要「完整性哨兵」——`usr/bin/dpkg` 在归档**前段**，解包若被
        //   `am force-stop` / 进程回收**中途打断**（真机实测发生过一次），dpkg 已在、`/etc` 却**整块缺**
        //   ⇒ 旧判据只看 dpkg ⇒ 半成品被判「就绪」⇒ **永久**缺 resolv.conf/hosts/nsswitch.conf
        //     ⇒ 沙盒里 `curl` 必报 `Could not resolve host`（正是乙-21 现场）。
        //   哨兵选 `etc/passwd` ＋ `srv`（★ 归档**最后一条**就是 `./srv/`）——
        //   ⚠️ **不能**用 resolv.conf/hosts/nsswitch.conf 当哨兵：`SandboxNet` 会兜底建它们，
        //      否则哨兵会被"自己人"满足 ⇒ 永远跳不过重解包（第一版就这么踩了）。
        if (!File(rf, "etc/passwd").exists() || !File(rf, "srv").isDirectory) {
            Log.w(TAG, "rootfs 不完整（缺 etc/passwd 或 srv）⇒ 视为未就绪，需重解")
            return false
        }
        val want = assetVersion(ctx) ?: return true   // 读不到资产版本 ⇒ 退回旧判据，避免无限重解
        val have = installedVersion(ctx)
        if (have == want) return true
        Log.i(TAG, "rootfs 版本不符（已解=$have 资产=$want）⇒ 需重解")
        return false
    }

    /** 资产里声明的版本号（`assets/<ASSET_VERSION_FILE>`）；读不到返回 null */
    fun assetVersion(ctx: Context): String? = try {
        ctx.assets.open(ASSET_VERSION_FILE).bufferedReader().use { it.readText().trim() }
            .ifBlank { null }
    } catch (e: Exception) {
        Log.w(TAG, "读资产版本失败：${e.message}"); null
    }

    /** 已解出来的 rootfs 里的版本号（`<rootfs>/<ASSET_VERSION_FILE>`） */
    fun installedVersion(ctx: Context): String? =
        File(rootfsDir(ctx), ASSET_VERSION_FILE).takeIf { it.exists() }
            ?.runCatching { readText().trim() }?.getOrNull()

    /** 第二阶段（dpkg 配置）完成的标志：python3 能跑（+ 标记文件） */
    fun stage2Done(ctx: Context) = File(rootfsDir(ctx), STAGE2_FLAG).exists()

    /** 沙盒能不能真干活（给 UI 显示用） */
    fun pythonReady(ctx: Context) = File(rootfsDir(ctx), "usr/bin/python3").exists()

    // ---------------- ② Debian rootfs ----------------
    /**
     * 首次展开 Debian（阻塞，放后台线程）。
     * 已就绪直接返回 true；失败返回 false（text 里是原因）。
     */
    fun installRootfs(ctx: Context): Boolean {
        if (rootfsReady(ctx)) { set("Debian 已就绪（${installedVersion(ctx) ?: "13.7"}）"); return true }
        if (File(rootfsDir(ctx), "usr/bin/dpkg").exists()) {
            set("资产版本已变 ⇒ 清旧 rootfs 重解…", 0)
            Log.i(TAG, "版本不符：已解=${installedVersion(ctx)} / 资产=${assetVersion(ctx)} ⇒ 清旧重解")
        }
        if (busy) return false
        busy = true
        val tmp = File(ctx.filesDir, ".env-tmp")
        try {
            // 空间检查：解包后第一阶段 ~273M、第二阶段 ~600M，留足 1G
            val need = 1024L * 1024 * 1024
            if (ctx.filesDir.usableSpace < need) {
                set("磁盘空间不足（需 ≥1G 余量）"); return false
            }

            tmp.deleteRecursively(); tmp.mkdirs()
            val xz = File(tmp, "rootfs.tar.xz")
            val tar = File(tmp, "rootfs.tar")

            // ① assets → tmp（按 MB 报进度）
            set("铺素材…", 0)
            val total = assetLength(ctx, ROOTFS_ASSET)
            ctx.assets.open(ROOTFS_ASSET).use { ins ->
                FileOutputStream(xz).use { outs ->
                    val buf = ByteArray(1 shl 20)
                    var done = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        outs.write(buf, 0, n)
                        done += n
                        if (total > 0) set("铺素材…", (done * 30 / total).toInt())
                    }
                }
            }
            Log.i(TAG, "素材已落盘：${xz.length()}B")

            // ② xz → tar（进度 30%→70%）
            set("解压（xz）…", 30)
            var read = 0L
            XZInputStream(FileInputStream(xz)).use { ins ->
                FileOutputStream(tar).use { outs ->
                    val buf = ByteArray(1 shl 20)
                    while (true) {
                        val n = ins.read(buf)
                        if (n < 0) break
                        outs.write(buf, 0, n)
                        read += n
                        if (total > 0) set("解压（xz）…", (30 + read * 40 / (total * 5)).coerceAtMost(70).toInt())
                    }
                }
            }
            Log.i(TAG, "tar 已解出：${tar.length()}B")
            xz.delete()                       // 早点腾地方

            // ③ tar → filesDir/rootfs（进度 70%→99%）
            set("展开 rootfs…", 70)
            val dest = rootfsDir(ctx)
            if (dest.exists()) dest.deleteRecursively()
            dest.mkdirs()
            val rc = runTar(tar, dest) { set("展开 rootfs…", (70 + it * 29 / 100).toInt()) }
            tar.delete()
            // ★ 成功判据看内容（dpkg 在不在），不看 rc —— tar 会因为非致命项（属主/设备节点）返回非 0
            if (!rootfsReady(ctx)) { set("tar 解包失败（rc=$rc，dpkg 未就位）"); return false }
            if (rc != 0) Log.w(TAG, "tar rc=$rc（已忽略：设备节点/属主类非致命错误）")

            // ★ 归档里的 /dev/* 是设备节点，非 root 建不了 → 已排除；这里补回目录，
            //   助手 chroot 时会自己挂真 /dev、proc、sys 到这些挂载点上
            listOf("dev", "dev/pts", "dev/shm", "proc", "sys", "tmp").forEach {
                File(dest, it).mkdirs()
            }
            // 助手自己的目录（chroot 内 HOME）
            File(dest, "root").mkdirs()

            // ★ 用户数据库（见 MIN_* 注释）：**仅在缺失时写**，跑过 stage 2 就不动它
            writeIfMissing(File(dest, "etc/passwd"), MIN_PASSWD)
            writeIfMissing(File(dest, "etc/group"), MIN_GROUP)
            writeIfMissing(File(dest, "etc/shadow"), MIN_SHADOW)

            // ★★ 剥 setuid/setgid（见 stripSetuidSetgid；**每次解包都做**，不是一次性动作）
            stripSetuidSetgid(dest)

            // ★ r187：资产版本落到 rootfs（归档里带了就一致；万一归档漏了，这里兜底写，防下次误判重解）
            assetVersion(ctx)?.let { writeIfMissing(File(dest, ASSET_VERSION_FILE), "$it\n", force = true) }

            set("rootfs 展开完成", 100)
            Log.i(TAG, "rootfsReady=${rootfsReady(ctx)}")
            return rootfsReady(ctx)
        } catch (e: Exception) {
            Log.e(TAG, "installRootfs 失败", e)
            set("解包失败：${e.message}")
            return false
        } finally {
            tmp.deleteRecursively()
            busy = false
        }
    }

    // ---------------- ③ 第二阶段（走助手沙盒，root） ----------------
    /**
     * dpkg 把 191 个包 unpack + configure（几分钟）。**需要助手 READY**。
     * 判据：沙盒里 python3 能跑 + 落 .stage2-done 标记。
     */
    fun runStage2(ctx: Context): Boolean {
        if (stage2Done(ctx)) { set("第二阶段已完成"); return true }
        if (!PrivilegeManager.available()) {
            set("su 通道不可用（先授权 root）"); return false
        }
        busy = true
        try {
            // ① unpack：**必须带 --force-depends** —— 全新 rootfs 里包之间是「unpacked but never configured」，
            //    不带它 dpkg 会卡在 Pre-Depends 上（实测 bash 预依赖 libc6 → pre-dependency problem）
            set("第二阶段：unpack 191 个包…", 40)
            val r1 = PrivilegeManager.exec(
                "dpkg --unpack --force-depends /var/cache/apt/archives/*.deb > /tmp/s2.log 2>&1; echo rc=$?; tail -2 /tmp/s2.log",
                15 * 60_000L
            )
            Log.i(TAG, "stage2-unpack: ${r1.out.take(500)}")

            // ② configure：**必须非交互 + 预设时区** —— tzdata 的 postinst 会问「Geographic area:」，
            //    非交互环境下会一直等输入把 configure 挂死（实测，还会留下 dpkg 锁）
            set("第二阶段：configure…", 70)
            val r2 = PrivilegeManager.exec(
                "export DEBIAN_FRONTEND=noninteractive; echo Asia/Shanghai > /etc/timezone; " +
                    "ln -sf /usr/share/zoneinfo/Asia/Shanghai /etc/localtime; " +
                    "dpkg --configure -a --force-depends > /tmp/s2.log 2>&1; echo rc=$?; " +
                    "dpkg -l 2>/dev/null | grep -c '^ii'; tail -2 /tmp/s2.log",
                25 * 60_000L
            )
            Log.i(TAG, "stage2-configure: ${r2.out.take(500)}")

            // ③ 再补一轮 configure：dpkg 一遍走不通的个别包（实测 base-passwd / ca-certificates），
            //    第二轮就能配上（第二轮本来就靠第一轮拉好的依赖）
            set("第二阶段：补尾巴…", 90)
            val r3 = PrivilegeManager.exec(
                "export DEBIAN_FRONTEND=noninteractive; dpkg --configure -a --force-depends >> /tmp/s2.log 2>&1; echo rc=$?; " +
                    "dpkg -l 2>/dev/null | grep -c '^ii'; dpkg --audit 2>&1 | head -3",
                10 * 60_000L
            )
            Log.i(TAG, "stage2-configure2: ${r3.out.take(300)}")

            // ④ 收尾体检（五条）+ 修 DNS（2026-09-24 评审/作者定）
            //   背景：chroot 里 glibc 直接发 UDP 53、不走 Android netd；
            //   而原 resolv.conf 是 systemd-resolved 的 stub（127.0.0.53，chroot 里没人监听）⇒ 解析必失败
            //   ⇒ 判据名「**离线能用、一联网就露**」
            set("第二阶段：收尾体检（DNS/依赖/证书）…", 95)
            val r4 = PrivilegeManager.exec(
                "printf 'nameserver 223.5.5.5\nnameserver 119.29.29.29\nnameserver 8.8.8.8\n' > /etc/resolv.conf; " +
                    "python3 -V >/dev/null 2>&1 && echo PY=ok || echo PY=FAIL; " +
                    "echo AUDIT=$(dpkg --audit 2>/dev/null | wc -l); " +
                    "apt-get check >/dev/null 2>&1 && echo CHK=ok || echo CHK=FAIL; " +
                    "echo CERT=$(grep -c 'BEGIN CERTIFICATE' /etc/ssl/certs/ca-certificates.crt 2>/dev/null || echo 0); " +
                    "echo NET=$(curl -sS -o /dev/null -w '%{http_code}' https://mirrors.tuna.tsinghua.edu.cn/ 2>/dev/null || echo 000)",
                90_000L
            )
            Log.i(TAG, "stage2-checkup: ${r4.out.take(300)}")

            val ok = PrivilegeManager.exec(
                "test -x /usr/bin/python3 && apt-get check >/dev/null 2>&1 && " +
                    "test -s /etc/ssl/certs/ca-certificates.crt && touch /.stage2-done && echo STAGE2_OK",
                60_000L
            )
            val done = ok.out.contains("STAGE2_OK")
            set(if (done) "第二阶段完成 ✅" else "第二阶段失败（看 /tmp/s2.log）", if (done) 100 else -1)
            return done
        } catch (e: Exception) {
            Log.e(TAG, "runStage2 失败", e); set("第二阶段异常：${e.message}"); return false
        } finally {
            busy = false
        }
    }

    /** 一把梭：rootfs（+ 沙盒就绪时顺手第二阶段） */
    fun provision(ctx: Context): Boolean {
        val r = installRootfs(ctx)
        if (r && !stage2Done(ctx)) runStage2(ctx)
        if (r) configureRootfs(ctx)          // ★ 幂等：补网络/主机名（已铺好的也会被修好，不必重铺）
        return r
    }

    /**
     * 沙盒的「四样配置」——幂等，缺失才写。
     *
     * 起因（2026-09-24）：stage-2 rootfs 铺好后 `apt-get update` 报
     * `Temporary failure resolving 'mirrors.tuna.tsinghua.edu.cn'` ⇒ 沙盒里没有 /etc/resolv.conf。
     * （同理补 hosts / hostname；/tmp 保证存在）
     */
    /**
     * ★★ 2026-09-25 · 评审「三层」定稿：
     *   ① 造的时候：随便用一个能联网的（223.5.5.5 完全可以）
     *   ② 打包之前：不是"换一个写死"，是"**别写死**"
     *   ③ 运行时：  **由当前环境给** —— Android 侧本就能拿到"这个 WiFi 的 DNS"
     *   ★ 一句判据："能通用"还不够，要"**能跟着环境变**"。资产里该存的是「机制」，不是「某个值」。
     */
    /**
     * ★ r199：gai.conf 里补一行「IPv4 优先」——**追加式**（不覆盖 Debian 自带的那份注释版）。
     * 幂等：已含 `::ffff:0:0/96` 就跳过。写失败只记日志，不中断。
     */
    private fun writeGaiPreferV4(f: File) {
        runCatching {
            val cur = if (f.exists()) f.readText() else ""
            // ⚠️ Debian 自带的 /etc/gai.conf 里**注释行**就有 `#precedence ::ffff:0:0/96  100`
            //  ⇒ 不能只 `contains("::ffff:0:0/96")`（会误判成“已有”而跳过）——
            //  只认**未注释的 precedence 行**才算真的加了。
            val hasActive = cur.lineSequence().any { l ->
                val t = l.trim()
                !t.startsWith("#") && t.startsWith("precedence") && t.contains("::ffff:0:0/96")
            }
            if (hasActive) return@runCatching
            f.parentFile?.mkdirs()
            f.appendText("\n# r199：v4 优先（v6 不稳时的兜底；纯 v6 环境仍回落 v6）\n" +
                "precedence ::ffff:0:0/96  100\n")
            Log.i(TAG, "gai.conf ← 追加 IPv4 优先")
        }.onFailure { Log.w(TAG, "写 gai.conf 失败：${it.message}") }
    }

    fun configureRootfs(ctx: Context) {
        val root = rootfsDir(ctx)
        if (!root.isDirectory) return
        val etc = File(root, "etc").apply { if (!isDirectory) mkdirs() }
        // ★★ 乙-21（r212）：DNS / hosts / nsswitch 交给 SandboxNet ——
        //   · 取：ConnectivityManager 活动网络 `LinkProperties.getDnsServers()`（v4/v6 都取）＋ 属性/公网兜底
        //   · 写：`<rootfs>/etc/resolv.conf`（每次沙盒启动 / 网络变化都重写）
        //   · 自检：`getent hosts`（不通如实报）
        //   （原来只在这里**写一次** ⇒ 换网 / 重启 / 重解包后停在旧值或干脆没有 —— 那正是乙-21 的根因）
        SandboxNet.write(ctx)
        writeIfMissing(File(etc, "hostname"), "nephari\n", force = true)
        // ★★ r199（② v6/pip 实测）：v6 在部分机器上**不稳**（实测平板沙盒 `curl -6` 在 200/000 间跳），
        //   且 pip 在无 v4 偏好时会先连 AAAA 而失败 ⇒ 按口径加两道「v4 兜底」（写进 rootfs，幂等）：
        //   ① /etc/gai.conf：**IPv4 优先**（`precedence ::ffff:0:0/96 100`）—— 有 v4 就走 v4，
        //      纯 v6 环境自动回落 v6（gai 只改地址排序，不改可达性）
        //   ② /etc/pip.conf：**break-system-packages**（Debian trixie 的 PEP 668 直接拒 `pip install --user`）
        //      ＋ 国内可用源（PyPI 直连实测能通，镜像更稳）
        writeGaiPreferV4(File(etc, "gai.conf"))
        writeIfMissing(File(etc, "pip.conf"),
            "[global]\nbreak-system-packages = true\n" +
                "index-url = https://pypi.tuna.tsinghua.edu.cn/simple\ntimeout = 30\n")
        File(root, "tmp").mkdirs()
        Log.i(TAG, "configureRootfs 完成（resolv.conf/hosts/hostname/gai.conf/pip.conf）")
    }

    // ---------------- ★ 剥 setuid/setgid（评审 v11.8 §1） ----------------
    /**
     * ★★ 2026-09-26：解包后**剥掉 rootfs 里所有 setuid / setgid 位**（进流程，每次解包都做）。
     *
     * 为什么必须进流程（不是一次性动作）：
     *   沙盒进程 uid = 2900，若 rootfs 里有「属主 root + setuid 4755」的 passwd/su/mount…
     *   ⇒ 一执行，内核把 euid 设成【文件属主】= 0 ⇒ **DAC（uid）那层当场被绕过**
     *   ⇒（域继承 ksu ⇒ SELinux 那层早放行）⇒ **两层全废**，euid=0 之后还能 chroot 出去。
     *   ⇒ 判据不是「跑不通就算了」，是「**不许存在**」—— 跟「沙盒里不许是 root」是同一件事的另一面。
     *
     * ★ 现状事实（对我们有利，但**不依赖它**）：两台设备的 `/data` 都是 `nosuid`（2026-09-26 实测）
     *   ⇒ 现状下 setuid 位本就不生效；但**位置一挪（换挂载点/换设备/换目录）就变了** ⇒ 照剥。
     *
     * ★ capabilities：Debian rootfs 一般没有（要 xattr；toybox tar 也不还原 xattr）⇒
     *   App 侧这里只需处理 setuid/setgid；有 cap 的场合由宿主侧打包脚本 `getcap` 清（见 bake.sh）。
     *
     * 实现：遍历用 java.nio.file（minSdk 26 ✓，**不跟符号链接** ⇒ 不会走出 rootfs）；
     *   读写 mode 用 `android.system.Os.lstat` + `Os.chmod`（**公开 API**；2026-09-26 在 android-36
     *   android.jar 上 javap 核过：lstat(String)→StructStat.st_mode、chmod(String,int) 都在）。
     *   ⚠️ 不能用 `java.nio.file.attribute.PosixFilePermission` —— 它**只有 9 个权限位，没有**
     *   SETUID/SETGID（编译期 Unresolved reference，实测踩过）。
     *   ⚠️ 符号链接**跳过**：`chmod(2)` 会跟到链接目标（lstat 不跟，但 chmod 跟）⇒ 不改链接目标。
     *   单个失败只记日志，不中断整体解包。
     *
     * @return 剥掉的条目数（0 也算正常：干净 rootfs）
     */
    private fun stripSetuidSetgid(root: File): Int {
        var stripped = 0
        val rootPath = root.toPath()
        try {
            Files.walkFileTree(rootPath, object : SimpleFileVisitor<Path>() {
                override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (dir != rootPath && stripPrivBits(dir)) stripped++   // 目录也可能带 setgid
                    return FileVisitResult.CONTINUE
                }

                override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
                    if (stripPrivBits(file)) {
                        stripped++
                        if (stripped <= 20) Log.i(TAG, "剥 setuid/setgid：${rootPath.relativize(file)}")
                    }
                    return FileVisitResult.CONTINUE
                }

                override fun visitFileFailed(file: Path, exc: java.io.IOException): FileVisitResult {
                    return FileVisitResult.CONTINUE
                }
            })
        } catch (e: Exception) {
            Log.w(TAG, "stripSetuidSetgid 异常：${e.message}")
        }
        Log.i(TAG, "stripSetuidSetgid 完成：剥了 $stripped 个 setuid/setgid 位")
        return stripped
    }

    // 八进制 04000 / 02000 / 类型掩码 / 符号链接类型（Kotlin 无八进制字面量 ⇒ 用十六进制）
    private const val S_ISUID = 0x800
    private const val S_ISGID = 0x400
    private const val S_IFMT = 0xF000
    private const val S_IFLNK = 0xA000

    /** 单个条目：带 setuid/setgid 就去掉这两位（其余权限位保留）。返回是否改过。 */
    private fun stripPrivBits(path: Path): Boolean = try {
        val mode = android.system.Os.lstat(path.toString()).st_mode
        if ((mode and S_IFMT) == S_IFLNK) false                        // 符号链接：跳过
        else {
            val perm = mode and 0xFFF
            if ((perm and (S_ISUID or S_ISGID)) == 0) false
            else {
                android.system.Os.chmod(path.toString(), perm and (S_ISUID or S_ISGID).inv())
                true
            }
        }
    } catch (e: Exception) {
        Log.w(TAG, "剥位失败（跳过）$path：${e.message}")
        false
    }

    // ---------------- 小工具 ----------------
    /** 只在文件不存在/为空时写入（避免覆盖 dpkg 已配好的那份）；force=true 时总是覆盖 */
    private fun writeIfMissing(f: File, text: String, force: Boolean = false) {
        try {
            if (!force && f.exists() && f.length() > 0) return
            f.parentFile?.mkdirs()
            f.writeText(text)
            Log.i(TAG, "补写 ${f.absolutePath}（${text.length}B）")
        } catch (e: Exception) {
            Log.w(TAG, "补写 ${f.absolutePath} 失败：${e.message}")
        }
    }

    private fun assetLength(ctx: Context, name: String): Long = try {
        ctx.assets.openFd(name).use { it.length }      // 需 noCompress（见 build.gradle.kts）
    } catch (_: Exception) { -1L }

    private fun md5Of(open: () -> java.io.InputStream): String = open().use { ins ->
        val md = MessageDigest.getInstance("MD5")
        val buf = ByteArray(1 shl 16)
        while (true) {
            val n = ins.read(buf); if (n < 0) break; md.update(buf, 0, n)
        }
        md.digest().joinToString("") { "%02x".format(it) }
    }

    /** toybox tar 解包（App 自己的 uid，落在自己目录里，不需要 root）
     *  ★ 两个坑（2026-09-23 真机实测）：
     *    ① 归档里的 dev 下那几个是**字符设备节点**，非 root 建不了 → 把它整个排除掉
     *    ② 属主改不了会报错 → `-o`（Ignore owner）
     *    完成判据看内容（dpkg 在不在），别看 rc：非致命项也会让它返回 1。
     *    ⚠️ 写注释时别出现斜杠加星号的组合：Kotlin 块注释**可嵌套**，会噎死后面的代码。
     */
    private fun runTar(tar: File, dest: File, onTick: (Int) -> Unit = {}): Int {
        val p = ProcessBuilder(
            "/system/bin/tar", "-xf", tar.absolutePath, "-C", dest.absolutePath,
            "-o", "--exclude", "./dev"
        ).redirectErrorStream(true).start()
        onTick(1)
        Thread {
            try {
                p.inputStream.bufferedReader().forEachLine { line -> Log.i(TAG, "tar: $line") }
            } catch (_: Exception) {}
        }.start()
        val done = p.waitFor(20, java.util.concurrent.TimeUnit.MINUTES)
        if (!done) { p.destroyForcibly(); set("tar 超时"); return -1 }
        onTick(100)
        return p.exitValue()
    }
}
