package top.nephari.tools

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.BatteryManager
import android.os.PowerManager

/**
 * ★★ 2026-10-18（作者：「事件式环境感知」）：**环境变化的小本子**。
 *
 * 为什么不是"规则触发"：作者的口径是模型驱动 —— 这里**只记账**（最近发生了什么），
 * 由 `local_env` 一次交给模型，让它在需要时自己看「刚才是不是插上电了 / 网络换了」。
 * ✗ 不在这里写"插电就跑某个任务"那种硬规则；真要自动干活，用 `local_later` 或后台任务。
 *
 * 记什么（全是零权限广播）：
 *   · 插电 / 拔电（ACTION_POWER_CONNECTED / DISCONNECTED）
 *   · 亮屏 / 灭屏（ACTION_SCREEN_ON / OFF）
 *   · 解锁（ACTION_USER_PRESENT）
 *   · 网络变化（CONNECTIVITY_ACTION ⇒ wifi / cellular / none + 是否已验证）
 *
 * 存储：**只在内存**（环形缓冲，最多 20 条），不落盘、不进日志正文（只有 kind）。
 */
object EnvEvents {

    data class Ev(val ts: Long, val kind: String, val detail: String = "")

    private const val MAX = 20
    private val buf = ArrayDeque<Ev>()

    @Volatile private var installed = false

    fun install(ctx: Context) {
        if (installed) return
        synchronized(this) {
            if (installed) return
            val app = ctx.applicationContext
            val r = object : BroadcastReceiver() {
                override fun onReceive(c: Context?, intent: Intent?) {
                    val i = intent ?: return
                    when (i.action) {
                        Intent.ACTION_POWER_CONNECTED -> add("充电", "已插电")
                        Intent.ACTION_POWER_DISCONNECTED -> add("拔电", "已断开电源")
                        Intent.ACTION_SCREEN_ON -> add("亮屏")
                        Intent.ACTION_SCREEN_OFF -> add("灭屏")
                        Intent.ACTION_USER_PRESENT -> add("解锁")
                        ConnectivityManager.CONNECTIVITY_ACTION -> add("网络变化", netKind(c ?: app))
                    }
                }
            }
            val f = IntentFilter().apply {
                addAction(Intent.ACTION_POWER_CONNECTED)
                addAction(Intent.ACTION_POWER_DISCONNECTED)
                addAction(Intent.ACTION_SCREEN_ON)
                addAction(Intent.ACTION_SCREEN_OFF)
                addAction(Intent.ACTION_USER_PRESENT)
                addAction(ConnectivityManager.CONNECTIVITY_ACTION)
            }
            runCatching { app.registerReceiver(r, f) }
            installed = true
            // 先记一条当前状态当基线
            add("基线", "电=${battery(app)} · 网=${netKind(app)}")
        }
    }

    private fun netKind(c: Context): String = runCatching {
        val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        val caps = cm.activeNetwork?.let { cm.getNetworkCapabilities(it) }
        when {
            caps == null -> "无"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi" + if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) "（已验证）" else "（未验证）"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
            caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线"
            else -> "其它"
        }
    }.getOrDefault("读不到")

    private fun battery(c: Context): String = runCatching {
        val bm = c.getSystemService(Context.BATTERY_SERVICE) as BatteryManager
        "${bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)}%" + if (bm.isCharging) "（充电中）" else "（未充电）"
    }.getOrDefault("读不到")

    private fun add(kind: String, detail: String = "") = synchronized(this) {
        buf.addLast(Ev(System.currentTimeMillis(), kind, detail))
        while (buf.size > MAX) buf.removeFirst()
    }

    /** 最近 [n] 条（新的在前） */
    fun recent(n: Int = 10): List<Ev> = synchronized(this) { buf.toList().takeLast(n).reversed() }

    /** 给工具输出用的一行一条 */
    fun describe(n: Int = 10): String {
        val list = recent(n)
        if (list.isEmpty()) return "（还没记录到变化）"
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.getDefault())
        return list.joinToString("\n") { "- ${fmt.format(java.util.Date(it.ts))} ${it.kind}" + (if (it.detail.isBlank()) "" else "：${it.detail}") }
    }
}
