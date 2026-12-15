package top.nephari.tools

import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.usage.UsageEvents
import android.app.usage.UsageStatsManager
import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.PowerManager
import android.os.SystemClock
import android.provider.AlarmClock
import android.provider.CalendarContract
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.Prefs
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.TimeZone

/**
 * ★★ r179 · 本地工具（`local` 域）
 *
 * 口径（作者 2026-09-27 02:28）：
 *   · 「**先做接口和开关**」⇒ 本轮重点 = **工具面（接口 / 注册 / 开关接线）** ＋ **一页「本地工具」单开关页**
 *   · 「本地工具」页形态（每个工具一行：名称 / 一句说明 / 右侧开关，无图标）
 *   · ★ r188（2026-09-27）：**JS 已落主线** —— 内置 QuickJS（native），工具名 `local_js`
 *     （作者 03:28「js 可以落主线 这东西可以轻量调用也不错 给模型一个选择」）
 *
 * ★ 唯一的闸（开关语义）：开关**关掉** ⇒
 *   ① 该工具**根本不注册进给模型的清单**（`ToolRegistry.declarations` 里没有它）
 *   ② **被调用时如实拒**（`ToolRegistry.runTool` 明说“开关关着”，而不是拿档位当借口）
 *   ⇒ **不许静默放行、不许假装成功** ✗
 * ★ 单一路径：声明与派发**都只走** `ToolRegistry`（别的入口一律从它进，无旁路）。
 */
enum class LocalTool(
    /** 展示用 id */
    val id: String,
    /** 给模型的工具名 */
    val tool: String,
    /** 人话名（设置页标题） */
    val label: String,
    /** 一句说明（设置页副标题） */
    val desc: String,
) {
    TIME("time", "local_time", "时间信息", "报当前日期 / 星期 / 时刻 / 时区"),
    // ★★ 2026-10-17（B7）：**定时提醒**（App 自己的日程，不是系统闹钟）
    //   分工：local_clock 改**系统闹钟**（会响系统闹钟）；local_reminder 是 Nephari 的提醒
    //   —— 到点弹通知，点开就是新会话并预填那句话。
    // ★★ 2026-10-17（B9 · 作者）：**音频转文字**（百炼 qwen-audio-3.0-asr-flash）
    TRANSCRIBE("transcribe", "local_transcribe", "音频转文字", "把一段音频/视频音轨转成文字（百炼 ASR；离线不转）"),
    REMINDER("reminder", "local_reminder", "定时提醒", "给用户设一条 Nephari 提醒（到点弹通知，点开=新会话并预填）"),
    // ★★ r182：时钟（闹钟 / 计时器 / 秒表 三合一）—— 零权限；秒表自己用单调时钟算
    CLOCK("clock", "local_clock", "时钟", "闹钟 / 计时器 / 秒表（三合一；秒表自己算，零权限）"),
    // ★ 文字转语音：**接到 r174 的 `text_to_speech` 同一条线**（AgentEvent.Speak + TtsManager，实现一字未改）
    TTS("tts", "local_tts", "文字转语音", "把一段文字读出来（后台播 + 挂语音条；接 r174 的朗读线）"),
    ASK("ask", "local_ask", "询问用户", "在消息流里出一张**内联问答卡**（★ 填了的=答、没填的=跳过；不阻塞，你拿到答案或「没拿到答案」后再继续）"),
    CLIPBOARD("clipboard", "local_clipboard", "剪贴板", "读写剪贴板纯文本（Android 10+ 要亮屏 + 有焦点）"),
    // ★★ r185：应用信息（★ 把 r179 的 `local_screen_time` **并进来** ⇒ 一个工具、kind=usage）
    //   · list（已安装应用列表 · 零权限；全量可见靠 Manifest 的 QUERY_ALL_PACKAGES）
    //   · usage（屏幕使用时间 · 要「使用情况访问」特殊权限）· foreground（当前前台 · 同那个权限）
    //   ★ 边界如实：读不到「谁在运行」（Android 从 5.1 起没有公开 API 列运行中进程）
    APPS("apps", "local_apps", "应用信息", "已安装应用列表 / 屏幕使用时间 / 当前前台（三合一）"),
    CALENDAR("calendar", "local_calendar", "日历", "查询 / 创建日历事件（要日历运行时权限）"),
    // ★★ r184：天气（Open-Meteo 免费免 key；位置来源 = 手动城市[默认]/取一次粗定位[要权限]）
    WEATHER("weather", "local_weather", "天气", "当前天气 ＋ 未来几天简报（Open-Meteo；手动城市或取一次粗定位）"),
    // ★★ r279（A2）：位置信息（`local_location`）—— **默认关**（作者拍过「加！」）
    //   · 能力 = 取一次粗定位 ＋ 逆地理编码（OSM/Nominatim 优先·系统 Geocoder 回退）⇒ 城市＋地名
    //   · ★ 隐私口径：默认关 · 用一次取一次 · ✗ 后台/✗ 前台服务/✗ 自动上报 · 坐标/地名 ✗ 进日志
    LOCATION("location", "local_location", "定位", "取一次粗定位 ＋ 逆地理编码，报城市/地名（★默认关）"),
    // ★★ r288：WiFi 信息（`local_wifi`）—— 当前 WiFi 名（SSID）/ 信号 / 是否计费 / 是否已连 / 网络类型
    //   · ★ SSID 要**定位权限**（Android 10+）⇒ 没授权**如实说「要定位权限」**（✗ 不谎报成「WiFi」）
    //   · ★ 默认关（与 local_location 一致）；✗ 不能程序化开/关 WiFi ⇒ 如实说「请你自己开」
    WIFI("wifi", "local_wifi", "WiFi 信息", "当前 WiFi 名（SSID）/ 信号 / 是否计费 / 是否已连 / 网络类型（★ SSID 要定位权限·默认关）"),
    // ★★ r189：「零权限」一批（7 个）—— 全部零权限；不给单独开关（归域总闸）
    DEVICE("device", "local_device", "设备信息", "设备 / 存储 / 电量（Build · StatFs · BatteryManager；零权限）"),
    VOLUME("volume", "local_volume", "音量", "读 / 调音量、静音（AudioManager；改了就是改了·没撤销）"),
    NIGHT_MODE("night_mode", "local_night_mode", "深色模式", "切系统深色 / 浅色 / 自动（UiModeManager；个别 ROM 可能不生效）"),
    TORCH("torch", "local_torch", "手电筒", "开 / 关手电筒（CameraManager；改了就是改了·没撤销）"),
    SENSORS("sensors", "local_sensors", "传感器", "列出 / 读取传感器（朝向·光感·气压·加速度…；零权限）"),
    OPEN("open", "local_open", "打开界面", "打开 App / 拨号 / 导航 / 分享（打开界面，不是静默完成）"),
    IR("ir", "local_ir", "红外", "列载波 / 发红外（ConsumerIrManager；没红外器就如实报 ✗）"),
    // ★★ r190：B 组「一次运行时权限」一批（5 个）—— 闸 = 系统权限本身（没授权 ⇒ 如实报 + 给跳转）
    CONTACTS("contacts", "local_contacts", "联系人", "搜 / 读联系人姓名·电话（要 READ_CONTACTS；只读姓名/电话，不外倒全量）"),
    MEDIA("media", "local_media", "媒体", "列图片 / 音频的名·大小·时间（要读媒体权限；✗ 不读内容）"),
    BLUETOOTH("bluetooth", "local_bluetooth", "蓝牙", "列已配对 / 限时扫描（要 BLUETOOTH_CONNECT/SCAN；扫描到点必停）"),
    CAMERA("camera", "local_camera", "相机", "弹系统相机拍一张（★ 零权限 ACTION_IMAGE_CAPTURE；✗ 不做免界面拍照）"),
    CALL("call", "local_call", "拨号", "弹拨号盘带上号码（★ 只 ACTION_DIAL；✗ 不直接拨 ACTION_CALL）"),
    // ★★ r188：JS（内置 QuickJS native 引擎）—— 进程内纯计算 / JSON 变换，✗ **不是隔离层**
    JS("js", "local_js", "JS 计算", "内置 QuickJS 跑纯计算 / JSON 变换的小脚本（进程内，非隔离层）"),
    // ★★ 乙-14（r205）· C 组 —— 两个都是**特殊权限**（闸 = 系统权限本身；弹框要不到，要手点去系统页授）
    NOTIFICATIONS("notifications", "local_notifications", "读通知", "读最近通知（时间/应用/标题/文本；只读用户可见；要「通知使用权」）"),
    DND("dnd", "local_dnd", "勿扰", "读 / 切勿扰模式（要「勿扰访问」特殊权限；改完读回确认）"),
    // ★★ 2026-10-17（作者「模型驱动」）：**时间轴** —— 把手里这件事挂起，到点自己接着干
    //   不是"定时任务"：条目由**模型自己**排，到点后台续跑同一轮，结果推通知；人只看到结果。
    LATER("later", "local_later", "过会儿继续", "把当前这件事挂起：after=10m / 2h / 21:30，note=到点做什么。到点后台接着干并通知你"),
    // ★★ 2026-10-17（模型驱动 · 2）：**环境快照** —— 充电/电量/屏幕/网络/前台 App/最近通知，模型想知道时自己查
    ENV("env", "local_env", "环境快照", "充电/电量/屏幕/网络/前台 App/最近通知（只读；缺权限如实说）"),
    // ★★ 2026-10-17（模型驱动 · 3）：**看图闭环** —— 截屏 → 视觉模型 → 把看到的当工具结果回到同一轮
    LOOK("look", "local_look", "看屏幕", "截一张当前屏幕交给看图模型看，回答 question（拿不到图就退回读界面树）"),
    // ★★ 2026-10-17（作者）：**后台长任务** —— 把一段活丢到后台跑，完成推通知
    BG("bg", "local_bg", "后台任务", "把一段任务丢到后台跑（不占这轮），完成推通知。参数：prompt"),
    // ★★ 2026-10-17（作者）：**做梦**（记忆整理）—— 提炼最近对话里值得长期记住的东西
    DREAM("dream", "local_dream", "做梦（记忆整理）", "整理最近 24h 对话：提炼值得长期记住的，写进记忆库（自带去重/合并）"),
    WATCH("watch", "local_watch", "条件监控", "盯着一个条件：每隔 N 分钟查一次，满足就汇报并结束；默认最多盯 2 小时"),
    PDF("pdf", "local_pdf", "PDF 读取", "按页读 PDF：info（几页/有无文本层）/ text（读指定页）/ render（扫描页渲染成图交给看图模型）"),
    ;

    companion object {
        fun byToolName(n: String): LocalTool? = entries.firstOrNull { it.tool == n }
        fun byId(id: String): LocalTool? = entries.firstOrNull { it.id == id }
    }
}

    /**
     * ★★ 2026-10-17（模型驱动）：`local_later` —— 把当前任务挂起，到点由后台服务续跑。
     * 参数：`after`（10m / 2h / 21:30）+ `note`（到点要做什么）。
     * ★ 挂在哪条会话上：取引擎当前轮次的 convId（[AskBus.currentConvId]），没有就 0（新会话）。
     */
    private fun later(ctx: android.content.Context?, argsJson: String?): String {
        if (ctx == null) return "工具不可用：local_later（App 上下文未就绪）"
        val o = runCatching { JSONObject(argsJson ?: "{}") }.getOrElse { JSONObject() }
        val after = o.optString("after").ifBlank { o.optString("when") }.trim()
        val note = o.optString("note").ifBlank { o.optString("text") }.trim()
        if (note.isBlank()) return "缺少参数 note（到点要做什么）"
        val at = parseWhen(after) ?: return "看不懂时间「$after」—— 用 10m / 2h / 21:30 这种写法"
        val conv = runCatching { top.nephari.tools.AskBus.currentConvId }.getOrNull() ?: 0L
        val d = top.nephari.notif.DeferredStore.add(conv, at, note)
        top.nephari.notif.DeferredAlarms.schedule(ctx, d)
        val fmt = android.text.format.DateFormat.format("MM-dd HH:mm", at)
        return "已排好：$fmt（约 ${'$'}{maxOf(0L, (at - System.currentTimeMillis()) / 60000)} 分钟后）继续「$note」。" +
            "到点我会在后台接着干，做完推一条通知给你；不用你在场。"
    }

    /** 解析"多少分钟"：`10` / `5m` / `1h`（非法回默认） */
    private fun parseMinutes(s: String, def: Int): Int {
        val t = s.trim().lowercase()
        if (t.isBlank()) return def
        Regex("^(\\d+)\\s*([smh])?$").find(t)?.let { m ->
            val n = m.groupValues[1].toIntOrNull() ?: return def
            val unit = m.groupValues[2]
            return when (unit) { "s" -> (n / 60).coerceAtLeast(1); "h" -> n * 60; else -> n }
        }
        return def
    }

    /** 解析时间：`90s` / `10m` / `2h` / `21:30`（今天或明天最近的） */
    private fun parseWhen(after: String): Long? {
        if (after.isBlank()) return null
        val now = System.currentTimeMillis()
        Regex("^(\\d+)\\s*([smhSMH])$").find(after)?.let { m ->
            val n = m.groupValues[1].toLongOrNull() ?: return null
            val unit = when (m.groupValues[2].lowercase()) { "s" -> 1000L; "m" -> 60_000L; else -> 3_600_000L }
            return now + n * unit
        }
        Regex("^(\\d{1,2}):(\\d{2})$").find(after)?.let { m ->
            val h = m.groupValues[1].toIntOrNull() ?: return null
            val mi = m.groupValues[2].toIntOrNull() ?: return null
            if (h > 23 || mi > 59) return null
            val c = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, h); set(java.util.Calendar.MINUTE, mi)
                set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
            }
            if (c.timeInMillis <= now) c.add(java.util.Calendar.DAY_OF_YEAR, 1)
            return c.timeInMillis
        }
        return null
    }

/**
 * 本地工具的**实现 + 给模型的 schema**。
 * 需要 Context 的三个工具（剪贴板 / 屏幕时间 / 日历）靠 [init] 接上 App 上下文。
 */
object LocalTools {

    private const val TAG = "NephariLocal"

    // ★★ r193（乙-2）：**不再硬等 120s** —— 见下面的 `ask()`（改成「立即返回待确认标记 + 内联卡」）

    private var appCtx: Context? = null

    fun init(ctx: Context) { appCtx = ctx.applicationContext }

    // ---------------- ★★ r182：域总闸 ＋ 能力清单（形态定稿） ----------------
    //   口径（作者 2026-09-27 02:59「行 听你的」⇒ 取①）：
    //     · ✗ **不给单独开关**（r179 那 6 个已拆掉）—— 只有**一个「本地工具」域总闸**（默认开）
    //     · 总闸关 ⇒ 这批工具**都不进模型清单** ＋ 调用**如实拒**
    //     · 零权限无隐私项（时间/时钟/TTS/询问）⇒ **无闸**（就是 App 的本事）
    //     · 要权限 / 碰隐私（剪贴板/屏幕时间/日历…）⇒ ★ **系统权限本身就是闸**
    //       （不给权限＝用不了，**如实报** + 给跳转）—— ✗ 不自造第二套 per-tool 开关

    enum class Cap { OK, NEED_PERM, UNAVAILABLE }

    data class CapItem(val tool: LocalTool, val state: Cap, val why: String)

    fun capability(t: LocalTool): CapItem {
        val ctx = appCtx
        return when (t) {
            // ★ 时间轴：不需要任何权限/能力，永远可用（到点由后台服务续跑）
            LocalTool.LATER -> CapItem(t, Cap.OK, "把当前任务挂起，到点自动在后台续跑（零权限）")
            LocalTool.ENV -> CapItem(t, Cap.OK, "只读环境快照；个别项要「使用情况访问」/「通知使用权」，没给会如实说")
            LocalTool.LOOK -> CapItem(t, Cap.OK, "截屏（su→adb）+ 看图模型；拿不到图会退回读界面树")
            LocalTool.BG -> CapItem(t, Cap.OK, "后台跑一段（前台服务 + 完成通知）")
            LocalTool.DREAM -> CapItem(t, Cap.OK, "本地整理记忆（要模型可用）")
            LocalTool.CLOCK ->
                if (ctx != null && canHandle(ctx, AlarmClock.ACTION_SET_ALARM))
                    CapItem(t, Cap.OK, "闹钟/计时器走系统时钟 · 秒表自己算（零通知/零前台服务/零权限）")
                else CapItem(t, Cap.UNAVAILABLE, "这台机器上没有能处理「设闹钟」的时钟 App")
            // ★★ 2026-10-17（B9）：转写要百炼 key（没有就如实说不可用）
            LocalTool.TRANSCRIBE ->
                if (top.nephari.speech.DashScope.key().isNotBlank())
                    CapItem(t, Cap.OK, "走百炼 qwen-audio-3.0-asr-flash（联网；单次 ≤25MB）")
                else CapItem(t, Cap.UNAVAILABLE, "百炼没有 key ⇒ 转写不可用（去「模型（池）」填百炼连接的 Key）")
            // ★★ 2026-10-17（B7）：提醒走 App 自己的 AlarmManager + 通知（不需要系统时钟 App）
            LocalTool.REMINDER ->
                CapItem(t, Cap.OK, "Nephari 自己的提醒：到点弹通知（点开=新会话并预填）；不靠系统时钟 App")
            // ★★ r185：应用信息 —— 列表免权限；使用时间 / 前台要「使用情况访问」
            LocalTool.APPS ->
                if (ctx != null && hasUsageAccess(ctx))
                    CapItem(t, Cap.OK, "列表免权限（QUERY_ALL_PACKAGES 已声明 ⇒ 全量可见）；使用时间/前台：已授权「使用情况访问」")
                else CapItem(
                    t, Cap.NEED_PERM,
                    "列表免权限可用；使用时间 / 前台要「使用情况访问」特殊权限（弹框要不到，必须手点）",
                )
            LocalTool.CALENDAR ->
                if (ctx != null && hasCalendarPerm(ctx)) CapItem(t, Cap.OK, "READ/WRITE_CALENDAR 已授权")
                else CapItem(t, Cap.NEED_PERM, "要 READ_CALENDAR / WRITE_CALENDAR 运行时权限")
            LocalTool.CLIPBOARD ->
                CapItem(t, Cap.OK, "无权限；★ 读要亮屏+锁屏外+本 App 有焦点，缺一读不到（如实报）")
            LocalTool.TTS -> CapItem(t, Cap.OK, "接 r174 朗读线（系统没引擎 ⇒ 如实失败）")
            LocalTool.ASK -> CapItem(t, Cap.OK, "出**内联问答卡**（跟工具调用同一处；不阻塞·可跳过；聊天页不在 ⇒ 如实拒）")
            LocalTool.TIME -> CapItem(t, Cap.OK, "无权限")
            // ★★ r188：JS —— 内置 QuickJS（native），随包而来 ⇒ 恒可用；✗ 不是隔离层（如实写明）
            LocalTool.JS -> CapItem(
                t, Cap.OK,
                "内置 QuickJS（native · 进程内纯计算）· 无文件 / 网络 / 宿主权限 · ✗ 不是隔离层（跑在 App 进程内）"
            )
            // ★★ r279（A2）：定位 —— 默认关（开关在「设置→本地工具」）；开了才谈权限
            LocalTool.LOCATION -> if (!Prefs.locationToolOn)
                CapItem(t, Cap.NEED_PERM, "★ 默认关 —— 到 设置→本地工具 打开「定位」开关（用一次取一次；✗ 不后台）")
            else if (ctx != null && Weather.hasCoarsePerm(ctx))
                CapItem(t, Cap.OK, "已开 ＋ 已授权「大致位置」；用一次取一次（OSM/Nominatim 逆地理优先）")
            else
                CapItem(t, Cap.NEED_PERM, "开关已开，但**没给「大致位置」权限**（点这里去授权）")
            // ★★ r288：WiFi 信息 —— 默认关；SSID 要「定位权限」
            LocalTool.WIFI -> if (!Prefs.wifiToolOn)
                CapItem(t, Cap.NEED_PERM, "★ 默认关 —— 到 设置→本地工具 打开「WiFi 信息」开关（SSID 要定位权限）")
            else if (ctx != null && (
                    LocalPermTools.granted(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) ||
                        LocalPermTools.granted(ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION)
                    )
            )
                CapItem(t, Cap.OK, "已开 ＋ 已授权「定位」；可读 SSID / 信号 / 是否计费 / 网络类型（一次一取）")
            else
                CapItem(t, Cap.NEED_PERM, "开关已开，但**没给「定位」权限**（SSID 拿不到，会如实报；点这里去授权）")
            // ★★ r184：天气 —— 手动城市（零权限）⇒ ✅；切到取一次粗定位而没授权 ⇒ ⚠️ 要权限
            LocalTool.WEATHER -> if (ctx != null && Prefs.weatherSource == "coarse") {
                if (Weather.hasCoarsePerm(ctx))
                    CapItem(t, Cap.OK, "位置来源=取一次粗定位（已授权「大致位置」）；也可改回手动城市")
                else
                    CapItem(t, Cap.NEED_PERM, "位置来源=取一次粗定位，但**没给「大致位置」权限**（给权限，或改回手动城市）")
            } else {
                CapItem(
                    t, Cap.OK,
                    "位置来源=手动城市「" + (Prefs.weatherCity.ifBlank { "（未设）" }) + "」（零权限）· Open-Meteo 免 key",
                )
            }
            // ★★ r189：「零权限」一批（7 个）—— 全部零权限 ⇒ 基本都是 ✅；红外/手电筒按本机硬件如实
            LocalTool.DEVICE -> if (ctx != null &&
                (LocalPermTools.granted(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) ||
                    LocalPermTools.granted(ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION)))
                CapItem(t, Cap.OK, "读设备 / 存储 / 电量（零权限）；kind=wifi 已可读 SSID（有定位权限）")
            else CapItem(
                t, Cap.OK,
                "读设备 / 存储 / 电量（零权限）；★ kind=wifi 的 **SSID 要定位权限**（现未给）⇒ 拿不到 SSID（会如实报）",
            )
            LocalTool.VOLUME -> CapItem(t, Cap.OK, "读 / 调音量、静音（AudioManager）—— 零权限；★ 改了就是改了（没撤销）")
            LocalTool.NIGHT_MODE -> CapItem(t, Cap.OK, "切系统深色 / 浅色 / 自动（UiModeManager）—— 零权限；个别 ROM 可能不生效（以系统为准）")
            LocalTool.TORCH ->
                if (ctx != null && LocalDevTools.hasFlash(ctx))
                    CapItem(t, Cap.OK, "本机有闪光灯；CameraManager.setTorchMode —— 零权限；★ 改了就是改了（没撤销）")
                else CapItem(t, Cap.UNAVAILABLE, "本机没有闪光灯 / 手电筒 ⇒ 用不了")
            LocalTool.SENSORS -> CapItem(t, Cap.OK, "读零权限传感器（朝向 / 光感 / 气压 / 加速度…）；步数 / 心率要权限 ⇒ 不读")
            LocalTool.OPEN -> CapItem(t, Cap.OK, "打开 App / 拨号 / 导航 / 分享 —— 零权限；★ 是「打开界面」，不是静默完成")
            LocalTool.IR ->
                if (ctx != null && LocalDevTools.hasIr(ctx))
                    CapItem(t, Cap.OK, "本机有红外发射器（TRANSMIT_IR 是 normal 权限，声明即授予）")
                else CapItem(t, Cap.UNAVAILABLE, "本机没有红外发射器（hasIrEmitter()=false）")
            // ★★ r190：B 组「一次运行时权限」一批（5 个）—— ★ 闸 = 系统权限本身
            LocalTool.CONTACTS ->
                if (ctx != null && LocalPermTools.granted(ctx, android.Manifest.permission.READ_CONTACTS))
                    CapItem(t, Cap.OK, "已授权 READ_CONTACTS（只读姓名 / 电话，✗ 不外倒全量）")
                else CapItem(t, Cap.NEED_PERM, "要 READ_CONTACTS（读联系人）运行时权限")
            LocalTool.MEDIA -> {
                val miss = if (ctx != null)
                    LocalPermTools.mediaPerms().filter { !LocalPermTools.granted(ctx, it) }
                else LocalPermTools.mediaPerms().toList()
                if (miss.isEmpty()) CapItem(t, Cap.OK, "已授权读媒体（列名 / 大小 / 时间，✗ 不读内容）")
                else CapItem(t, Cap.NEED_PERM, "要读媒体权限（缺：" + miss.joinToString("、") { LocalPermTools.cn(it) } + "）")
            }
            LocalTool.BLUETOOTH -> when {
                // ★★ r288：默认关（与 local_location 一致）
                !Prefs.bluetoothToolOn ->
                    CapItem(t, Cap.NEED_PERM, "★ 默认关 —— 到 设置→本地工具 打开「蓝牙」开关（要 BLUETOOTH_CONNECT）")
                ctx == null -> CapItem(t, Cap.OK, "列已配对（只给名/类型）/ 限时扫描（要 BLUETOOTH_CONNECT / SCAN）")
                !LocalPermTools.hasBtAdapter(ctx) -> CapItem(t, Cap.UNAVAILABLE, "本机没有蓝牙适配器 ⇒ 用不了")
                Build.VERSION.SDK_INT >= Build.VERSION_CODES.S &&
                    LocalPermTools.btPerms().any { !LocalPermTools.granted(ctx, it) } ->
                    CapItem(t, Cap.NEED_PERM, "要 " + LocalPermTools.btPerms().joinToString(" / ") { LocalPermTools.cn(it) })
                else -> CapItem(t, Cap.OK, "列已配对（★ 只给名/类型，✗ 不给 MAC/地址）/ 限时扫描（★ 到点必停；✗ 不连接不传数据）")
            }
            LocalTool.CAMERA ->
                if (ctx != null && LocalPermTools.canHandle(ctx, android.provider.MediaStore.ACTION_IMAGE_CAPTURE))
                    CapItem(t, Cap.OK, "★ 零权限：走系统相机（ACTION_IMAGE_CAPTURE）；✗ 不做免界面拍照")
                else CapItem(t, Cap.UNAVAILABLE, "本机没有能处理拍照的系统相机 App ⇒ 用不了")
            LocalTool.CALL ->
                if (ctx != null && LocalPermTools.canHandle(ctx, Intent.ACTION_DIAL))
                    CapItem(t, Cap.OK, "零权限：只弹**拨号盘**（ACTION_DIAL）；✗ 不直接拨号（不做 ACTION_CALL）")
                else CapItem(t, Cap.UNAVAILABLE, "本机没有能处理拨号的 App ⇒ 用不了")
            // ★★ 乙-14（r205）· C 组 —— 闸 = 系统权限本身（特殊权限；没授权 ⇒ 如实报 + 给跳转）
            LocalTool.NOTIFICATIONS -> when {
                ctx == null -> CapItem(t, Cap.NEED_PERM, "要「通知使用权」特殊权限（弹框要不到，只能手点）")
                !LocalNotifTools.hasNotifAccess(ctx) ->
                    CapItem(t, Cap.NEED_PERM, "要「通知使用权」特殊权限（弹框要不到，只能手点；✗ 不返回空还装成功）")
                !top.nephari.notif.NephariNotificationListener.isConnected() ->
                    CapItem(t, Cap.OK, "已授权「通知使用权」，但监听服务还没连上（稍等 / 关开一次开关）")
                else -> CapItem(t, Cap.OK, "已授权「通知使用权」＋监听服务已连；只读用户可见通知（★ 内容只留内存，不写日志/不落盘）")
            }
            LocalTool.DND ->
                if (ctx != null && LocalNotifTools.hasDndAccess(ctx))
                    CapItem(t, Cap.OK, "已授权「勿扰访问」；可读当前模式 ＋ 切一次（改完**读回确认**）")
                else CapItem(t, Cap.NEED_PERM, "要「勿扰访问」特殊权限（弹框要不到，只能手点）")
            LocalTool.PDF -> CapItem(t, Cap.OK, "PdfBox 逐页抽文字（离线）+ PdfRenderer 渲染扫描页；识图要配看图模型")
            LocalTool.WATCH -> CapItem(t, Cap.OK, "按间隔后台检查条件（前台服务 + 闹钟；到期限自动停）")
        }
    }

    /**
     * ★★ r190：某个工具「要哪些运行时权限」（页面「去授权」按钮据此现申请）。
     *   ★ 只列**真正影响该工具**的运行时权限；零权限工具返回空数组。
     */
    fun runtimePermsFor(t: LocalTool): Array<String> = when (t) {
        LocalTool.CALENDAR -> arrayOf(
            android.Manifest.permission.READ_CALENDAR,
            android.Manifest.permission.WRITE_CALENDAR,
        )
        LocalTool.WEATHER -> arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        // ★★ r279（A2）：定位 —— 取一次粗定位（只要大致位置）
        LocalTool.LOCATION -> arrayOf(android.Manifest.permission.ACCESS_COARSE_LOCATION)
        // ★★ r288：WiFi 信息 —— 读 SSID 要**定位权限**（Android 10+）：申请「精确位置」（系统会一并给大致位置）
        LocalTool.WIFI -> arrayOf(android.Manifest.permission.ACCESS_FINE_LOCATION)
        LocalTool.CONTACTS -> arrayOf(android.Manifest.permission.READ_CONTACTS)
        LocalTool.MEDIA -> LocalPermTools.mediaPerms()
        LocalTool.BLUETOOTH -> LocalPermTools.btPerms()
        // ★ 设备信息本体零权限；kind=wifi 的 **SSID** 要定位权限（拿不到就如实报）
        LocalTool.DEVICE -> arrayOf(
            android.Manifest.permission.ACCESS_FINE_LOCATION,
            android.Manifest.permission.NEARBY_WIFI_DEVICES,
        )
        // ★★ 乙-14（r205）：这两个是**特殊权限**（不是运行时权限）⇒ 页面走「去系统页」跳转，不现申请
        LocalTool.NOTIFICATIONS, LocalTool.DND -> arrayOf()
        else -> arrayOf()
    }

    fun capabilityLines(): String =
        "本地工具域总闸：" + (if (Prefs.localDomainOn) "开" else "关") + "\n" +
            LocalTool.entries.joinToString("\n") { t ->
                val c = capability(t)
                val mark = when (c.state) {
                    Cap.OK -> "✅ 能用"; Cap.NEED_PERM -> "⚠️ 要权限"; Cap.UNAVAILABLE -> "✗ 用不了"
                }
                "· ${t.label}（${t.tool}）$mark —— ${c.why}"
            }

    /** 工具名 → 是不是 TTS 那条线（引擎据此 emit Speak；UI 侧处理与 r174 完全一致） */
    fun isTtsTool(name: String): Boolean = name == LocalTool.TTS.tool

    // ---------------- 给模型的 schema（ToolRegistry 组装用） ----------------

    fun descFor(t: LocalTool): String = when (t) {
        LocalTool.ENV ->
            "【本地工具·环境快照】一次拿到：电量/是否充电 · 屏幕亮不亮/锁没锁 · 网络类型与是否已验证 · " +
                "当前前台 App（要「使用情况访问」）· 最近通知（要「通知使用权」）。" +
                "★ 只读、不自动上报；哪项拿不到会**明确写为什么**。"
        LocalTool.BG ->
            "【本地工具·后台任务】把一段活**丢到后台跑**（前台服务承载，不占当前这一轮），跑完推通知。" +
                "参数：`prompt`（要它做的事）。适合：要跑很久、或你想先回用户一句话再慢慢干。"
        LocalTool.DREAM ->
            "【本地工具·做梦】整理**最近 24 小时对话**：提炼值得长期记住的偏好/决定/事实，写进记忆库" +
                "（`MemoryStore` 自带去重：命中已有条目只会合并，不会覆盖原文）。★ 没新东西就写 0 条。"
        LocalTool.LOOK ->
            "【本地工具·看屏幕】截一张当前屏幕，交给**看图模型**看，把结果作为工具结果返回给你。" +
                "参数：`question`（想问什么；空=描述屏幕+抄下报错）。" +
                "★ 截屏走 su→adb；没有 root 时**退回读界面树**（文本节点，通常也够用）。" +
                "★ **给了 `target`（例如「登录按钮」）= 定位模式**：模型只回结构化位置，我按截图尺寸换成像素，" +
                "直接给你能填进 `ui_click` 的 `xy=x,y`；找不到会如实说 found=false，**不编坐标**。"
        LocalTool.LATER ->
            "【本地工具·过会儿继续】把**当前这件事挂起**，到点我自动在后台接着干，做完推一条通知。" +
                "用于：需要等结果（等部署/等回复/等某个时间点再看）、或要跑很久的任务。" +
                "参数：`after`（10m / 2h / 21:30）+ `note`（到点要做什么，写给未来的自己）。" +
                "★ 到点续跑用的是**同一条会话**，所以你可以直接接着上下文做。"
        LocalTool.TIME ->
            "【本地工具】报当前**日期 / 星期 / 时刻 / 时区**（用本机时区）。"
        LocalTool.TRANSCRIBE ->
            "【本地工具·音频转文字】把一段录音/视频音轨转成文字：给 path（手机侧路径），返回转写文本。" +
                "走百炼 qwen-audio-3.0-asr-flash（要百炼连接里有 key）。★ 离线转不了，如实说。"
        LocalTool.REMINDER ->
            "【本地工具·定时提醒】给用户设一条 Nephari 提醒：到点弹通知，点开就是新会话并预填那句话。" +
                "action=add/list/remove；add 要 title + time(HH:MM) + 可选 text/daily。" +
                "★ 与 local_clock 分工：clock 是**系统闹钟**（会响系统闹钟），reminder 是 **App 内提醒**（不打扰系统时钟）。" +
                "★ 用户说「明天早上八点提醒我…」⇒ 用这个；固定每天的事用 daily=true。"
        LocalTool.CLOCK ->
            "【本地工具·时钟】闹钟 / 计时器 / 秒表 **三合一**，按 `kind` 分派：" +
                "`alarm`（设闹钟：hour 0–23 必填 / minute 0–59 / days 重复星期 1=周日…7=周六 / label 标签）；" +
                "`timer`（设计时器：length 时长秒 / label 标签）；" +
                "`stopwatch`（秒表：action=start|stop|reset|read；★ 本 App 自己用单调时钟算，零通知/零前台服务/零权限，切后台照样走）；" +
                "`open`（打开系统时钟页：which=alarm|timer）。" +
                "★ 闹钟/计时器是**交给系统时钟 App 设**（`AlarmClock.ACTION_SET_ALARM/ACTION_SET_TIMER`，带 SKIP_UI）——" +
                "`SKIP_UI` **各 ROM 行为不一**（小米/澎湃可能仍弹一次确认）⇒ 结果以实际界面为准。" +
                "★ **读不到 / 改不了 / 取消不了**已经设好的闹钟与计时器（系统没公开 API；`DISMISS_*` 只对正在响的有效）" +
                "⇒ 要核对/取消请到系统「时钟」App 里手动做（如实报，不假装）。"
        LocalTool.TTS ->
            "【本地工具】把一段文字**读出来**（TTS 语音合成）。★ 调了它：音频后台播（不占对话），" +
                "并在这条消息下挂一条**语音条**；★ 不是每条消息都带语音，只在你调它时才出。" +
                "★ 接 r174 的朗读线（系统没引擎 ⇒ 如实失败，不假装出声）。"
        LocalTool.ASK ->
            "【本地工具】给用户**弹一张问答卡**，**等他的回答**再继续。" +
                "★ 参数 `questions` 是**数组**：**一次可以问多个问题**；每项含 " +
                "`id`（必填，答案的 key）/ `question`（必填，题面）/ `options`（可选，**建议**选项）/ " +
                "`selection_type`（`text` 自由文本[默认] / `single` 选一个或自己输入 / `multi` 多选＋可加自定义文本）。" +
                "★ `options` 只是**建议**，不是限制 —— 用户在**任何**题型里都能自己输入文本。" +
                "★ **答案以 JSON 返回**：`{\"answers\": {\"<问题id>\": \"<用户回答>\"}}`。" +
                "★ 用户没答（超时 / 关掉卡）⇒ **如实报告没拿到答案**，不要自己编一个。"
        LocalTool.CLIPBOARD ->
            "【本地工具】读写剪贴板**纯文本**。★ 读：Android 10+ 要【亮屏 + 锁屏外 + 本 App 有输入焦点】，" +
                "缺一即读不到（**如实报读不到**，别当成“剪贴板是空的”）。★ 写：直接写。"
        LocalTool.APPS ->
            "【本地工具·应用信息】按 `kind` 分派：" +
                "`list`（**已安装应用列表**：应用名 / 包名 / 版本 / 是否系统应用；★ **零权限**）；" +
                "`usage`（各 App **屏幕使用时间**；要「使用情况访问」特殊权限；没授权 ⇒ **如实报 + 给跳转**）；" +
                "`foreground`（**当前前台是哪个 App**；同 `usage` 那个权限）。" +
                "★ **全量可见**：Manifest 已声明 `QUERY_ALL_PACKAGES` ⇒ Android 11+ 也能列出全部包" +
                "（不声明时系统只让看到一部分 ⇒ 列表会偏少）。" +
                "★ 注：少数 ROM（实测 **MIUI / HyperOS**）即使声明了 `QUERY_ALL_PACKAGES`，仍可能在**系统层**只让看到自己（列表偏少）—— 如实报，这是 ROM 限制。" +
                "★ **边界如实**：**读不到「谁在运行」** —— Android 从 5.1 起**没有公开 API** 能列出运行中进程；" +
                "能查的只有「**当前前台**是哪个 App」（`foreground`）。✗ 别承诺做不到的事。" +
                "参数：`kind`（list / usage / foreground，默认 list）/ `arg`（usage：时间窗 today|7d|24h；list：过滤 user|system，空=全部）。"
        LocalTool.CALENDAR ->
            "【本地工具】**查询 / 创建**日历事件。★ 要 READ_CALENDAR / WRITE_CALENDAR 运行时权限；" +
                "没有 ⇒ **如实说明 + 指去授权**（设置 → 本地工具）。"
        LocalTool.WEATHER ->
            "【本地工具】查天气（数据源 **Open-Meteo · 免费免 key**）。默认用**手动城市**（零权限）；" +
                "也可用**取一次粗定位**（要 ACCESS_COARSE_LOCATION，没给权限 ⇒ **如实报 + 给跳转去授权**，✗ 不假装有位置）。" +
                "输出：**当前天气**（温度 / 体感 / 湿度 / 风 / 降水）＋ **未来几天简报**（高低温 / 降水概率）。" +
                "★ 联网在 **App 侧**；失败 / 超时 **如实报**（✗ 不编天气）。" +
                "参数：`city`（城市名，默认用设置里的手动城市）/ `lat`+`lon`（显式坐标）/ `days`（未来几天，1–7，默认 4）/ `source`（city|coarse，默认取设置）。"
        // ★★ r279（A2）：位置信息（`local_location`）—— 给模型主动问「你在哪」的能力（★默认关）
        LocalTool.LOCATION ->
            "【本地工具】取**一次**当前位置并做**逆地理编码**，返回【城市 ＋ 地名】（如“北京市朝阳区××路”）＋精度。" +
                "★ 什么时候用：用户用**文字**说了他在哪（“我在哪”“定位一下”）而你确实需要位置时。" +
                "★ 隐私：**用一次取一次** —— ✗ 不后台/✗ 不常驻/✗ 不自动上报；没给权限/取不到 ⇒ **如实报原文**，✗ 不编地名、✗ 不猜城市。" +
                "★ 默认**关**（设置→本地工具）；参数：`arg`（可选备用命令，一般不用）。"
        // ★★ r188：JS —— ★ 描述写清「什么时候用它」（给模型一个选择）＋「它不是隔离层」＋与沙盒的分工
        LocalTool.JS ->
            "【本地工具】用内置 **QuickJS（native · 进程内）** 跑一段 JavaScript，**返回最后一个表达式的值**。" +
                "★ 什么时候用它（给模型一个选择）：" +
                "✓ 适合 —— **纯计算 / JSON 变换 / 小脚本**（如求和、map/filter、把一段 JSON 重排成别的形状）；" +
                "✗ 不适合 —— **碰手机 / 读文件 / 联网** ⇒ 那些走**沙盒**（`exec`）与 `host_*`，✗ 不是这里。" +
                "★ **它不是隔离层**（跑在 App 进程内）—— 没有文件系统 / 网络 / 宿主 API，只有纯计算；" +
                "★ 它会**超时**（长任务先想清楚；别指望它跑重活）。" +
                "★ 分工提示：**JSON 查询 / 变换优先用沙盒里的 `jq`**（更稳更省）；" +
                "沙盒里 **awk 是 `mawk`**（✗ 没有 `gensub()` / `asort()` 等 gawk 扩展）。" +
                "★ 限制（如实）：内存 64MB · 栈 256KB · 单次执行超时 10s · 日志 ≤64KB · 结果 ≤1MB；" +
                "返回值**先转成字符串**（对象走 `JSON.stringify`）。" +
                "`console.log/info/warn/error/debug` 会被捕获进 `logs`。"
        // ★★ r189：「零权限」一批（7 个）
        LocalTool.DEVICE ->
            "【本地工具】读**设备 / 存储 / 电量 / WiFi**（按 `kind` 分派）；全是零权限：" +
                "`info`（品牌 / 型号 / 代号 / 系统版本 / SDK / 构建号 / 指纹 / ABI / 屏幕分辨率）；" +
                "`storage`（StatFs 读 /data、共享存储、/system 的总量 / 可用 / 已用）；" +
                "`battery`（BatteryManager：电量%、是否充电、电源来源、健康、温度、电压、电流、**省电模式**）；" +
                "`wifi`（WiFi 开关 / **SSID** / IP / 链接速度 / 信号 / 频率）。" +
                "★ **如实（wifi）**：`ACCESS_WIFI_STATE` 是 normal 权限（声明即授予），" +
                "**但 Android 10+ 读 SSID 要定位权限** —— 没给 ⇒ **SSID 拿不到，如实报「需定位权限」**（✗ 不假装、✗ 不用假 SSID）。" +
                "★ 参数：`kind`（info | storage | battery | wifi，默认 info）。"
        LocalTool.VOLUME ->
            "【本地工具】读 / 调**音量**（AudioManager，零权限）：" +
                "`get`（媒体 / 铃声 / 闹钟 / 通知 / 通话 / 系统 各流量的当前 / 最大值 ＋ 铃声模式）；" +
                "`set`（要 `stream` ＋ `level`，设完**读回**确认）；`mute`（铃声：`arg=on|off|vibrate`）。" +
                "★ 如实：**改了就是改了（没有撤销）** —— 要还原请先记原值再设回去；开着「勿扰」时静音可能被系统拦（会如实报）。"
        LocalTool.NIGHT_MODE ->
            "【本地工具】切**系统深色模式**（UiModeManager，零权限）：`kind=on|off|auto`。" +
                "★ 如实：**个别 ROM 可能不生效** —— 回执写「已请求，实际以系统为准」；" +
                "若本机把该项锁成受保护权限，会**如实报全局改不了**（不假装）。"
        LocalTool.TORCH ->
            "【本地工具】开 / 关**手电筒**（CameraManager.setTorchMode，零权限）：`kind=on|off`。" +
                "★ 回执会**读回真实状态**（TorchCallback）佐证真生效；读不到或与请求不一致都**如实报**。" +
                "★ 如实：**改了就是改了（没有撤销）** —— 要关就再调一次 `kind=off`。"
        LocalTool.SENSORS ->
            "【本地工具】列出 / 读取**传感器**（SensorManager，零权限）：" +
                "`list`（全部传感器：名称 / 类型 / 厂商 / 范围 / 分辨率 / 功耗）；" +
                "`read`（采样约 0.9s，读 加速度 / 陀螺 / 磁场 / 光感 / 气压 / 距离 / 温湿度 / 重力 / 旋转矢量，并用加速度＋磁场算**朝向**）。" +
                "★ 如实：步数 / 心率等**要权限**的传感器**不读**；某传感器本次没读到样本会**如实报**（不当成 0）。"
        LocalTool.OPEN ->
            "【本地工具】**打开界面**（零权限）：`kind=app`（`package` 包名，`getLaunchIntentForPackage`＋`startActivity`）/" +
                "`dial`（`number`，`ACTION_DIAL` 只带号码）/`map`（`query` 或 `lat`＋`lon`，`geo:`）/" +
                "`share`（`text`，`ACTION_SEND` 弹分享面板）。" +
                "★ **如实：这是「打开界面」不是「静默完成」** —— 拨号 / 导航 / 分享都要**用户再点一下**才真正发生。"
        LocalTool.IR ->
            "【本地工具】列载波 / 发**红外**（ConsumerIrManager）：" +
                "`list`（hasIrEmitter ＋ 可用载波频率）；`send`（`freq` 载波频率 Hz ＋ `pattern` 交替的开 / 关时长·微秒，个数须为偶数）。" +
                "★ **如实：本机没有红外发射器（hasIrEmitter()=false）就明说 ✗**，绝不假装能发。" +
                "★ `TRANSMIT_IR` 是 normal 权限（声明即授予）；发出去没有撤销。"
        // ★★ r190：B 组「一次运行时权限」一批（5 个）
        LocalTool.CONTACTS ->
            "【本地工具】搜 / 读**联系人**（按 `kind` 分派）：" +
                "`search`（按 `query` 搜姓名 / 号码，默认） / `read`（列联系人，默认前 20 条）。" +
                "★ 要 **READ_CONTACTS** 运行时权限；没有 ⇒ **如实说明 + 指去授权**（设置 → 本地工具）。" +
                "★ **只读姓名 / 电话**（不读邮箱 / 地址 / 备注）；★ **不全量倒**（`limit` 默认 20、上限 100，超出仅报条数）。" +
                "参数：`kind`（search | read）/ `query`（search 必填）/ `limit`（默认 20，1–100）。"
        LocalTool.MEDIA ->
            "【本地工具】列**媒体**（按 `kind` 分派）：" +
                "`images`（图片，默认）/ `audio`（音频）。" +
                "★ 要 **READ_MEDIA_IMAGES / READ_MEDIA_AUDIO**（Android 13+；<13 走 READ_EXTERNAL_STORAGE）；" +
                "没授权 ⇒ **如实报 + 给跳转**。" +
                "★ **只列名 / 大小 / 时间**（图片另附尺寸、音频附时长），✗ **不读内容**（不取缩略图 / 不把二进制塞进上下文）。" +
                "参数：`kind`（images | audio）/ `limit`（默认 50，1–200）。"
        LocalTool.BLUETOOTH ->
            "【本地工具·蓝牙】读**蓝牙**（按 `kind` 分派）：" +
                "`paired`（**开关状态 ＋ 已配对设备列表**：★ **只给设备名 / 类型**，✗ **不给 MAC / 地址**，默认）/ " +
                "`scan`（**用户主动**的**限时扫描**：到点**必停**，只给名 / 类型 / 信号）。" +
                "★ 要 **BLUETOOTH_CONNECT**（Android 12+；扫描另要 **BLUETOOTH_SCAN**）；没授权 ⇒ **如实报 + 给跳转**；蓝牙没开也如实报。" +
                "★ **做不到（如实）**：**不能程序化开 / 关蓝牙**（Android 13+ 基本禁止）⇒ 只能如实回「请你自己开」，✗ 不返回成功。" +
                "★ ✗ **不许后台 / 定时扫描**（扫描只在**用户主动调用**这一次发生，且限时）；" +
                "★ 只**发现 / 列名**，✗ **不连接、不配对、不传数据**；★ 隐私：✗ 不写日志 · ✗ 不进备份。" +
                "参数：`kind`（paired | scan）/ `seconds`（scan 时长秒，默认 8，3–20）。"
        LocalTool.WIFI ->
            "【本地工具·WiFi 信息】读**当前 WiFi 的状态**：**WiFi 名（SSID）** / 信号强度 / 是否计费（metered）/ " +
                "是否已连 / 网络类型（WiFi / 蜂窝 / 以太网 / 无网）。" +
                "★ 什么时候用：用户问「连的什么 WiFi / 信号怎么样 / 是不是在用流量」时。" +
                "★ **如实（关键）**：**Android 10+ 读 SSID 要「定位权限」** —— 没给定位权限 ⇒ **SSID 拿不到**，" +
                "**如实说「要定位权限」**（✗ **不谎报成 WiFi 名 / ✗ 不编 SSID**）；其余字段照常给。" +
                "★ **做不到（如实）**：**不能程序化开 / 关 WiFi**（Android 10+ 基本禁止）⇒ 只能如实回「请你自己开」（✗ 不返回成功）。" +
                "★ 隐私：一次一取 · ✗ 不写日志 · ✗ 不进备份；参数：`arg`（可选，一般不用）。"
        LocalTool.CAMERA ->
            "【本地工具·相机】★ **零权限**：弹**系统相机**拍一张（`ACTION_IMAGE_CAPTURE`）—— " +
                "返回 `kind=capture`。★ **不是免界面拍照**（✗ 不做后台偷拍）：相机界面是系统弹的，**拍照由用户完成**；" +
                "本工具等相机回结果（最多 90s），拍完把**图片存到 App 私有目录**并回路径 / 大小 / 尺寸（可交给模型看）。" +
                "★ 未拍到 / 用户取消 ⇒ **如实报**（不假装拍到）。参数：`kind`（capture，默认）。"
        LocalTool.CALL ->
            "【本地工具·拨号】★ **只弹拨号盘**（`ACTION_DIAL` 带上号码）—— **不会拨出去**，要用户自己按拨打键。" +
                "★ **零权限**。★ **不做 `ACTION_CALL`（直接拨）**（误拨风险；“会真做事”的一律交用户点确认）。" +
                "参数：`number`（要拨的号码）。"
        // ★★ 乙-14（r205）· C 组
        LocalTool.NOTIFICATIONS ->
            "【本地工具·读通知】读**最近通知**（时间 / 应用名 / 标题 / 文本）。按 `kind` 分派：" +
                "`list`（读最近通知，默认）/ `recent`（同 list；可用 `app` 按应用过滤）。" +
                "★ **要「通知使用权」特殊权限**（弹框要不到，只能让用户去系统页手点）；没授权 ⇒ **如实报 + 给跳转**（✗ 不返回空还装成功）。" +
                "★ 只读**用户可见**的通知（跳过分组汇总 / 锁屏不显示的内容）；只列**最近**（`limit` 默认 30，上限 100）。" +
                "★ **做不到**：✗ 自动朗读 / ✗ 转发 / ✗ 改通知内容（那是别的功能，不是本工具）。" +
                "★★ **隐私**：通知内容只在本进程内存里用于本次读取 —— **不写日志、不落盘**；" +
                "本工具**返回**里会带标题/文本（这是功能本身），别把它再转写进任何文件 / 日志。" +
                "参数：`kind`（list / recent，默认 list）/ `app`（按应用包名过滤）/ `limit`（默认 30，1–100）。"
        LocalTool.DND ->
            "【本地工具·勿扰】读 / 切**勿扰模式**（Do Not Disturb）。按 `kind` 分派：" +
                "`get`（读当前模式：全部 / 仅优先 / 仅闹钟 / 静音，默认）/ `set`（切一次：`mode`=all|priority|alarms|none；★ 改完**读回确认**）。" +
                "★ **要「勿扰访问」特殊权限**（弹框要不到，只能让用户去系统页手点）；没授权 ⇒ **如实报 + 给跳转**。" +
                "★ **如实**：`set` 会**读回**确认是否真变了（个别 ROM 可能忽略 / 有延迟）；本工具**不会自动复原** —— 要还原请自己把 mode 设回原值。" +
                "参数：`kind`（get / set）/ `mode`（set：all / priority / alarms / none）。"
        LocalTool.WATCH ->
            "【本地工具·条件监控】让后台**每隔 N 分钟查一次某个条件**，满足就汇报并结束。" +
                "参数：`cond`（要盯什么，自然语言）· `every`（分钟，默认 10）· `for`（最多盯多久，如 30m/2h，默认 2h）· `onHit`（达成时做什么，可空）。" +
                "★ 每轮由**你自己**判断满足没（回 `WATCH: DONE` / `WATCH: WAIT`）；★ 别拿它盯秒级变化。"
        LocalTool.PDF ->
            "【本地工具·PDF】按页读 PDF（**模型理解、工具读取**）：`mode=info`（几页、每页多少字、有没有文本层）· " +
                "`mode=text`（读 from..to 页的文字）· `mode=render`（扫描页渲染成图交给看图模型，返回描述）。" +
                "★ **扫描版不用你操心**：`mode=text` 抽出来的字太少时，会**自动**渲染第 1 页交给看图模型读（结果里会标「不是文本层」）；" +
                "只有一页，要更多页请自己用 `mode=render` 指定 from/to。" +
                "参数：`path`、`mode`、`from`、`to`、`max_pages`（render 默认 3）、`question`。★ 别一次读整本：先 info 看结构，再按需读几页。" +
                "★ 需要**精确排版/表格/坐标**时：沙盒里已装好 pymupdf（`python3 -c \"import pymupdf\"` 可用、能联网），" +
                "可以把文件放进 /work 用 exec 跑脚本自己抽。"
    }

    fun propsFor(t: LocalTool): JSONObject = when (t) {
        LocalTool.ENV -> JSONObject()
        LocalTool.BG -> JSONObject()
            .put("prompt", param("string", "丢到后台要做的事"))
        LocalTool.DREAM -> JSONObject()
        LocalTool.LOOK -> JSONObject()
            .put("question", param("string", "想问屏幕上的什么（可空）"))
            .put(
                "target",
                param("string", "要点的东西，例如『登录按钮』；给了就会返回可直接用的点击坐标（ui_click 的 xy=x,y）"),
            )
        LocalTool.LATER -> JSONObject()
            .put("after", param("string", "多久之后 / 什么时刻：10m、2h、21:30"))
            .put("note", param("string", "到点要做什么（一句话，写给未来的自己）"))
        LocalTool.TIME -> JSONObject()
        LocalTool.CLOCK -> JSONObject()
            .put("kind", param("string", "alarm（设闹钟）/ timer（设计时器）/ stopwatch（秒表）/ open（打开时钟页）"))
            .put("hour", param("integer", "alarm：小时 0–23"))
            .put("minute", param("integer", "alarm：分钟 0–59（默认 0）"))
            .put(
                "days",
                JSONObject()
                    .put("type", "array")
                    .put("description", "alarm：重复星期（1=周日 … 7=周六）；留空=不重复")
                    .put("items", param("integer", "星期（1=周日 … 7=周六）")),
            )
            .put("label", param("string", "alarm / timer：标签（EXTRA_MESSAGE）"))
            .put("length", param("integer", "timer：时长（秒，>0）"))
            .put("action", param("string", "stopwatch：start / stop / reset / read（默认 read）"))
            .put("skip_ui", param("boolean", "alarm / timer：是否跳过确认界面（默认 true；★ 各 ROM 行为不一）"))
            .put("which", param("string", "open：alarm（闹钟页，默认）或 timer（计时页）"))
        LocalTool.TRANSCRIBE -> JSONObject()
            .put("path", param("string", "音频文件路径（手机侧，如 /sdcard/Download/a.wav 或应用私有目录）"))
            .put("format", param("string", "可选：wav / mp3 / m4a（默认按扩展名猜）"))
        LocalTool.REMINDER -> JSONObject()
            .put("action", param("string", "add（新建）/ list（列出）/ remove（删除）"))
            .put("title", param("string", "add：通知标题（如「吃药」）"))
            .put("text", param("string", "add：到点要预填进输入框的话（可空）"))
            .put("time", param("string", "add：HH:MM（24 小时制），如 08:30"))
            .put("daily", param("boolean", "add：true=每天同一时刻（默认 true）/ false=只响一次"))
            .put("id", param("string", "remove：要删的那条 id（从 list 里取）"))
        LocalTool.TTS -> JSONObject().put("text", param("string", "要朗读的文字"))
        // ★★ r181：`questions[]` 形态（一次可问多个）
        LocalTool.ASK -> JSONObject().put(
            "questions",
            JSONObject()
                .put("type", "array")
                .put("description", "要问用户的问题列表（一次可问多个）")
                .put(
                    "items",
                    JSONObject()
                        .put("type", "object")
                        .put(
                            "properties",
                            JSONObject()
                                .put("id", param("string", "该问题在本批里的唯一标识（答案 key）"))
                                .put("question", param("string", "显示给用户的问题正文"))
                                .put(
                                    "options",
                                    JSONObject()
                                        .put("type", "array")
                                        .put(
                                            "description",
                                            "可选：建议选项（★ 只是建议，不是限制 —— 用户任何时候都能自己输入文本）"
                                        )
                                        .put("items", param("string", "一个建议选项")),
                                )
                                .put(
                                    "selection_type",
                                    JSONObject()
                                        .put("type", "string")
                                        .put("enum", JSONArray(listOf("text", "single", "multi")))
                                        .put(
                                            "description",
                                            "回答类型：text（自由文本，默认）/ single（选一个，或自己输入）/ multi（可多选，且可再加自定义文本）"
                                        ),
                                ),
                        )
                        .put("required", JSONArray(listOf("id", "question"))),
                ),
        )
        LocalTool.CLIPBOARD -> JSONObject()
            .put("action", param("string", "read（读，默认）或 write（写）"))
            .put("text", param("string", "write 时要写入剪贴板的文本"))
        LocalTool.APPS -> JSONObject()
            .put("kind", param("string", "list（已安装应用列表，默认）/ usage（屏幕使用时间）/ foreground（当前前台 App）"))
            .put("arg", param("string", "usage：时间窗 today|7d|24h（默认近 24 小时）；list：过滤 user|system（空=全部）"))
        LocalTool.CALENDAR -> JSONObject()
            .put("action", param("string", "query（查，默认）或 create（建）"))
            .put("title", param("string", "create 时的事件标题"))
            .put("start", param("string", "create 时开始：毫秒时间戳或 yyyy-MM-dd HH:mm"))
            .put("end", param("string", "create 时结束（可省，默认 +1 小时）"))
            .put("arg", param("string", "query 时查未来多少天（默认 7）"))
        // ★★ r184：天气 —— 全部可选（不填就用设置里的来源/城市）
        LocalTool.WEATHER -> JSONObject()
            .put("city", param("string", "城市名（如 北京 / 北京）；不填则用设置里的默认城市"))
            .put("lat", param("number", "纬度（与 lon 一起用，显式坐标）"))
            .put("lon", param("number", "经度（与 lat 一起用）"))
            .put("days", param("integer", "未来几天简报（1–7，默认 4）"))
            .put("source", param("string", "位置来源：city（手动城市）/ coarse（取一次粗定位）；默认取设置"))
        // ★★ r279（A2）：定位 —— 无参数（用一次取一次）
        LocalTool.LOCATION -> JSONObject()
            .put("arg", param("string", "可选；一般不用"))
        // ★★ r288：WiFi 信息 —— 无参数（一次一取）
        LocalTool.WIFI -> JSONObject()
            .put("arg", param("string", "可选；一般不用"))
        // ★★ r188：JS —— 唯一参数 `code`（要执行的 JS；返回最后一个表达式的值）
        LocalTool.JS -> JSONObject()
            .put("code", param("string", "要执行的 JavaScript；返回最后一个表达式的值（console.* 进 logs）"))
        // ★★ r189：「零权限」一批（7 个）
        LocalTool.DEVICE -> JSONObject()
            .put("kind", param("string", "info（设备信息，默认）/ storage（存储）/ battery（电量）/ wifi（WiFi 名与状态）"))
        LocalTool.VOLUME -> JSONObject()
            .put("kind", param("string", "get（读，默认）/ set（调音量）/ mute（静音）"))
            .put("stream", param("string", "set：music|ring|alarm|notification|call|system（默认 music）"))
            .put("level", param("integer", "set：目标音量 0..max"))
            .put("arg", param("string", "mute：on（静音，默认）| off（正常）| vibrate（振动）"))
        LocalTool.NIGHT_MODE -> JSONObject()
            .put("kind", param("string", "on（深色）/ off（浅色）/ auto（自动）"))
        LocalTool.TORCH -> JSONObject()
            .put("kind", param("string", "on（开）/ off（关）"))
        LocalTool.SENSORS -> JSONObject()
            .put("kind", param("string", "list（列出，默认）/ read（采样读一次）"))
        LocalTool.OPEN -> JSONObject()
            .put("kind", param("string", "app（打开 App）/ dial（拨号盘）/ map（地图）/ share（分享）"))
            .put("package", param("string", "kind=app：要打开的 App 包名"))
            .put("number", param("string", "kind=dial：号码"))
            .put("query", param("string", "kind=map：地点名"))
            .put("lat", param("string", "kind=map：纬度（与 lon 一起用）"))
            .put("lon", param("string", "kind=map：经度"))
            .put("text", param("string", "kind=share：要分享的文本"))
        LocalTool.IR -> JSONObject()
            .put("kind", param("string", "list（列载波，默认）/ send（发红外）"))
            .put("freq", param("integer", "send：载波频率 Hz"))
            .put(
                "pattern",
                JSONObject().put("type", "array")
                    .put("description", "send：红外码 —— 交替的 开 / 关 时长（微秒），个数须为偶数")
                    .put("items", param("integer", "一段时长（微秒）")),
            )
        // ★★ r190：B 组（5 个）
        LocalTool.CONTACTS -> JSONObject()
            .put("kind", param("string", "search（按 query 搜，默认）/ read（列联系人）"))
            .put("query", param("string", "search：姓名 / 号码片段"))
            .put("limit", param("integer", "最多列几条（默认 20，1–100）"))
        LocalTool.MEDIA -> JSONObject()
            .put("kind", param("string", "images（图片，默认）/ audio（音频）"))
            .put("limit", param("integer", "最多列几个（默认 50，1–200）"))
        LocalTool.BLUETOOTH -> JSONObject()
            .put("kind", param("string", "paired（列已配对，默认）/ scan（限时扫描）"))
            .put("seconds", param("integer", "scan：扫描时长秒（默认 8，3–20；到点必停）"))
        LocalTool.CAMERA -> JSONObject()
            .put("kind", param("string", "capture（弹系统相机拍一张，唯一取值）"))
        LocalTool.CALL -> JSONObject()
            .put("number", param("string", "要拨的号码（只弹拨号盘，不会拨出去）"))
        // ★★ 乙-14（r205）· C 组
        LocalTool.NOTIFICATIONS -> JSONObject()
            .put("kind", param("string", "list（读最近通知，默认）/ recent（同 list，可按 app 过滤）"))
            .put("app", param("string", "按应用包名过滤（如 com.tencent.mm）；留空=全部应用"))
            .put("limit", param("integer", "最多列几条（默认 30，1–100）"))
        LocalTool.DND -> JSONObject()
            .put("kind", param("string", "get（读当前模式，默认）/ set（切一次）"))
            .put("mode", param("string", "set：all（全部）/ priority（仅优先）/ alarms（仅闹钟）/ none（静音）"))
        LocalTool.WATCH -> JSONObject()
            .put("cond", param("string", "要盯的条件（自然语言）"))
            .put("every", param("string", "检查间隔：10（分钟）/ 5m / 1h，默认 10 分钟"))
            .put("for", param("string", "最多盯多久：30m / 2h，默认 2h"))
            .put("onHit", param("string", "达成时做什么（可空）"))
        LocalTool.PDF -> JSONObject()
            .put("path", param("string", "PDF 的绝对路径"))
            .put("mode", param("string", "info / text / render（默认 info）"))
            .put("from", param("integer", "起始页（1 基）"))
            .put("to", param("integer", "结束页（含）"))
            .put("max_pages", param("integer", "render 最多渲染几页（默认 3，上限 5）"))
            .put("question", param("string", "render 时想问这几页什么"))
    }

    fun requiredFor(t: LocalTool): Array<String> = when (t) {
        LocalTool.CLOCK -> arrayOf("kind")
        LocalTool.TTS -> arrayOf("text")
        LocalTool.ASK -> arrayOf("questions")
        LocalTool.CLIPBOARD -> arrayOf("action")
        LocalTool.CALENDAR -> arrayOf("action")
        LocalTool.WEATHER -> arrayOf()   // ★ r184：全部可选
        LocalTool.JS -> arrayOf("code") // ★ r188：code 必填
        // ★★ r189：「零权限」一批（7 个）—— 有默认值的都可不填；要消歧的（open/ir/night/torch）kind 必填
        LocalTool.NIGHT_MODE -> arrayOf("kind")
        LocalTool.TORCH -> arrayOf("kind")
        LocalTool.OPEN -> arrayOf("kind")
        LocalTool.IR -> arrayOf("kind")
        // ★★ r190：B 组（5 个）
        LocalTool.CONTACTS -> arrayOf("kind")
        LocalTool.CALL -> arrayOf("number")
        // ★★ 乙-14（r205）· C 组
        LocalTool.NOTIFICATIONS -> arrayOf("kind")
        LocalTool.DND -> arrayOf("kind")
        // ★★ r279（A2）：定位 —— 无必需参数
        LocalTool.LOCATION -> arrayOf()
        // ★★ r288：WiFi 信息 —— 无必需参数
        LocalTool.WIFI -> arrayOf()
        else -> arrayOf()
    }

    private fun param(type: String, desc: String): JSONObject =
        JSONObject().put("type", type).put("description", desc)

    // ---------------- 派发（只被 ToolRegistry.runTool 调） ----------------

    fun run(name: String, argsJson: String?): String = when (name) {
        LocalTool.TIME.tool -> time()
        LocalTool.LATER.tool -> later(appCtx, argsJson)
        LocalTool.ENV.tool -> {
            val c = appCtx
            if (c == null) "工具不可用：$name（上下文未就绪）" else ContextTools.env(c)
        }
        LocalTool.BG.tool -> {
            val c = appCtx
            if (c == null) "工具不可用：$name（上下文未就绪）"
            else {
                val pr = jstr(argsJson, "prompt").ifBlank { argOf(argsJson) }
                if (pr.isBlank()) "缺少参数 prompt" else {
                    val conv = runCatching { top.nephari.tools.AskBus.currentConvId }.getOrNull() ?: 0L
                    top.nephari.notif.BackgroundAgentService.startPrompt(c, conv, pr)
                    "已丢到后台（完成会推一条通知）。这一轮你可以继续干别的。"
                }
            }
        }
        LocalTool.WATCH.tool -> {
            val c = appCtx
            val o = runCatching { JSONObject(argsJson ?: "{}") }.getOrElse { JSONObject() }
            val cond = o.optString("cond").ifBlank { argOf(argsJson) }.trim()
            if (c == null) "工具不可用：上下文未就绪"
            else if (cond.isBlank()) "缺少 cond（要盯什么）"
            else {
                val every = parseMinutes(o.optString("every"), 10)
                val span = parseMinutes(o.optString("for"), 120)
                val conv = runCatching { top.nephari.tools.AskBus.currentConvId }.getOrNull() ?: 0L
                val w = top.nephari.notif.WatchStore.add(
                    conv, cond, every, System.currentTimeMillis() + span * 60_000L, o.optString("onHit"),
                )
                top.nephari.notif.WatchAlarms.scheduleIn(c, w.id, every)
                "已挂上监控（id=${w.id}）：每 ${every} 分钟查一次，最多盯 ${span / 60} 小时；满足就通知你。"
            }
        }
        LocalTool.PDF.tool -> {
            val o = runCatching { JSONObject(argsJson ?: "{}") }.getOrElse { JSONObject() }
            val path = o.optString("path").ifBlank { argOf(argsJson) }.trim()
            if (path.isBlank()) "缺少 path（PDF 的绝对路径，手机侧）"
            else {
                val f = java.io.File(path)
                if (!f.exists()) "文件不存在：$path" else {
                    when (o.optString("mode", "info").lowercase()) {
                        "text" -> {
                            // ★ 2026-12-06：把会话 id 传下去 —— 抽不出字时 text 会**自己**渲一页交给看图模型
                            //   （口径同 LOOK / render：AskBus.currentConvId；取不到就当 0 ⇒ 自动降级不走识图）
                            val conv = runCatching { top.nephari.tools.AskBus.currentConvId }.getOrNull() ?: 0L
                            PdfTool.text(
                                f, o.optInt("from", 1).coerceAtLeast(1),
                                o.optInt("to", o.optInt("from", 1).coerceAtLeast(1)), ctx = appCtx,
                                convId = conv,
                            )
                        }
                        "render" -> {
                            val c = appCtx
                            val conv = runCatching { top.nephari.tools.AskBus.currentConvId }.getOrNull() ?: 0L
                            if (c == null) "工具不可用：上下文未就绪" else PdfTool.render(
                                c, f, o.optInt("from", 1).coerceAtLeast(1),
                                o.optInt("to", o.optInt("from", 1).coerceAtLeast(1)),
                                o.optInt("max_pages", 3), o.optString("question"), conv,
                            )
                        }
                        else -> PdfTool.infoJson(f, appCtx)
                    }
                }
            }
        }
        LocalTool.DREAM.tool -> {
            val c = appCtx
            if (c == null) "工具不可用：$name（上下文未就绪）"
            else {
                val r = top.nephari.memory.MemoryDream.run(c, hours = 24)
                if (r.ok) "做梦完成：${r.note}" else "这次没做：${r.note}"
            }
        }
        LocalTool.LOOK.tool -> {
            val c = appCtx
            if (c == null) "工具不可用：$name（上下文未就绪）"
            else {
                val q = jstr(argsJson, "question").ifBlank { argOf(argsJson) }
                val conv = runCatching { top.nephari.tools.AskBus.currentConvId }.getOrNull() ?: 0L
                // ★ 2026-12-06：target 非空 ⇒ 定位模式（回可直接用的点击坐标）；空 ⇒ 还是原来的描述
                val target = jstr(argsJson, "target")
                val r = ContextTools.look(c, q, conv, target)
                if (r.ok) r.text else "看图没成：${r.text}"
            }
        }
        LocalTool.CLOCK.tool -> clock(appCtx, argsJson)
        LocalTool.REMINDER.tool -> reminder(appCtx, argsJson)
        LocalTool.TRANSCRIBE.tool -> transcribe(argsJson)
        LocalTool.TTS.tool -> tts(argsJson)
        LocalTool.ASK.tool -> ask(argsJson)
        LocalTool.CLIPBOARD.tool -> clipboard(appCtx, argsJson)
        LocalTool.APPS.tool -> apps(appCtx, argsJson)
        LocalTool.CALENDAR.tool -> calendar(appCtx, argsJson)
        LocalTool.WEATHER.tool -> Weather.run(appCtx, argsJson)
        // ★★ r279（A2）：位置信息 —— 取一次粗定位＋逆地理编码（如实失败）
        LocalTool.LOCATION.tool -> {
            val c = appCtx
            if (c == null) "工具不可用：$name（App 上下文未就绪）"
            else {
                val (card, err) = LocationOnce.takeCard(c)
                if (card == null) "位置取不到（如实报）：$err" else card.modelText()
            }
        }
        // ★★ r288：WiFi 信息 —— 当前 WiFi 名（SSID）/ 信号 / 是否计费 / 是否已连 / 网络类型（★ SSID 要定位权限）
        LocalTool.WIFI.tool -> {
            val c = appCtx
            if (c == null) "工具不可用：$name（App 上下文未就绪）" else wifi(c)
        }
        // ★★ r188：JS —— 内置 QuickJS（native）；返回 JSON 文本（ok/kind/ms/result/logs/error）
        LocalTool.JS.tool -> JsEngine.evalBlocking(jstr(argsJson, "code").ifBlank { argOf(argsJson) })
        // ★★ r189：「零权限」一批（7 个）—— 实现都在 LocalDevTools（零权限；闸在 ToolRegistry）
        LocalTool.DEVICE.tool, LocalTool.VOLUME.tool, LocalTool.NIGHT_MODE.tool,
        LocalTool.TORCH.tool, LocalTool.SENSORS.tool, LocalTool.OPEN.tool, LocalTool.IR.tool ->
            LocalDevTools.run(LocalTool.byToolName(name)!!, appCtx, argsJson)
        // ★★ r190：B 组「一次运行时权限」一批（5 个）—— 实现都在 LocalPermTools（闸 = 系统权限本身）
        LocalTool.CONTACTS.tool, LocalTool.MEDIA.tool, LocalTool.BLUETOOTH.tool,
        LocalTool.CAMERA.tool, LocalTool.CALL.tool ->
            LocalPermTools.run(LocalTool.byToolName(name)!!, appCtx, argsJson)
        // ★★ 乙-14（r205）· C 组「读通知 / 勿扰」（闸 = 系统权限本身；实现都在 LocalNotifTools）
        LocalTool.NOTIFICATIONS.tool, LocalTool.DND.tool ->
            LocalNotifTools.run(LocalTool.byToolName(name)!!, appCtx, argsJson)
        else -> "工具不可用：$name"
    }

    // ---------------- ① 时间信息（无权限） ----------------

    private fun time(): String {
        val tz = TimeZone.getDefault()
        val df = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.CHINA).apply { timeZone = tz }
        val week = arrayOf("日", "一", "二", "三", "四", "五", "六")
        val w = week[Calendar.getInstance(tz).get(Calendar.DAY_OF_WEEK) - 1]
        val offMin = tz.rawOffset / 60_000
        val sign = if (offMin >= 0) "+" else "-"
        val off = String.format(Locale.ROOT, "%s%02d:%02d", sign, kotlin.math.abs(offMin) / 60, kotlin.math.abs(offMin) % 60)
        return "现在：${df.format(Date())}（周$w）\n时区：${tz.id}（UTC$off）· ${tz.getDisplayName(false, TimeZone.LONG, Locale.CHINA)}"
    }

    // ---------------- ② 文字转语音（接 r174 的 text_to_speech 线） ----------------

    private fun tts(argsJson: String?): String {
        val t = jstr(argsJson, "text").ifBlank { argOf(argsJson) }.trim()
        if (t.isBlank()) return "缺少参数 text（要朗读的文字）"
        return "已请求朗读（${t.length} 字）—— ★ 只出声，不占对话（音频后台播，语音条挂在这条消息下）"
    }

    // ---------------- ③ 询问用户（问答卡） ----------------

    private fun ask(argsJson: String?): String {
        val questions = parseQuestions(argsJson)
        if (questions.isEmpty())
            return "缺少参数 questions（要问用户的问题数组；每项含 id / question，可选 options / selection_type）"

        // ★★ 兜底（HITL 防线）：ask_user **必须由 HITL 流程处理**。
        //   没有问答卡 UI 在订阅 ⇒ 不能当**普通工具**执行 ⇒ **如实拒**（不出卡、不等、不编答案）。
        if (!AskBus.hitlReady) {
            return "工具不可用：${LocalTool.ASK.tool} —— ★ ask_user **必须由 HITL（问答卡）流程处理**，" +
                "当前没有可用的问答卡 UI（聊天页不在组合里 / 没订阅卡片）⇒ **如实拒：没弹卡，也没拿到答案**。" +
                "（它不是普通工具，不能在普通工具路径里执行。）"
        }

        // ★★ r193（乙-2）：**不阻塞** —— 立即返回「待确认标记」。
        //   引擎识别标记后 ⇒ ① 把它当本工具的**临时输出**（写「等你提交 / 如实：还没拿到答案」）
        //                 ② 往消息流发一张**内联卡**（跟工具调用同一处、同一步）
        //                 ③ 本轮到此为止（不硬等）；用户可先继续聊
        //   ★★ r200：整卡只有一个「提交」—— 填了的=答、没填的=跳过 ⇒ 引擎回填
        //   `{"answers":{…},"unanswered":[…]}`；**全没填 ⇒ 等同全跳过** ⇒ 回填 [AskBus.NO_ANSWER]（如实「没拿到答案」，✗ 绝不编）。
        return AskBus.pendingQuestion(questions)
    }

    /**
     * `questions[]` ⇒ [AskBus.Question] 列表。
     * ★ 兼容旧形态（单个 `question` ＋ `options` 字符串）—— 老测试钩子还能用，但清单只暴露新形态。
     */
    private fun parseQuestions(argsJson: String?): List<AskBus.Question> {
        val root = runCatching { JSONObject(argsJson ?: "{}") }.getOrNull() ?: return emptyList()
        val arr = root.optJSONArray("questions")
        if (arr == null) {
            val q = root.optString("question").ifBlank { argOf(argsJson) }.trim()
            if (q.isBlank()) return emptyList()
            return listOf(AskBus.Question("q1", q, parseOptions(argsJson), AskBus.SelectionType.TEXT))
        }
        val out = mutableListOf<AskBus.Question>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val q = o.optString("question").trim()
            if (q.isBlank()) continue
            val id = o.optString("id").trim().ifBlank { "q" + (i + 1) }
            val opts = o.optJSONArray("options")?.let { a ->
                (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
            } ?: emptyList()
            val st = AskBus.SelectionType.of(o.optString("selection_type").ifBlank { null })
            out += AskBus.Question(id, q, opts, st)
        }
        return out
    }

    // ---------------- ④ 剪贴板（读 / 写纯文本） ----------------

    private fun clipboard(ctx: Context?, argsJson: String?): String {
        if (ctx == null) return "本地工具没接上 App 上下文 —— 如实失败（App 未初始化）"
        val cm = ctx.getSystemService(ClipboardManager::class.java)
            ?: return "这台机器没有剪贴板服务 —— 如实失败"
        val action = jstr(argsJson, "action").ifBlank { argOf(argsJson) }.trim().lowercase()
        return when (action) {
            "write", "set", "写", "写入" -> {
                val t = jstr(argsJson, "text")
                if (t.isEmpty()) return "缺少参数 text（要写进剪贴板的内容）"
                val ok = runCatching { cm.setPrimaryClip(ClipData.newPlainText("Nephari", t)) }.isSuccess
                if (ok) "已写入剪贴板（${t.length} 字）${focusDiag(ctx)}" else "写剪贴板失败（系统拒绝）—— 如实报"
            }
            else -> {
                val clip = runCatching { cm.primaryClip }.getOrNull()
                val text = runCatching {
                    clip?.takeIf { it.itemCount > 0 }?.getItemAt(0)?.coerceToText(ctx)?.toString()
                }.getOrNull()
                if (text.isNullOrEmpty()) {
                    "剪贴板**读不到**（null）${focusDiag(ctx)} —— Android 10+ 读剪贴板要" +
                        "【亮屏 + 锁屏外 + 本 App 有输入焦点】，缺一即 null。★ 如实：是“读不到”，不是“剪贴板是空的”。"
                } else {
                    "剪贴板内容：$text"
                }
            }
        }
    }

    /** 读剪贴板失败时的**如实诊断**（屏幕 / 锁屏态——不假装“空”） */
    private fun focusDiag(ctx: Context): String {
        val pm = runCatching { ctx.getSystemService(PowerManager::class.java) }.getOrNull()
        val km = runCatching { ctx.getSystemService(KeyguardManager::class.java) }.getOrNull()
        val screen = if (pm?.isInteractive == true) "屏幕亮" else "屏幕灭"
        val lock = if (km?.isKeyguardLocked == true) "锁屏中" else "未锁屏"
        return "（$screen · $lock）"
    }

    // ---------------- ⑤ 应用信息（列表 / 屏幕使用时间 / 当前前台）—— ★★ r185 ----------------
    //   ★ 口径（作者 2026-09-27）：把 r179 的 `local_screen_time` **并进来** ⇒ 一个工具 `local_apps`，按 kind 分派：
    //     · list       —— 已安装应用列表（应用名/包名/版本/是否系统应用）；★ 零权限；
    //                     全量可见靠 Manifest 的 `QUERY_ALL_PACKAGES`（不声明 ⇒ Android 11+ 只看得到一部分）
    //     · usage      —— 各 App 屏幕使用时间；要「使用情况访问」特殊权限
    //     · foreground —— 当前前台是哪个 App；同 usage 那个权限
    //   ★ 闸：usage/foreground 没授权 ⇒ **如实报 + 给跳转**（不假装有数据）；list 零权限 ⇒ 无闸
    //   ★ 边界**如实**：**读不到「谁在运行」** —— Android 从 5.1 起没有公开 API 能列运行中进程 ⇒ 不承诺做不到的事

    fun hasUsageAccess(ctx: Context): Boolean = runCatching {
        val ops = ctx.getSystemService(AppOpsManager::class.java) ?: return false
        @Suppress("DEPRECATION")
        val mode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            ops.unsafeCheckOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), ctx.packageName,
            )
        } else {
            ops.checkOpNoThrow(
                AppOpsManager.OPSTR_GET_USAGE_STATS,
                android.os.Process.myUid(), ctx.packageName,
            )
        }
        mode == AppOpsManager.MODE_ALLOWED
    }.getOrDefault(false)

    /** r185 · 应用信息：按 kind 分派（list / usage / foreground） */
    private fun apps(ctx: Context?, argsJson: String?): String {
        if (ctx == null) return "本地工具没接上 App 上下文 —— 如实失败（App 未初始化）"
        val k = jstr(argsJson, "kind").trim().lowercase()
            .ifBlank { jstr(argsJson, "which").trim().lowercase() }
            .ifBlank { "list" }
        return when (k) {
            "list", "列表", "apps", "app", "installed" -> appsList(ctx, argsJson)
            "usage", "屏幕时间", "screentime", "screen_time", "使用" -> appsUsage(ctx, argsJson)
            "foreground", "前台", "fg", "current" -> appsForeground(ctx)
            else -> "不认识的 kind：$k（可用：list / usage / foreground）"
        }
    }

    /** kind=list：已安装应用列表（应用名 / 包名 / 版本 / 是否系统应用）—— ★ 零权限 */
    private fun appsList(ctx: Context, argsJson: String?): String {
        val pm = ctx.packageManager
        val all = runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                pm.getInstalledPackages(PackageManager.PackageInfoFlags.of(0L))
            else {
                @Suppress("DEPRECATION")
                pm.getInstalledPackages(0)
            }
        }.getOrNull()
        if (all.isNullOrEmpty()) return "查不到已安装应用（如实报 —— 系统没回列表）"
        val filter = jstr(argsJson, "arg").trim().lowercase()
        val inclUser = filter !in setOf("system", "sys", "系统")
        val inclSys = filter !in setOf("user", "用户")
        var sys = 0
        var usr = 0
        val rows = ArrayList<String>()
        all.forEach { p ->
            val ai = p.applicationInfo
            val isSys = ((ai?.flags ?: 0) and ApplicationInfo.FLAG_SYSTEM) != 0
            if (isSys) sys++ else usr++
            if (isSys && !inclSys) return@forEach
            if (!isSys && !inclUser) return@forEach
            val label = runCatching { ai?.let { pm.getApplicationLabel(it).toString() } }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: p.packageName
            val ver = p.versionName ?: "?"
            rows += "$label　${p.packageName}　v$ver　[" + (if (isSys) "系统" else "用户") + "]"
        }
        val sorted = rows.sortedBy { it.lowercase() }
        val cap = 150
        val sb = StringBuilder()
        sb.append("已安装应用：共 ${all.size} 个（用户 App $usr · 系统 App $sys）")
        if (filter.isNotBlank()) sb.append("　· 过滤=$filter")
        sb.append("\n★ 全量可见：Manifest 已声明 QUERY_ALL_PACKAGES ⇒ Android 11+ 也能列出全部包（未声明时系统只回一部分 ⇒ 列表会偏少）\n")
        if (all.size <= 3) sb.append(
            "★ 注意：本机只看到 ${all.size} 个包 —— 即使声明了 QUERY_ALL_PACKAGES，" +
                "**部分 ROM（实测 MIUI / HyperOS）仍在系统层额外过滤包列表** ⇒ 这是 ROM 的限制、" +
                "**不是本工具没实现**（如实报，别当成“列表就是这些”）。\n",
        )
        sorted.take(cap).forEach { sb.append("· ").append(it).append('\n') }
        if (sorted.size > cap) sb.append("…（还有 ${sorted.size - cap} 个未列出；可用 arg=user / arg=system 过滤）\n")
        return sb.toString().trimEnd()
    }

    /** kind=usage：各 App 屏幕使用时间（原 r179 `local_screen_time` 并入）—— 要「使用情况访问」 */
    private fun appsUsage(ctx: Context, argsJson: String?): String {
        if (!hasUsageAccess(ctx)) return USAGE_GATE
        val usm = ctx.getSystemService(UsageStatsManager::class.java)
            ?: return "这台机器没有 UsageStatsManager —— 如实失败"
        val days = when (jstr(argsJson, "arg").ifBlank { argOf(argsJson) }.trim().lowercase()) {
            "today", "今天", "d", "1" -> 1
            "7d", "week", "周", "7" -> 7
            "30d", "30" -> 30
            else -> 1
        }
        val end = System.currentTimeMillis()
        val start = end - days * 24L * 3600_000L
        val list = runCatching { usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, start, end) }.getOrNull()
        if (list.isNullOrEmpty())
            return "已授权，但没查到用量数据（这台机器近 ${days} 天没有可读记录）—— 如实"
        val agg = HashMap<String, Long>()
        list.forEach { s -> agg[s.packageName] = (agg[s.packageName] ?: 0L) + s.totalTimeInForeground }
        val total = agg.values.sum()
        val pm = ctx.packageManager
        val sb = StringBuilder()
        sb.append("屏幕使用时间（近 ${days} 天 · 前台时长）：总计 ${fmtDur(total)}\n")
        agg.entries.sortedByDescending { it.value }.take(15).forEach { (pkg, ms) ->
            if (ms <= 0) return@forEach
            val label = runCatching {
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrDefault(pkg)
            sb.append("· ").append(label.take(16)).append("　").append(fmtDur(ms)).append('\n')
        }
        return sb.toString().trimEnd()
    }

    /** kind=foreground：当前前台是哪个 App —— 同「使用情况访问」权限；★ 读不到「谁在运行」 */
    @Suppress("DEPRECATION")   // MOVE_TO_FOREGROUND 在 API29+ 被 ACTIVITY_RESUMED 取代，但旧机（<29）仍要它
    private fun appsForeground(ctx: Context): String {
        if (!hasUsageAccess(ctx)) return USAGE_GATE
        val usm = ctx.getSystemService(UsageStatsManager::class.java)
            ?: return "这台机器没有 UsageStatsManager —— 如实失败"
        val end = System.currentTimeMillis()
        val begin = end - 2L * 3600_000L
        var pkg = ""
        var ts = 0L
        // 近 2 小时的「回到前台 / Activity 恢复」事件，取最后一条
        runCatching {
            val ev = usm.queryEvents(begin, end)
            val e = UsageEvents.Event()
            while (ev.hasNextEvent()) {
                ev.getNextEvent(e)
                if (e.eventType == UsageEvents.Event.MOVE_TO_FOREGROUND ||
                    e.eventType == UsageEvents.Event.ACTIVITY_RESUMED
                ) {
                    if (e.timeStamp >= ts) { ts = e.timeStamp; pkg = e.packageName }
                }
            }
        }
        // 兜底：没用事件时，用 queryUsageStats 里 lastTimeUsed 最大的那条
        if (pkg.isBlank()) {
            runCatching {
                usm.queryUsageStats(UsageStatsManager.INTERVAL_DAILY, end - 24L * 3600_000L, end)?.forEach { s ->
                    if (s.lastTimeUsed >= ts) { ts = s.lastTimeUsed; pkg = s.packageName }
                }
            }
        }
        if (pkg.isBlank())
            return "已授权，但没读到「当前前台」事件（这台机器近 2 小时没有可读的前台记录）—— 如实"
        val pm = ctx.packageManager
        val label = runCatching { pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString() }.getOrDefault(pkg)
        val ago = ((System.currentTimeMillis() - ts) / 1000).coerceAtLeast(0)
        return "当前前台：**$label**\n包名：$pkg\n（判定依据：最后一次「回到前台」事件，约 ${ago} 秒前）\n" +
            "★ 如实：这是**带延迟的近似**（UsageStats 有粒度 / 系统写入有延迟）；" +
            "★ 读不到「谁在运行」（Android 从 5.1 起没有公开 API 列运行中进程）—— 只能看「当前前台是谁」。"
    }

    private fun fmtDur(ms: Long): String {
        val m = ms / 60_000
        return if (m >= 60) "${m / 60} 时 ${m % 60} 分" else "$m 分"
    }

    // ---------------- ⑥ 日历（查询 / 创建） ----------------

    fun hasCalendarPerm(ctx: Context): Boolean =
        ctx.checkSelfPermission(android.Manifest.permission.READ_CALENDAR) == PackageManager.PERMISSION_GRANTED &&
            ctx.checkSelfPermission(android.Manifest.permission.WRITE_CALENDAR) == PackageManager.PERMISSION_GRANTED

    private fun calendar(ctx: Context?, argsJson: String?): String {
        if (ctx == null) return "本地工具没接上 App 上下文 —— 如实失败（App 未初始化）"
        if (!hasCalendarPerm(ctx)) {
            return "没有日历权限（READ_CALENDAR / WRITE_CALENDAR）⇒ **读不了也写不了**。\n" +
                "★ 给跳转：到【设置 → 本地工具】点「日历」旁的「去授权」（运行时权限，会弹框）；" +
                "或在系统设置 → 应用 → Nephari → 权限 → 日历 里给。"
        }
        val action = jstr(argsJson, "action").ifBlank { argOf(argsJson) }.trim().lowercase()
        return when (action) {
            "create", "add", "建", "创建" -> calCreate(ctx, argsJson)
            else -> calQuery(ctx, argsJson)
        }
    }

    private fun calQuery(ctx: Context, argsJson: String?): String {
        val days = jstr(argsJson, "arg").trim().toIntOrNull() ?: 7
        val now = System.currentTimeMillis()
        val end = now + days * 24L * 3600_000L
        val proj = arrayOf(
            CalendarContract.Events.TITLE, CalendarContract.Events.DTSTART,
            CalendarContract.Events.ALL_DAY,
        )
        val sel = "${CalendarContract.Events.DTSTART} >= ? AND ${CalendarContract.Events.DTSTART} <= ? " +
            "AND ${CalendarContract.Events.DELETED} = 0"
        val sb = StringBuilder()
        var failed: String? = null
        runCatching {
            ctx.contentResolver.query(
                CalendarContract.Events.CONTENT_URI, proj, sel,
                arrayOf(now.toString(), end.toString()), "${CalendarContract.Events.DTSTART} ASC",
            )?.use { c ->
                var n = 0
                while (c.moveToNext() && n < 30) {
                    n++
                    val title = c.getString(0) ?: "(无标题)"
                    val st = c.getLong(1)
                    val allDay = c.getInt(2) == 1
                    sb.append("· ").append(fmtTs(st, allDay)).append(' ').append(title).append('\n')
                }
            }
        }.onFailure { failed = it.message }
        failed?.let { return "查日历失败：$it（如实报，不假装没事件）" }
        return "未来 ${days} 天的日历事件：\n" +
            sb.toString().trimEnd().ifBlank { "（没有查到 —— 可能这台机器没建日历账户）" }
    }

    private fun calCreate(ctx: Context, argsJson: String?): String {
        val title = jstr(argsJson, "title").trim()
        if (title.isBlank()) return "缺少参数 title（事件标题）"
        val startMs = parseTs(jstr(argsJson, "start"))
            ?: return "缺少 / 看不懂参数 start（用毫秒时间戳或 yyyy-MM-dd HH:mm）"
        val endMs = parseTs(jstr(argsJson, "end")) ?: (startMs + 3600_000L)
        val calId = defaultCalendarId(ctx)
            ?: return "这台机器没有可写的日历账户（找不到 calendar）—— 如实失败"
        val values = ContentValues().apply {
            put(CalendarContract.Events.CALENDAR_ID, calId)
            put(CalendarContract.Events.TITLE, title)
            put(CalendarContract.Events.DTSTART, startMs)
            put(CalendarContract.Events.DTEND, endMs)
            put(CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().id)
        }
        val uri = runCatching { ctx.contentResolver.insert(CalendarContract.Events.CONTENT_URI, values) }.getOrNull()
        return if (uri != null) {
            "已创建日历事件「$title」：${fmtTs(startMs, false)} → ${fmtTs(endMs, false)}"
        } else {
            "创建失败（系统拒绝插入）—— 如实报"
        }
    }

    private fun defaultCalendarId(ctx: Context): Long? = runCatching {
        ctx.contentResolver.query(
            CalendarContract.Calendars.CONTENT_URI,
            arrayOf(
                CalendarContract.Calendars._ID,
                CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL,
                CalendarContract.Calendars.IS_PRIMARY,
            ),
            null, null, null,
        )?.use { c ->
            var best: Long? = null
            var primary: Long? = null
            while (c.moveToNext()) {
                val id = c.getLong(0)
                val access = c.getInt(1)
                if (access < CalendarContract.Calendars.CAL_ACCESS_CONTRIBUTOR) continue
                val isPrimary = !c.isNull(2) && c.getInt(2) == 1
                if (isPrimary) primary = id else if (best == null) best = id
            }
            primary ?: best
        }
    }.getOrNull()

    // ---------------- ⑦ 时钟：闹钟 / 计时器 / 秒表（三合一 · r182） ----------------
    //   ★ 口径（作者 2026-09-27 03:0x）：**一个工具 `local_clock`**，按 `kind` 分派：
    //     · alarm     —— `AlarmClock.ACTION_SET_ALARM`（时/分 · 重复星期 · 标签 · SKIP_UI）
    //     · timer     —— `AlarmClock.ACTION_SET_TIMER`（时长秒 · 标签 · SKIP_UI）
    //     · stopwatch —— ★ **自己实现**：状态存 App，用**单调时钟**（SystemClock.elapsedRealtime）算差值
    //                    ⇒ **零通知 / 零前台服务 / 零权限**；切后台照样走，回来按差值显示
    //     · open      —— `ACTION_SHOW_ALARMS` / `ACTION_SHOW_TIMERS` 打开时钟页
    //   ★ 边界**必须如实报**（不许假装）：
    //     ① `SKIP_UI` 各 ROM 行为不一（小米/澎湃可能仍弹一次确认）⇒ 结果里如实说“以实际界面为准”
    //     ② **读不到 / 改不了 / 取消不了**已设的闹钟与计时器（无公开 API；`DISMISS_*` 只对正在响的有效）
    //        ⇒ 工具描述与回执都写明；要核对/取消请到系统时钟 App 手动做

    /** ★★ r185：没有「使用情况访问」时的**如实闸文案**（usage / foreground 共用）—— 不假装有数据 */
    private val USAGE_GATE: String =
        "读不到：**没有「使用情况访问」特殊权限**（这个权限**弹框要不到，只能用户手点**）。\n" +
            "★ 给跳转：设置 → 应用 → 特殊应用权限 → 使用情况访问 → Nephari → 允许；\n" +
            "   或直接跳到该页：Intent(android.settings.ACTION_USAGE_ACCESS_SETTINGS)；\n" +
            "   （没授权**如实报**，不拿假数据糊弄。★ 注：`kind=list`（应用列表）**不需要**这个权限。）"

    private val CLOCK_TAIL: String =
        "\n★ 边界如实：**读不到 / 改不了 / 取消不了**已经设好的闹钟/计时器" +
            "（系统没公开 API；DISMISS_* 只对**正在响**的有效）⇒ 要核对或取消，请到系统「时钟」App 里手动做。"

    /**
     * ★★ 2026-10-17（B7）：定时提醒（App 自己的日程）。
     * ★ 与 `local_clock` 的区别：clock 是**系统闹钟**；reminder 是**Nephari 的提醒**
     *   （到点弹通知 → 点开就是新会话并预填那句话）。
     * ★ 参数不合法**如实拒**，别猜。
     */
    /**
     * ★★ 2026-10-17（B9）：音频转文字（百炼 qwen-audio-3.0-asr-flash）。
     * ★ 只读本地文件、不落库；失败如实报（没 key / 文件不在 / 格式不认）。
     */
    private fun transcribe(argsJson: String?): String {
        val o = runCatching { JSONObject(argsJson ?: "{}") }.getOrElse { JSONObject() }
        val path = o.optString("path").ifBlank { o.optString("cmd") }.trim()
        if (path.isBlank()) return "缺少参数 path（音频文件路径）"
        val f = java.io.File(path)
        if (!f.exists()) return "文件不存在：$path"
        if (f.length() > 25L * 1024 * 1024) return "文件太大（${f.length() / 1024 / 1024}MB）—— 百炼 ASR 单次上限 25MB"
        val fmt = o.optString("format").ifBlank {
            f.extension.lowercase().ifBlank { "wav" }
        }
        return runCatching {
            val bytes = f.readBytes()
            val text = top.nephari.speech.DashScope.asr(bytes, format = fmt)
            "转写完成（${bytes.size / 1024}KB · $fmt）：\n$text"
        }.getOrElse { "转写失败：${it.message}" }
    }

    private fun reminder(c: Context?, argsJson: String?): String {
        val ctx = c ?: return "工具不可用：local_reminder（App 上下文未就绪）"
        val o = runCatching { JSONObject(argsJson ?: "{}") }.getOrElse { JSONObject() }
        return when (val action = o.optString("action", "list").trim().lowercase()) {
            "add" -> {
                val t = o.optString("time", "").trim()
                val hm = t.split(":")
                val h = hm.getOrNull(0)?.toIntOrNull()
                val m = hm.getOrNull(1)?.toIntOrNull()
                if (h == null || m == null || h !in 0..23 || m !in 0..59) {
                    "时间格式不对：要 HH:MM（24 小时制，时 0–23 · 分 0–59），收到「$t」⇒ 这条没建"
                } else {
                    val daily = if (o.has("daily")) o.optBoolean("daily", true) else true
                    val s = top.nephari.notif.ScheduleStore.add(
                        title = o.optString("title", "提醒"),
                        text = o.optString("text", ""),
                        hour = h, minute = m, daily = daily,
                    )
                    top.nephari.notif.ScheduleAlarms.schedule(ctx, s)
                    "已设提醒（id=${s.id}）：${s.timeText()} · 标题「${s.title}」" +
                        (if (s.text.isNotBlank()) " · 到点预填「${s.text.take(30)}」" else "") +
                        "\n到点弹通知，点开就是新会话（不会在后台偷偷替你跑模型）"
                }
            }
            "remove" -> {
                val id = o.optString("id", "").toLongOrNull()
                    ?: o.optLong("id", -1L).takeIf { it > 0L }
                val s = if (id != null) top.nephari.notif.ScheduleStore.find(id) else null
                if (id == null || s == null) {
                    "没找到这条提醒（id=$id）—— 先用 action=list 看有哪些"
                } else {
                    top.nephari.notif.ScheduleAlarms.cancel(ctx, id)
                    top.nephari.notif.ScheduleStore.remove(id)
                    "已删除提醒（id=$id）"
                }
            }
            "list" -> {
                val items = top.nephari.notif.ScheduleStore.list()
                if (items.isEmpty()) "还没有提醒（用 action=add 建一条）"
                else items.joinToString("\n") { s ->
                    "· id=${s.id} · ${s.timeText()} · ${s.title}" +
                        (if (s.enabled) "" else "（已停用）") +
                        (if (s.text.isNotBlank()) " · 预填：${s.text.take(30)}" else "")
                }
            }
            else -> "不认识的 action「$action」（只支持 add / list / remove）"
        }
    }

    private fun clock(ctx: Context?, argsJson: String?): String {
        if (ctx == null) return "本地工具没接上 App 上下文 —— 如实失败（App 未初始化）"
        return when (val k = jstr(argsJson, "kind").trim().lowercase().ifBlank { "stopwatch" }) {
            "alarm", "闹钟", "set_alarm" -> clockAlarm(ctx, argsJson)
            "timer", "计时器", "计时", "set_timer" -> clockTimer(ctx, argsJson)
            "open", "打开", "show" -> clockOpen(ctx, argsJson)
            "stopwatch", "秒表" -> clockStopwatch(argsJson)
            else -> "不认识的 kind：$k（可用：alarm / timer / stopwatch / open）"
        }
    }

    private fun clockAlarm(ctx: Context, argsJson: String?): String {
        val h = jstr(argsJson, "hour").trim().toIntOrNull()
        val m = jstr(argsJson, "minute").trim().toIntOrNull() ?: 0
        if (h == null || h !in 0..23 || m !in 0..59)
            return "缺少 / 看不懂参数 hour · minute（hour 必填 0–23；minute 0–59，默认 0）"
        if (!canHandle(ctx, AlarmClock.ACTION_SET_ALARM))
            return "这台机器上**没有能处理「设闹钟」的时钟 App** ⇒ 用不了（如实报，不假装设上了）" + CLOCK_TAIL
        val days = parseDays(argsJson)
        val label = jstr(argsJson, "label").trim().ifBlank { jstr(argsJson, "message").trim() }
        val skipUi = jbool(argsJson, "skip_ui", true)
        val i = Intent(AlarmClock.ACTION_SET_ALARM).apply {
            putExtra(AlarmClock.EXTRA_HOUR, h)
            putExtra(AlarmClock.EXTRA_MINUTES, m)
            if (days.isNotEmpty()) putExtra(AlarmClock.EXTRA_DAYS, ArrayList(days))
            if (label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(i)
            val rep = if (days.isEmpty()) "不重复" else "重复：" + days.joinToString("、") { dName(it) }
            "已请系统时钟设闹钟：" + two(h) + ":" + two(m) + "（" + rep + "）" +
                (if (label.isNotBlank()) " 标签「$label」" else "") + "\n" +
                "★ EXTRA_SKIP_UI=" + skipUi + " —— **各 ROM 行为不一**（小米/澎湃可能仍弹一次确认）⇒ 以**实际界面**为准；" +
                "请到系统「时钟 → 闹钟」里核对真的出现了。" + CLOCK_TAIL
        } catch (t: Throwable) {
            "设闹钟失败：" + t.javaClass.simpleName + ": " + t.message + " —— 如实报" + CLOCK_TAIL
        }
    }

    private fun clockTimer(ctx: Context, argsJson: String?): String {
        val len = jstr(argsJson, "length").trim().toIntOrNull()
            ?: jstr(argsJson, "seconds").trim().toIntOrNull()
            ?: jstr(argsJson, "arg").trim().toIntOrNull()
        if (len == null || len <= 0)
            return "缺少 / 看不懂参数 length（设计时器的**时长·秒**，>0）"
        if (!canHandle(ctx, AlarmClock.ACTION_SET_TIMER))
            return "这台机器上**没有能处理「设计时器」的时钟 App** ⇒ 用不了（如实报，不假装设上了）" + CLOCK_TAIL
        val label = jstr(argsJson, "label").trim().ifBlank { jstr(argsJson, "message").trim() }
        val skipUi = jbool(argsJson, "skip_ui", true)
        val i = Intent(AlarmClock.ACTION_SET_TIMER).apply {
            putExtra(AlarmClock.EXTRA_LENGTH, len)
            if (label.isNotBlank()) putExtra(AlarmClock.EXTRA_MESSAGE, label)
            putExtra(AlarmClock.EXTRA_SKIP_UI, skipUi)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return try {
            ctx.startActivity(i)
            "已请系统时钟设计时器：" + fmtLen(len) + (if (label.isNotBlank()) " 标签「$label」" else "") + "\n" +
                "★ EXTRA_SKIP_UI=" + skipUi + " —— **各 ROM 行为不一**（小米/澎湃可能仍弹一次确认）⇒ 以**实际界面**为准；" +
                "请到系统「时钟 → 计时器」里核对真的出现了。" + CLOCK_TAIL
        } catch (t: Throwable) {
            "设计时器失败：" + t.javaClass.simpleName + ": " + t.message + " —— 如实报" + CLOCK_TAIL
        }
    }

    private fun clockOpen(ctx: Context, argsJson: String?): String {
        val which = jstr(argsJson, "which").trim().lowercase().ifBlank { jstr(argsJson, "arg").trim().lowercase() }
        val isTimer = which.startsWith("timer") || which.contains("计时")
        val act = if (isTimer) AlarmClock.ACTION_SHOW_TIMERS else AlarmClock.ACTION_SHOW_ALARMS
        val name = if (isTimer) "计时器" else "闹钟"
        if (!canHandle(ctx, act)) return "这台机器上没有能打开「$name」页的时钟 App ⇒ 用不了（如实报）"
        return try {
            ctx.startActivity(Intent(act).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            "已打开系统时钟的「$name」页 ✓（ACTION = $act）"
        } catch (t: Throwable) {
            "打开失败：" + t.javaClass.simpleName + ": " + t.message + " —— 如实报"
        }
    }

    /** ★ 秒表：**自己实现**（状态存 App，用单调时钟算差值）⇒ 零通知 / 零前台服务 / 零权限 */
    private fun clockStopwatch(argsJson: String?): String {
        val action = jstr(argsJson, "action").trim().lowercase()
            .ifBlank { jstr(argsJson, "arg").trim().lowercase() }
            .ifBlank { "read" }
        return when (action) {
            "start", "开始", "go", "run" ->
                if (Prefs.swRunning) "秒表**本来就在跑**（没有重复开始）—— 当前 " + fmtSw(swElapsedMs())
                else {
                    Prefs.swStartElapsed = SystemClock.elapsedRealtime()
                    Prefs.swRunning = true
                    "秒表已**开始**（单调时钟计时 · 零通知/零前台服务/零权限）—— 当前 00:00:00.0\n" +
                        "★ 切后台照样走：回来读的时候按 elapsedRealtime 差值算，不飘。"
                }
            "stop", "pause", "停止", "暂停", "halt" ->
                if (!Prefs.swRunning) "秒表本来就没在跑 —— 当前 " + fmtSw(swElapsedMs())
                else {
                    Prefs.swAccumMs = swElapsedMs()
                    Prefs.swRunning = false
                    "秒表已**停止** —— 读数 " + fmtSw(Prefs.swAccumMs)
                }
            "reset", "clear", "清零", "复位", "归零" -> {
                Prefs.swAccumMs = 0L
                Prefs.swStartElapsed = SystemClock.elapsedRealtime()
                "秒表已**清零**（" + (if (Prefs.swRunning) "仍在跑" else "未在跑") + "）—— 当前 " + fmtSw(swElapsedMs())
            }
            else ->
                if (Prefs.swRunning)
                    "秒表**在跑** —— 读数 " + fmtSw(swElapsedMs()) + "（单调时钟差值，切后台照样走）"
                else
                    "秒表**没在跑** —— 上次读数 " + fmtSw(Prefs.swAccumMs) + "（reset 可清零）"
        }
    }

    private fun swElapsedMs(): Long =
        Prefs.swAccumMs + if (Prefs.swRunning)
            (SystemClock.elapsedRealtime() - Prefs.swStartElapsed).coerceAtLeast(0L) else 0L

    private fun fmtSw(ms: Long): String {
        val t = ms.coerceAtLeast(0L)
        val h = t / 3_600_000L; val mi = (t / 60_000L) % 60L; val s = (t / 1000L) % 60L; val d = (t / 100L) % 10L
        return String.format(Locale.ROOT, "%02d:%02d:%02d.%d", h, mi, s, d)
    }

    private fun fmtLen(sec: Int): String =
        if (sec >= 3600) "${sec / 3600} 时 ${(sec % 3600) / 60} 分 ${sec % 60} 秒"
        else if (sec >= 60) "${sec / 60} 分 ${sec % 60} 秒"
        else "$sec 秒"

    /** 这台机器上有没有能处理该时钟动作的 App（package visibility 靠 Manifest <queries>） */
    private fun canHandle(ctx: Context, action: String): Boolean = runCatching {
        ctx.packageManager.queryIntentActivities(Intent(action), 0).isNotEmpty()
    }.getOrDefault(false)

    /** `days` 数组 / 名字 ⇒ Calendar 常量（周日=1 … 周六=7） */
    private fun parseDays(argsJson: String?): List<Int> {
        val o = runCatching { JSONObject(argsJson ?: "{}") }.getOrNull() ?: return emptyList()
        if (!o.has("days")) return emptyList()
        val out = mutableListOf<Int>()
        when (val v = o.opt("days")) {
            is JSONArray -> for (i in 0 until v.length()) {
                val n = v.optInt(i, -1)
                if (n in 1..7) out += n else dayNum(v.optString(i))?.let { out += it }
            }
            is String -> v.split(",", "，", "、", "|", "/", " ").map { it.trim() }
                .filter { it.isNotEmpty() }.forEach { dayNum(it)?.let { d -> out += d } }
            is Int -> if (v in 1..7) out += v
        }
        return out.distinct().sorted()
    }

    private fun dayNum(s: String): Int? = when (s.trim().lowercase()) {
        "1", "日", "周日", "星期日", "sun", "sunday" -> Calendar.SUNDAY
        "2", "一", "周一", "星期一", "mon", "monday" -> Calendar.MONDAY
        "3", "二", "周二", "星期二", "tue", "tuesday" -> Calendar.TUESDAY
        "4", "三", "周三", "星期三", "wed", "wednesday" -> Calendar.WEDNESDAY
        "5", "四", "周四", "星期四", "thu", "thursday" -> Calendar.THURSDAY
        "6", "五", "周五", "星期五", "fri", "friday" -> Calendar.FRIDAY
        "7", "六", "周六", "星期六", "sat", "saturday" -> Calendar.SATURDAY
        else -> null
    }

    private fun dName(d: Int): String = when (d) {
        Calendar.SUNDAY -> "周日"; Calendar.MONDAY -> "周一"; Calendar.TUESDAY -> "周二"
        Calendar.WEDNESDAY -> "周三"; Calendar.THURSDAY -> "周四"; Calendar.FRIDAY -> "周五"
        Calendar.SATURDAY -> "周六"; else -> d.toString()
    }

    private fun two(n: Int): String = String.format(Locale.ROOT, "%02d", n)

    private fun jbool(argsJson: String?, key: String, def: Boolean): Boolean = runCatching {
        val o = JSONObject(argsJson ?: "{}")
        if (o.has(key)) o.optBoolean(key, def) else def
    }.getOrDefault(def)

    // ---------------- 小工具 ----------------

    private fun fmtTs(ms: Long, allDay: Boolean): String =
        if (allDay) SimpleDateFormat("MM-dd", Locale.CHINA).format(Date(ms))
        else SimpleDateFormat("MM-dd HH:mm", Locale.CHINA).format(Date(ms))

    private fun parseTs(s: String): Long? {
        val t = s.trim()
        if (t.isEmpty()) return null
        t.toLongOrNull()?.let { return it }
        for (p in arrayOf("yyyy-MM-dd HH:mm", "yyyy-MM-dd HH:mm:ss", "MM-dd HH:mm")) {
            runCatching {
                SimpleDateFormat(p, Locale.CHINA).parse(t)?.time
            }.getOrNull()?.let { return it }
        }
        return null
    }

    private fun jstr(argsJson: String?, key: String): String =
        runCatching { JSONObject(argsJson ?: "{}").optString(key, "") }.getOrDefault("")

    private fun argOf(argsJson: String?): String =
        runCatching { JSONObject(argsJson ?: "{}").optString("arg", "") }.getOrDefault("")

    private fun parseOptions(argsJson: String?): List<String> {
        val o = runCatching { JSONObject(argsJson ?: "{}") }.getOrNull() ?: return emptyList()
        if (!o.has("options")) return emptyList()
        val v = o.opt("options")
        if (v is JSONArray) return (0 until v.length()).map { v.optString(it) }.filter { it.isNotBlank() }
        if (v is String) return v.split(",", "，", "|", "/").map { it.trim() }.filter { it.isNotEmpty() }
        return emptyList()
    }

    // ---------------- ★★ r288：WiFi 信息（`local_wifi`） ----------------

    /**
     * 当前 WiFi 名（SSID）/ 信号 / 是否计费 / 是否已连 / 网络类型。
     * ★ SSID 要**定位权限**（Android 10+）⇒ 没授权**如实说「要定位权限」**（✗ 不谎报成 WiFi 名）。
     * ★ ✗ 不程序化开 / 关 WiFi（Android 10+ 基本禁止）⇒ 如实说「请你自己开」。
     * ★ 隐私：一次一取 · ✗ 不写日志 · ✗ 不进备份。
     */
    private fun wifi(ctx: Context): String {
        val wm = runCatching { ctx.getSystemService(android.net.wifi.WifiManager::class.java) }.getOrNull()
        val cm = runCatching { ctx.getSystemService(android.net.ConnectivityManager::class.java) }.getOrNull()
        val hasLoc = LocalPermTools.granted(ctx, android.Manifest.permission.ACCESS_FINE_LOCATION) ||
            LocalPermTools.granted(ctx, android.Manifest.permission.ACCESS_COARSE_LOCATION)
        val locOn = runCatching {
            ctx.getSystemService(android.location.LocationManager::class.java)?.isLocationEnabled == true
        }.getOrDefault(false)

        val sb = StringBuilder("WiFi 信息：\n")

        // 网络类型 / 是否已连 / 是否计费（★ 这些不需要定位权限）
        runCatching {
            val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
            val type = when {
                caps == null -> "无网络（当前没有活动网络）"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI) -> "WiFi"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_CELLULAR) -> "蜂窝（移动数据）"
                caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_ETHERNET) -> "以太网"
                else -> "其它"
            }
            sb.append("· 网络类型：").append(type).append('\n')
            sb.append("· 是否已连：").append(if (caps != null) "已连（有活动网络）" else "未连（无活动网络）").append('\n')
            sb.append("· 是否计费（metered）：").append(
                when {
                    caps == null -> "未知（无活动网络）"
                    !caps.hasCapability(android.net.NetworkCapabilities.NET_CAPABILITY_NOT_METERED) -> "是（计费网络，如手机流量 / 收费热点）"
                    else -> "否（不计费）"
                },
            ).append('\n')
        }

        // WiFi 开关（读状态 —— normal 权限，声明即授予）
        val wifiEnabled = runCatching { wm?.isWifiEnabled }.getOrNull()
        sb.append("· WiFi 开关：").append(when (wifiEnabled) { true -> "开"; false -> "关"; null -> "读不到（如实报）" }).append('\n')

        // SSID（★ 要定位权限）
        if (!hasLoc) {
            sb.append("· 当前 WiFi 名（SSID）：**要定位权限** —— Android 10+ 读 SSID 需要「定位」权限，现在**没给** ⇒ **拿不到**。")
                .append("★ 如实报，✗ **不谎报成 WiFi 名 / ✗ 不编 SSID**。\n")
            sb.append("　★ 去授权：设置 → 本地工具 → 「WiFi 信息」旁「去授权」（会弹框）。\n")
        } else {
            @Suppress("DEPRECATION")
            val legacy = runCatching { wm?.connectionInfo }.getOrNull()
            val modern = if (Build.VERSION.SDK_INT >= 31) runCatching {
                val caps = cm?.getNetworkCapabilities(cm.activeNetwork)
                if (caps != null && caps.hasTransport(android.net.NetworkCapabilities.TRANSPORT_WIFI))
                    caps.transportInfo as? android.net.wifi.WifiInfo else null
            }.getOrNull() else null
            fun cleanSsid(raw: String?): String? = raw?.let {
                if (it.length >= 2 && it.startsWith("\"") && it.endsWith("\"")) it.substring(1, it.length - 1) else it
            }?.takeIf { it.isNotBlank() && it != "<unknown ssid>" && it != "0x" }
            var ssid: String? = null
            var src = ""
            listOf("CM.transportInfo" to modern, "getConnectionInfo" to legacy).forEach { (nm, w) ->
                val s = cleanSsid(runCatching { w?.ssid }.getOrNull())
                if (ssid == null && s != null) { ssid = s; src = nm }
            }
            if (ssid == null) {
                val why = when {
                    !locOn -> "已给定位权限，但**系统定位服务关着**（Android 要「定位服务开 ＋ 定位权限」才有 SSID）—— 请打开系统定位服务后重试。"
                    else -> "已给权限 / 定位服务也开着，仍读不到（本 ROM 可能把非系统 App 的 SSID 额外脱敏，或当前**没连 WiFi**）—— 如实报，✗ 不假装。"
                }
                sb.append("· 当前 WiFi 名（SSID）：**拿不到** —— ").append(why).append('\n')
            } else {
                sb.append("· 当前 WiFi 名（SSID）：**").append(ssid).append("**（来源：").append(src).append("）\n")
            }
            // 信号强度 / 链接速度 / 频率（★ 不需要定位权限）
            runCatching { legacy?.rssi?.takeIf { it != 0 }?.let { sb.append("· 信号强度（RSSI）：").append(it).append(" dBm\n") } }
            runCatching { legacy?.linkSpeed?.takeIf { it > 0 }?.let { sb.append("· 链接速度：").append(it).append(" Mbps\n") } }
            runCatching { legacy?.frequency?.takeIf { it > 0 }?.let { sb.append("· 频率：").append(it).append(" MHz\n") } }
        }

        sb.append("★ 做不到（如实）：本工具**不能**帮你开 / 关 WiFi（Android 10+ 基本禁止程序化开关）⇒ 要开会关请你自己在系统里操作（✗ 不返回成功）。")
        return sb.toString().trimEnd()
    }
}
