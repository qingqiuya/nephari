package top.nephari.bootstrap

import android.content.Context
import android.net.ConnectivityManager
import android.net.LinkProperties
import android.net.Network
import android.net.NetworkCapabilities
import android.util.Log
import java.io.File
import java.util.concurrent.TimeUnit

// ============================================================
// 沙盒 DNS / 网络就绪（乙-21 · r212 · 0.7.77-sbdns ｜ 作者 2026-09-27）
// ============================================================
// 问题（现场）：
//   沙盒里 `curl -4` / `curl -6` 都 `Could not resolve host` —— **不是网络不通**
//   （沙盒内 `id` 正常、宿主 `ping6` 通），而是**沙盒自己那份 resolv.conf 没生成 / 过期**。
//   ・安卓**没有** `/etc/resolv.conf`（DNS 归 netd），`getprop | grep net.dns` 也**常空**
//     ⇒ 「沙盒该用哪个 DNS」只能**现问系统**（ConnectivityManager），不能靠静态属性。
//   ・原来只在 provision 时**写一次**（`EnvInstaller.configureRootfs`），
//     换网 / 重启 / rootfs 被重解 后就**停在旧值或干脆没有**。
//
// 口径（评审「三层」+ 作者 22:29）：
//   ① 取：`ConnectivityManager` → 活动网络 → **`LinkProperties.getDnsServers()`**（★ v4/v6 都取）
//         ＋ 兜底 `dhcp.<iface>.dns*` / `net.dns*` 属性 ＋ 最后公网兜底
//   ② 写：`<rootfs>/etc/resolv.conf`（每行一个 `nameserver …`）＋ 兜底 `/etc/hosts`、`/etc/nsswitch.conf`
//   ③ 时机：★ **沙盒每次启动前重写** ＋ **网络变化时重写**（注册 `NetworkCallback`）
//   ④ 自检：写完真去 `getent hosts <域名>`；★ 通才算好，**不通如实报**（✗ 不静默）
//
// ★ 只影响沙盒（rootfs 随包）；**不写手机的 /etc** ✗。
// ============================================================

object SandboxNet {

    private const val TAG = "NephariDns"

    /** 拿不到当前网络 DNS 时的兜底（**不是常态**，只保证"有得用"） */
    private val FALLBACK = listOf("223.5.5.5", "119.29.29.29")

    /** 默认自检域名（能解析就说明 DNS 通） */
    const val CHECK_DOMAIN = "www.taobao.com"

    @Volatile private var registered = false

    /** 上次写进去的 DNS（用于日志"变了没"；也为将来调试用） */
    @Volatile var lastDns: List<String> = emptyList()
        private set
    @Volatile var lastError: String = ""
        private set

    fun resolvFile(ctx: Context) = File(EnvInstaller.rootfsDir(ctx), "etc/resolv.conf")

    // ---------------- ① 取 DNS ----------------
    /**
     * 当前网络的 DNS（**v4 / v6 都取**）。来源优先级：
     *   ① `ConnectivityManager` 活动网络 → `LinkProperties.dnsServers`（首选 —— 这才是「这张 WiFi 的 DNS」）
     *   ② 所有网络（多网 / VPN 兜底）
     *   ③ 系统属性 `dhcp.<iface>.dns1/2`、`net.dns1/2`（老属性；Android 10+ 常空，仅兜底）
     *   ④ 公网兜底 DNS
     * ★ 别只读 `getprop net.dns*`（实测平板全空）。
     */
    fun currentDns(ctx: Context): List<String> {
        val out = LinkedHashSet<String>()
        runCatching {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching
            // ① 活动网络
            cm.activeNetwork?.let { nw ->
                cm.getLinkProperties(nw)?.dnsServers?.forEach { out += it.hostAddress ?: "" }
            }
            // ② 所有网络（含 VPN / 多网）
            cm.allNetworks.forEach { nw ->
                cm.getLinkProperties(nw)?.dnsServers?.forEach { out += it.hostAddress ?: "" }
            }
        }.onFailure { Log.w(TAG, "读 ConnectivityManager DNS 失败：${it.message}") }

        var list = out.map { it.trim() }.filter { it.isNotEmpty() && it != "0.0.0.0" && it != "::" }
        if (list.isEmpty()) {
            list = propDns()
            if (list.isNotEmpty()) Log.i(TAG, "DNS 来自系统属性（兜底）：$list")
        }
        if (list.isEmpty()) {
            list = FALLBACK
            Log.w(TAG, "拿不到当前网络 DNS ⇒ 用公网兜底：$list")
        }
        return list.distinct()
    }

    private fun propDns(): List<String> {
        val keys = listOf(
            "dhcp.wlan0.dns1", "dhcp.wlan0.dns2",
            "dhcp.eth0.dns1", "dhcp.eth0.dns2",
            "net.dns1", "net.dns2"
        )
        return keys.mapNotNull { k ->
            sysProp(k)?.trim()?.takeIf { it.isNotEmpty() && it != "0.0.0.0" }
        }.distinct()
    }

    /** 读系统属性：先反射 `android.os.SystemProperties`，再退 `getprop` 命令（隐藏 API 被限时用） */
    private fun sysProp(key: String): String? {
        runCatching {
            val c = Class.forName("android.os.SystemProperties")
            val m = c.getMethod("get", String::class.java)
            val v = m.invoke(null, key) as? String
            if (!v.isNullOrBlank()) return v
        }
        return runCatching {
            val p = ProcessBuilder("/system/bin/getprop", key).redirectErrorStream(true).start()
            val t = p.inputStream.bufferedReader().use { it.readText() }.trim()
            if (!p.waitFor(2, TimeUnit.SECONDS)) p.destroyForcibly()
            t.ifBlank { null }
        }.getOrNull()
    }

    // ---------------- ② 写进沙盒 ----------------
    /**
     * 写 `<rootfs>/etc/resolv.conf`（每行一个 `nameserver …`）＋ 兜底 `/etc/hosts`、`/etc/nsswitch.conf`。
     * **自己建 `etc`**（防「rootfs 还没建好 etc」时写不进去）；幂等（后两者缺才写）。
     * @return 实际写入的 DNS 列表
     */
    fun write(ctx: Context, dns: List<String> = currentDns(ctx)): List<String> {
        val root = EnvInstaller.rootfsDir(ctx)
        if (!root.isDirectory) {
            Log.i(TAG, "rootfs 还没展开 ⇒ 跳过 resolv 写入（不建半成品目录）")
            return dns
        }
        val etc = File(root, "etc")
        if (!etc.isDirectory && !etc.mkdirs()) {
            lastError = "rootfs/etc 建不出来"
            Log.w(TAG, lastError)
            return dns
        }
        // ★★ 2026-10-17：**IPv4 排前面**（这台机实测 IPv6 那条 DNS 是死的 ⇒
        //   先撞 6s 超时，apt 直接报 Temporary failure resolving）
        val ordered = dns.sortedBy { if (it.contains(':')) 1 else 0 }
        val body = buildString {
            ordered.forEach { append("nameserver ").append(it).append('\n') }
            // 多台 DNS 时快速换下一台（死的那台只等 2s，不拖住解析）
            append("options timeout:2 attempts:2\n")
        }
        val f = File(etc, "resolv.conf")
        runCatching { f.writeText(body) }
            .onSuccess { lastError = "" }
            .onFailure { lastError = "写 resolv.conf 失败：${it.message}"; Log.w(TAG, lastError) }

        // hosts 兜底（localhost；缺才写 —— 别覆盖 dpkg 已配好的那份）
        val hosts = File(etc, "hosts")
        if (!hosts.exists() || hosts.length() == 0L) {
            runCatching {
                hosts.writeText("127.0.0.1\tlocalhost\n::1\tlocalhost ip6-localhost ip6-loopback\n")
            }
        }
        // nsswitch 兜底（确保 `hosts: files dns`；缺才写）
        val nss = File(etc, "nsswitch.conf")
        if (!nss.exists() || nss.length() == 0L) {
            runCatching { nss.writeText("hosts: files dns\n") }
        }
        lastDns = ordered
        Log.i(TAG, "resolv.conf ← $ordered（${f.absolutePath}）")
        return ordered
    }

    /**
     * 沙盒**每次启动前**调（`ExecTool` 入口）＋ 网络变化时调。
     * 每次重写（文件很小，成本≈0）—— 满足「✗ 别只写一次」。
     * @return 写入的 DNS
     */
    fun refresh(ctx: Context): List<String> {
        val dns = currentDns(ctx)
        val changed = dns != lastDns
        write(ctx, dns)
        if (changed && lastDns.isNotEmpty()) Log.i(TAG, "DNS 变化：$lastDns → $dns")
        return dns
    }

    // ---------------- ③ 网络变化监听 ----------------
    /**
     * 注册默认网络回调：网络可用 / 链路属性变 / 能力变 ⇒ **重写 resolv.conf**。
     * 幂等（重复调只注册一次）。失败只记日志（不影响 App）。
     */
    fun register(ctx: Context) {
        if (registered) return
        val app = ctx.applicationContext
        val cm = app.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager ?: return
        runCatching {
            cm.registerDefaultNetworkCallback(object : ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: Network) {
                    runCatching { refresh(app) }
                }

                override fun onLinkPropertiesChanged(network: Network, lp: LinkProperties) {
                    runCatching { refresh(app) }
                }

                override fun onCapabilitiesChanged(network: Network, nc: NetworkCapabilities) {
                    runCatching { refresh(app) }
                }
            })
            registered = true
            Log.i(TAG, "已注册网络监听（DNS 随网络变化重写）")
        }.onFailure { Log.w(TAG, "注册 NetworkCallback 失败：${it.message}") }
    }

    // ---------------- ④ 自检 ----------------
    /**
     * 自检：写完**真去解析一次**（沙盒里 `getent hosts`）。通才算好；**不通如实报**。
     * @return 一行结论（含 DNS 与解析结果），供 logcat / 测试钩子用
     */
    fun selfCheck(ctx: Context, domain: String = CHECK_DOMAIN): String {
        val dns = refresh(ctx)
        val r = runCatching {
            top.nephari.tools.ExecTool.run(
                "getent hosts $domain 2>&1 || getent ahosts $domain 2>&1 || echo NO_RESOLVE"
            )
        }.getOrElse { return "DNS=$dns ｜ 自检异常：${it.message}" }
        val out = r.output.trim()
        val ok = out.isNotEmpty() && !out.contains("NO_RESOLVE") && r.exitCode == 0
        return if (ok) "DNS=$dns ｜ getent hosts $domain ⇒ ✓ ${out.lineSequence().firstOrNull() ?: ""}"
        else "DNS=$dns ｜ getent hosts $domain ⇒ ✗ 失败（真原文见下）\n$out"
    }
}
