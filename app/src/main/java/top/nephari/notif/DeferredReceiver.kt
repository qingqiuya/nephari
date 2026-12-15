package top.nephari.notif

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * ★★ 2026-10-17：`local_later` 到点 —— 拉起 [BackgroundAgentService] 接着那一轮继续。
 * ★ 找不到条目就静默结束（可能被用户删了），但**留一行日志**。
 */
class DeferredReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        val id = intent.getLongExtra("id", 0L)
        val d = DeferredStore.find(id)
        if (d == null || d.status != "pending") {
            android.util.Log.w("NephosLater", "到点了但找不到条目（id=$id）⇒ 忽略")
            return
        }
        android.util.Log.i("NephosLater", "到点继续：${d.note.take(40)}")
        BackgroundAgentService.startDeferred(ctx, id)
    }
}
