package top.nephari.notif

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import top.nephari.MainActivity

/**
 * ★★ 2026-10-17（B7）：到点触发 —— 弹一条通知（点开 = 新会话并预填那句话），然后登记下一次。
 * 另外还负责开机后重新登记（`BOOT_COMPLETED`）—— 否则重启一次，所有闹钟都丢。
 */
class ScheduleReceiver : BroadcastReceiver() {

    companion object {
        const val ACTION_FIRE = "top.nephari.SCHEDULE_FIRE"
        private const val CHANNEL = "nephari.remind"

        fun ensureChannel(ctx: Context) {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL) != null) return
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "定时提醒", NotificationManager.IMPORTANCE_DEFAULT).apply {
                    description = "到点提醒你去跟 Nephari 说一句话"
                },
            )
        }
    }

    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED -> {
                ScheduleAlarms.rescheduleAll(ctx)
                // ★★ 2026-10-17（B8）：语音唤醒也顺手续上 —— 只是**尽力**：Android 14+ 从
                //   BOOT_COMPLETED 起 microphone 型前台服务可能直接 SecurityException，
                //   那就兜住，等下次打开 App 由 MainActivity 补（那条是前台起，稳）。
                runCatching {
                    top.nephari.Prefs.init(ctx)
                    if (top.nephari.Prefs.wakeOn) top.nephari.speech.WakeWordService.start(ctx)
                }.onFailure {
                    android.util.Log.w("NephosWake", "开机续唤醒被系统拒：${it.javaClass.simpleName}")
                }
            }
            ACTION_FIRE -> {
                val id = intent.getLongExtra("id", 0L)
                val s = ScheduleStore.find(id)
                if (s == null || !s.enabled) return
                notifyFire(ctx, s)
                // 一次性 ⇒ 响完关掉；每天 ⇒ 登记明天同一时刻
                if (!s.daily) {
                    ScheduleStore.setEnabled(s.id, false)
                } else {
                    ScheduleAlarms.schedule(ctx, s)
                }
            }
        }
    }

    private fun notifyFire(ctx: Context, s: Schedule) {
        ensureChannel(ctx)
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        val i = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("go", "new")
            putExtra("prefill", s.text)
        }
        val pi = PendingIntent.getActivity(
            ctx, (9000 + (s.id % 10000)).toInt(), i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(ctx, CHANNEL)
            .setContentTitle(s.title.ifBlank { "提醒" })
            .setContentText(s.text.ifBlank { "到点了" }.take(80))
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setAutoCancel(true)
            .setContentIntent(pi)
            .build()
        runCatching { nm.notify((9100 + (s.id % 10000)).toInt(), n) }
    }
}
