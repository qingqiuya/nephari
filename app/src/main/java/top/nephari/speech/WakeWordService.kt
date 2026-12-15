package top.nephari.speech

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import top.nephari.MainActivity
import top.nephari.Prefs

/**
 * ★★ 2026-10-17（B8）：**常听服务** —— 前台服务 + 通知栏常驻（Android 要求这么干才能一直拿麦克风）。
 *   ★ 开关在设置里；关掉 = 立即停服务（notification 也撤）。
 *   ★ 唤醒命中 ⇒ 打开语音会话（`go=voice`）并**自己停 5 秒**，避免同一句话连触发。
 */
class WakeWordService : Service() {

    companion object {
        const val CHANNEL = "nephari.wake"
        const val ACTION_START = "top.nephari.WAKE_START"
        const val ACTION_STOP = "top.nephari.WAKE_STOP"
        @Volatile var running = false
            private set

        fun start(ctx: Context) {
            val i = Intent(ctx, WakeWordService::class.java).setAction(ACTION_START)
            runCatching { ctx.startForegroundService(i) }
        }

        fun stop(ctx: Context) {
            ctx.stopService(Intent(ctx, WakeWordService::class.java))
            running = false
        }
    }

    private var engine: SherpaKwsEngine? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        // ★★ 2026-10-17：服务可能被直接拉起（App 进程没跑过）⇒ Prefs 还没 init，
        //   否则 onStartCommand 读 Prefs.wakePhrase 会 lateinit 崩（真机复现过）
        runCatching { top.nephari.Prefs.init(this) }
        ensureChannel()
        startForeground(4711, notification("正在听唤醒词…"))
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP) { stopSelf(); return START_NOT_STICKY }
        if (engine == null) {
            running = true
            engine = newEngine()
        }
        return START_STICKY
    }

    private fun onWake(text: String) {
        // ★★ 2026-10-17：**自测模式** —— 只计数、重新武装，不弹浮窗、不开界面（别打扰）
        if (WakeWordBench.active) {
            WakeWordBench.onHit()
            android.util.Log.i("NephosWake", "自测命中（${text.take(12)}）⇒ 只计数，不弹浮窗")
            runCatching { engine?.stop() }
            engine = null
            android.os.Handler(mainLooper).postDelayed({
                if (running && WakeWordBench.active) engine = newEngine()
            }, 1200)
            return
        }
        // ★★ 2026-10-17（作者）：默认**弹浮窗**（顶部灵动岛 + 底部 Siri 球），不把人从当前界面拽走；
        //   无障碍没连上 / 开关关了 ⇒ 回落到原来的"打开全屏语音会话"，不静默失败。
        val overlay = Prefs.wakeOverlay && top.nephari.a11y.WakeOverlay.isAvailable(this)
        android.util.Log.i(
            "NephosWake",
            "唤醒命中（${text.take(20)}）⇒ " + if (overlay) "弹浮窗" else "打开全屏语音会话",
        )
        if (overlay) {
            runCatching { top.nephari.a11y.WakeOverlay.showAndListen(this) }
                .onFailure { android.util.Log.w("NephosWake", "浮窗失败，回落全屏：${it.message}") }
        } else {
            runCatching {
                val i = Intent(this, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("go", "voice")
                }
                startActivity(i)
            }
        }
        // 3 秒内引擎自己会压重；这里再停一下监听，避免"唤醒后自己说话又被当成唤醒"
        runCatching { engine?.stop() }
        engine = null
        android.os.Handler(mainLooper).postDelayed({
            // ★ 浮窗/语音会话可能正占着麦克风 ⇒ 等它收起再重新常听（每 1s 看一次，最多 30s）
            if (running && top.nephari.a11y.WakeOverlay.isBusy()) {
                rearmWhenFree(0)
                return@postDelayed
            }
            if (running) engine = newEngine()
        }, 5000)
    }

    /** 造一台常听引擎（唯一出处：唤醒词 / 灵敏度 / 回调都在这定） */
    private fun newEngine(): SherpaKwsEngine = SherpaKwsEngine(
        this,
        phrases = Prefs.wakePhrase.split(',', '，').map { it.trim() }.filter { it.isNotEmpty() },
        onWake = { t -> onWake(t) },
        onState = { s -> runCatching { nm().notify(4711, notification(s)) } },
    ).also { it.start() }

    /** 浮窗还开着就先不抢麦；最多等 30 秒 */
    private fun rearmWhenFree(tries: Int) {
        if (!running || tries > 30) return
        android.os.Handler(mainLooper).postDelayed({
            if (!running) return@postDelayed
            if (top.nephari.a11y.WakeOverlay.isBusy() || engine != null) {
                rearmWhenFree(tries + 1)
            } else {
                engine = newEngine()
            }
        }, 1000)
    }

    override fun onDestroy() {
        running = false
        runCatching { engine?.stop() }
        engine = null
        super.onDestroy()
    }

    private fun nm(): NotificationManager = getSystemService(NotificationManager::class.java)

    private fun ensureChannel() {
        if (nm().getNotificationChannel(CHANNEL) != null) return
        nm().createNotificationChannel(
            NotificationChannel(CHANNEL, "语音唤醒", NotificationManager.IMPORTANCE_LOW).apply {
                description = "一直在本地听唤醒词（音频不出本机）"
                setShowBadge(false)
            },
        )
    }

    private fun notification(text: String): Notification {
        val i = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("go", "voice")
        }
        val pi = PendingIntent.getActivity(
            this, 47, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 48, Intent(this, WakeWordService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CHANNEL)
            .setContentTitle("Nephari 正在听唤醒词")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setOngoing(true)
            .setContentIntent(pi)
            .addAction(Notification.Action.Builder(null, "停止", stop).build())
            .build()
    }
}
