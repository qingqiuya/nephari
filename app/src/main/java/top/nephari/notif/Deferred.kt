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
 * ★★ 2026-10-17（作者：「这是个模型驱动的框架」）：**时间轴** —— 让模型能说「过会儿再干」。
 *
 * 为什么它不是"定时任务"：条目是**模型自己**在对话里排的（`local_later` 工具），
 * 到点由 [DeferredReceiver] 拉起 [BackgroundAgentService] **接着那一轮继续想**，结果推一条通知。
 * 人只看到结果，不配规则。
 *
 * 存储：SharedPreferences 一行 JSON（与 ScheduleStore 同一套极简口径）。
 */
data class Deferral(
    val id: Long,
    /** 哪条对话上继续（0 = 新的） */
    val convId: Long,
    /** 到点时刻（毫秒） */
    val at: Long,
    /** 到时候要接着做的事（模型自己写的一句话） */
    val note: String,
    /** pending / done / failed */
    val status: String = "pending",
    val result: String = "",
)

object DeferredStore {

    private const val KEY = "deferred_runs"

    fun list(): List<Deferral> {
        val raw = Prefs.rawString(KEY)
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val a = JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                Deferral(
                    id = o.optLong("id"),
                    convId = o.optLong("convId"),
                    at = o.optLong("at"),
                    note = o.optString("note"),
                    status = o.optString("status", "pending"),
                    result = o.optString("result"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun save(list: List<Deferral>) {
        val a = JSONArray()
        list.forEach { d ->
            a.put(JSONObject().apply {
                put("id", d.id); put("convId", d.convId); put("at", d.at)
                put("note", d.note); put("status", d.status); put("result", d.result.take(500))
            })
        }
        Prefs.putRawString(KEY, a.toString())
    }

    fun add(convId: Long, at: Long, note: String): Deferral {
        val d = Deferral(id = System.currentTimeMillis(), convId = convId, at = at, note = note)
        save(list() + d)
        return d
    }

    fun find(id: Long): Deferral? = list().firstOrNull { it.id == id }

    fun update(id: Long, status: String, result: String = "") =
        save(list().map { if (it.id == id) it.copy(status = status, result = result) else it })

    fun remove(id: Long) = save(list().filterNot { it.id == id })

    /** 还挂着的（启动时可重登） */
    fun pending(): List<Deferral> = list().filter { it.status == "pending" && it.at > 0 }
}

/** 到点唤醒（与 [ScheduleAlarms] 同一套路：能精确就精确，不能就晚几分钟） */
object DeferredAlarms {

    private const val REQ = 7600

    private fun pi(ctx: Context, id: Long): PendingIntent {
        val i = Intent(ctx, DeferredReceiver::class.java).apply { putExtra("id", id) }
        return PendingIntent.getBroadcast(
            ctx, (REQ + (id % 100000)).toInt(), i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun schedule(ctx: Context, d: Deferral) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val op = pi(ctx, d.id)
        runCatching {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, d.at, op)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, d.at, op)
            }
        }.onFailure { android.util.Log.w("NephosLater", "登记失败：${it.message}") }
    }

    fun cancel(ctx: Context, id: Long) {
        runCatching { ctx.getSystemService(AlarmManager::class.java)?.cancel(pi(ctx, id)) }
    }
}
