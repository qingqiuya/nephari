package top.nephari.notif

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import top.nephari.MainActivity

/**
 * ★★ r318（2026-10-17）：**回复完成通知** —— 切后台/锁屏时，它答完了喊你一声。
 *
 * 之前只有"运行中"那个常驻通知（`AgentFgService`，IMPORTANCE_LOW、不响不亮），
 * 你切走后它答完了**没有任何提示**，回来才发现已经好了。
 *
 * 三条口径：
 *   ① **只在前台看不见时才发**（`AppVisibility`）—— 正在看的时候弹通知是噪音；
 *   ② 点通知**直接落到那条会话**（复用 MainActivity 现有的 `go=chat&conv=…` 路由）；
 *   ③ 正文**截断**（120 字）—— 通知栏不是读长文的地方；全文在会话里。
 */
object ReplyNotify {

    private const val CHANNEL = "nephari.reply"

    private fun idFor(convId: Long): Int = (2000 + (convId % 100000)).toInt()

    private fun ensureChannel(ctx: Context, nm: NotificationManager) {
        if (nm.getNotificationChannel(CHANNEL) != null) return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "回复完成", NotificationManager.IMPORTANCE_DEFAULT).apply {
                description = "Nephari 在后台答完一轮时提醒你"
                setShowBadge(true)
            },
        )
    }

    /** 组名：多条会话的"答完了"归到一组（小米/原生都会折叠） */
    private const val GROUP = "nephari.reply.group"
    private const val SUMMARY_ID = 1999

    /**
     * 答完了 ⇒ 喊一声（调用方自己判该不该喊；这里**不**判前台）。
     *
     * ★★ 2026-10-17（A2）：这里加两道闸 ——
     *   ① 这个会话**静音**了 ⇒ 不弹（会话列表长按菜单里切）
     *   ② 现在在**免打扰时段** ⇒ 不弹（设置 → 其他设置 → 回复完成通知）
     *   被挡下时不发通知，但**不改会话状态**（未读标记照常）。
     */
    fun done(ctx: Context, convId: Long, title: String, text: String) {
        if (top.nephari.Prefs.convMuted(convId)) {
            android.util.Log.i("NephosNotify", "会话 $convId 已静音 ⇒ 不弹")
            return
        }
        if (top.nephari.Prefs.inDndNow()) {
            android.util.Log.i("NephosNotify", "免打扰时段 ⇒ 不弹（会话 $convId）")
            return
        }
        val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
        ensureChannel(ctx, nm)
        val intent = Intent(ctx, MainActivity::class.java).apply {
            putExtra("go", "chat")
            putExtra("conv", convId)
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val pi = PendingIntent.getActivity(
            ctx, idFor(convId), intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(ctx, CHANNEL)
            .setContentTitle(title.ifBlank { "Nephari" })
            .setContentText(text.replace('\n', ' ').take(120))
            .setStyle(Notification.BigTextStyle().bigText(text.take(400)))
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setAutoCancel(true)
            .setGroup(GROUP)
            .setContentIntent(pi)
            .build()
        // ★ 没给通知权限（Android 13+）时系统会静默忽略；✗ 不让它崩主流程
        runCatching { nm.notify(idFor(convId), n) }
        runCatching { postSummary(ctx, nm) }
    }

    /** 组摘要：≥2 条时才出（一条时系统自己折叠成一条，不用摘要） */
    private fun postSummary(ctx: Context, nm: NotificationManager) {
        val alive = nm.activeNotifications.filter { it.id != SUMMARY_ID && it.packageName == ctx.packageName }
        if (alive.size < 2) {
            nm.cancel(SUMMARY_ID)
            return
        }
        val summary = Notification.Builder(ctx, CHANNEL)
            .setContentTitle("${alive.size} 个会话有新回复")
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setGroup(GROUP)
            .setGroupSummary(true)
            .setAutoCancel(true)
            .build()
        nm.notify(SUMMARY_ID, summary)
    }

    /** 打开那条会话 ⇒ 把通知收掉 */
    fun cancel(ctx: Context, convId: Long) {
        runCatching {
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return@runCatching
            nm.cancel(idFor(convId))
            // 只剩一条（或没有）时把摘要收掉，别留个"2 个会话"的空壳
            val alive = nm.activeNotifications.filter { it.id != SUMMARY_ID && it.packageName == ctx.packageName }
            if (alive.size < 2) nm.cancel(SUMMARY_ID)
        }
    }
}

/**
 * ★ App 在不在前台 —— 用**活动计数**（ActivityLifecycleCallbacks 维护）判断。
 * 比 ProcessLifecycleOwner 少一个依赖；对"要不要弹通知"这种判断足够。
 */
object AppVisibility {
    @Volatile
    var startedActivities: Int = 0

    val inForeground: Boolean get() = startedActivities > 0
}
