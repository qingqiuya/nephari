package top.nephari.notif

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.os.Build

/**
 * ★★ 2026-10-17（作者：「做梦」）：**每天 03:00 整理一次记忆**。
 *
 * 口径：
 *   · 只在**充电**时做（半夜不充电就跳过 —— 省电、也符合"睡觉时才整理"的直觉）
 *   · 做完推一条「做梦完成：候选 N · 新增 M · 合并 K」；没东西可记也如实说
 *   · 失败不吵（只留日志），因为这是后台整理，不该半夜弹错误
 */
object DreamAlarms {

    private const val REQ = 7701

    private fun pi(ctx: Context): PendingIntent {
        val i = Intent(ctx, DreamReceiver::class.java)
        return PendingIntent.getBroadcast(
            ctx, REQ, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }

    fun schedule(ctx: Context) {
        val am = ctx.getSystemService(AlarmManager::class.java) ?: return
        val c = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 3); set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0); set(java.util.Calendar.MILLISECOND, 0)
            if (timeInMillis <= System.currentTimeMillis()) add(java.util.Calendar.DAY_OF_YEAR, 1)
        }
        runCatching {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()) {
                am.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, c.timeInMillis, pi(ctx))
            } else {
                am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, c.timeInMillis, pi(ctx))
            }
        }
    }

    fun cancel(ctx: Context) = runCatching { ctx.getSystemService(AlarmManager::class.java)?.cancel(pi(ctx)) }
}

class DreamReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        // 明天继续排（一次性闹钟）
        DreamAlarms.schedule(ctx)
        val bm = ctx.getSystemService(Context.BATTERY_SERVICE) as? android.os.BatteryManager
        val charging = bm?.isCharging ?: false
        if (!charging) {
            android.util.Log.i("NephosDream", "到点了但没在充电 ⇒ 这次跳过（明天再说）")
            return
        }
        android.util.Log.i("NephosDream", "03:00 且在充电 ⇒ 开始整理记忆")
        BackgroundAgentService.startDream(ctx)
    }
}
