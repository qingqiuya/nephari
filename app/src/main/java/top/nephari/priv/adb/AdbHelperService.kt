package top.nephari.priv.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder

/**
 * adb 档 · 助手看护前台服务  v1.0（2026-09-26 作者）
 *
 * 为什么需要它（item 3 · 无 root 机）：
 *   adb(2000) 助手是**独立进程**（`nephari_shell`）。它被杀之后，靠 App 自己把它拉回来；
 *   而这个「拉回」的动作必须**在进程不被冻死/回收的前提下**才做得到 ⇒ 放进前台服务。
 *   （没有前台服务：App 退后台变 cached → 被冻结 ⇒ 看护循环停摆 ⇒ 助手没人管 ✗）
 *
 * ★ 职责刻意做小：**只跑看护循环**（[AdbHelperWatch.startWatchdog]），不搬业务。
 * ★ 提醒：无 root 机上「重新拉起」= App 自己连 adbd ⇒ 设备会弹「允许 USB 调试吗」，
 *   需要点一下（或由宿主侧 `nephari_adb_grant.sh` 代劳）。这是本档**如实的上限**，不是 bug。
 */
class AdbHelperService : Service() {

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        ensureChannel(this)
        startForeground(NOTIFY_ID, buildNotification())
        AdbHelperWatch.init(this)
        AdbHelperWatch.startWatchdog()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int = START_STICKY

    override fun onDestroy() {
        AdbHelperWatch.stopWatchdog()
        super.onDestroy()
    }

    private fun buildNotification(): Notification {
        val b = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O)
            Notification.Builder(this, CHANNEL)
        else
            @Suppress("DEPRECATION") Notification.Builder(this)
        return b.setContentTitle("Nephari adb 助手看护中")
            .setContentText("助手不在时自动拉回（无 root 机需点一次授权框）")
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL = "nephari.adbhelper"
        private const val NOTIFY_ID = 1002

        fun start(ctx: Context) {
            runCatching { ctx.startForegroundService(Intent(ctx, AdbHelperService::class.java)) }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, AdbHelperService::class.java)) }
        }

        private fun ensureChannel(ctx: Context) {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) return
            val nm = ctx.getSystemService(NotificationManager::class.java) ?: return
            if (nm.getNotificationChannel(CHANNEL) != null) return
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL, "Nephari adb 看护", NotificationManager.IMPORTANCE_LOW).apply {
                    setShowBadge(false)
                }
            )
        }
    }
}
