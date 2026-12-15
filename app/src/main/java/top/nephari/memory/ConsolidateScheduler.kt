package top.nephari.memory

import android.content.Context
import android.os.Handler
import android.os.Looper
import java.util.concurrent.ConcurrentHashMap
import top.nephari.data.ConversationRepo
import top.nephari.notif.BackgroundAgentService

/**
 * ★★ 2026-12-05：**什么时候整理会话记忆**（作者「一起来」的那条：轮数 / 离开 / 切后台 / 启动补跑）。
 *
 * 为什么不用固定闹钟（原来的做梦是每天 03:00 且要充电）：
 *   · 错过一晚就白等一天；白天聊得再久也不会整理；
 *   · 而"该整理没整理"是**静默丢失**——用户根本不知道。
 *
 * 四个触发点（按我们自己的结构）：
 *   ① 一轮结束：攒够 [PENDING_TRIGGER] 条消息**立刻跑**；不够就挂个 [IDLE_MS] 的空闲定时
 *   ② 离开会话：人走了不会马上有新消息 ⇒ 立刻跑
 *   ③ 切到后台：之后空闲定时不一定走得完 ⇒ 把所有待整理的跑掉
 *   ④ 启动补跑：进程被杀前没跑完的，进来补
 *
 * 三条保护：
 *   · **同一会话同一时间只跑一次**（[running]）；
 *   · 没有新内容（[ConversationRepo.pendingMessages] == 0）**一律不起服务** —— 不白跑、不弹通知；
 *   · 所有调度都包在 runCatching 里 —— 调度坏了也不能把聊天搞挂。
 */
object ConsolidateScheduler {

    /** 攒够这么多条消息（≈3 轮问答）就不等空闲，立刻整理 */
    private const val PENDING_TRIGGER = 6

    /** 没攒够时的空闲等待：人停了这么久才算"聊完了这一段" */
    private const val IDLE_MS = 2 * 60_000L

    private val main = Handler(Looper.getMainLooper())
    private val running = ConcurrentHashMap<Long, Boolean>()
    private val timers = HashMap<Long, Runnable>()

    /** ① 一轮结束（[AgentEngine] 流式收尾后调用） */
    fun onTurnFinished(ctx: Context?, convId: Long) {
        if (ctx == null || convId <= 0L) return
        runCatching {
            val pending = ConversationRepo.pendingMessages(convId)
            if (pending <= 0) return@runCatching
            if (pending >= PENDING_TRIGGER) runNow(ctx, convId) else scheduleIdle(ctx, convId)
        }
    }

    /** ② 离开会话（[ChatScreen] 的 onDispose） */
    fun onConversationLeft(ctx: Context?, convId: Long) {
        if (ctx == null || convId <= 0L) return
        runCatching {
            cancelTimer(convId)
            if (ConversationRepo.pendingMessages(convId) > 0) runNow(ctx, convId)
        }
    }

    /** ③ 切到后台 / ④ 启动补跑：把所有还有新内容的会话排上 */
    fun flushPending(ctx: Context?, limit: Int = 8) {
        if (ctx == null) return
        runCatching {
            ConversationRepo.conversationsWithPending(limit = limit).forEach { runNow(ctx, it) }
        }
    }

    /** 手动：用户/模型要求现在整理这个会话（工具 `local_note` 之类可挂这里） */
    fun organizeNow(ctx: Context?, convId: Long) {
        if (ctx == null || convId <= 0L) return
        runCatching {
            cancelTimer(convId)
            runNow(ctx, convId)
        }
    }

    /** 取消所有定时（退出/测试用） */
    fun cancelAll() {
        runCatching {
            timers.values.forEach { main.removeCallbacks(it) }
            timers.clear()
        }
    }

    // ───────────────────────── 内部 ─────────────────────────

    private fun scheduleIdle(ctx: Context, convId: Long) {
        cancelTimer(convId)
        val r = Runnable {
            runCatching {
                timers.remove(convId)
                if (ConversationRepo.pendingMessages(convId) > 0) runNow(ctx.applicationContext, convId)
            }
        }
        timers[convId] = r
        main.postDelayed(r, IDLE_MS)
    }

    private fun cancelTimer(convId: Long) {
        timers.remove(convId)?.let { main.removeCallbacks(it) }
    }

    /**
     * 真起服务。**同步占位**（放进 [running] 再起服务）——
     * 否则"一轮结束"和"离开会话"几乎同时触发时，会各起一个服务跑两遍、花两份钱。
     */
    private fun runNow(ctx: Context, convId: Long) {
        if (running.putIfAbsent(convId, true) != null) return
        runCatching {
            BackgroundAgentService.startConsolidate(ctx, convId)
        }.onFailure {
            running.remove(convId)   // 起不来就放掉，别把它永久锁死
        }
    }

    /** 由服务在整理结束后调用（成功失败都要放，否则这个会话再也不会被整理） */
    fun finished(convId: Long) {
        running.remove(convId)
    }
}
