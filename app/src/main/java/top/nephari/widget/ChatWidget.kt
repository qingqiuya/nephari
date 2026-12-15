package top.nephari.widget

import android.app.PendingIntent
import android.appwidget.AppWidgetManager
import android.appwidget.AppWidgetProvider
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews
import top.nephari.MainActivity
import top.nephari.R

/**
 * ★★ 2026-10-17（B11 · 作者）：**桌面小组件** —— 一键「新会话 / 语音 / 打开」。
 *
 * 为什么不做输入框：桌面上的 EditText 各家 ROM 行为不一致（有的直接不给焦点），
 *   而且小组件点开 App 打字本来就更顺 —— 所以这里只做**入口**，不假装能直接聊。
 * 刷新策略：`updatePeriodMillis=0`（不周期刷新）—— 三个按钮是静态的，没必要定时唤醒耗电。
 */
class ChatWidget : AppWidgetProvider() {

    override fun onUpdate(ctx: Context, mgr: AppWidgetManager, ids: IntArray) {
        ids.forEach { id ->
            val v = RemoteViews(ctx.packageName, R.layout.widget_chat)
            v.setOnClickPendingIntent(R.id.w_new, go(ctx, "new", 1))
            v.setOnClickPendingIntent(R.id.w_voice, go(ctx, "voice", 2))
            v.setOnClickPendingIntent(R.id.w_open, go(ctx, "", 3))
            mgr.updateAppWidget(id, v)
        }
    }

    private fun go(ctx: Context, route: String, code: Int): PendingIntent {
        val i = Intent(ctx, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            if (route.isNotEmpty()) putExtra("go", route)
        }
        return PendingIntent.getActivity(
            ctx, code, i,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
    }
}
