package top.nephari.priv.adb

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.app.Service
import android.content.Context
import android.content.Intent
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.util.Log
import top.nephari.MainActivity
import top.nephari.Prefs
import top.nephari.R
import top.nephari.net.AdbPairingClient
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledFuture
import java.util.concurrent.TimeUnit

/**
 * ★★ r177（2026-09-27 作者）：**无线调试配对 · 通知栏填码**（入口③）＋ **剪贴板兜底**
 *
 * 口径来源（参考 Shizuku 的做法，见 `内部设计文档`）：
 *   · 配对入口 = **前台服务 ＋ 通知里填配对码（RemoteInput）**（Shizuku `AdbPairingService.kt` 同法）
 *   · ★ 机型卡点（同档 `:46`）：**MIUI/HyperOS 通知样式会导致填不了配对码** ⇒ **必须自带兜底**
 *     ⇒ 这条通知上**另给一个动作**「从剪贴板配对」（用户在那 6 位码上长按复制即可），绕开通知输入。
 *
 * 职责边界（本轮的规矩）：
 *   · **只做「填码入口」**：不碰配对协议本身（协议腿 = r176 的 [AdbPairingClient] / [Spake2]，一行不改）
 *   · 通知**只在配对流程里出现**：配对一发起就挂着，出结果后展示 [AFTER_OK_MS]/[AFTER_FAIL_MS] 再撤（配完即撤）
 *   · **6 位码不落盘、不进 log**：只在内存里传给 AdbPairingClient，用完即弃
 *   · 与「TTS 不弹通知/悬浮窗」那条口径**不冲突**（TTS 那条说的是 TTS 自己不出通知 ✗；这里是配对的入口 ✓）
 *
 * 三条入口并存（谁通用谁）：
 *   ① 通知栏输入框（RemoteInput）—— 本服务
 *   ② 通知栏「从剪贴板配对」—— [ClipboardPairActivity]（HyperOS 通知输入不可用时的正路）
 *   ③ App 内手填（r176 已有）—— `ui/TierSettingsScreen.kt`「adb 档 · 无线调试配对」卡片
 */
class AdbPairingService : Service() {

    private val exec = Executors.newSingleThreadExecutor()
    private val scheduler = Executors.newSingleThreadScheduledExecutor()
    private var dismissJob: ScheduledFuture<*>? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        Prefs.init(applicationContext)
        inst = this
        ensureChannel()
        // 前台服务：配对要 mDNS 发现(8s) + TLS/SPAKE2(≤12s)，进程不能被回收
        startForeground(NOTIFY_ID, buildNotification(status))
        Log.i(TAG, "配对通知服务起 ⇒ 「$TITLE」")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_START -> {
                busy = false          // ★ 结果态点【重新配对】回来时，必须先把忙碌位/结果态放下
                status = WAIT_HINT
                refresh()
                Log.i(TAG, "等待填码（通知已挂出）")
            }
            ACTION_SUBMIT -> submit(
                intent.getStringExtra(EXTRA_CODE).orEmpty(),
                intent.getStringExtra(EXTRA_FROM) ?: "?",
                intent.getStringExtra(EXTRA_RAW),
            )
            ACTION_CANCEL -> shutdown()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        if (inst === this) inst = null
        dismissJob?.cancel(false)
        exec.shutdownNow()
        scheduler.shutdownNow()
        super.onDestroy()
    }

    // ==================== 主流程（只调 r176 的配对腿，不改协议） ====================

    /** 拿到 6 位码 ⇒ 发现配对口 ⇒ 配对 ⇒ 如实回显（通知里同步状态） */
    private fun submit(code: String, from: String, raw: String?) {
        if (busy) { status = "配对已在进行中，请稍等…"; refresh(); return }
        val c = code.trim()
        if (c.length != 6 || !c.all { it in '0'..'9' }) {
            finish(false, "没读到 6 位数字" + when {
                !raw.isNullOrBlank() -> "（剪贴板里是「${raw.trim().take(40)}」）"
                c.isEmpty() -> "（没填 / 没读到内容）"
                else -> "（读到的是「${c.take(20)}」）"
            }, null)
            return
        }
        busy = true
        PairState.start(from)   // ★ r180：通知栏 / 剪贴板入口的进度先广播给卡片
        status = if (from == "clipboard") "从剪贴板拿到 6 位码 ⇒ 配对中…" else "收到 6 位码 ⇒ 配对中…"
        refresh()
        exec.submit {
            val res: Pair<Boolean, String> = try {
                val port = runCatching { AdbPairingClient.discoverPairPort(applicationContext, 8_000) }.getOrNull()
                if (port == null) {
                    false to ("未发现 `_adb-tls-pairing._tcp` ⇒ 设备侧「使用配对码配对设备」面板没开着" +
                        "（面板一关就不广播配对口）")
                } else {
                    val r = runCatching { AdbPairingClient.pair(applicationContext, port, c) }
                        .getOrElse { AdbPairingClient.Result(false, it.javaClass.simpleName + ": " + it.message, "exception") }
                    Log.i(TAG, "配对结果 ok=${r.ok} stage=${r.stage} ms=${r.ms}")   // ★ 不打码
                    r.ok to (r.message + "（端口 $port，${r.ms}ms）")
                }
            } catch (t: Throwable) {
                false to (t.javaClass.simpleName + ": " + t.message)
            }
            finish(res.first, res.second, null)
        }
    }

    /**
     * ★★ r180：**结果统一出口**（真流程与自检注入都走这里）
     *
     * 顺序是硬要求（作者 02:44 报的 bug①「通知没更新结果就撤了」）：
     *   ① 先把**卡片事实源**定下来（`PairState`）⇒ 页面立即重组
     *   ② 再把**通知标题与正文都改成结果**并重挂（[postResult]）——**这一步在安排自撤之前**
     *   ③ 最后才 [autoDismiss]（20s 自撤保留，但绝不静默撤）
     */
    private fun finish(ok: Boolean, text: String, port: Int?) {
        busy = false
        status = (if (ok) "✓ " else "✗ ") + text
        // ★ 卡片口径：成功 = Prefs **存储口径**原文（时间 ｜ 端口）；失败 = 原因
        PairState.finish(ok, if (ok) Prefs.adbPairLine() else status)
        postResult(ok, text)
        // ★ 成功短留（看一眼就走）、失败多留一会儿（要让用户读完原因再决定重试）
        autoDismiss(if (ok) AFTER_OK_MS else AFTER_FAIL_MS)
    }

    /**
     * ★★ r180：把**结果**挂进通知 —— **重挂同 id 的前台通知**（系统才会真重渲染），
     *   随即 `DETACH`：结果通知与前台服务**解绑** ⇒ 即使服务被系统回收，结果也还挂着。
     *   自撤三重保底：① [Notification.Builder.setTimeoutAfter]（系统级，进程没了也照撤）
     *   ② [autoDismiss]（App 侧，20s）③ 用户点「取消」。
     */
    private fun postResult(ok: Boolean, text: String) {
        // ★★ r256：权限声明页把「通知」开关关了 ⇒ 不发这条**结果通知**（App 侧开关，✗ 不静默假装发过）
        //   ★ 只抑制**可选的结果通知**；前台服务的常驻通知是系统硬要求，不在这里动。
        if (!top.nephari.tools.PermGate.on(top.nephari.tools.PermGate.NOTIFICATION)) {
            Log.i(TAG, "跳过结果通知：App 侧「通知」开关关着")
            return
        }
        val n = buildNotification(text, title = if (ok) TITLE_DONE else TITLE_FAIL, result = true, ok = ok)
        runCatching {
            startForeground(NOTIFY_ID, n)
            stopForeground(STOP_FOREGROUND_DETACH)
        }.onFailure {
            Log.w(TAG, "挂结果通知失败（重挂前台）：$it")
            runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIFY_ID, n) }
        }
    }

    /** ★ r180 自检专用：注入一次结果（**走与真流程完全相同的出口**：通知 ＋ 卡片） */
    private fun injectResult(ok: Boolean, port: Int?, msg: String?) {
        if (ok) {
            val p = port ?: Prefs.adbPairPort.takeIf { it > 0 } ?: 35375
            Prefs.adbPaired = true
            Prefs.adbPairPort = p
            Prefs.adbPairedAt = System.currentTimeMillis()
            finish(true, msg ?: "配对成功 ⇒ 设备已把本 App 的证书记进信任账（端口 $p）", p)
        } else {
            finish(false, msg ?: "6 位码错误或已过期（解不开设备回包）", null)
        }
    }

    /** 剪贴板里没 6 位数字 ⇒ 如实说（不假装是别的原因） */
    private fun miss(raw: String?) {
        if (busy) return
        finish(false, "剪贴板里没找到 6 位数字" +
            if (!raw.isNullOrBlank()) "（读到「${raw.trim().take(40)}」）" else "（剪贴板是空的）", null)
    }

    private fun autoDismiss(ms: Long) {
        dismissJob?.cancel(false)
        dismissJob = scheduler.schedule({ runCatching { shutdown() } }, ms, TimeUnit.MILLISECONDS)
    }

    /** 过程态（等待填码 / 配对中 / 早期失败）：**重挂同 id 前台通知** ⇒ 文案跟着变 */
    private fun refresh() {
        runCatching { startForeground(NOTIFY_ID, buildNotification(status)) }
            .onFailure { runCatching { getSystemService(NotificationManager::class.java)?.notify(NOTIFY_ID, buildNotification(status)) } }
    }

    private fun shutdown() {
        runCatching { stopForeground(STOP_FOREGROUND_REMOVE) }
        runCatching { getSystemService(NotificationManager::class.java)?.cancel(NOTIFY_ID) }
        stopSelf()
    }

    // ==================== 通知（标题 ＋ RemoteInput 输入框 ＋ 剪贴板兜底 ＋ 取消） ====================

    /**
     * ★★ 2026-12-06（样式重构）：**三种形态共用同一个 builder**（同一个 id 重挂，系统才会真重渲染）
     *
     *   · 等待态（[TITLE]）：RemoteInput【填码配对】＋【从剪贴板读取】＋【取消】
     *   · 配对中（[busy]）：标题换 [TITLE_BUSY]，**输入动作撤掉**（防重复提交），只剩【取消】
     *   · 结果态（[result]）：标题本身就是结论 —— 成功 [TITLE_DONE] 只留【关闭】；
     *     失败 [TITLE_FAIL] 给【重新配对】＋【从剪贴板读取】＋【关闭】
     *
     * ★ 彻底清退 `android.R.drawable.stat_notify_sync` / `ic_menu_*` 那些骨灰级系统图标：
     *   小图标换成自带单色矢量 [R.drawable.ic_stat_pairing]（各 ROM 染色都正常），
     *   大图标用 App 图标，并加品牌强调色 `R.color.brand_accent`。
     *
     * @param text   等待态 = 指引正文；结果态 = 失败原因 / 成功细节
     * @param title  标题（结果态由调用方传 [TITLE_DONE] / [TITLE_FAIL]）
     * @param result 结果态：要重新提醒那一次 ＋ 系统级自撤
     * @param ok     仅结果态有意义：决定动作组与自撤时长
     */
    private fun buildNotification(
        text: String,
        title: String = TITLE,
        result: Boolean = false,
        ok: Boolean = false,
    ): Notification {
        val b = Notification.Builder(this, CHANNEL)
            // ★ 小图标必须是单色矢量（mipmap 自适应图标当 smallIcon 会渲染成空白，所以这里不用 ic_launcher）
            .setSmallIcon(R.drawable.ic_stat_pairing)
            .setLargeIcon(Icon.createWithResource(this, R.mipmap.ic_launcher))
            .setColor(getColor(R.color.brand_accent))
            .setCategory(Notification.CATEGORY_STATUS)
            .setContentTitle(if (result) title else if (busy) TITLE_BUSY else title)
            .setContentText(contentText(text, result, ok))
            .setStyle(Notification.BigTextStyle().bigText(bigText(text, result, ok)))
            .setSubText(SUBTEXT)
            .setContentIntent(piOpenApp())
            .setOnlyAlertOnce(!result)   // ★ 结果那一下要**重新提醒**（等待/配中保持只提醒一次）
            .setAutoCancel(false)
            .setOngoing(false)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
        // ★ 系统级自撤（App 进程被系统回收也照撤）—— 与 App 侧 [autoDismiss] 等时
        if (result) b.setTimeoutAfter(if (ok) AFTER_OK_MS else AFTER_FAIL_MS)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            // ★ Android 12+ 前台服务通知默认压 10s 才出（用户急着填码时根本等不到）⇒ 要求立即出
            b.setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
        }

        when {
            result && ok -> b.addAction(actionDismiss("关闭"))
            result -> {
                b.addAction(actionRetry())
                b.addAction(actionClipboard())
                b.addAction(actionDismiss("关闭"))
            }
            busy -> b.addAction(actionDismiss("取消"))
            else -> {
                b.addAction(actionInput())
                b.addAction(actionClipboard())
                b.addAction(actionDismiss("取消"))
            }
        }
        return b.build()
    }

    /** 折叠态正文（大字只放一句结论，细节全在 [bigText] 里） */
    private fun contentText(text: String, result: Boolean, ok: Boolean): String = when {
        result && ok -> "已成功建立配对连接"
        result -> "配对没能成功，点「重新配对」再试一次"
        busy -> text
        else -> "已开启无线配对监听 · 点「填码配对」输入 6 位码"
    }

    /** 展开态正文（BigTextStyle）：分清楚「现在该做什么」/「为什么失败」 */
    private fun bigText(text: String, result: Boolean, ok: Boolean): String = when {
        result && ok ->
            "已成功建立配对连接。\n\n$text\n\n设备已把本 App 的证书记进信任账，之后可直接无线连接；这条通知会自动撤掉。"
        result ->
            "失败原因：$text\n\n请核对：开发者选项里「使用配对码配对设备」面板是否还开着、码是否已过期" +
                "（码会过期，以当前显示的为准）。确认后点【重新配对】再来一次。"
        busy -> "$text\n\n正在发现配对口并握手，几秒到十几秒，请别离开这条通知。"
        else ->
            "$text\n\n点【填码配对】弹出输入框，填 6 位纯数字后回车即可。" +
                "若系统把输入框折叠了（HyperOS/MIUI 常见）：长按复制那 6 位码，再点【从剪贴板读取】。"
    }

    /** ① 通知栏里直接填码（RemoteInput）—— Shizuku 同法 */
    private fun actionInput(): Notification.Action {
        val ri = RemoteInput.Builder(KEY_CODE)
            .setLabel("请输入 6 位配对码")
            .setAllowFreeFormInput(true)
            .build()
        return Notification.Action.Builder(
            Icon.createWithResource(this, R.drawable.ic_pair_code),
            "填码配对",
            piBroadcast(AdbPairingReceiver.ACTION_CODE_INPUT, 11),
        ).addRemoteInput(ri).build()
    }

    /** ② 兜底：从剪贴板读那 6 位码（走透明 Activity 拿焦点再读，绕开 HyperOS 通知输入不可用） */
    private fun actionClipboard(): Notification.Action = Notification.Action.Builder(
        Icon.createWithResource(this, R.drawable.ic_pair_clipboard),
        "从剪贴板读取",
        PendingIntent.getActivity(
            this, 12,
            Intent(this, ClipboardPairActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ),
    ).build()

    /** ③ 失败后的【重新配对】：重起等待态（同 id 重挂，不新建服务） */
    private fun actionRetry(): Notification.Action = Notification.Action.Builder(
        Icon.createWithResource(this, R.drawable.ic_pair_retry),
        "重新配对",
        PendingIntent.getForegroundService(
            this, 14,
            Intent(this, AdbPairingService::class.java).setAction(ACTION_START),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        ),
    ).build()

    /** ④ 取消 / 关闭：仍走原来的广播回执（[AdbPairingReceiver.ACTION_CANCEL] 逻辑一行未改） */
    private fun actionDismiss(label: String): Notification.Action = Notification.Action.Builder(
        Icon.createWithResource(this, R.drawable.ic_pair_close),
        label,
        piBroadcast(AdbPairingReceiver.ACTION_CANCEL, 13),
    ).build()

    private fun piBroadcast(action: String, req: Int): PendingIntent = PendingIntent.getBroadcast(
        this, req,
        Intent(this, AdbPairingReceiver::class.java).setAction(action),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE,   // ★ RemoteInput 结果要塞进来 ⇒ 必须 mutable
    )

    private fun piOpenApp(): PendingIntent = PendingIntent.getActivity(
        this, 10,
        Intent(this, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

    /**
     * ★★ 2026-12-06：渠道**每次都创建一遍**（原来是「已存在就 return」⇒ 名字/描述/锁屏可见性永远改不动）。
     *   ⚠️ `IMPORTANCE_HIGH` 只在**首次创建**那一刻生效；用户后来在系统设置里调过优先级，系统不许 App 覆盖
     *   （Android 的规矩，不强来）。国产 ROM 仍可能把它折进「不重要」盒子 —— 那是用户/系统收的，
     *   App 这边把能做的做到：HIGH ＋ [Notification.CATEGORY_STATUS] ＋ 前台通知立即展示。
     */
    private fun ensureChannel() {
        val nm = getSystemService(NotificationManager::class.java) ?: return
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL, "无线调试配对", NotificationManager.IMPORTANCE_HIGH).apply {
                description = "无线调试配对时在通知栏填 6 位配对码（只在配对流程里出现，配完即撤）"
                setShowBadge(true)
                lockscreenVisibility = Notification.VISIBILITY_PUBLIC
            }
        )
    }

    companion object {
        private const val TAG = "NephariPair"
        const val TITLE = "等待输入 6 位配对码"
        /** ★ 配对中（收到码、正在发现配对口 + 握手） */
        const val TITLE_BUSY = "正在配对，请稍候…"
        /** ★ 结果态标题（标题本身就出结果，不靠正文） */
        const val TITLE_DONE = "无线配对成功 ✓"
        const val TITLE_FAIL = "无线配对失败 ✗"
        /** 副标题：同一条通知的三种形态都带它，观感不乱跳 */
        const val SUBTEXT = "Nephari · 无线调试"
        const val ACTION_START = "top.nephari.pair.START"
        const val ACTION_SUBMIT = "top.nephari.pair.SUBMIT"
        const val ACTION_CANCEL = "top.nephari.pair.CANCEL"
        const val EXTRA_CODE = "code"
        const val EXTRA_FROM = "from"
        const val EXTRA_RAW = "raw"
        const val CHANNEL = "nephari.pairing"
        const val NOTIFY_ID = 1003
        const val KEY_CODE = "nephari_pair_code"
        /** 结果通知自撤时间：成功短留（看一眼就走）/ 失败多留（要读完原因再决定重试） */
        const val AFTER_OK_MS = 12_000L
        const val AFTER_FAIL_MS = 20_000L

        private const val WAIT_HINT =
            "已开启无线配对监听：请前往「开发者选项 → 无线调试 →「使用配对码配对设备」」查看 6 位配对码，" +
                "或直接点下方【填码配对】输入。"

        @Volatile private var inst: AdbPairingService? = null
        @Volatile private var status: String = "准备配对…"
        @Volatile private var busy: Boolean = false

        /** 入口①：挂出「有输入框的配对通知」（前台服务） */
        fun startFlow(ctx: Context) {
            runCatching {
                ctx.startForegroundService(Intent(ctx, AdbPairingService::class.java).setAction(ACTION_START))
            }.onFailure { Log.w(TAG, "起配对通知服务失败：$it") }
        }

        /**
         * ★★ r180 自检：**注入**一次「配对成功 / 失败」结果（作者 02:44 报的两处 bug 都要靠它验）。
         *   没有在跑的流程 ⇒ 先按入口①把通知挂起来，再注入（等 onCreate/startForeground 完成）。
         */
        fun simulateResult(ctx: Context, ok: Boolean, port: Int?, msg: String?) {
            Log.i(TAG, "注入结果 ok=$ok（自检）")
            val svc = inst
            if (svc != null) { svc.injectResult(ok, port, msg); return }
            startFlow(ctx)
            Handler(Looper.getMainLooper()).postDelayed({
                (inst ?: return@postDelayed).injectResult(ok, port, msg)
            }, 400)
        }

        /** 通知输入框 / 剪贴板 Activity 都走这里（通知在 ⇒ 服务活着 ⇒ 直接调；否则回落到拉起服务） */
        fun submit(ctx: Context, code: String, from: String, raw: String? = null) {
            Log.i(TAG, "提交填码入口=$from（码长度=${code.trim().length}）")
            inst?.let { it.submit(code, from, raw); return }
            runCatching {
                ctx.startForegroundService(
                    Intent(ctx, AdbPairingService::class.java).setAction(ACTION_SUBMIT)
                        .putExtra(EXTRA_CODE, code).putExtra(EXTRA_FROM, from).putExtra(EXTRA_RAW, raw)
                )
            }
        }

        fun noteMiss(ctx: Context, raw: String?) {
            inst?.miss(raw)
        }

        fun cancel(ctx: Context) {
            inst?.let { it.shutdown(); return }
            runCatching { ctx.startService(Intent(ctx, AdbPairingService::class.java).setAction(ACTION_CANCEL)) }
        }

        fun isShowing(): Boolean = inst != null
        fun statusLine(): String = status
        fun isBusy(): Boolean = busy
    }
}
