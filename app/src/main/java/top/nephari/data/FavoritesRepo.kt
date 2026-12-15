package top.nephari.data

import android.content.ContentValues
import android.content.Context

/**
 * ★★ r232（乙-43 · A3）：**消息级收藏**。
 *
 * 口径（照开工单）：
 *   · 长按消息 ⇒ 收藏 / 取消收藏 ✓
 *   · 收藏列表页：可按**会话** / **时间**筛 ✓；点一条 ⇒ **跳回原会话并定位到那条** ✓
 *   · 持久化：落 `favorites` 表（✗ 不放内存；进程重启后仍在 ✓）
 *   · 老数据迁移安全：新表 + 幂等建表（✗ 不动 messages / conversations 一行）✓
 *
 * ★ 快照（seq/role/excerpt）：收藏页能**独立渲染**（原消息被删也看得到那条是什么）；
 *   同时存 conv_id + msg_id ⇒ 定位回原处能精确到那条 ✓。
 */
object FavoritesRepo {

    private var helper: NephariDb? = null
    fun init(ctx: Context) { if (helper == null) helper = NephariDb(ctx) }
    private fun db() = helper!!.writableDatabase

    /** 收藏列表里的一条（含所属会话标题，列表页直接渲染） */
    data class Fav(
        val id: Long,
        val convId: Long,
        val msgId: Long,
        val seq: Long,
        val role: String,
        val excerpt: String,
        val createdAt: Long,
        val convTitle: String = "",
    )

    /**
     * 排序口径：时间倒序（默认）/ 时间正序 / 按会话（会话内按时间倒序）。
     * ★★ r254（乙-65）：加 [key] —— 这串是**落盘用**的稳定标识（`Prefs.favSort`），
     *   ⇒ 退出 App 再进仍读回上次选的那档（✗ 别拿 enum 序号或 label 存，label 会改）。
     */
    enum class Sort(val key: String, val label: String) {
        TIME_DESC("time", "最新在前"),
        TIME_ASC("timeasc", "最早在前"),
        BY_CONV("conv", "按会话"),
    }

    /** ★★ r254：落盘 key → 排序口径（认不出/为空 ⇒ 回默认「最新在前」，✗ 不崩） */
    fun sortFromKey(k: String?): Sort = Sort.entries.firstOrNull { it.key == k } ?: Sort.TIME_DESC

    /**
     * 收藏一条消息（幂等：同一条重复收藏只更新快照/时间，✗ 不出现两条）。
     * @return 入库行 id（失败 -1）
     */
    fun add(convId: Long, msgId: Long, seq: Long, role: String, excerpt: String): Long {
        if (convId <= 0 || msgId <= 0) return -1
        val cv = ContentValues().apply {
            put("conv_id", convId); put("msg_id", msgId); put("seq", seq)
            put("role", role); put("excerpt", excerpt.take(2000))
            put("created_at", System.currentTimeMillis())
        }
        // CONFLICT_REPLACE ⇒ 命中 UNIQUE(conv_id,msg_id) 时替换（幂等收藏）
        return db().insertWithOnConflict("favorites", null, cv, android.database.sqlite.SQLiteDatabase.CONFLICT_REPLACE)
    }

    fun remove(convId: Long, msgId: Long): Int =
        db().delete("favorites", "conv_id=? AND msg_id=?", arrayOf(convId.toString(), msgId.toString()))

    /**
     * ★★ r233（乙-44 · A2）：消息被**编辑**后刷新收藏的**快照摘录**（✗ 不删收藏行、✗ 不悬空报错）。
     *   编辑是就地改文本 ⇒ msg_id 不变 ⇒ 收藏本身仍有效；这里只把展示用的摘录同步为新文本。
     * @return 改动行数（0 = 这条本来没被收藏，正常）
     */
    fun updateExcerpt(convId: Long, msgId: Long, excerpt: String): Int =
        db().update(
            "favorites",
            ContentValues().apply { put("excerpt", excerpt.take(2000)) },
            "conv_id=? AND msg_id=?", arrayOf(convId.toString(), msgId.toString()),
        )

    /** 收藏 / 取消 一键切换；返回切换后**是否已收藏** */
    fun toggle(convId: Long, msgId: Long, seq: Long, role: String, excerpt: String): Boolean {
        return if (isFav(convId, msgId)) { remove(convId, msgId); false }
        else { add(convId, msgId, seq, role, excerpt); true }
    }

    fun isFav(convId: Long, msgId: Long): Boolean =
        db().rawQuery("SELECT 1 FROM favorites WHERE conv_id=? AND msg_id=? LIMIT 1",
            arrayOf(convId.toString(), msgId.toString())).use { it.moveToFirst() }

    /** 某会话已收藏的消息 id 集合（ChatScreen 渲染气泡星标用） */
    fun ids(convId: Long): Set<Long> {
        val out = HashSet<Long>()
        db().rawQuery("SELECT msg_id FROM favorites WHERE conv_id=?", arrayOf(convId.toString())).use { r ->
            while (r.moveToNext()) out += r.getLong(0)
        }
        return out
    }

    /**
     * 收藏列表。
     * @param convFilter null = 全部会话；否则只出这个会话的
     * @param sort 排序口径（时间倒序 / 时间正序 / 按会话）
     */
    fun list(convFilter: Long? = null, sort: Sort = Sort.TIME_DESC): List<Fav> {
        val out = mutableListOf<Fav>()
        val where = if (convFilter != null) "WHERE f.conv_id = ?" else ""
        val args = if (convFilter != null) arrayOf(convFilter.toString()) else null
        val order = when (sort) {
            Sort.TIME_DESC -> "f.created_at DESC"
            Sort.TIME_ASC -> "f.created_at ASC"
            Sort.BY_CONV -> "f.conv_id ASC, f.created_at DESC"
        }
        db().rawQuery(
            """
            SELECT f.id, f.conv_id, f.msg_id, f.seq, f.role, f.excerpt, f.created_at,
                   IFNULL(c.title,'') AS title
            FROM favorites f LEFT JOIN conversations c ON c.id = f.conv_id
            $where ORDER BY $order
            """.trimIndent(), args,
        ).use { r ->
            while (r.moveToNext()) {
                out += Fav(
                    id = r.getLong(0), convId = r.getLong(1), msgId = r.getLong(2), seq = r.getLong(3),
                    role = r.getString(4) ?: "", excerpt = r.getString(5) ?: "",
                    createdAt = r.getLong(6), convTitle = r.getString(7) ?: "",
                )
            }
        }
        return out
    }

    /** 有收藏的会话（筛选下拉用）：id + 标题 + 该会话收藏数，按时间倒序 */
    fun conversationsWithFavs(): List<Triple<Long, String, Int>> {
        val out = mutableListOf<Triple<Long, String, Int>>()
        db().rawQuery(
            """
            SELECT f.conv_id, IFNULL(c.title,'') AS title, COUNT(*) AS n
            FROM favorites f LEFT JOIN conversations c ON c.id = f.conv_id
            GROUP BY f.conv_id ORDER BY MAX(f.created_at) DESC
            """.trimIndent(), null,
        ).use { r ->
            while (r.moveToNext()) out += Triple(r.getLong(0), r.getString(1) ?: "", r.getInt(2))
        }
        return out
    }

    fun count(): Int = db().rawQuery("SELECT COUNT(*) FROM favorites", null)
        .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    fun countFor(convId: Long): Int =
        db().rawQuery("SELECT COUNT(*) FROM favorites WHERE conv_id=?", arrayOf(convId.toString()))
            .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** 清空全部（测试收尾用；✗ 正常流程不调） */
    fun clearAll(): Int = db().delete("favorites", null, null)

    /** 测试收尾：删掉「摘录里含 marker」的收藏行 */
    fun clearByExcerptMarker(marker: String): Int =
        db().delete("favorites", "excerpt LIKE ?", arrayOf("%$marker%"))
}
