package top.nephari.tools

import android.content.Context
import android.content.pm.PackageManager
import android.location.Address
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.CancellationSignal
import android.os.Looper
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * ★★ r278（P1 · §2.5）：**取一次粗定位 ＋ 逆地理编码** —— 位置卡片 / `local_location` 工具的**唯一出处**。
 *
 * 口径（任务书 §2.5）：
 *   · ★★ **逆地理编码优先免 key 的 OSM / Nominatim**（纯 HTTP，✗ 不引 SDK；★ 带 UA、别高频）
 *   · 回退：系统 `Geocoder`（国内 ROM 常不可用 ⇒ 失败就退）
 *   · ★ 都拿不到 ⇒ **只给坐标并如实说「没拿到地名」**（✗ 不编地名、✗ 不猜城市）
 *   · ★ 主信息 = 「城市 ＋ 地名」（逐级取 省/市 → 区/县 → 街道/路）
 *   · ★ 给模型的消息：`位置：北京市朝阳区 ××路（精度约±100m）`（✗ 别只丢经纬度）
 *   · ★ 隐私：默认关 · **用一次取一次** · ✗ 后台持续定位 · ✗ 加前台服务 · ✗ 自动上报 · 坐标/地名 **✗ 进日志**
 */
object LocationOnce {

    data class Fix(val lat: Double, val lon: Double, val acc: Float?, val src: String)

    /**
     * ★★ r279（A1 · 位置卡片）：**一次定位的结构化结果** —— 卡片要能「回放」（重进 App 还在），
     *   所以把坐标等一起**编进消息正文**（用一段控制字符标记包住），UI 侧解出来画卡片，
     *   ★ 发给模型时把标记段**剥掉**（`stripForModel`）⇒ 模型只看到「城市＋地名」文本（✗ 不是坐标堆）。
     */
    const val MARK: String = "\u0001NEPHARI_LOC\u0001"

    data class Card(
        val place: String?,
        val lat: Double,
        val lon: Double,
        val acc: Float?,
        val src: String,
        /** ★★ r293（P2）：手动填/地图点选（✗ 不依赖定位权限）；true 时 lat/lon 可能为 0（只有地名） */
        val manual: Boolean = false,
    ) {
        val hasCoords: Boolean get() = !(lat == 0.0 && lon == 0.0)
        /** 主信息 = 城市＋地名（没地名 ⇒ 退坐标，并如实说） */
        val title: String get() = place?.takeIf { it.isNotBlank() } ?: coords
        val coords: String get() = String.format(Locale.US, "%.5f, %.5f", lat, lon)
        val accText: String get() = acc?.let { "精度约±${it.toInt()}m" } ?: "精度未知"
        /** 副文本（卡片第二行）：有坐标 ⇒ 经纬度小字；无坐标（手填）⇒ 如实说 */
        val subtitle: String get() = if (hasCoords) "$coords · $accText · $src" else "（无坐标·手动填写）· $src"

        /** ★ 「在地图中打开」的 Intent URI（无坐标 ⇒ 用地名搜索） */
        fun mapUri(): String = if (hasCoords)
            "geo:$lat,$lon?q=$lat,$lon(" + android.net.Uri.encode(title) + ")"
        else "geo:0,0?q=" + android.net.Uri.encode(title)

        /** 给模型的那条消息（★ 城市＋地名为主；没地名 ⇒ 只给坐标并如实说） */
        fun modelText(): String = if (place.isNullOrBlank())
            (if (hasCoords) "位置：$coords（$accText · 没拿到地名 · $src）" else "位置：未取得（$src）")
        else "位置：$place（${if (manual) "手动/地图填写" else accText} · $src）"

        /** 进库的正文 = 模型文本 ＋ 标记 ＋ 结构化 JSON（UI 回放用；发模型前剥掉） */
        fun encode(): String = modelText() + MARK + JSONObject().apply {
            put("place", place ?: ""); put("lat", lat); put("lon", lon)
            put("acc", acc?.toDouble() ?: -1.0); put("src", src); put("manual", manual)
        }.toString()

        companion object {
            /** 从存库正文里解出卡片（没有标记 ⇒ null ⇒ 按普通消息渲染） */
            fun decode(content: String): Card? {
                val i = content.indexOf(MARK)
                if (i < 0) return null
                val j = runCatching { JSONObject(content.substring(i + MARK.length)) }.getOrNull() ?: return null
                return Card(
                    place = j.optString("place").takeIf { it.isNotBlank() },
                    lat = j.optDouble("lat", 0.0),
                    lon = j.optDouble("lon", 0.0),
                    acc = j.optDouble("acc", -1.0).takeIf { it > 0 }?.toFloat(),
                    src = j.optString("src"),
                    manual = j.optBoolean("manual", false),
                )
            }

            /** ★ 发给模型前：把标记段剥掉 ⇒ 模型只看到「位置：城市＋地名（精度…）」 */
            fun stripForModel(content: String): String {
                val i = content.indexOf(MARK)
                return if (i < 0) content else content.substring(0, i)
            }
        }
    }

    /** ★ r279：取一次 ⇒ 结构化卡片结果（A1 位置卡片用）；失败 ⇒ 如实原因 */
    fun takeCard(ctx: Context): Pair<Card?, String> {
        val (fix, err) = fixOnce(ctx)
        if (fix == null) return null to err
        val place = reverse(ctx, fix.lat, fix.lon)
        return Card(place, fix.lat, fix.lon, fix.acc, fix.src) to ""
    }

    // ==================== ★★ r293（P2）：位置卡片兜底（✗ 不依赖定位权限）====================

    /** 手动填地址：正向地理编码（Nominatim search，免 key）—— 拿到就带坐标，拿不到就只给地名 */
    fun manualByAddress(ctx: Context, address: String): Pair<Card?, String> {
        val addr = address.trim()
        if (addr.isBlank()) return null to "地址是空的"
        val hit = forward(addr)
        return if (hit != null) {
            val place = reverse(ctx, hit.first, hit.second) ?: addr
            Card(place, hit.first, hit.second, null, "手动填写", manual = true) to ""
        } else {
            // 拿不到坐标 ⇒ 只给地名的卡片（✗ 不编坐标）
            Card(addr, 0.0, 0.0, null, "手动填写", manual = true) to ""
        }
    }

    /** 地图点选：给一个坐标（✗ 不经定位）⇒ 逆地理编码出地名 */
    fun fromLatLon(ctx: Context, lat: Double, lon: Double): Pair<Card?, String> {
        if (lat < -90 || lat > 90 || lon < -180 || lon > 180) return null to "经纬度超出范围"
        val place = reverse(ctx, lat, lon)
        return Card(place, lat, lon, null, "地图点选", manual = true) to ""
    }

    /** Nominatim 正向搜索（免 key，带 UA） */
    private fun forward(q: String): Pair<Double, Double>? = runCatching {
        val url = "https://nominatim.openstreetmap.org/search?q=" +
            java.net.URLEncoder.encode(q, "UTF-8") + "&format=json&limit=1&accept-language=zh"
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000; readTimeout = 8000
            setRequestProperty("User-Agent", "Nephari/0.8.55 (Android)")
        }
        val body = c.inputStream.bufferedReader().use { it.readText() }
        c.disconnect()
        val arr = org.json.JSONArray(body)
        if (arr.length() == 0) null else {
            val o = arr.getJSONObject(0)
            o.optString("lat").toDoubleOrNull()?.let { la -> o.optString("lon").toDoubleOrNull()?.let { lo -> la to lo } }
        }
    }.getOrNull()

    /**
     * 取一次。
     * @return (给模型的文本, 错误文案)；文本 == null ⇒ 失败（错误文案是**如实原因**）
     */
    fun take(ctx: Context): Pair<String?, String> =
        takeCard(ctx).let { (c, err) -> c?.modelText() to err }

    private fun hasCoarse(ctx: Context): Boolean = runCatching {
        ctx.checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    private fun locationEnabled(ctx: Context): Boolean = runCatching {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) lm.isLocationEnabled
        else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) || lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }.getOrDefault(false)

    private fun fixOnce(ctx: Context, timeoutMs: Long = 9000): Pair<Fix?, String> {
        if (!hasCoarse(ctx)) return null to "没给「位置信息」权限（去系统权限里开一下）"
        val lm = runCatching { ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager }.getOrNull()
            ?: return null to "这台机器没有定位服务（LocationManager 拿不到）"
        if (!locationEnabled(ctx)) return null to "系统「位置信息」开关关着"
        val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
        if (providers.isEmpty()) return null to "没有可用的定位提供者（网络定位 / GPS 都关着）"

        // 先看缓存
        var cached: Location? = null
        for (p in providers) {
            val l = runCatching { lm.getLastKnownLocation(p) }.getOrNull() ?: continue
            val cur = cached
            if (cur == null || l.time > cur.time) cached = l
        }

        // 再要一次新定位（一次就够）
        val latch = CountDownLatch(1)
        var fresh: Location? = null
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val cs = CancellationSignal()
                val ex = Executors.newSingleThreadExecutor()
                for (p in providers) {
                    runCatching { lm.getCurrentLocation(p, cs, ex) { l -> if (l != null) { fresh = l; latch.countDown() } } }
                }
            } else {
                val listener = object : LocationListener {
                    override fun onLocationChanged(location: Location) { fresh = location; latch.countDown() }
                    @Suppress("OVERRIDE_DEPRECATION")
                    override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
                    override fun onProviderEnabled(provider: String) {}
                    override fun onProviderDisabled(provider: String) {}
                }
                @Suppress("DEPRECATION")
                for (p in providers) runCatching { lm.requestSingleUpdate(p, listener, Looper.getMainLooper()) }
            }
            latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        } catch (e: SecurityException) {
            return null to "定位被系统拒绝（SecurityException）：${e.message}"
        } catch (e: Throwable) {
            return null to "定位异常：${e.javaClass.simpleName}: ${e.message}"
        }

        val loc = fresh ?: cached
        if (loc == null) return null to "没取到定位（${timeoutMs / 1000}s 内没有位置回报；可能室内无信号）"
        val src = if (fresh != null) "实时定位" else "上次缓存"
        return Fix(loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy else null, src) to ""
    }

    /** 逆地理编码：① OSM/Nominatim（免 key）→ ② 系统 Geocoder；都拿不到 ⇒ null */
    private fun reverse(ctx: Context, lat: Double, lon: Double): String? {
        // ① OSM / Nominatim（免 key）
        runCatching {
            val q = "https://nominatim.openstreetmap.org/reverse?lat=$lat&lon=$lon&format=json&accept-language=zh&zoom=18"
            val c = (URL(q).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "Nephari/0.8.40 (Android)")
            }
            val body = c.inputStream.bufferedReader().use { it.readText() }
            c.disconnect()
            val o = JSONObject(body)
            val a = o.optJSONObject("address") ?: return@runCatching null
            val parts = listOf("state", "city", "municipality", "county", "district", "suburb", "town", "village", "road", "neighbourhood")
                .mapNotNull { k -> a.optString(k).takeIf { s -> s.isNotBlank() } }
                .distinct()
                // ★★ r281：只取前 4 级（省/市/区/街道）—— Nominatim 会把 POI 也列出来，全串上是「一长串地名」✗
                .take(4)
            if (parts.isEmpty()) null else parts.joinToString("")
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }

        // ② 系统 Geocoder（国内 ROM 常不可用 ⇒ 失败就退）
        runCatching {
            @Suppress("DEPRECATION")
            val lst: List<Address>? = android.location.Geocoder(ctx, Locale.CHINA).getFromLocation(lat, lon, 1)
            val addr = lst?.firstOrNull() ?: return@runCatching null
            val bits = (0..addr.maxAddressLineIndex).mapNotNull { addr.getAddressLine(it) }
            bits.joinToString("").ifBlank {
                listOfNotNull(addr.adminArea, addr.locality, addr.subLocality, addr.thoroughfare)
                    .distinct().joinToString("")
            }
        }.getOrNull()?.takeIf { it.isNotBlank() }?.let { return it }

        return null
    }
}
