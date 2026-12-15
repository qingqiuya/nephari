package top.nephari.tools

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Looper
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import top.nephari.Prefs
import java.net.URLEncoder
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit

/**
 * ★★ r184 · 天气（`local_weather`）＋ 位置来源 —— 2026-09-27 作者
 *
 * 口径来源：内部设计文档 §改造队列 `r184`
 *   ① 数据源 = **Open-Meteo**（★ **免费、免 key** —— ✗ 不引任何付费服务）
 *      · 地理编码 `https://geocoding-api.open-meteo.com/v1/search`
 *      · 预报     `https://api.open-meteo.com/v1/forecast`
 *   ② 位置来源两档（★ 归 B 组：**系统权限就是闸**）
 *      · 手动城市（**默认**、零权限）
 *      · **取一次**粗定位（`ACCESS_COARSE_LOCATION`；**用户开了权限才用**）
 *      ⇒ 用系统 `LocationManager` **按需取一次**（✗ 不引 Play 服务等第三方）
 *      ⇒ 没给权限 / 开关关着 ⇒ **如实报「没位置权限」＋给跳转去授权**（✗ 不假装有位置）
 *      ⇒ ✗ 不后台定位、✗ 不申请 `ACCESS_BACKGROUND_LOCATION`
 *
 * ★ 联网在 **App 侧**（不走沙盒）✓；失败/超时**如实报**（✗ 不编天气）
 */
object Weather {

    private const val GEO = "https://geocoding-api.open-meteo.com/v1/search"
    private const val FC = "https://api.open-meteo.com/v1/forecast"

    /** 单次调用预算：连接 6s / 读 8s / 总 12s（慢就如实报超时，不干等） */
    private val http: OkHttpClient by lazy {
        OkHttpClient.Builder()
            .connectTimeout(6, TimeUnit.SECONDS)
            .readTimeout(8, TimeUnit.SECONDS)
            .callTimeout(12, TimeUnit.SECONDS)
            .build()
    }

    // ---------------- 位置（B 组：系统权限就是闸） ----------------

    fun hasCoarsePerm(ctx: Context): Boolean = runCatching {
        ctx.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
    }.getOrDefault(false)

    /** 系统定位开关（不是权限；权限给了但开关关着也取不到） */
    fun locationEnabled(ctx: Context): Boolean = runCatching {
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) lm.isLocationEnabled
        else lm.isProviderEnabled(LocationManager.GPS_PROVIDER) ||
            lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER)
    }.getOrDefault(false)

    private data class Fix(val lat: Double, val lon: Double, val acc: Float?, val src: String)

    /**
     * ★ **取一次**粗定位（按需，不订阅、不留后台）。
     * @return (fix, errText)；fix == null ⇒ errText 里有**如实原因**
     */
    private fun coarseOnce(ctx: Context, timeoutMs: Long = 9000): Pair<Fix?, String> {
        val lm = runCatching { ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager }.getOrNull()
            ?: return null to "这台机器没有定位服务（LocationManager 拿不到）"
        if (!locationEnabled(ctx)) return null to "系统「位置信息」开关关着（给了权限也取不到 —— 去设置里打开）"
        val providers = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
            .filter { runCatching { lm.isProviderEnabled(it) }.getOrDefault(false) }
        if (providers.isEmpty()) return null to "没有可用的定位提供者（网络定位 / GPS 都关着）"

        // 先看有没有缓存定位（可能立刻就有）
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
                val cs = android.os.CancellationSignal()
                val ex = Executor { r -> r.run() }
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
        val src = if (fresh != null) "实时" else "上次缓存"
        return Fix(loc.latitude, loc.longitude, if (loc.hasAccuracy()) loc.accuracy else null, src) to ""
    }

    /** 只取一次并落盘（给设置页「取一次粗定位」按钮用）；返回给用户看的一句话 */
    fun grabCoarseOnce(ctx: Context): String {
        if (!hasCoarsePerm(ctx))
            return "没位置权限（ACCESS_COARSE_LOCATION 未授予）⇒ 没取。请点「去授权」给「大致位置」权限。"
        val (fix, err) = coarseOnce(ctx)
        if (fix == null) return "取粗定位失败：$err —— 如实报（没编位置）"
        Prefs.weatherLat = fix.lat
        Prefs.weatherLon = fix.lon
        Prefs.weatherLocAt = System.currentTimeMillis()
        return "已取到一次粗定位：${fmtCoord(fix.lat)}, ${fmtCoord(fix.lon)}" +
            (fix.acc?.let { "（精度约 ${it.toInt()} m · ${fix.src}）" } ?: "（${fix.src}）")
    }

    // ---------------- 工具入口 ----------------

    private data class Geo(val lat: Double, val lon: Double, val label: String)

    /** `local_weather` 的实现（由 LocalTools.run 派发过来） */
    fun run(ctx: Context?, argsJson: String?): String {
        if (ctx == null) return "本地工具没接上 App 上下文 —— 如实失败（App 未初始化）"
        val o = runCatching { JSONObject(argsJson ?: "{}") }.getOrNull() ?: JSONObject()
        val days = o.optInt("days", 0).takeIf { it in 1..7 } ?: 4

        // ① 显式坐标（lat + lon）
        val lat = numOrNull(o.opt("lat"))
        val lon = numOrNull(o.opt("lon"))
        if (lat != null && lon != null) {
            return fetchAndFormat(lat, lon, "坐标 ${fmtCoord(lat)},${fmtCoord(lon)}", days)
        }

        // ② 来源：参数 source 覆盖 > 设置里的默认
        val src = o.optString("source").trim().lowercase().ifBlank { Prefs.weatherSource }
        val useCoarse = src.startsWith("coarse") || src == "gps" || src.contains("定位")

        if (!useCoarse) {
            // 手动城市（默认、零权限）
            val city = o.optString("city").trim().ifBlank { o.optString("arg").trim() }
                .ifBlank { Prefs.weatherCity }.trim()
            if (city.isBlank())
                return "还没设默认城市（设置 → 本地工具 → 天气），也没给 `city` 参数 ⇒ 查不了（如实报）"
            val (g, gerr) = geocode(city)
            if (g == null) return "查城市「$city」失败：$gerr —— **如实报，不编天气** ✗"
            return fetchAndFormat(g.lat, g.lon, g.label, days)
        }

        // ③ 取一次粗定位（**要权限**）
        if (!hasCoarsePerm(ctx)) {
            return "**没位置权限**（ACCESS_COARSE_LOCATION 未授予）⇒ 取不了粗定位，**也不假装有位置** ✗\n" +
                "★ 两条路（任选）：\n" +
                "  ① 设置 → 本地工具 → 天气：位置来源改回**手动城市**（零权限）；\n" +
                "  ② 或点那里的「**去授权**」给「大致位置」权限（**只取一次**，不用后台定位）。"
        }
        if (!locationEnabled(ctx)) {
            return "**系统「位置信息」开关关着** ⇒ 取不到位置（权限给了也没用）。\n" +
                "★ 请到系统设置里打开「位置信息」，或把位置来源改回**手动城市**。"
        }
        val (fix, lerr) = coarseOnce(ctx)
        if (fix == null) return "取粗定位失败：$lerr —— **如实报**（没编位置，也没编天气）"
        Prefs.weatherLat = fix.lat
        Prefs.weatherLon = fix.lon
        Prefs.weatherLocAt = System.currentTimeMillis()
        val acc = fix.acc?.let { " · 精度约 ${it.toInt()} m" } ?: ""
        return fetchAndFormat(fix.lat, fix.lon, "粗定位 ${fmtCoord(fix.lat)},${fmtCoord(fix.lon)}（${fix.src}$acc）", days)
    }

    // ---------------- Open-Meteo ----------------

    private fun geocode(city: String): Pair<Geo?, String> {
        // ★★ 实测（2026-09-27）：Open-Meteo 的地名库对**裸名**会漏掉大城市 ——
        //   查裸名可能只回几个同名小镇，漏掉目标大城市；
        //   加个「市」后能正确命中该市。
        //   ⇒ 中文名（含 CJK）不带“市”后缀时，**追加“市”再查一次**，两次结果合并后**按人口挑最大的**。
        val variants = LinkedHashSet<String>()
        variants += city
        if (city.any { it.code > 0x7F } && !city.endsWith("市")) variants += city + "市"

        var best: JSONObject? = null
        var bestPop = -1.0
        var lastErr = ""
        for (v in variants) {
            val url = "$GEO?name=" + URLEncoder.encode(v, "UTF-8") + "&count=10&language=zh&format=json"
            val (body, err) = httpGet(url)
            if (body == null) { lastErr = err; continue }
            val j = runCatching { JSONObject(body) }.getOrNull() ?: continue
            val arr = j.optJSONArray("results") ?: continue
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val pop = r.optDouble("population", 0.0)
                val cur = best
                if (cur == null || pop > bestPop) { best = r; bestPop = pop }
            }
        }
        val r = best ?: return null to (lastErr.ifBlank { "查不到城市「$city」（Open-Meteo 没匹配）" })
        val la = r.optDouble("latitude", Double.NaN)
        val lo = r.optDouble("longitude", Double.NaN)
        if (la.isNaN() || lo.isNaN()) return null to "地理编码缺坐标"
        val label = listOf(r.optString("name"), r.optString("admin1"), r.optString("country"))
            .filter { it.isNotBlank() }.distinct().joinToString(" · ")
        return Geo(la, lo, label.ifBlank { city }) to ""
    }

    private fun fetchAndFormat(lat: Double, lon: Double, label: String, days: Int): String {
        val url = "$FC?latitude=${fmtCoord(lat)}&longitude=${fmtCoord(lon)}" +
            "&current=temperature_2m,relative_humidity_2m,apparent_temperature,precipitation,weather_code,wind_speed_10m" +
            "&daily=weather_code,temperature_2m_max,temperature_2m_min,precipitation_probability_max" +
            "&timezone=auto&forecast_days=$days"
        val (body, err) = httpGet(url)
        if (body == null) return "取天气失败（$label）：$err —— **如实报，不编天气** ✗"
        val j = runCatching { JSONObject(body) }.getOrNull() ?: return "天气返回不是 JSON（$label）—— 如实报"
        val cur = j.optJSONObject("current") ?: return "天气返回缺 current（$label）—— 如实报"
        val daily = j.optJSONObject("daily")

        val sb = StringBuilder()
        sb.append("地点：").append(label).append('\n')
        sb.append("数据源：Open-Meteo（免费免 key）\n")
        sb.append("—— 当前天气 ——\n")
        sb.append("天气：").append(wmo(cur.optInt("weather_code", -1))).append('\n')
        sb.append("气温：").append(fmtT(cur.optDouble("temperature_2m", Double.NaN)))
            .append("（体感 ").append(fmtT(cur.optDouble("apparent_temperature", Double.NaN))).append("）\n")
        sb.append("湿度：").append(jiffy(cur.optDouble("relative_humidity_2m", Double.NaN), "%")).append('\n')
        sb.append("风：").append(jiffy(cur.optDouble("wind_speed_10m", Double.NaN), " km/h")).append('\n')
        sb.append("降水（当前）：").append(jiffy(cur.optDouble("precipitation", Double.NaN), " mm")).append('\n')

        if (daily != null) {
            val times = daily.optJSONArray("time")
            val codes = daily.optJSONArray("weather_code")
            val maxs = daily.optJSONArray("temperature_2m_max")
            val mins = daily.optJSONArray("temperature_2m_min")
            val pops = daily.optJSONArray("precipitation_probability_max")
            if (times != null && times.length() > 0) {
                sb.append("—— 未来几天简报 ——\n")
                for (i in 0 until times.length()) {
                    val d = times.optString(i)
                    sb.append("· ").append(dDayLabel(d, i)).append(" ")
                        .append(wmo(codes?.optInt(i, -1) ?: -1)).append("  ")
                        .append(fmtT(mins?.optDouble(i, Double.NaN) ?: Double.NaN)).append(" ~ ")
                        .append(fmtT(maxs?.optDouble(i, Double.NaN) ?: Double.NaN))
                    val pop = pops?.optDouble(i, Double.NaN) ?: Double.NaN
                    if (!pop.isNaN()) sb.append("  降水概率 ").append(pop.toInt()).append("%")
                    sb.append('\n')
                }
            }
        }
        return sb.toString().trimEnd()
    }

    private fun httpGet(url: String): Pair<String?, String> = try {
        val req = Request.Builder().url(url).header("User-Agent", "Nephari/0.7.49-weather").build()
        http.newCall(req).execute().use { r ->
            val body = r.body?.string() ?: ""
            if (!r.isSuccessful) null to "HTTP ${r.code}：${body.take(200)}" else body to ""
        }
    } catch (e: java.net.SocketTimeoutException) {
        null to "请求超时（网络慢或不通）"
    } catch (e: java.io.IOException) {
        null to "网络错误：${e.message}"
    } catch (e: Throwable) {
        null to "请求异常：${e.javaClass.simpleName}: ${e.message}"
    }

    // ---------------- 小工具 ----------------

    private fun numOrNull(v: Any?): Double? = when (v) {
        null -> null
        is Number -> v.toDouble()
        is String -> v.trim().toDoubleOrNull()
        else -> null
    }

    private fun fmtCoord(d: Double): String = String.format(Locale.ROOT, "%.4f", d)

    private fun fmtT(t: Double): String = if (t.isNaN()) "?" else String.format(Locale.ROOT, "%.1f℃", t)

    private fun jiffy(v: Double, unit: String): String = if (v.isNaN()) "?" else String.format(Locale.ROOT, "%.1f%s", v, unit)

    private fun dDayLabel(date: String, i: Int): String = when (i) {
        0 -> "$date（今天）"
        1 -> "$date（明天）"
        2 -> "$date（后天）"
        else -> date
    }

    /** WMO weather code → 中文（Open-Meteo 用 WMO 4677） */
    private fun wmo(code: Int): String = when (code) {
        0 -> "晴"
        1 -> "大部晴朗"
        2 -> "局部多云"
        3 -> "阴"
        45 -> "雾"
        48 -> "雾凇"
        51 -> "小毛毛雨"; 53 -> "中毛毛雨"; 55 -> "大毛毛雨"
        56 -> "冻毛毛雨（轻）"; 57 -> "冻毛毛雨（重）"
        61 -> "小雨"; 63 -> "中雨"; 65 -> "大雨"
        66 -> "冻雨（轻）"; 67 -> "冻雨（重）"
        71 -> "小雪"; 73 -> "中雪"; 75 -> "大雪"; 77 -> "雪粒"
        80 -> "小阵雨"; 81 -> "中阵雨"; 82 -> "大阵雨"
        85 -> "小阵雪"; 86 -> "大阵雪"
        95 -> "雷阵雨"
        96 -> "雷阵雨伴小冰雹"; 99 -> "雷阵雨伴大冰雹"
        else -> "未知（code=$code）"
    }
}
