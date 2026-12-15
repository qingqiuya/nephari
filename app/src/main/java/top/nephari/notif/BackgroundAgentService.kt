package top.nephari.notif

import android.app.ActivityManager
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.IBinder
import org.json.JSONObject
import top.nephari.MainActivity
import top.nephari.Prefs

/**
 * ★★ 2026-10-17（作者：「后台长任务」+「模型驱动」）：**后台跑一轮**。
 *
 * 用来干两件事：
 *   · `local_later` 到点后**接着上一轮继续想**（[startDeferred]）
 *   · 模型自己要求"扔后台跑"（[startPrompt]）
 *
 * 为什么是前台服务：跑网络/工具时 App 可能已在后台，没前台服务会被杀；
 * 通知栏显示"正在继续…"，跑完换成结果通知（点开落到那条会话）。
 * ★ 失败**如实**写进通知（HTTP 码 / 异常名），不装成功。
 */
class BackgroundAgentService : Service() {

    companion object {
        const val CH = "nephari.bg"
        const val ACTION_CANCEL = "top.nephari.BG_CANCEL"
        private const val CH_RESULT = "nephari.reply"
        private const val NOTI_ID = 4812

        /**
         * 到点继续一条 deferred。
         */
        fun startDeferred(ctx: Context, deferralId: Long) {
            val i = Intent(ctx, BackgroundAgentService::class.java)
                .putExtra("kind", "deferred")
                .putExtra("id", deferralId)
            runCatching { ctx.startForegroundService(i) }
        }

        /** 条件监控到点：后台查一次（由 WatchReceiver 拉起） */
        fun startWatch(ctx: Context, id: Long) {
            val i = Intent(ctx, BackgroundAgentService::class.java)
                .putExtra("kind", "watch").putExtra("id", id)
            runCatching { ctx.startForegroundService(i) }
        }

        /** 夜里整理记忆（03:00 由 DreamAlarms 拉起；也可手动） */
        fun startDream(ctx: Context) {
            val i = Intent(ctx, BackgroundAgentService::class.java).putExtra("kind", "dream")
            runCatching { ctx.startForegroundService(i) }
        }

        /** ★★ 2026-12-05：整理一个会话的记忆（小结 + 兜底拾漏）——由 ConsolidateScheduler 拉起 */
        fun startConsolidate(ctx: Context, convId: Long) {
            val i = Intent(ctx, BackgroundAgentService::class.java)
                .putExtra("kind", "consolidate")
                .putExtra("convId", convId)
            runCatching { ctx.startForegroundService(i) }
        }

        /** 模型自己要求后台跑一段（不排期，立刻跑） */
        fun startPrompt(ctx: Context, convId: Long, prompt: String) {
            val i = Intent(ctx, BackgroundAgentService::class.java)
                .putExtra("kind", "prompt")
                .putExtra("convId", convId)
                .putExtra("prompt", prompt)
            runCatching { ctx.startForegroundService(i) }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        runCatching { Prefs.init(this) }
        ensureChannels()
    }

    /** 正在跑的那一轮（取消时用） */
    @Volatile private var current: top.nephari.engine.AgentSession? = null
    @Volatile private var running = false
    private val ticker = android.os.Handler(android.os.Looper.getMainLooper())
    private var startedAt = 0L
    private var steps = 0

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_CANCEL) {
            current?.cancel()
            android.util.Log.i("NephosBg", "用户取消后台任务")
            runCatching { nm().notify(NOTI_ID, notif("正在取消…", "")) }
            return START_NOT_STICKY
        }
        val kind = intent?.getStringExtra("kind") ?: ""
        val id = intent?.getLongExtra("id", 0L) ?: 0L
        val prompt = intent?.getStringExtra("prompt").orEmpty()
        val convId = intent?.getLongExtra("convId", 0L) ?: 0L
        startForeground(NOTI_ID, notif("正在后台处理…", ""))
        startedAt = System.currentTimeMillis()
        steps = 0
        running = true
        tick()
        Thread {
            val text = when (kind) {
                "deferred" -> runDeferred(id)
                "prompt" -> runPrompt(convId, prompt)
                // ★ 2026-10-17：手机端「做梦」—— 夜里整理记忆（不使用模型对话轮次，直接调 MemoryDream）
                "dream" -> runDream()
                // ★ 2026-10-18：条件监控 —— 查一次，模型自己判断满足没
                "watch" -> runWatch(id)
                // ★★ 2026-12-05：会话整理（小结 + 兜底拾漏）
                "consolidate" -> runConsolidate(convId)
                else -> "未知任务类型：$kind"
            }
            running = false
            postResult(text)
            stopSelf()
        }.apply { name = "bg-agent"; isDaemon = true }.start()
        return START_NOT_STICKY
    }

    // ------------------------------------------------------------------ 跑

    /** 初始化 App 侧依赖（与 MainActivity.onCreate 里那批 init 的子集） */
    private fun initApp() {
        Prefs.init(this)
        runCatching { top.nephari.data.CapabilityStore.init(this) }
        runCatching { top.nephari.data.ModelStore.init(this) }
        runCatching { top.nephari.data.ConversationRepo.init(this) }
        runCatching { top.nephari.memory.MemoryStore.init(this) }
        runCatching { top.nephari.data.UsageStore.init(this) }
        // ★ 2026-10-17（真机踩到）：不 init MCP 仓 ⇒ declarations 里读 enabledTools() 抛 NPE，
        //   后台那轮的 MCP 工具会静默消失。补上。
        runCatching { top.nephari.data.McpRepo.init(this) }
        runCatching { top.nephari.tools.EnvEvents.install(this) }
        runCatching { top.nephari.tools.LocalTools.init(this) }
        runCatching { top.nephari.tools.ExecTool.init(this) }
        runCatching { top.nephari.engine.AgentEngine.init(this) }
        runCatching { top.nephari.exec.TierRouter.init(this) }
    }

    private fun runDeferred(id: Long): String {
        val d = DeferredStore.find(id) ?: return "找不到这条待继续的任务（可能已删）"
        initApp()
        val now = android.text.format.DateFormat.format("MM-dd HH:mm", System.currentTimeMillis())
        val ask = "【继续】之前你排的：${d.note}\n（现在 $now；到点了，接着这件事往下做。）\n" +
            "如果还需要再等，就用 local_later 再排一次；如果已经做完，直接给结论。"
        val reply = runTurn(d.convId, ask)
        DeferredStore.update(id, if (reply.startsWith("失败")) "failed" else "done", reply)
        return reply
    }

    /**
     * 条件监控：跑一轮，让模型自己判断满足没。
     * 约定（写进 prompt）：满足 ⇒ 回复里带一行 `WATCH: DONE`；不满足 ⇒ `WATCH: WAIT`。
     * ★ 以模型为准（它是判据），这里只负责：DONE 时发通知并结束、WAIT 时排下一次。
     */
    private fun runWatch(id: Long): String {
        val w = top.nephari.notif.WatchStore.find(id) ?: return "这条监控不存在"
        initApp()
        val last = w.lastNote.take(200)
        val prompt = """
            【条件监控】你要盯的是：
            ${w.cond}

            上一轮的观察（可能为空）：${last.ifBlank { "（无）" }}
            现在是：${android.text.format.DateFormat.format("MM-dd HH:mm", System.currentTimeMillis())}

            请**实际去查**（能用工具就用：local_env / local_pdf / exec / 网络请求等），然后二选一结尾：
            · 条件已满足 ⇒ 最后一行只写 `WATCH: DONE`，并在上面给出结论${if (w.onHit.isNotBlank()) "，按这个要求做：${w.onHit}" else ""}
            · 还没满足 ⇒ 最后一行只写 `WATCH: WAIT`，并在上面写一句你看到了什么
        """.trimIndent()
        val reply = runTurn(w.convId, prompt)
        val done = reply.contains("WATCH: DONE")
        top.nephari.notif.WatchStore.update(id) {
            it.copy(
                checks = it.checks + 1,
                lastNote = reply.take(300),
                status = if (done) "done" else it.status,
            )
        }
        if (done) {
            postResult("监控达成：${w.cond.take(60)}\n\n${reply.take(600)}")
        } else if (System.currentTimeMillis() + w.everyMin * 60_000L <= w.until) {
            top.nephari.notif.WatchAlarms.scheduleIn(this, id, w.everyMin)
        } else {
            top.nephari.notif.WatchStore.update(id) { it.copy(status = "expired") }
            postResult("监控到期：${w.cond.take(60)}（共查了 ${w.checks + 1} 次）")
        }
        return reply
    }

    private fun runDream(): String {
        initApp()
        val r = runCatching { top.nephari.memory.MemoryDream.run(this, hours = 24) }
            .getOrElse { return "做梦失败：${it.javaClass.simpleName} ${it.message}" }
        return if (r.ok) "做梦完成：${r.note}" else "做梦没做：${r.note}"
    }

    /**
     * ★★ 2026-12-05：整理一个会话。**无论成败都要放掉调度锁**（`ConsolidateScheduler.finished`），
     * 否则这个会话以后再也不会被整理 —— 那是静默失效。
     */
    private fun runConsolidate(convId: Long): String {
        initApp()
        return try {
            val out = runCatching { top.nephari.memory.SessionConsolidator.run(this, convId) }
            val text = out.fold(
                onSuccess = { r ->
                    android.util.Log.i("NephosMem", "会话 $convId 整理：ok=${r.ok} · ${r.note}")
                    if (r.ok) r.note else "整理没做成：${r.note}"
                },
                onFailure = { e ->
                    android.util.Log.w("NephosMem", "会话 $convId 整理异常：${e.javaClass.simpleName} ${e.message}")
                    "整理失败：${e.javaClass.simpleName} ${e.message}"
                },
            )
            text
        } finally {
            // ★ 成败都要放锁，否则这个会话以后再也不会被整理
            runCatching { top.nephari.memory.ConsolidateScheduler.finished(convId) }
        }
    }

    private fun runPrompt(convId: Long, prompt: String): String {
        initApp()
        return runTurn(convId, prompt)
    }

    private fun runTurn(convId: Long, prompt: String): String {
        val sb = StringBuilder()
        return runCatching {
            val sess = top.nephari.engine.AgentEngine.newSession(convId = convId)
            current = sess
            sess.send(prompt) { ev ->
                when (ev) {
                    is top.nephari.engine.AgentEvent.AssistantDone -> sb.append(ev.fullText)
                    is top.nephari.engine.AgentEvent.Failed -> sb.append("失败：").append(ev.message)
                    // ★★ 2026-12-04：用户在前台通知里按了取消 ⇒ 如实写“已取消”（✗ 不写成失败、✗ 不装完成）
                    is top.nephari.engine.AgentEvent.Cancelled -> sb.append("（这一轮已取消）")
                    // ★★ 2026-12-06：工具轮次到上限 ⇒ ✗ 不当作完成（后面没有 AssistantDone），如实记一笔
                    is top.nephari.engine.AgentEvent.TurnLimit -> sb.append("（工具轮次到上限，可继续）")
                    is top.nephari.engine.AgentEvent.ToolStarted -> { steps++; tick() }
                    is top.nephari.engine.AgentEvent.Thinking -> tick()
                    else -> {}
                }
            }
            current = null
            sb.toString().ifBlank { "（这一轮没有任何回复）" }
        }.getOrElse {
            current = null
            "失败：${it.javaClass.simpleName} ${it.message}"
        }
    }

    /** 进度刷新：用了多久 / 干了几步（每 2 秒一次） */
    private fun tick() {
        if (!running) return
        val sec = (System.currentTimeMillis() - startedAt) / 1000
        runCatching { nm().notify(NOTI_ID, notif("后台处理中… ${sec}s", if (steps > 0) "已调工具 $steps 次" else "正在想…")) }
        ticker.postDelayed({ tick() }, 2000)
    }

    // ------------------------------------------------------------------ 通知

    private fun ensureChannels() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        if (nm.getNotificationChannel(CH) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CH, "后台任务", NotificationManager.IMPORTANCE_LOW).apply {
                    description = "在后台继续想 / 跑长任务"
                    setShowBadge(false)
                },
            )
        }
        if (nm.getNotificationChannel(CH_RESULT) == null) {
            nm.createNotificationChannel(
                NotificationChannel(CH_RESULT, "后台结果", NotificationManager.IMPORTANCE_DEFAULT),
            )
        }
    }

    private fun nm(): NotificationManager = getSystemService(NotificationManager::class.java)

    private fun notif(title: String, text: String): Notification {
        val cancel = PendingIntent.getService(
            this, 4814,
            Intent(this, BackgroundAgentService::class.java).setAction(ACTION_CANCEL),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        return Notification.Builder(this, CH)
            .setContentTitle(title)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.stat_notify_sync)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(null, "取消", cancel).build())
            .build()
    }

    private fun postResult(text: String) {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        val i = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra("go", "chat")
        }
        val pi = PendingIntent.getActivity(
            this, 4813, i, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val n = Notification.Builder(this, CH_RESULT)
            .setContentTitle("后台任务完成")
            .setContentText(text.take(120))
            .setStyle(Notification.BigTextStyle().bigText(text.take(800)))
            .setSmallIcon(android.R.drawable.stat_notify_chat)
            .setContentIntent(pi)
            .setAutoCancel(true)
            .build()
        runCatching { nm.notify(NOTI_ID + 1, n) }
        android.util.Log.i("NephosBg", "后台任务完成：${text.take(200)}")
    }
}
