package top.nephari.notif

import android.app.Notification
import android.content.Context
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import java.util.concurrent.CopyOnWriteArrayList

/**
 * ★★ 乙-14（r205）· C 组 —— 「通知使用权」（`NotificationListenerService`）
 *
 * 口径：
 *   · 读通知**必须**有「通知使用权」（**特殊权限**，只能用户手点；弹框要不到）
 *     ⇒ 没授权 = 用不了 ⇒ ★ **如实报 ＋ 给跳转**（✗ 不返回空还装成功）
 *   · ★★ **隐私**：通知的**标题 / 文本**只在**本进程内存**里留存（供 `local_notifications` 本次读取），
 *     **✗ 不写日志、✗ 不落盘**（除非用户显式要求导出 —— 本棒不提供导出）。
 *     实现上：**绝不**把 title/text 打进 Log，也不写进任何 JSON 文件。
 *   · ★ **只收「用户可见」的通知**：跳过分组汇总（`FLAG_GROUP_SUMMARY`，内容是子项汇总）
 *     与 `VISIBILITY_SECRET`（锁屏上都不显示的内容）。
 *
 * 这个类只做**内存缓存 + 读取**；权限判断 / 跳转 / 工具面在 `tools.LocalNotifTools`。
 * 注意：本服务只在系统**绑上**它时才活着（用户授权后系统会绑）—— 见 [isConnected]。
 */
class NephariNotificationListener : NotificationListenerService() {

    override fun onCreate() {
        super.onCreate()
        inst = this
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        connected = true
        inst = this
    }

    override fun onListenerDisconnected() {
        super.onListenerDisconnected()
        connected = false
    }

    override fun onDestroy() {
        if (inst === this) {
            inst = null
            connected = false
        }
        super.onDestroy()
    }

    /** 新通知 → 进内存缓存（**不落盘、不打日志**） */
    override fun onNotificationPosted(sbn: StatusBarNotification?) {
        val s = sbn ?: return
        if (ignorable(s)) return
        keep(itemOf(s))
    }

    /** 通知被划掉 → 从缓存移除（保证「最近」= 还在的 or 刚来过的） */
    override fun onNotificationRemoved(sbn: StatusBarNotification?) {
        val s = sbn ?: return
        buffer.removeAll { it.key == s.key }
    }

    /**
     * 一条通知的**最小快照**（内存用）。
     * ★ 只含工具要的四样（时间 / 应用 / 标题 / 文本）＋ 身份键，别的（悬浮窗、图片、按钮…）一律不留。
     */
    data class Item(
        val key: String,
        val pkg: String,
        val postTime: Long,
        val title: String,
        val text: String,
        val ongoing: Boolean,
        val clearable: Boolean,
    )

    companion object {
        private const val MAX = 200

        /** 内存缓存（FIFO 上限 [MAX]，只在本进程；**不落盘**） */
        private val buffer = CopyOnWriteArrayList<Item>()

        @Volatile
        private var inst: NephariNotificationListener? = null

        @Volatile
        var connected: Boolean = false
            private set

        /** 服务是否**真的连上**（授权 ≠ 已连；刚授权系统要一点时间才绑） */
        fun isConnected(): Boolean = inst != null

        private fun keep(it: Item) {
            buffer.removeAll { x -> x.key == it.key }
            buffer.add(it)
            while (buffer.size > MAX) buffer.removeAt(0)
        }

        /** 用户可见性过滤（**只读用户可见的通知**） */
        private fun ignorable(s: StatusBarNotification): Boolean {
            val n = s.notification ?: return true
            if ((n.flags and Notification.FLAG_GROUP_SUMMARY) != 0) return true
            if (n.visibility == Notification.VISIBILITY_SECRET) return true
            return false
        }

        private fun itemOf(s: StatusBarNotification): Item {
            val n = s.notification
            val e = n?.extras
            val title = e?.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty().trim()
            val text = (
                e?.getCharSequence(Notification.EXTRA_TEXT)?.toString()
                    ?: e?.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
                ).orEmpty().trim()
            val ongoing = ((n?.flags ?: 0) and Notification.FLAG_ONGOING_EVENT) != 0
            return Item(
                key = s.key ?: (s.packageName + "#" + s.postTime),
                pkg = s.packageName ?: "?",
                postTime = s.postTime,
                title = title,
                text = text,
                ongoing = ongoing,
                clearable = s.isClearable,
            )
        }

        /**
         * 读「最近通知」：**内存缓存 ∪ 当前仍挂着的**，去重（按 key）后按时间倒序取前 [limit] 条。
         * ★ 只读用户可见的通知；[filterPkg] 非空时按应用过滤。
         * ★ 返回的是内存快照；调用方**不得**把它写进日志 / 落盘（除非用户显式要求导出）。
         */
        fun readItems(filterPkg: String?, limit: Int): List<Item> {
            val map = LinkedHashMap<String, Item>()
            for (it in buffer) {
                if (filterPkg.isNullOrBlank() || it.pkg == filterPkg) map[it.key] = it
            }
            val me = inst
            if (me != null) {
                runCatching { me.activeNotifications }.getOrNull()?.forEach { sbn ->
                    if (sbn != null && !ignorable(sbn)) {
                        val it = itemOf(sbn)
                        if (filterPkg.isNullOrBlank() || it.pkg == filterPkg) map[it.key] = it
                    }
                }
            }
            return map.values.sortedByDescending { it.postTime }.take(limit.coerceIn(1, MAX))
        }

        /** 应用名（读不到就回包名）；**只用于展示**，不落盘 */
        fun appLabel(ctx: Context?, pkg: String): String {
            if (ctx == null) return pkg
            return runCatching {
                val pm = ctx.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(pkg, 0)).toString()
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: pkg
        }
    }
}
