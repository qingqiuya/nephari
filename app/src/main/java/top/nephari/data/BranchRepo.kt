package top.nephari.data

import android.content.ContentValues
import android.content.Context

/**
 * ★★ r233（乙-44 · A2）：**分支选中态**仓库（轻量分支模型 ②）。
 *
 * 数据模型（写清，见台账）：
 *   · 分支的**实体**不在这张表 —— 在 `messages` 的两列：
 *       `parent_id`（这条回应消息回答哪条 user 消息）＋ `branch`（同 parent 下第几号分支）
 *   · 本表只记**每条 user 消息当前选中哪一号分支**（`UNIQUE(conv_id,user_mid)` ⇒ 幂等）。
 *
 * ⇒ 代价（如实）：① ✗ 不是消息树 —— 只能表达「同一 user 消息下挂多条 assistant」，
 *    ✗ 不支持「编辑 user 文本 ⇒ 用户消息本身也多版本」（编辑是**就地改文本**，旧回答留分支）；
 *    ② 工具/错误/用量消息随分支走（同一 parent+branch）；③ 引擎内存历史与库不联动（既有事实）。
 */
object BranchRepo {

    private var helper: NephariDb? = null

    fun init(ctx: Context) {
        if (helper == null) helper = NephariDb(ctx)
    }

    private fun db() = helper!!.writableDatabase

    /** 该会话所有 user 消息的「当前选中分支号」（没记过 ⇒ 不在 map 里 ⇒ 调用方按 0 处理） */
    fun activeMap(convId: Long): Map<Long, Int> {
        val out = HashMap<Long, Int>()
        runCatching {
            db().rawQuery(
                "SELECT user_mid, branch FROM branch_active WHERE conv_id=?",
                arrayOf(convId.toString()),
            ).use { r -> while (r.moveToNext()) out[r.getLong(0)] = r.getInt(1) }
        }
        return out
    }

    /** 单条 user 消息当前选中的分支号（默认 0 = 原始回答） */
    fun activeOf(convId: Long, userMid: Long): Int =
        runCatching {
            db().rawQuery(
                "SELECT branch FROM branch_active WHERE conv_id=? AND user_mid=?",
                arrayOf(convId.toString(), userMid.toString()),
            ).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        }.getOrDefault(0)

    /** 切到某条 user 消息的某个分支（幂等 upsert） */
    fun setActive(convId: Long, userMid: Long, branch: Int): Int {
        if (convId <= 0L || userMid <= 0L) return 0
        val db = db()
        val n = db.update(
            "branch_active",
            ContentValues().apply {
                put("branch", branch); put("updated_at", System.currentTimeMillis())
            },
            "conv_id=? AND user_mid=?", arrayOf(convId.toString(), userMid.toString()),
        )
        if (n > 0) return n
        return runCatching {
            db.insert("branch_active", null, ContentValues().apply {
                put("conv_id", convId); put("user_mid", userMid); put("branch", branch)
                put("updated_at", System.currentTimeMillis())
            })
        }.getOrDefault(-1L).toInt()
    }

    /** 删会话时连带清（✗ 不留悬空） */
    fun clearByConv(convId: Long): Int =
        runCatching {
            db().delete("branch_active", "conv_id=?", arrayOf(convId.toString()))
        }.getOrDefault(0)

    /** 测试/清理用：按 user_mid 属于哪些会话 —— 由调用方筛 */
    fun count(): Int =
        runCatching {
            db().rawQuery("SELECT COUNT(*) FROM branch_active", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        }.getOrDefault(0)
}
