package top.nephari.engine

import java.util.concurrent.ConcurrentHashMap

/**
 * ★★ 2026-10-17（A6）：**多把 key 的轮换池**。
 *
 * 为什么要它：一条连接只有一把 key 时，那把 key 被限流/欠费/禁掉 ⇒ **整条连接废掉**；
 * 而实际用的人常常备着两三把（不同账号/不同中转站额度）。
 *
 * 口径（简单、可预期，不装聪明）：
 *   · **轮换**：按连接记一个下标，每次请求 +1 ⇒ 多把均匀用（不会"总用第一把"）
 *   · **冷却**：某把被判坏（401/403）⇒ 它在 **120 秒**内不再被选中；其它照用
 *   · **全冷却**：所有 key 都在冷却 ⇒ 还是发（拿最后一把）—— 不然请求根本发不出去，
 *     报错也说不清是"没 key"还是"key 都被冷却"
 *   · ★ 不持久化冷却表（进程重启就清空）：它是"临时避让"，不是"永久拉黑"
 */
object KeyPool {

    private const val COOLDOWN_MS = 120_000L
    /** "connId|key指纹" → 冷却到什么时候 */
    private val cooldown = ConcurrentHashMap<String, Long>()

    private fun slot(connId: String, key: String): String = connId + "|" + key.hashCode()

    /** 选一把（keys 为空 ⇒ 空串；只有一把 ⇒ 就它） */
    fun pick(connId: String, keys: List<String>): String {
        if (keys.isEmpty()) return ""
        if (keys.size == 1) return keys[0]
        val start = (top.nephari.Prefs.keyRR(connId) + 1).mod(keys.size)
        top.nephari.Prefs.setKeyRR(connId, start)
        val now = System.currentTimeMillis()
        for (i in keys.indices) {
            val k = keys[(start + i) % keys.size]
            val until = cooldown[slot(connId, k)] ?: 0L
            if (until <= now) return k
        }
        return keys[start]
    }

    /** 判坏（401/403 时由客户端回调）；120 秒内不再选它 */
    fun markBad(connId: String, key: String) {
        if (key.isBlank()) return
        cooldown[slot(connId, key)] = System.currentTimeMillis() + COOLDOWN_MS
        android.util.Log.w("NephosKey", "连接 $connId 的一把 key 被判坏，冷却 120 秒（不写日志明文）")
    }

    /** 冷却中的把数（诊断用） */
    fun coolingCount(): Int {
        val now = System.currentTimeMillis()
        return cooldown.values.count { it > now }
    }
}
