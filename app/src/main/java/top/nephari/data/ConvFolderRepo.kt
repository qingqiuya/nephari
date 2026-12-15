package top.nephari.data

import android.content.ContentValues
import android.content.Context

/**
 * ★★ r232（乙-43 · A3）：**会话文件夹分组**（新建 / 改名 / 删除 / 移入）。
 *
 * · 文件夹本身落 `conv_folders`；会话归属落 `conversations.folder_id`（0 = 未分组）
 * · 删除文件夹 ⇒ 里面的会话**退回未分组**（✗ 不连坐删会话 —— 判据要求「老数据不丢」）
 * · 全部落库（✗ 不放内存；重启后仍在）
 */
object ConvFolderRepo {

    private var helper: NephariDb? = null
    fun init(ctx: Context) { if (helper == null) helper = NephariDb(ctx) }
    private fun db() = helper!!.writableDatabase

    data class Folder(val id: Long, val name: String, val sortIndex: Int, val createdAt: Long, val count: Int = 0)

    fun list(): List<Folder> {
        val out = mutableListOf<Folder>()
        db().rawQuery(
            """
            SELECT f.id, f.name, f.sort_index, f.created_at,
                   (SELECT COUNT(*) FROM conversations c WHERE c.folder_id = f.id) AS n
            FROM conv_folders f ORDER BY f.sort_index ASC, f.id ASC
            """.trimIndent(), null,
        ).use { r ->
            while (r.moveToNext()) {
                out += Folder(r.getLong(0), r.getString(1) ?: "", r.getInt(2), r.getLong(3), r.getInt(4))
            }
        }
        return out
    }

    fun nameOf(id: Long): String =
        db().rawQuery("SELECT name FROM conv_folders WHERE id=?", arrayOf(id.toString()))
            .use { if (it.moveToFirst()) it.getString(0) ?: "" else "" }

    fun create(name: String): Long {
        val n = name.trim().ifBlank { "未命名文件夹" }
        val now = System.currentTimeMillis()
        val sort = db().rawQuery("SELECT IFNULL(MAX(sort_index),0)+1 FROM conv_folders", null)
            .use { if (it.moveToFirst()) it.getInt(0) else 1 }
        return db().insert("conv_folders", null, ContentValues().apply {
            put("name", n); put("sort_index", sort); put("created_at", now)
        })
    }

    fun rename(id: Long, name: String): Int =
        db().update("conv_folders", ContentValues().apply { put("name", name.trim().ifBlank { "未命名文件夹" }) },
            "id=?", arrayOf(id.toString()))

    /** 删除文件夹：里面的会话**退回未分组**（folderId=0），✗ 不删会话 */
    fun delete(id: Long): Int {
        db().update("conversations", ContentValues().apply { put("folder_id", 0L) }, "folder_id=?", arrayOf(id.toString()))
        return db().delete("conv_folders", "id=?", arrayOf(id.toString()))
    }

    /** 移入文件夹（folderId=0 ⇔ 移出到未分组） */
    fun moveConv(convId: Long, folderId: Long): Int = ConversationRepo.setFolder(convId, folderId)

    fun count(): Int = db().rawQuery("SELECT COUNT(*) FROM conv_folders", null)
        .use { if (it.moveToFirst()) it.getInt(0) else 0 }

    /** 测试收尾：删掉名字含 marker 的文件夹（并把它里面的会话退回未分组） */
    fun clearByNameMarker(marker: String): Int {
        var n = 0
        db().rawQuery("SELECT id FROM conv_folders WHERE name LIKE ?", arrayOf("%$marker%")).use { r ->
            val ids = mutableListOf<Long>()
            while (r.moveToNext()) ids += r.getLong(0)
            ids.forEach { n += delete(it) }
        }
        return n
    }
}
