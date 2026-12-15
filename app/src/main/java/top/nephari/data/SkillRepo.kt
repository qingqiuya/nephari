package top.nephari.data

import android.content.ContentValues
import android.content.Context
import org.json.JSONArray

/**
 * ★★ r234（乙-45 · A5）技能库 → ★★ **r293（P1 · 目录版）**。
 *
 * 口径（r293 升级）：
 *   · 技能 = **一个目录 ＋ `SKILL.md`**（frontmatter `name`/`description` ＋ 正文 = 指令）—— 落盘见 [SkillFs]
 *   · ★ 存储 = **现有 skills 表（索引）＋ 文件目录（正文/附件）**，加法式：
 *       - 表新增 `dir_name`（落点）；正文仍冗余存一份（老路径「插进输入框」+ 备份往返都不受影响）
 *       - 磁盘是**正文/名字/描述**的权威；表是 **id / 图标 / 附加参数 / 排序位** 的权威
 *   · ★ **老数据原地升级**：`dir_name` 为空的老行 ⇒ 就地写一份「只有正文」的 `SKILL.md`（✗ 不丢、✗ 不改内容）
 *   · ★ **按人格开关**：启用集合存在 `personas.enabled_skills`（JSON 数组，目录名）—— **默认空 = 关**
 *   · ★ **孤儿清理**：磁盘上没了（物化过又被外部删）的技能 ⇒ 删索引行 ＋ 从各人格启用列表里剔掉
 *   · ★ 一键套用（插进输入框）**保留**（老路不废，与新 `use_skill` 双入口）
 */
object SkillRepo {

    private var helper: NephariDb? = null
    private var ctx: Context? = null

    fun init(c: Context) {
        if (helper == null) helper = NephariDb(c.applicationContext)
        if (ctx == null) { ctx = c.applicationContext; runCatching { migrate() } }
    }

    private fun app(): Context = ctx!!
    private fun db() = helper!!.writableDatabase

    /** ★ r293：给工具层（SkillUse）用 —— 已初始化的 app 上下文 */
    fun appContext(): Context? = ctx

    data class Skill(
        val id: Long,
        val name: String,
        val icon: String,
        val description: String,
        val body: String,
        val extra: String,
        val sortIndex: Int,
        val createdAt: Long,
        val updatedAt: Long,
        val dirName: String = "",
    )

    // ==================== 迁移 / 孤儿清理 ====================

    /**
     * ① 老行（dir_name 空）⇒ 就地物化 `SKILL.md`（只有正文）；② 磁盘上有、表里没有的技能目录 ⇒ 收编；
     * ③ 物化过但磁盘没了的（孤儿）⇒ 删行 ＋ 从各人格启用列表剔掉。
     */
    fun migrate() {
        val c = app()
        // ① 老行物化
        runCatching {
            db().rawQuery("SELECT id,name,icon,description,body,extra,dir_name FROM skills ORDER BY id ASC", null).use { r ->
                while (r.moveToNext()) {
                    val id = r.getLong(0)
                    val name = r.getString(1) ?: ""
                    val ext = r.getString(3) ?: ""
                    val body = r.getString(4) ?: ""
                    val dirName = r.getString(6) ?: ""
                    if (dirName.isNotBlank()) continue
                    val dn = SkillFs.uniqueDirName(c, name.ifBlank { "skill-$id" })
                    val md = SkillFs.compose(name.ifBlank { "技能$id" }, ext, body)
                    if (SkillFs.writeSkill(c, dn, mapOf(SkillFs.SKILL_MD to md.toByteArray()))) {
                        db().update("skills", ContentValues().apply { put("dir_name", dn) }, "id=?", arrayOf(id.toString()))
                    }
                }
            }
        }
        // ② 收编磁盘上有、表里没有的目录
        runCatching { SkillFs.skillDirs(c).forEach { upsertFromDisk(c, it) } }
        // ③ 孤儿清理
        runCatching { pruneOrphans() }
    }

    /** 磁盘上没了（表里有 dir_name、但目录/SKILL.md 不在）⇒ 删行 ＋ 剔启用。返回被清的名字。 */
    fun pruneOrphans(): List<String> {
        val c = app()
        val removed = mutableListOf<String>()
        db().rawQuery("SELECT id,name,dir_name FROM skills ORDER BY id ASC", null).use { r ->
            while (r.moveToNext()) {
                val id = r.getLong(0); val name = r.getString(1) ?: ""; val dn = r.getString(2) ?: ""
                if (dn.isBlank()) continue
                val dir = SkillFs.dirOf(c, dn)
                if (dir == null || !java.io.File(dir, SkillFs.SKILL_MD).exists()) {
                    db().delete("skills", "id=?", arrayOf(id.toString()))
                    removed += dn
                }
            }
        }
        if (removed.isNotEmpty()) removed.forEach { PersonaStore.removeSkillFromAll(it) }
        return removed
    }

    /** 磁盘目录 → 表（收编/导入后）。表里已有同 dir_name ⇒ 就地更新名字/描述/正文。 */
    fun upsertFromDisk(c: Context, dirName: String) {
        val dir = SkillFs.dirOf(c, dirName) ?: return
        val md = SkillFs.readMd(dir) ?: return
        val name = md.name.ifBlank { dirName }
        val exist = db().rawQuery("SELECT id FROM skills WHERE dir_name=?", arrayOf(dirName)).use { if (it.moveToFirst()) it.getLong(0) else 0L }
        val now = System.currentTimeMillis()
        if (exist > 0L) {
            db().update("skills", ContentValues().apply {
                put("name", name); put("description", md.description); put("body", md.body); put("updated_at", now)
            }, "id=?", arrayOf(exist.toString()))
        } else {
            val maxSort = db().rawQuery("SELECT IFNULL(MAX(sort_index),0)+1 FROM skills", null).use { if (it.moveToFirst()) it.getInt(0) else 1 }
            db().insert("skills", null, ContentValues().apply {
                put("name", name); put("icon", ""); put("description", md.description); put("body", md.body)
                put("extra", ""); put("sort_index", maxSort); put("dir_name", dirName)
                put("created_at", now); put("updated_at", now)
            })
        }
    }

    // ==================== CRUD（表 ＋ 目录一起） ====================

    fun list(): List<Skill> {
        val c = app()
        val out = mutableListOf<Skill>()
        db().rawQuery(
            "SELECT id,name,icon,description,body,extra,sort_index,created_at,updated_at,dir_name FROM skills ORDER BY sort_index ASC, id ASC",
            null,
        ).use { r ->
            while (r.moveToNext()) {
                val dirName = r.getString(9) ?: ""
                // ★ 磁盘权威：能读到 SKILL.md 就用磁盘的名字/描述/正文；读不到（没物化）⇒ 用表里的
                var name = r.getString(1) ?: ""; var desc = r.getString(3) ?: ""; var body = r.getString(4) ?: ""
                val dir = if (dirName.isBlank()) null else SkillFs.dirOf(c, dirName)
                val md = dir?.let { SkillFs.readMd(it) }
                if (md != null) { name = md.name.ifBlank { name }; desc = md.description; body = md.body }
                out += Skill(
                    r.getLong(0), name, r.getString(2) ?: "", desc, body, r.getString(5) ?: "",
                    r.getInt(6), r.getLong(7), r.getLong(8), dirName,
                )
            }
        }
        return out
    }

    fun get(id: Long): Skill? = list().firstOrNull { it.id == id }
    fun byDir(dirName: String): Skill? = list().firstOrNull { it.dirName == dirName }

    fun count(): Int = db().rawQuery("SELECT COUNT(*) FROM skills", null).use { if (it.moveToFirst()) it.getInt(0) else 0 }

    private fun nextSort(): Int = db().rawQuery("SELECT IFNULL(MAX(sort_index),0)+1 FROM skills", null)
        .use { if (it.moveToFirst()) it.getInt(0) else 1 }

    fun create(name: String, icon: String = "", description: String = "", body: String = "", extra: String = ""): Long {
        val c = app()
        val now = System.currentTimeMillis()
        val nm = name.trim().ifBlank { "未命名技能" }
        val dn = SkillFs.uniqueDirName(c, nm)
        // 先落盘（磁盘权威）；落盘失败也要留下表行（正文不丢）
        val md = SkillFs.compose(nm, description.trim(), body)
        val okDisk = SkillFs.writeSkill(c, dn, mapOf(SkillFs.SKILL_MD to md.toByteArray()))
        return db().insert("skills", null, ContentValues().apply {
            put("name", nm); put("icon", icon.trim()); put("description", description.trim()); put("body", body)
            put("extra", extra); put("sort_index", nextSort())
            put("dir_name", if (okDisk) dn else ""); put("created_at", now); put("updated_at", now)
        })
    }

    fun update(id: Long, name: String, icon: String, description: String, body: String, extra: String): Int {
        val c = app()
        val cur = get(id) ?: return 0
        var dirName = cur.dirName
        if (dirName.isBlank()) {
            dirName = SkillFs.uniqueDirName(c, name.trim().ifBlank { "未命名技能" })
        }
        val nm = name.trim().ifBlank { "未命名技能" }
        val saved = SkillFs.updateMd(c, dirName, SkillFs.compose(nm, description.trim(), body)) {
            val database = db()
            database.beginTransaction()
            try {
                val rows = database.update("skills", ContentValues().apply {
                    put("name", nm); put("icon", icon.trim()); put("description", description.trim()); put("body", body)
                    put("extra", extra); put("dir_name", dirName); put("updated_at", System.currentTimeMillis())
                }, "id=?", arrayOf(id.toString()))
                if (rows == 1) database.setTransactionSuccessful()
                rows == 1
            } finally { database.endTransaction() }
        }
        return if (saved) 1 else 0
    }

    fun delete(id: Long): Int {
        val s = get(id) ?: return 0
        if (s.dirName.isNotBlank()) runCatching { SkillFs.deleteSkillDir(app(), s.dirName); PersonaStore.removeSkillFromAll(s.dirName) }
        return db().delete("skills", "id=?", arrayOf(id.toString()))
    }

    fun duplicate(id: Long): Long {
        val s = get(id) ?: return 0L
        return create(name = "${s.name} 副本", icon = s.icon, description = s.description, body = s.body, extra = s.extra)
    }

    /** 排序：上/下移一位（与相邻交换 sort_index）。 */
    fun move(id: Long, dir: Int): Boolean {
        val all = list()
        val i = all.indexOfFirst { it.id == id }
        if (i < 0) return false
        val j = i + dir
        if (j < 0 || j >= all.size) return false
        val a = all[i]; val b = all[j]
        db().beginTransaction()
        try {
            db().update("skills", ContentValues().apply { put("sort_index", j) }, "id=?", arrayOf(a.id.toString()))
            db().update("skills", ContentValues().apply { put("sort_index", i) }, "id=?", arrayOf(b.id.toString()))
            if (a.sortIndex == b.sortIndex) {
                all.forEachIndexed { idx, s -> db().update("skills", ContentValues().apply { put("sort_index", idx) }, "id=?", arrayOf(s.id.toString())) }
            }
            db().setTransactionSuccessful()
        } finally { db().endTransaction() }
        return true
    }

    /** 一键套用（老路 · 保留）：正文（＋ 可选附加参数，空行分隔） */
    fun applyText(s: Skill): String = if (s.extra.isBlank()) s.body else s.body.trimEnd() + "\n\n" + s.extra.trim()

    fun clearByNameMarker(marker: String): Int {
        var n = 0
        list().filter { it.name.contains(marker) }.forEach { n += delete(it.id) }
        return n
    }

    // ==================== 按人格启用（默认关） ====================

    /** 某人格启用的技能（只返回磁盘上还在的） */
    fun availableFor(personaId: Long): List<Skill> {
        val enabled = PersonaStore.enabledSkillDirs(personaId).toSet()
        if (enabled.isEmpty()) return emptyList()
        return list().filter { it.dirName.isNotBlank() && it.dirName in enabled }
    }

    fun setEnabled(personaId: Long, dirName: String, on: Boolean) {
        if (dirName.isBlank()) return
        PersonaStore.setSkillEnabled(personaId, dirName, on)
    }

    /** 供钩子「列表」用：一条技能的状态串 */
    fun statusLine(s: Skill, personaId: Long): String {
        val dir = if (s.dirName.isBlank()) "(未物化)" else s.dirName
        val on = s.dirName.isNotBlank() && s.dirName in PersonaStore.enabledSkillDirs(personaId)
        return "${s.name} ｜ dir=$dir ｜ 人格${personaId}启用=${if (on) "是" else "否"}"
    }

    /** 供 diagnostics：磁盘目录列表 */
    fun diskDirs(): JSONArray = JSONArray(SkillFs.skillDirs(app()))
}
