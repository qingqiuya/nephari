package top.nephari.a11y

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import top.nephari.MainActivity
import top.nephari.Prefs
import top.nephari.speech.VoicePhase
import top.nephari.speech.VoiceSessionBus
import top.nephari.speech.VoiceSessionController

/**
 * ★★ 2026-10-17（作者：「顶部一个波纹浮窗 类似小米的灵动岛，底部显示一个类似 siri 的东西，
 * 中间显示原本屏幕内容」）—— **唤醒浮窗**。
 *
 * 形态：
 *   · **顶部胶囊（灵动岛）**：一条深色圆角条，左边一个随声音跳动的波形，右边一句话状态
 *     （「在听…」/ 转写 / 「思考中…」/ 回复摘要）；点它 = 展开全屏语音会话
 *   · **底部圆球（Siri 那种）**：呼吸光晕；点它 = 结束本轮并收起
 *   · **中间不动**：两个窗口都是 `WRAP_CONTENT` 悬浮层，底下的应用照常可见、可点
 *
 * 权限：
 *   · 用**无障碍的** `TYPE_ACCESSIBILITY_OVERLAY` ⇒ **不需要**「显示在其他应用上层」
 *     （SYSTEM_ALERT_WINDOW 是我们一直不申请的敏感权限，见 AndroidManifest 那条口径注）
 *   · 所以要求无障碍服务在跑（`ui.*` 的眼睛和手本来就依赖它）；不在跑 ⇒ [isAvailable] 为 false，
 *     调用方回落到"打开全屏语音会话"的老路径，**不静默失败**
 *
 * 对话：复用 [VoiceSessionController]（听→发→说 的现成状态机），这里只做"画出来 + 点一下"。
 */
object WakeOverlay {

    private const val TAG = "NephosIsland"
    private val main = Handler(Looper.getMainLooper())

    private var pill: IslandPillView? = null
    private var wm: WindowManager? = null
    private var ctl: VoiceSessionController? = null
    private var scope: CoroutineScope? = null
    private var collectJob: Job? = null
    private var hideRunnable: Runnable? = null
    /** 这一轮是否已经答过（答完就收，不无限对话 —— 浮窗的定位是"说一句就走"） */
    private var answered = false

    /** 无障碍服务在不在（不在就弹不出来 —— 没有它就没有这个窗口类型） */
    fun isAvailable(ctx: Context): Boolean = NephariA11yService.INSTANCE != null

    /** 浮窗正开着 = 语音会话占着麦克风 ⇒ 常听引擎这时**不该**抢麦 */
    @Volatile private var visible = false
    fun isBusy(): Boolean = visible

    /** 唤醒时调：弹浮窗 + 自动开始一轮语音会话 */
    fun showAndListen(ctx: Context) {
        val app = ctx.applicationContext
        if (!isAvailable(app)) {
            Log.w(TAG, "无障碍服务没连上 ⇒ 浮窗不可用")
            return
        }
        runCatching { Prefs.init(app) }
        if (Prefs.wakeOverlayConv <= 0) {
            // 第一次用：开一条专门的「唤醒浮窗」会话（之后一直用它，历史连着）
            val id = runCatching {
                top.nephari.data.ConversationRepo.newConversation("唤醒浮窗")
            }.getOrDefault(0L)
            Prefs.wakeOverlayConv = id
        }
        // ★ 2026-10-17（作者）：**息屏唤醒要亮屏** —— 屏幕黑着就点一下（短时 wakelock，8 秒后放）
        runCatching {
            val pm = app.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
            if (!pm.isInteractive) {
                val wl = pm.newWakeLock(
                    android.os.PowerManager.SCREEN_BRIGHT_WAKE_LOCK or
                        android.os.PowerManager.ACQUIRE_CAUSES_WAKEUP or
                        android.os.PowerManager.ON_AFTER_RELEASE,
                    "nephari:wake",
                )
                wl.acquire(8000)
                Log.i(TAG, "屏幕是黑的 ⇒ 已点亮（8 秒 wakelock）")
            }
        }.onFailure { Log.w(TAG, "亮屏失败：${it.message}") }
        hide()          // 先把可能残留的旧窗口收掉（幂等），避免"已经在显示"把自己卡住
        show(app)
        // 与全屏语音会话**同一个**状态机/同一份对话：把它挂到 Bus 上，页面上也能看到同一轮
        val running = VoiceSessionBus.current
        val c = if (running != null && running.isRunning) running else {
            VoiceSessionController(app, Prefs.wakeOverlayConv).also { VoiceSessionBus.current = it }
        }
        ctl = c
        main.post {
            if (!c.isRunning) c.start()
        }
    }

    /**
     * 只弹窗不对话（自检/预览用）。
     * ★ 唤醒回调跑在 KWS 的音频线程上，而**加窗口/建 View 必须在主线程**（否则
     *   `Can't create handler inside thread that has not called Looper.prepare()`）⇒ 一律 post 到主线程。
     */
    fun show(ctx: Context) {
        if (visible) { Log.i(TAG, "浮窗已经在显示，不重复弹"); return }
        visible = true          // 先占位：让 isBusy() 立刻为真（常听引擎别抢麦）
        val app = ctx.applicationContext
        main.post { showOnMain(app) }
    }

    private fun showOnMain(app: Context) {
        if (pill != null) { Log.i(TAG, "浮窗已在，不重复弹"); return }
        val svc = NephariA11yService.INSTANCE
        val s2 = svc ?: run {
            Log.w(TAG, "无障碍服务没连上 ⇒ 不弹")
            visible = false
            return
        }
        val w = s2.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        if (w == null) { Log.w(TAG, "拿不到 WindowManager ⇒ 不弹"); visible = false; return }
        wm = w
        val p = IslandPillView(s2)
        // ★ 2026-10-17（作者定）：**浮窗里不放开关** —— 点胶囊 = 展开全屏；
        //   想关掉浮窗就去设置里关「唤醒弹浮窗」（那条开关才是唯一入口）
        p.setOnClickListener { expand(s2) }
        val lpTop = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            overlayType(),
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                // ★ 2026-10-17：息屏/锁屏唤醒时也要能看见（作者：「息屏唤醒亮屏」）
                WindowManager.LayoutParams.FLAG_SHOW_WHEN_LOCKED,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
            y = dp(s2, 10)
        }
        runCatching { w.addView(p, lpTop) }
            .onFailure {
                Log.w(TAG, "浮窗加不上：${it.javaClass.simpleName} ${it.message}")
                visible = false
                return
            }
        pill = p
        visible = true
        p.set("在听…", 0f)
        hideRunnable?.let { main.removeCallbacks(it) }
        answered = false
        startCollect(app)
        Log.i(TAG, "浮窗已弹出（无障碍 overlay）")
    }

    fun hide() {
        val w = wm
        val p = pill
        pill = null; visible = false
        collectJob?.cancel(); collectJob = null
        scope = null
        main.post {
            runCatching { if (p != null) w?.removeView(p) }
        }
        Log.i(TAG, "浮窗已收起")
    }

    /** 点顶部胶囊：展开全屏语音会话（浮窗让位，会话不打断） */
    private fun expand(ctx: Context) {
        runCatching {
            ctx.startActivity(
                Intent(ctx, MainActivity::class.java).apply {
                    flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    putExtra("go", "voice")
                },
            )
        }
        hide()
    }

    /** 点底部圆球：结束这一轮并收起 */
    private fun finish(ctx: Context) {
        runCatching { ctl?.stop() }
        ctl = null
        hide()
    }

    private fun startCollect(ctx: Context) {
        collectJob?.cancel()
        val sc = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope = sc
        collectJob = sc.launch {
            VoiceSessionBus.state.collectLatest { st ->
                val p = pill ?: return@collectLatest
                val amp = st.amplitudes.lastOrNull() ?: 0f
                when (st.phase) {
                    VoicePhase.LISTENING -> {
                        if (answered) {
                            answered = false
                            if (Prefs.voiceContinuous) {
                                // ★ 2026-10-17（作者）：连续对话 —— 答完继续听，不用再喊唤醒词；
                                //   12 秒没动静就自己收（不然浮窗一直挂着）
                                scheduleHide(12000)
                            } else {
                                runCatching { ctl?.stop() }
                                scheduleHide(2200)
                            }
                        }
                        // ★ 2026-10-17（作者）：连续对话时**不要文字提示**，只显示语音条（波形）
                        val t = when {
                            st.transcript.isNotBlank() -> st.transcript
                            Prefs.voiceContinuous -> ""
                            else -> "在听…"
                        }
                        p.set(t, amp)
                    }
                    VoicePhase.THINKING -> {
                        cancelHide()   // 新的一轮开始了，别被上一次的自动收起打断
                        p.set(if (st.transcript.isBlank()) "思考中…" else st.transcript, 0.15f)
                    }
                    VoicePhase.SPEAKING -> {
                        if (st.reply.isNotBlank()) answered = true
                        p.set(st.reply.ifBlank { "正在回答…" }, 0.5f)
                    }
                    VoicePhase.PAUSED -> p.set(st.note.ifBlank { "已暂停" }, 0f)
                    VoicePhase.ERROR -> {
                        p.set(st.error.ifBlank { "出错了" }, 0f)
                        runCatching { ctl?.stop() }
                        scheduleHide(4000)
                    }
                    VoicePhase.IDLE -> {
                        val c = ctl
                        when {
                            // ★ 预览模式（没有语音会话）⇒ 停在"预览"，别自己 3 秒收起
                            c == null -> p.set("浮窗预览", 0f)
                            !c.isRunning -> {
                                p.set(st.reply.ifBlank { "已完成" }, 0f)
                                scheduleHide()
                            }
                            else -> p.set("在听…", 0f)
                        }
                    }
                }
            }
        }
    }

    private fun scheduleHide(delayMs: Long = 3000) {
        hideRunnable?.let { main.removeCallbacks(it) }
        val r = Runnable {
            runCatching { if (ctl?.isRunning == true) ctl?.stop() }
            hide(); ctl = null
        }
        hideRunnable = r
        main.postDelayed(r, delayMs)
    }

    /** 语音会话一开始就跑起来了（RUNNING）⇒ 取消待收起 */
    private fun cancelHide() {
        hideRunnable?.let { main.removeCallbacks(it) }
        hideRunnable = null
    }

    private fun overlayType(): Int =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP)
            WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY
        else WindowManager.LayoutParams.TYPE_SYSTEM_OVERLAY

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density).toInt()
}

/** 顶部「灵动岛」：圆角深色条 + 左边波形 + 右边文字 */
private class IslandPillView(ctx: Context) : View(ctx) {

    private val padH = dp(14f)
    private val h = dp(38f)
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EDEFF5")
        textSize = dp(13f)
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }
    private val barPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#8CE0A8")
        strokeWidth = dp(2.6f)
        strokeCap = Paint.Cap.ROUND
    }
    private var label: String = "在听…"
    private var amp: Float = 0f
    private var phase = 0f
    private var lastW = 0

    private val bars = 4
    private val barW = dp(10f)
    var onExpand: (() -> Unit)? = null

    init {
        setBackgroundDrawable(
            GradientDrawable().apply {
                cornerRadius = h / 2f
                setColor(Color.parseColor("#E8171A20"))
                setStroke(dp(1f).toInt(), Color.parseColor("#33FFFFFF"))
            },
        )
    }

    fun set(s: String, a: Float) {
        val changed = label != s
        label = s
        amp = a.coerceIn(0f, 1f)
        if (changed) {
            phase += 0.7f
            requestLayout()
        }
        postInvalidateOnAnimation()
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (label.isBlank()) {
            // 只显示语音条：两侧留白 + 波形，不占文字宽度
            lastW = (padH * 2 + barW).toInt()
            setMeasuredDimension(lastW, h.toInt())
            return
        }
        // 最长到「屏幕宽 - 两侧各 24dp」，超了就截断加省略号（别让文字被硬切掉一半）
        val screen = resources.displayMetrics.widthPixels
        val maxText = minOf(dp(260f), screen - padH * 2 - barW - dp(8f) - dp(48f))
        var t = label
        while (t.length > 2 && text.measureText(t) > maxText) t = t.dropLast(1)
        if (t != label) label = t.dropLast(1) + "…"
        val tw = text.measureText(label)
        val w = (padH * 2 + barW + dp(8f) + tw).toInt()
        lastW = w
        setMeasuredDimension(w, h.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val cy = height / 2f
        // 波形：4 根竖条，随音量跳
        val bx = padH
        for (i in 0 until bars) {
            val base = 0.35f + 0.65f * kotlin.math.abs(
                kotlin.math.sin((phase + i * 0.8f) * 1.7f),
            )
            val a = (0.25f + amp * 1.6f).coerceAtMost(1f) * base
            val half = dp(3f) + a * dp(6f)
            val x = bx + i * (barW / bars + dp(2f))
            canvas.drawLine(x, cy - half, x, cy + half, barPaint)
        }
        val tx = bx + barW + dp(8f)
        canvas.drawText(label, tx, cy + text.textSize * 0.36f, text)
    }
}
