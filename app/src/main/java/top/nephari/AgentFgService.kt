package top.nephari

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * 前台服务：让「长回复」在锁屏 / 切后台时不断
 *
 * ★ 为什么需要（定稿 01 §2 硬需求）：
 *   没有前台服务时，App 退到后台 → 进程变 cached → 会被冻结/回收 → 流式回包中断，
 *   现象就是「一锁屏就断」。有前台服务 = 进程处于前台优先级，协程能继续跑完。
 *
 * ★ 职责刻意做小：**只负责"别被冻死"**，不搬引擎、不搬业务。
 *   （把引擎搬进 Service 是另一个量级的改造；先解决"断"的问题。）
 *   用法：开始发送 start()，收完结 stop()。
 */
class AgentFgService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        startForeground(NOTIFY_ID, buildNotification())
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_NOT_STICKY

    private fun buildNotification(): Notification {
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL)
        else
            @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("Nephari 正在处理")
            .setContentText("模型回复中…（可以锁屏，回来还在）")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "nephari.agent"
        private const val NOTIFY_ID = 1001

        fun start(ctx: Context) {
            runCatching {
                val i = Intent(ctx, AgentFgService::class.java)
                ctx.startForegroundService(i)          // API 26+：先起服务，服务里 5s 内必须 startForeground
            }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, AgentFgService::class.java)) }
        }

        private fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL) != null) return
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Nephari 运行中", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            )
        }
    }
}
