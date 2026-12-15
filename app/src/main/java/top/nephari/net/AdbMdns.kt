package top.nephari.net

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.util.Log
import java.io.BufferedReader
import java.io.File
import java.io.FileReader
import java.net.InetAddress
import java.net.NetworkInterface
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * 无线调试端口发现（App 自己找，不问系统属性）  v0.1（2026-09-26 作者）
 *
 * 为什么不能读 `service.adb.tls.port`：那个属性标了 `adbd_prop` 标签 ——
 * 实测 **shell 域读它都被拒**（`avc: denied { read } … scontext=u:r:shell:s0`），
 * 普通 App 更读不到 ⇒ 只能走发现。
 *
 * 两条发现路（主 → 备）：
 *   ① NsdManager 发现 `_adb-tls-connect._tcp`（adbd 自己广播的，Shizuku 同法）
 *   ② `/proc/net/tcp{,6}` 里挑 **LISTEN** 端口的候选集（几十个）交给上层逐个试 TLS+AUTH
 *      —— 备路的意义：Android 16 起本地网络发现被 NEARBY_WIFI_DEVICES 门控，
 *         权限没批 / mDNS 不灵时还有路可走。
 */
object AdbMdns {

    private const val TAG = AdbKey.TAG
    const val TLS_CONNECT = "_adb-tls-connect._tcp"
    const val TLS_PAIRING = "_adb-tls-pairing._tcp"

    /** adbd 的 TLS 口只可能在这些范围里（Android 临时端口 32768–60999，留点余量） */
    private val EPHEMERAL = 30000..65535

    /** 本机地址（含环回）—— 用来挑「就是这台设备」的 mDNS 结果 */
    fun localAddresses(): Set<String> {
        val out = mutableSetOf("127.0.0.1", "::1")
        runCatching {
            NetworkInterface.getNetworkInterfaces().toList().forEach { ni ->
                ni.inetAddresses.toList().forEach { a -> out += a.hostAddress ?: "" }
            }
        }
        return out.filter { it.isNotEmpty() }.toSet()
    }

    /** 本机 wlan 地址（连自己的 wifi IP 也能到 adbd 的 TLS 口） */
    fun firstSiteLocalIp(): String? = runCatching {
        NetworkInterface.getNetworkInterfaces().toList()
            .flatMap { it.inetAddresses.toList() }
            .firstOrNull { it is InetAddress && !it.isLoopbackAddress && it is java.net.Inet4Address }
            ?.hostAddress
    }.getOrNull()

    // ---------------- ① NsdManager ----------------

    /** 阻塞等一个端口（后台线程调）。found=true 表示 NSD 给了答案 */
    fun nsdPort(ctx: Context, serviceType: String, waitMs: Long): Int? {
        // ★★ r256：权限声明页把「附近无线设备」开关关了 ⇒ 不走 mDNS，退回 /proc/net 端口扫描那条备路
        //   （如实：关掉 = App 不再用无线调试发现）
        if (!top.nephari.tools.PermGate.on(top.nephari.tools.PermGate.NEARWIFI)) {
            Log.i(TAG, "NSD 跳过：App 侧「附近无线设备」开关关着（退回端口扫描备路）")
            return null
        }
        val nm = ctx.getSystemService(NsdManager::class.java) ?: return null
        val latch = CountDownLatch(1)
        val result = Collections.synchronizedList(mutableListOf<Int>())
        val locals = localAddresses()

        val discovery = object : NsdManager.DiscoveryListener {
            override fun onDiscoveryStarted(serviceType: String) {
                Log.i(TAG, "NSD 开始发现 $serviceType")
            }
            override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
                Log.w(TAG, "NSD 发现失败 $serviceType err=$errorCode")
                latch.countDown()
            }
            override fun onDiscoveryStopped(serviceType: String) {}
            override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {}
            override fun onServiceFound(info: NsdServiceInfo) {
                Log.i(TAG, "NSD 找到 ${info.serviceName} type=${info.serviceType}")
                runCatching {
                    nm.resolveService(info, object : NsdManager.ResolveListener {
                        override fun onResolveFailed(i: NsdServiceInfo, e: Int) {
                            Log.w(TAG, "NSD 解析失败 $i err=$e")
                        }
                        override fun onServiceResolved(i: NsdServiceInfo) {
                            val host = i.host?.hostAddress
                            // 只认「就是本机」的地址（adbd 广播的是它自己）
                            if (host != null && (host in locals || host == firstSiteLocalIp())) {
                                result += i.port
                                latch.countDown()
                            }
                        }
                    })
                }
            }
            override fun onServiceLost(info: NsdServiceInfo) {}
        }

        return try {
            nm.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, discovery)
            latch.await(waitMs, TimeUnit.MILLISECONDS)
            result.firstOrNull()
        } catch (t: Throwable) {
            Log.w(TAG, "NSD 异常：${t}")
            null
        } finally {
            runCatching { nm.stopServiceDiscovery(discovery) }
        }
    }

    // ---------------- ② /proc/net 里的 LISTEN 候选 ----------------

    /** 挑出都在听的所有端口（几十个），交给上层逐个 TLS+AUTH 试 */
    fun listenPorts(): List<Int> {
        val ports = linkedSetOf<Int>()
        for (p in listOf("/proc/net/tcp", "/proc/net/tcp6")) {
            val f = File(p)
            if (!f.canRead()) { Log.w(TAG, "读不到 $p"); continue }
            runCatching {
                BufferedReader(FileReader(f)).useLines { lines ->
                    lines.drop(1).forEach { line ->
                        // sl local_address rem_address st ...
                        val parts = line.trim().split(Regex("\\s+"))
                        if (parts.size < 4) return@forEach
                        if (parts[3] != "0A") return@forEach          // 0A = TCP_LISTEN
                        val local = parts[1]                          // "0100007F:86C7"
                        val hex = local.substringAfterLast(':')
                        val port = hex.toIntOrNull(16) ?: return@forEach
                        if (port in EPHEMERAL) ports += port
                    }
                }
            }.onFailure { Log.w(TAG, "解析 $p 失败：$it") }
        }
        return ports.toList()
    }
}
