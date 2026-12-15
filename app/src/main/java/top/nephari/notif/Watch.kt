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
 * ★★ 2026-10-18（作者「还有啥功能」→ 条件监控）：**`local_watch`** —— 让模型自己下命令"盯着某件事"。
 *
 * 与 `local_later` 的区别：
 *   · later = **到点**继续（一次性）
 *   · watch = **按间隔反复看一个条件**，满足就汇报并结束；到期限自动停（默认 2 小时）
 *
 * 谁判断"满足没满足"：**模型自己**（每轮给它条件 + 上次结果，让它回 `WATCH: DONE` / `WATCH: WAIT`）。
 * 这里只做记账和闹钟，不做规则引擎 —— 与作者「模型驱动」的口径一致。
 */
data class WatchItem(
    val id: Long,
    /** 挂在哪条会话上（0 = 新会话） */
    val convId: Long,
    /** 要盯的条件（自然语言，模型每轮自己判断） */
    val cond: String,
    /** 检查间隔（分钟） */
    val everyMin: Int,
    /** 最晚盯到什么时候（毫秒） */
    val until: Long,
    /** 满足时要做的事（一句话，模型照做） */
    val onHit: String = "",
    val status: String = "watching",  // watching / done / expired / cancelled
    val checks: Int = 0,
    val lastNote: String = "",
)

object WatchStore {
    private const val KEY = "watch_items"

    fun list(): List<WatchItem> {
        val raw = Prefs.rawString(KEY)
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val a = JSONArray(raw)
            (0 until a.length()).map { i ->
                val o = a.getJSONObject(i)
                WatchItem(
                    id = o.optLong("id"), convId = o.optLong("convId"),
                    cond = o.optString("cond"), everyMin = o.optInt("everyMin", 5),
                    until = o.optLong("until"), onHit = o.optString("onHit"),
                    status = o.optString("status", "watching"),
                    checks = o.optInt("checks", 0), lastNote = o.optString("lastNote"),
                )
            }
        }.getOrDefault(emptyList())
    }

    private fun save(list: List<WatchItem>) {
        val a = JSONArray()
        list.forEach { w ->
            a.put(JSONObject().apply {
                put("id", w.id); put("convId", w.convId); put("cond", w.cond)
                put("everyMin", w.everyMin); put("until", w.until); put("onHit", w.onHit)
                put("status", w.status); put("checks", w.checks); put("lastNote", w.lastNote.take(300))
            })
        }
        Prefs.putRawString(KEY, a.toString())
    }

    fun add(convId: Long, cond: String, everyMin: Int, until: Long, onHit: String): WatchItem {
        val w = WatchItem(
            id = System.currentTimeMillis(), convId = convId, cond = cond,
            everyMin = everyMin.coerceIn(1, 720), until = until, onHit = onHit,
        )
        save(list() + w)
        return w
    }

    fun find(id: Long): WatchItem? = list().firstOrNull { it.id == id }

    fun update(id: Long, f: (WatchItem) -> WatchItem) = save(list().map { if (it.id == id) f(it) else it })

    fun cancel(id: Long) = update(id) { it.copy(status = "cancelled") }
}

object WatchAlarms {
    private const val REQ = 7800

    private fun pi(ctx: Context, id: Long): PendingIntent {
        val i = Intent(ctx, WatchReceiver::class.java).putExtra("id", id)
        return PendingIntent.getBroadcast(
            ctx, (REQ + (id % 100000)).toInt(), i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun scheduleIn(ctx: Context, id: Long, minutes: Int) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val at = System.currentTimeMillis() + minutes.coerceAtLeast(1) * 60_000L
        val op = pi(ctx, id)
        runCatching {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, op)
            }
        }
    }

    fun cancel(ctx: Context, id: Long) =
        runCatching { ctx.getSystemService(AlarmManager::class.java)?.cancel(pi(ctx, id)) }
}

class WatchReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getLongExtra("id", 0L)
        val w = WatchStore.find(id)
        if (w == null || w.status != "watching") {
            android.util.Log.w("NephosWatch", "到点了但条目不在/已结束（id=$id）")
            return
        }
        if (System.currentTimeMillis() > w.until) {
            WatchStore.update(id) { it.copy(status = "expired") }
            android.util.Log.i("NephosWatch", "到期自动停：${w.cond.take(40)}")
            return
        }
        BackgroundAgentService.startWatch(ctx, id)
    }
}
