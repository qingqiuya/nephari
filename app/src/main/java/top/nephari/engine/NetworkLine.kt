package top.nephari.engine

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager

/**
 * ★★ r288：附加段里的「网络」一行 —— 告诉模型**用的是 WiFi 还是流量**。
 *   · 每轮按**当下真实状态**取（✗ 不缓存旧值）；读不到 ⇒ **如实写「未知」**（✗ 不瞎猜成 WiFi）
 *   · 只用 `ConnectivityManager` / `NetworkCapabilities`（`ACCESS_NETWORK_STATE` 已有）⇒ ✗ 不新权限
 *   · SSID（可选）：**只在已授定位权限时**给（Android 10+ 读 SSID 要定位权限）
 *     —— ✗ 不偷偷申请权限 · ✗ 没权限就只给「WiFi」
 *   · ✗ 不给 IP/MAC · ✗ 不写日志 · ✗ 不进备份（只在本轮请求里现算现用）
 */
object NetworkLine {

    fun now(ctx: Context?): String {
        val c = ctx ?: return "网络：未知"
        return runCatching {
            val cm = c.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return@runCatching "网络：未知"
            val n = cm.activeNetwork ?: return@runCatching "网络：无网"
            val cap = cm.getNetworkCapabilities(n) ?: return@runCatching "网络：无网"
            val metered = !cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED)
            when {
                cap.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) ->
                    "网络：WiFi" + (if (metered) "（计费）" else "") + ssidSuffix(c)
                cap.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "网络：移动数据（计费）"
                cap.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "网络：有线"
                cap.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "网络：VPN"
                cap.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) -> "网络：已联网（其它）"
                else -> "网络：无网"
            }
        }.getOrDefault("网络：未知")
    }

    /** ★ 只在**已授定位权限**时读 SSID（✗ 不申请权限）；没权限/读不到 ⇒ 空串（只给「WiFi」） */
    private fun ssidSuffix(c: Context): String = runCatching {
        val granted = c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED ||
            c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!granted) return@runCatching ""
        @Suppress("DEPRECATION")
        val wm = c.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
        val ssid = runCatching { wm?.connectionInfo?.ssid }.getOrNull()
        if (ssid.isNullOrBlank() || ssid == "<unknown ssid>") "" else "（$ssid）"
    }.getOrDefault("")
}
