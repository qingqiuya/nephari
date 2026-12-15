package top.nephari.notif

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.Prefs

/**
 * ★★ 2026-10-17（B7 · 作者）：**定时提醒** —— 到点弹一条通知，点开就是一条新会话。
 *
 * v1 的诚实边界（写在这里，也写在界面上）：
 *   · 做的是**提醒**：到点通知你，点一下进入新会话并预填好那句话（不是偷偷在后台替你跑模型）
 *   · 为什么先不做"后台自动跑"：Android 8+ 后台服务会被掐，要跑得靠前台服务 + 常驻通知 +
 *     引擎会话语义（会话落库/失败重试/通知结果）—— 那是另一件事，等这条用顺手了再上
 *   · 重复口径：每天同一时刻（daily）或**只响一次**（once，响完自动关）
 *   · 设备重启：BOOT_COMPLETED 后重新登记（否则闹钟全丢）
 */
data class Schedule(
    val id: Long,
    val title: String,
    val text: String,
    val hour: Int,
    val minute: Int,
    val daily: Boolean,
    val enabled: Boolean,
) {
    fun timeText(): String = "%02d:%02d".format(hour, minute) + if (daily) " · 每天" else " · 一次"
}

object ScheduleStore {

    private const val KEY = "schedules_json"

    fun list(): List<Schedule> = runCatching {
        val raw = Prefs.rawString(KEY)
        if (raw.isBlank()) return emptyList()
        val arr = JSONArray(raw)
        (0 until arr.length()).mapNotNull { i ->
            val o = arr.optJSONObject(i) ?: return@mapNotNull null
            Schedule(
                id = o.optLong("id"),
                title = o.optString("title", "提醒"),
                text = o.optString("text", ""),
                hour = o.optInt("hour", 9),
                minute = o.optInt("minute", 0),
                daily = o.optBoolean("daily", true),
                enabled = o.optBoolean("enabled", true),
            )
        }
    }.getOrDefault(emptyList())

    fun save(items: List<Schedule>) {
        val arr = JSONArray()
        items.forEach { s ->
            arr.put(JSONObject().apply {
                put("id", s.id); put("title", s.title); put("text", s.text)
                put("hour", s.hour); put("minute", s.minute)
                put("daily", s.daily); put("enabled", s.enabled)
            })
        }
        Prefs.putRawString(KEY, arr.toString())
    }

    fun add(title: String, text: String, hour: Int, minute: Int, daily: Boolean): Schedule {
        val s = Schedule(
            id = System.currentTimeMillis(),
            title = title.ifBlank { "提醒" }, text = text, hour = hour, minute = minute,
            daily = daily, enabled = true,
        )
        save(list() + s)
        return s
    }

    fun remove(id: Long) = save(list().filterNot { it.id == id })

    fun setEnabled(id: Long, on: Boolean) = save(list().map { if (it.id == id) it.copy(enabled = on) else it })

    fun find(id: Long): Schedule? = list().firstOrNull { it.id == id }
}

/** 闹钟登记（exact 不给权限就退到 setAndAllowWhileIdle —— 晚几分钟也比不响强，如实记日志） */
object ScheduleAlarms {

    private const val REQ = 7300

    private fun pi(ctx: Context, id: Long): PendingIntent {
        val i = Intent(ctx, ScheduleReceiver::class.java).apply {
            action = ScheduleReceiver.ACTION_FIRE
            putExtra("id", id)
        }
        return PendingIntent.getBroadcast(
            ctx, (REQ + (id % 100000)).toInt(), i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    /** 下次触发时刻（毫秒）：今天的点过了就明天（daily）或不再（once 由调用方处理） */
    fun nextAt(s: Schedule, now: Long = System.currentTimeMillis()): Long {
        val c = java.util.Calendar.getInstance().apply {
            timeInMillis = now
            set(java.util.Calendar.HOUR_OF_DAY, s.hour)
            set(java.util.Calendar.MINUTE, s.minute)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        if (c.timeInMillis <= now) c.add(java.util.Calendar.DAY_OF_YEAR, 1)
        return c.timeInMillis
    }

    fun schedule(ctx: Context, s: Schedule) {
        if (!s.enabled) { cancel(ctx, s.id); return }
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val at = nextAt(s)
        val op = pi(ctx, s.id)
        runCatching {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
                android.util.Log.w("NephosSchedule", "没有精确闹钟权限 ⇒ 用 setAndAllowWhileIdle（可能晚几分钟）")
            }
        }.onFailure { android.util.Log.w("NephosSchedule", "登记闹钟失败：${it.message}") }
    }

    fun cancel(ctx: Context, id: Long) {
        runCatching {
            ctx.getSystemService(AlarmManager::class.java)?.cancel(pi(ctx, id))
        }
    }

    /** 全量重登（改了列表 / 开机后调） */
    fun rescheduleAll(ctx: Context) {
        ScheduleStore.list().forEach { s ->
            if (s.enabled) schedule(ctx, s) else cancel(ctx, s.id)
        }
    }
}
