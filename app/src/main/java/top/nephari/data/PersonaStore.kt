package top.nephari.data

import android.content.ContentValues
import android.content.Context
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.Log
import java.io.File

/**
 * ★★ r202（乙-11 · 人格 / 工作区 / 记忆体系 · 第一棒：模型层）
 *
 * 依据：内部设计文档
 *   §0 人格 = 「记忆 + 提示词 + 工作区（沙盒）+ 会话」这些私有东西的容器；**模型是里面可换的零件**。
 *
 * ★ 纪律（重要）：**只对字段/思路，✗ 未引用任何外部实现**。
 *   本文件除字段命名对齐（Persona/Workspace/scope）外，**全部自研**。
 *
 * ★ 迁移：现有「单人格 + 单沙盒」⇒「默认人格 ＋ 默认工作区」，**✗ 不许丢任何现有配置**
 *   （四档 / 许可 / 已记住的授权 / 岗位 / 记忆 —— 全在同表里就地补列，不重建）。
 */

/** 人格 —— 记忆 / 提示词 / 工作区 / 会话 的归属 */
data class Persona(
    val id: Long,
    val name: String,
    val avatar: String,
    /** 空 = 用内置提示词（`AgentSession` 里那份）；非空 = 这个人格自己的提示词 */
    val systemPrompt: String,
    /** 工作区（沙盒实例）；0 = 未指定 */
    val workspaceId: Long,
    /** 这个人格当前用的模型（空 = 跟全局主模型）；★ 切模型**不换人格** */
    val modelRef: String,
    /** ★ 乙-16：标签（导入外部包的 assistant.tags 用） */
    val tags: String = "",
    /** ★ 乙-16：RikkaHub assistant 原始 JSON 存档（全字段**原样保真**）。
     *    已生效的部分：temperature/topP/maxTokens 走 [paramsOf]（`AgentEngine` 拼请求时用）、
     *    regexes 走 [regexesOf]（`RegexRules`）；其余字段（localTools 等）仅存档，✗ 不假装生效。 */
    val extras: String = "",
    val createdAt: Long,
    /** ★★ r293（P1 · 技能目录版）：该人格**启用的技能目录名**（JSON 数组；★ 空 = 一个都不启用 ⇒ 默认关） */
    val enabledSkills: String = "",
)

/** 工作区 = 一套沙盒实例（共享的只读底座 ＋ 自己的可写工作目录） */
data class Workspace(
    val id: Long,
    val name: String,
    /** 自己的可写工作目录（★ 默认工作区 = 底座里的 /work；新工作区 = filesDir/ws/<id>） */
    val rootDir: String,
    /** 这档沙盒开关 */
    val sandboxOn: Boolean,
    /** ★ 是否被手动设为「共用」（多个人格指同一个） */
    val shared: Boolean,
    val createdAt: Long,
    /** ★★ r241（乙-52 · A11）：可写目录白名单（JSON 数组；空 = 只用 rootDir ⇒ 最小权限） */
    val writeDirs: String = "",
)

/** ★★ r241：一条「沙盒可写目录 → 沙盒内落点」的绑定 */
data class WsBind(val host: String, val guest: String, val rw: Boolean)

/**
 * 工作区存储 —— ★★ 省空间硬要求：**只读底座共享一份**（几百 MB 的 Debian rootfs）
 *   ＋ 每个工作区**自己的可写工作目录** ⇒ ✗ 绝不复制 rootfs。
 */
object WorkspaceStore {
    private const val TAG = "NephariWorkspace"
    private var db: NephariDb? = null
    private var ctx: Context? = null

    fun init(c: Context) {
        if (db == null) { db = NephariDb(c.applicationContext); ctx = c.applicationContext }
    }
    private fun d() = db ?: error("WorkspaceStore 未 init")
    private fun app() = ctx ?: error("WorkspaceStore 未 init")

    /** ★ 只读底座：**全 App 唯一一份**（迁移前就存在的那份 Debian rootfs）—— ✗ 绝不复制 */
    fun baseDir(c: Context = app()): File = File(c.filesDir, "rootfs")

    /** 默认工作区的可写目录 = 底座里的 `/work`（沿用历史落点 ⇒ 老数据原地可见，不搬） */
    fun defaultWorkDir(c: Context = app()): File = File(baseDir(c), "work").apply { mkdirs() }

    fun list(): List<Workspace> {
        val out = mutableListOf<Workspace>()
        d().readableDatabase.rawQuery(
            "SELECT id,name,root_dir,sandbox_on,shared,created_at,write_dirs FROM workspaces ORDER BY id ASC", null
        ).use { r ->
            while (r.moveToNext()) out += Workspace(
                r.getLong(0), r.getString(1) ?: "", r.getString(2) ?: "",
                r.getInt(3) == 1, r.getInt(4) == 1, r.getLong(5),
                r.getString(6) ?: "",
            )
        }
        return out
    }

    fun byId(id: Long): Workspace? = list().firstOrNull { it.id == id }

    /** 新建工作区（★ 只建它自己的可写目录，不动底座） */
    fun create(name: String, sandboxOn: Boolean = true, c: Context = app()): Long {
        val now = System.currentTimeMillis()
        val id = d().writableDatabase.insert("workspaces", null, ContentValues().apply {
            put("name", name.trim().ifBlank { "工作区" })
            put("root_dir", ""); put("sandbox_on", if (sandboxOn) 1 else 0)
            put("shared", 0); put("created_at", now)
        })
        val root = File(File(c.filesDir, "ws"), id.toString()).apply { mkdirs() }
        d().writableDatabase.update(
            "workspaces", ContentValues().apply { put("root_dir", root.absolutePath) },
            "id=?", arrayOf(id.toString()),
        )
        Log.i(TAG, "新建工作区 id=$id name=$name root=${root.absolutePath}")
        return id
    }

    /** ★ 默认工作区（迁移产物）—— 指向底座里的 /work，**不复制底座** */
    fun ensureDefault(c: Context = app()): Long {
        list().firstOrNull { it.name == "默认工作区" }?.let { return it.id }
        val work = defaultWorkDir(c)
        val id = d().writableDatabase.insert("workspaces", null, ContentValues().apply {
            put("name", "默认工作区"); put("root_dir", work.absolutePath)
            put("sandbox_on", 1); put("shared", 0); put("created_at", System.currentTimeMillis())
        })
        Log.i(TAG, "默认工作区 id=$id root=${work.absolutePath}（底座=${baseDir(c).absolutePath}）")
        return id
    }

    fun setShared(id: Long, shared: Boolean): Boolean =
        d().writableDatabase.update(
            "workspaces", ContentValues().apply { put("shared", if (shared) 1 else 0) },
            "id=?", arrayOf(id.toString()),
        ) > 0

    fun setSandboxOn(id: Long, on: Boolean): Boolean =
        d().writableDatabase.update(
            "workspaces", ContentValues().apply { put("sandbox_on", if (on) 1 else 0) },
            "id=?", arrayOf(id.toString()),
        ) > 0

    fun rename(id: Long, name: String): Boolean =
        d().writableDatabase.update(
            "workspaces", ContentValues().apply { put("name", name.trim().ifBlank { "工作区" }) },
            "id=?", arrayOf(id.toString()),
        ) > 0

    fun delete(id: Long): Boolean =
        d().writableDatabase.delete("workspaces", "id=?", arrayOf(id.toString())) > 0

    fun rootOf(id: Long): File? = byId(id)?.let { File(it.rootDir).apply { mkdirs() } }

    // ==================== ★★ r241（乙-52 · A11）：可写目录白名单 ====================
    //  口径（白名单式）：**只列允许写的** ✓；不在此列的沙盒目录一律**只读** ✓（内核级：写 ⇒ EACCES，明确报错）
    //  ★ 新建工作区 = 白名单为空 ⇒ **只有它自己的工作目录可写**（最小权限；✗ 不是默认全开）

    /** 白名单里**用户显式勾的**目录（不含默认的自身目录） */
    fun explicitWriteDirs(id: Long): List<String> {
        val raw = byId(id)?.writeDirs?.trim() ?: ""
        if (raw.isEmpty()) return emptyList()
        return runCatching {
            val a = org.json.JSONArray(raw)
            (0 until a.length()).map { a.getString(it).trim().trimEnd('/') }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    /** 这套沙盒**能写**的目录（绝对路径）—— 自身目录永远在内；其余看用户勾选 */
    fun writeDirsOf(id: Long): List<String> {
        val w = byId(id) ?: return emptyList()
        return (listOf(w.rootDir) + explicitWriteDirs(id)).map { it.trim().trimEnd('/') }
            .filter { it.isNotBlank() }.distinct()
    }

    fun setWriteDirs(id: Long, dirs: List<String>): Boolean {
        val a = org.json.JSONArray()
        dirs.map { it.trim().trimEnd('/') }.filter { it.isNotBlank() }.distinct().forEach { a.put(it) }
        return d().writableDatabase.update(
            "workspaces", ContentValues().apply { put("write_dirs", a.toString()) },
            "id=?", arrayOf(id.toString()),
        ) > 0
    }

    fun addWriteDir(id: Long, path: String) = setWriteDirs(id, explicitWriteDirs(id) + path)

    fun removeWriteDir(id: Long, path: String) = setWriteDirs(id, explicitWriteDirs(id) - path.trim().trimEnd('/'))

    /** 全 App 已知的「沙盒目录」（给 UI 勾选 + 绑进沙盒用） */
    fun knownDirs(): List<Pair<Long, String>> = list().map { it.id to it.rootDir.trimEnd('/') }

    /** 某目录在沙盒里的落点：底座内的按原路径；底座外的挂到 /mnt/ws/<id> */
    fun guestOf(id: Long, path: String, c: Context = app()): String {
        val base = baseDir(c).absolutePath.trimEnd('/')
        val p = path.trimEnd('/')
        return if (p == base) "/" else if (p.startsWith(base + "/")) p.substring(base.length) else "/mnt/ws/$id"
    }

    /**
     * ★★ r241：这套沙盒要绑的目录 —— ★ **只绑白名单里的**（可写）。
     *   ★ 白名单外的沙盒目录 ⇒ **根本不进沙盒**（不管可见也不给写入口）
     *     ⇒ 越权写 = 明确报错（No such file or directory / Permission denied），✗ 不静默。
     *   ⚠️ 实测记（2026-09-29 平板）：proot 档里**权限法不成**——沙盒进程 real uid = App uid，
     *     但对 chmod 0500 的目录**照样写得进去**（宿主侧同 uid 却 Permission denied）
     *     ⇒ 「只读」只能靠**挂载**（不进沙盒），不能靠 chmod。
     */
    fun bindsFor(activeId: Long): List<WsBind> {
        val allow = writeDirsOf(activeId).toSet()
        val own = byId(activeId)?.rootDir?.trimEnd('/')
        val out = LinkedHashSet<WsBind>()
        allow.forEach { p ->
            val pp = p.trimEnd('/')
            if (pp.isBlank()) return@forEach
            val w = list().firstOrNull { it.rootDir.trimEnd('/') == pp }
            val guest = if (w != null) guestOf(w.id, pp) else "/mnt/ws/" + pp.substringAfterLast('/')
            out += WsBind(pp, guest, true)
        }
        // ★ 本套沙盒自己的目录 ⇒ 同时绑到 /work（沙盒的「可写工作目录」就是它）
        if (!own.isNullOrBlank() && own != "/") out += WsBind(own, "/work", true)
        return out.toList()
    }

    /**
     * ★★ r241：把「可写/只读」落到**文件权限**上（内核级、两条执行体都生效）。
     *   活动沙盒白名单内的目录 = 可写；其余已知目录 = 只读（写 ⇒ EACCES）。
     *   ✗ 不动沙盒自己的系统盘（沙盒内放开；那些目录不在本管辖内）。
     */
    fun syncWritePerms(activeId: Long) {
        val allow = writeDirsOf(activeId).toSet()
        list().forEach { w ->
            val f = File(w.rootDir)
            if (!f.exists()) return@forEach
            runCatching { f.setWritable(allow.contains(w.rootDir.trimEnd('/')), false) }
        }
    }

    /** 现在哪套可写（给人看的一行） */
    fun writeListLine(id: Long): String {
        val wl = writeDirsOf(id)
        return "可写：" + wl.joinToString(" ") { it.substringAfterLast('/').ifBlank { it } }
    }

    /** 谁（人格 id 列表）指这个工作区 */
    fun personasUsing(id: Long): List<Long> = PersonaStore.list().filter { it.workspaceId == id }.map { it.id }

    // ——— 工作目录文件（人格按各自 workspaceId 落目录 ⇒ 共用者**看到同一份**） ———
    fun readFile(wsId: Long, rel: String): String? =
        rootOf(wsId)?.let { f -> File(f, rel).takeIf { it.isFile }?.readText() }

    fun writeFile(wsId: Long, rel: String, content: String): Boolean = runCatching {
        val root = rootOf(wsId) ?: return false
        withWritable(root) { val t = File(root, rel); t.parentFile?.mkdirs(); t.writeText(content); true }
    }.getOrDefault(false)

    /**
     * ★★ r241：沙盒的「只读」是**权限级**（非活动工作区目录 chmod 去写位）——
     *   App 自己（并非沙盒）要写时，临时把写位加回来，写完**还原**（✗ 不把沙盒的门一起开着）。
     */
    private fun <T> withWritable(root: File, block: () -> T): T {
        val wasW = runCatching { root.canWrite() }.getOrDefault(true)
        if (!wasW) runCatching { root.setWritable(true, false) }
        try { return block() } finally { if (!wasW) runCatching { root.setWritable(false, false) } }
    }

    fun listFiles(wsId: Long, rel: String = ""): List<String> =
        rootOf(wsId)?.let { root -> File(root, rel).listFiles()?.map { it.name }?.sorted() ?: emptyList() }
            ?: emptyList()

    fun dirSize(f: File?): Long {
        if (f == null || !f.exists()) return 0L
        return sz(f, HashSet())
    }

    /** ★ 不跟符号链接 + 按 inode 去重（硬链接只算一次）—— 跟 du 口径对齐 */
    private fun sz(f: File, seen: MutableSet<Long>): Long {
        if (runCatching { java.nio.file.Files.isSymbolicLink(f.toPath()) }.getOrDefault(false)) return 0L
        if (f.isFile) {
            val k = inodeKey(f.path)
            if (k != 0L && !seen.add(k)) return 0L
            return f.length()
        }
        return f.listFiles()?.sumOf { sz(it, seen) } ?: 0L
    }

    private fun inodeKey(p: String): Long = runCatching {
        val st = android.system.Os.lstat(p)
        (st.st_ino * 1_000_003L) xor st.st_dev
    }.getOrDefault(0L)

    fun human(b: Long): String = when {
        b >= (1L shl 30) -> String.format(java.util.Locale.US, "%.2f GB", b / 1073741824.0)
        b >= (1L shl 20) -> String.format(java.util.Locale.US, "%.2f MB", b / 1048576.0)
        b >= (1L shl 10) -> String.format(java.util.Locale.US, "%.1f KB", b / 1024.0)
        else -> "$b B"
    }

    /** ★ 磁盘占用对比（判据②：只读底座**没被复制**）—— 底座只量一次，工作区各量自己的可写目录 */
    fun usageLine(c: Context = app()): String {
        val base = baseDir(c)
        val sb = StringBuilder()
        sb.append("只读底座（**唯一一份**）：").append(base.absolutePath)
            .append(" = ").append(human(dirSize(base)))
        list().forEach { w ->
            val r = File(w.rootDir)
            val inside = r.absolutePath == base.absolutePath || r.absolutePath.startsWith(base.absolutePath + "/")
            sb.append("\n工作区 #").append(w.id).append(" ").append(w.name)
                .append("：").append(r.absolutePath).append(" = ").append(human(dirSize(r)))
                .append(if (inside) "（在底座内·不额外占一份）" else "（独立可写目录·**不含底座副本**）")
        }
        return sb.toString()
    }
}

/** 人格存储 —— 模型层；✗ 本棒不做 UI */
object PersonaStore {
    /**
     * ★★ 2026-12-05：这个人格**生效的模型参数**。
     *
     * 优先级：人格显式设置（设置页填的，存 sp）> `extras`（外部包导入带进来的
     * temperature / topP / maxTokens）> null（跟连接/模型级走）。
     * ★ 以前这几个字段是"保真存着但引擎没接"——导入过来的人以为生效了，其实没有。
     */
    fun paramsOf(p: Persona): top.nephari.Prefs.ModelParams? {
        val explicit = runCatching { top.nephari.Prefs.personaParams(p.id) }.getOrNull()
        if (explicit != null && !explicit.isDefault) return explicit
        return extrasParams(p.extras)?.takeIf { !it.isDefault }
    }

    /**
     * ★★ 2026-12-05：这个人格生效的**正则替换规则**。
     * 优先级：人格显式编辑（sp）> `extras.regexes`（外部包导入）> 空。
     */
    fun regexesOf(p: Persona): List<PersonaRegex> {
        val mine = runCatching { top.nephari.Prefs.personaRegexes(p.id) }.getOrDefault("")
        if (mine.isNotBlank()) return RegexRules.parse(mine)
        return runCatching { RegexRules.fromExtras(p.extras) }.getOrDefault(emptyList())
    }

    /**
     * ★★ 2026-12-06：这张人格是不是**角色卡**（酒馆卡）导进来的。
     *
     * 判据只认卡自己的痕迹：`extras` 里有 `tavern_card` 这一块（导入/编辑都经 [RpCard.mergeExtras] 写了它），
     * 或者卡字段直接平铺在 `extras` 顶层（老存档/外部包）且 [RpCard.fromExtras] 认得出。
     * ★ 用途：工具侧据此决定**没显式设过「允许操作手机」时，卡默认不给**（见 `tools/ToolRegistry.kt`）。
     * ✗ 不碰数据库 schema，也不改人格本身的任何字段。
     */
    fun isCardPersona(personaId: Long): Boolean {
        if (personaId <= 0L) return false
        val p = runCatching { byId(personaId) }.getOrNull() ?: return false
        return isCardExtras(p.extras)
    }

    /** 纯函数：`extras` 字符串 ⇒ 是不是角色卡（单测直接测，不碰数据库/Prefs） */
    internal fun isCardExtras(extras: String?): Boolean {
        if (extras.isNullOrBlank()) return false
        val root = runCatching { org.json.JSONObject(extras) }.getOrNull() ?: return false
        // 卡都整块存在 `tavern_card` 下（哪怕字段暂时为空，也说明这张人格是卡）
        if (root.optJSONObject(RpCard.KEY) != null) return true
        // 老存档/外部包可能把卡字段平铺在顶层 ⇒ 再用 RpCard 认一遍
        return RpCard.fromExtras(extras) != null
    }

    /** 从外部包的 `extras` JSON 里读参数（纯函数，单测直接测） */
    internal fun extrasParams(extras: String): top.nephari.Prefs.ModelParams? {
        if (extras.isBlank()) return null
        val o = runCatching { org.json.JSONObject(extras) }.getOrNull() ?: return null
        fun dbl(vararg keys: String): Double? = keys.firstNotNullOfOrNull { k ->
            if (o.has(k) && !o.isNull(k)) o.optDouble(k).takeIf { !it.isNaN() } else null
        }
        fun int(vararg keys: String): Int? = keys.firstNotNullOfOrNull { k ->
            if (o.has(k) && !o.isNull(k)) o.optInt(k, Int.MIN_VALUE).takeIf { it != Int.MIN_VALUE } else null
        }
        val p = top.nephari.Prefs.ModelParams(
            temperature = dbl("temperature"),
            topP = dbl("topP", "top_p"),
            maxTokens = int("maxTokens", "max_tokens"),
        )
        return if (p.isDefault) null else p
    }

    private const val TAG = "NephariPersona"
    /** 迁移出来的默认人格名（★ 老配置全归它，✗ 不丢） */
    const val DEFAULT_NAME = "默认人格"
    /** 测试用人格名前缀（清理时认它） */
    const val TEST_PREFIX = "测试"

    private var db: NephariDb? = null
    @Volatile private var activeCache: Long = 0L
    @Volatile private var migrated = false

    fun init(c: Context) {
        if (db == null) db = NephariDb(c.applicationContext)
        WorkspaceStore.init(c)
        migrate()
    }
    private fun d() = db ?: error("PersonaStore 未 init")

    fun list(): List<Persona> {
        val out = mutableListOf<Persona>()
        d().readableDatabase.rawQuery(
            "SELECT id,name,avatar,system_prompt,workspace_id,model_ref,tags,extras,created_at,enabled_skills FROM personas ORDER BY id ASC",
            null,
        ).use { r ->
            while (r.moveToNext()) out += Persona(
                r.getLong(0), r.getString(1) ?: "", r.getString(2) ?: "", r.getString(3) ?: "",
                r.getLong(4), r.getString(5) ?: "", r.getString(6) ?: "", r.getString(7) ?: "", r.getLong(8),
                r.getString(9) ?: "",
            )
        }
        return out
    }

    fun count(): Int = list().size
    fun byId(id: Long): Persona? = list().firstOrNull { it.id == id }
    fun byName(name: String): Persona? = list().firstOrNull { it.name == name.trim() }

    // ---------------- 当前人格（★ 会话/记忆/提示词/工作区都跟着它走） ----------------

    fun activeId(): Long {
        if (activeCache <= 0) activeCache = runCatching { top.nephari.Prefs.activePersona }.getOrDefault(0L)
        if (activeCache <= 0) activeCache = list().firstOrNull()?.id ?: 0L
        return activeCache
    }

    fun active(): Persona? {
        val id = activeId()
        return list().firstOrNull { it.id == id } ?: list().firstOrNull()
    }

    fun setActive(id: Long): Boolean {
        if (list().none { it.id == id }) return false
        activeCache = id
        runCatching { top.nephari.Prefs.activePersona = id }
        Log.i(TAG, "切换人格 → id=$id")
        return true
    }

    /** ★ 人格自己的提示词（空 ⇒ 用内置那份，✗ 不改动内置文本） */
    fun promptFor(p: Persona?): String = p?.systemPrompt?.trim().orEmpty()
    fun activePrompt(): String = promptFor(active())

    /** 这个人格当前该用的模型（空 ⇒ 跟全局；解析顺序见 `AgentEngine.resolvedModel`） */
    fun modelFor(p: Persona?): String = p?.modelRef?.trim().orEmpty()
    fun activeModel(): String = modelFor(active())

    // ---------------- 建 / 改 ----------------

    fun create(name: String, prompt: String = "", model: String = "", workspaceId: Long = 0L): Long {
        // ★ 默认每人格一套工作区（分离）；要共用 ⇒ 显式传 workspaceId（见设计 §2）
        val ws = if (workspaceId > 0) workspaceId else WorkspaceStore.create("${name}的工作区")
        val id = d().writableDatabase.insert("personas", null, ContentValues().apply {
            put("name", name.trim().ifBlank { "人格" })
            put("avatar", ""); put("system_prompt", prompt.trim())
            put("workspace_id", ws); put("model_ref", model.trim())
            put("created_at", System.currentTimeMillis())
        })
        Log.i(TAG, "新建人格 id=$id name=$name ws=$ws")
        return id
    }

    /**
     * ★ 乙-16（r207）：导入专用 —— 建人格时**一并带** tags / extras / 指定工作区 / 指定 id 关联。
     *   与原 [create] 分开：导入要能把外部包的 assistant 原样保真，且不改动既有路径。
     */
    fun importPersona(
        name: String, avatar: String, prompt: String, modelRef: String,
        workspaceId: Long, tags: String, extras: String, createdAt: Long,
    ): Long = d().writableDatabase.insert("personas", null, ContentValues().apply {
        put("name", name.trim().ifBlank { "人格" })
        put("avatar", avatar)
        put("system_prompt", prompt)
        put("workspace_id", workspaceId)
        put("model_ref", modelRef.trim())
        put("tags", tags)
        put("extras", extras)
        put("created_at", createdAt)
    })

    fun setPrompt(id: Long, prompt: String): Boolean =
        d().writableDatabase.update(
            "personas", ContentValues().apply { put("system_prompt", prompt.trim()) },
            "id=?", arrayOf(id.toString()),
        ) > 0

    /**
     * ★★ 2026-12-05：角色卡导入 —— 人格 + 卡片字段（`extras`）一次建好。
     * 和 [create] 一样默认给一套自己的工作区；`extras` 里只放 `tavern_card` 等键，
     * 不动数据库 schema，也不覆盖已有的外部 extras（调用方先用 [RpCard.mergeExtras] 合并）。
     * ★★ 2026-12-06：落库后顺手把卡里的 `character_book` 转成挂在这个人格上的世界书
     *   （见 [CardWorldBook]）；那一步失败只是少一本世界书，人格照建。
     */
    fun createCard(name: String, prompt: String, extras: String, avatar: String = ""): Long {
        val n = name.trim().ifBlank { "人格" }
        val ws = WorkspaceStore.create("${n}的工作区")
        val id = d().writableDatabase.insert("personas", null, ContentValues().apply {
            put("name", n)
            put("avatar", avatar)
            put("system_prompt", prompt.trim())
            put("workspace_id", ws)
            put("model_ref", "")
            put("extras", extras)
            put("created_at", System.currentTimeMillis())
        })
        Log.i(TAG, "角色卡建人格 id=$id name=$n ws=$ws")
        // ★★ 2026-12-06：卡里带的 `character_book` ⇒ 世界书，挂到这个人格上（这里就是人格落库的唯一出口）。
        //   **失败绝不能连累人物导入**：整段包住，只记日志；人格这时已经落库了。
        runCatching {
            val book = RpCard.fromExtras(extras)?.characterBook
            if (!book.isNullOrBlank()) {
                val r = CardWorldBook.import(id, n, book)
                Log.i(TAG, "卡内设定 → 世界书：${r.note}")
            }
        }.onFailure { e -> Log.w(TAG, "卡内设定转世界书失败（人格已建好，不影响）：${e.message}") }
        return id
    }

    fun setExtras(id: Long, extras: String): Boolean =
        d().writableDatabase.update(
            "personas", ContentValues().apply { put("extras", extras) },
            "id=?", arrayOf(id.toString()),
        ) > 0

    // ==================== ★★ r293（P1）：按人格启用技能（默认关） ====================

    /** 该人格启用的技能目录名集合（JSON 数组；空 ⇒ 空集） */
    fun enabledSkillDirs(personaId: Long): List<String> {
        val raw = runCatching {
            d().readableDatabase.rawQuery("SELECT enabled_skills FROM personas WHERE id=?", arrayOf(personaId.toString()))
                .use { if (it.moveToFirst()) it.getString(0) ?: "" else "" }
        }.getOrDefault("")
        if (raw.isBlank()) return emptyList()
        return runCatching {
            val a = org.json.JSONArray(raw); (0 until a.length()).map { a.optString(it) }.filter { it.isNotBlank() }
        }.getOrDefault(emptyList())
    }

    fun setEnabledSkillDirs(personaId: Long, dirs: List<String>): Boolean =
        d().writableDatabase.update(
            "personas", ContentValues().apply { put("enabled_skills", org.json.JSONArray(dirs.distinct()).toString()) },
            "id=?", arrayOf(personaId.toString()),
        ) > 0

    fun setSkillEnabled(personaId: Long, dirName: String, on: Boolean): Boolean {
        val cur = enabledSkillDirs(personaId).toMutableList()
        if (on) { if (dirName !in cur) cur += dirName } else cur.remove(dirName)
        return setEnabledSkillDirs(personaId, cur)
    }

    /** ★ 孤儿清理：把某目录名从**所有**人格的启用列表里剔掉 */
    fun removeSkillFromAll(dirName: String) {
        if (dirName.isBlank()) return
        runCatching {
            list().forEach { p ->
                val cur = enabledSkillDirs(p.id)
                if (dirName in cur) setEnabledSkillDirs(p.id, cur - dirName)
            }
        }
    }

    /** ★★ r218（乙-27）：人格改名（编辑页用；✗ 不换 id/不换记忆归属） */
    fun rename(id: Long, name: String): Boolean =
        d().writableDatabase.update(
            "personas", ContentValues().apply { put("name", name.trim().ifBlank { "人格" }) },
            "id=?", arrayOf(id.toString()),
        ) > 0

    /** ★ 切模型不换人格：只动 model_ref，记忆/提示词/工作区都不动 */
    fun setModel(id: Long, model: String): Boolean =
        d().writableDatabase.update(
            "personas", ContentValues().apply { put("model_ref", model.trim()) },
            "id=?", arrayOf(id.toString()),
        ) > 0

    /** ★ 手动共用一个工作区（多个人格指同一个） */
    fun setWorkspace(personaId: Long, wsId: Long): Boolean =
        d().writableDatabase.update(
            "personas", ContentValues().apply { put("workspace_id", wsId) },
            "id=?", arrayOf(personaId.toString()),
        ) > 0

    fun delete(id: Long): Boolean =
        d().writableDatabase.delete("personas", "id=?", arrayOf(id.toString())) > 0

    // ---------------- ★★ r218（乙-27 · 第 4 件）：人格头像（本地图 · ✗ 不上传） ----------------
    //
    //  照 r210 用户档案头像的做法：
    //    · 系统选择器（SAF / 相册）选图 ⇒ 拷进 App **私有目录**（✗ 不上传）
    //    · 落点：files/personas/（跟 files/profile/ 并列，互不干扰）
    //    · 校验：**必须真是图片**（BitmapFactory 只读边界，outWidth/Height>0）—— 非图直接拒（如实）
    //    · 换图时删旧文件（不留垃圾）；avatar 字段语义不变（存的还是**路径字符串**，✗ 不改数据格式）

    /** 人格头像落点（App 私有；✗ 不上传） */
    fun avatarDir(c: Context): File = File(c.filesDir, "personas").apply { mkdirs() }

    /** 这个人格的头像**路径**（若文件已不在 ⇒ 当没设，回落占位） */
    fun avatarPathOf(p: Persona): String {
        val raw = p.avatar.trim()
        if (raw.isEmpty()) return ""
        return if (File(raw).isFile) raw else ""
    }

    /** 这个人格的头像**文件**（null = 没设 / 文件丢了） */
    fun avatarFile(p: Persona): File? = avatarPathOf(p).takeIf { it.isNotBlank() }?.let { File(it) }

    /** 当前人格的头像路径（聊天页用） */
    fun activeAvatarPath(): String = active()?.let { avatarPathOf(it) }.orEmpty()

    fun setAvatar(id: Long, path: String): Boolean =
        d().writableDatabase.update(
            "personas", ContentValues().apply { put("avatar", path.trim()) },
            "id=?", arrayOf(id.toString()),
        ) > 0

    /**
     * 从系统选择器选的图 ⇒ 拷进私有目录并挂到人格上。
     * @return 新的头像路径；非图片 / 读不了 ⇒ **null**（如实；界面据此提示）
     */
    fun adoptAvatar(c: Context, id: Long, uri: Uri): String? = runCatching {
        val bytes = c.contentResolver.openInputStream(uri)?.use { it.readBytes() }
            ?: return null
        importAvatarBytes(c, id, bytes)
    }.getOrElse { Log.e(TAG, "人格头像导入失败", it); null }

    /** 直接给一个本地文件（自检 / 备份还原用） */
    fun setAvatarFromFile(c: Context, id: Long, src: File): String? = runCatching {
        if (!src.isFile) return null
        importAvatarBytes(c, id, src.readBytes())
    }.getOrElse { Log.e(TAG, "人格头像导入(文件)失败", it); null }

    private fun importAvatarBytes(c: Context, id: Long, bytes: ByteArray): String? {
        if (bytes.isEmpty()) return null
        // ★ 校验：真是图片才收（只看边界，不解大图）
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) {
            Log.w(TAG, "拒收：选中的不是图片（bound=$opts）")
            return null
        }
        val ext = guessImageExt(bytes)
        val f = File(avatarDir(c), "p${id}-avatar-${System.currentTimeMillis()}.$ext")
        f.writeBytes(bytes)
        val old = byId(id)?.avatar.orEmpty()
        setAvatar(id, f.absolutePath)
        if (old.isNotBlank() && old != f.absolutePath) runCatching { File(old).takeIf { it.isFile }?.delete() }
        Log.i(TAG, "人格 #$id 头像已落地：${f.name} ${bytes.size}B（本地私有，未上传）")
        return f.absolutePath
    }

    /** 清掉头像（文件一并删） */
    fun clearAvatar(c: Context, id: Long) {
        val old = byId(id)?.avatar.orEmpty()
        if (old.isNotBlank()) runCatching { File(old).takeIf { it.isFile }?.delete() }
        setAvatar(id, "")
    }

    /** 认图片类型（魔数）—— 只用于给文件起后缀 */
    private fun guessImageExt(b: ByteArray): String {
        if (b.size >= 8 && b[0] == 0x89.toByte() && b[1] == 0x50.toByte()) return "png"
        if (b.size >= 3 && b[0] == 0xFF.toByte() && b[1] == 0xD8.toByte()) return "jpg"
        if (b.size >= 12 && b[8] == 0x57.toByte() && b[9] == 0x45.toByte()) return "webp"
        return "img"
    }

    // ---------------- ★ 迁移（单人格 + 单沙盒 ⇒ 默认人格 ＋ 默认工作区） ----------------

    /**
     * 幂等迁移。**就地补列 + 归户**，绝不重建、绝不删数据：
     *   · 建「默认工作区」（= 老的底座 /work）＋「默认人格」
     *   · 老会话 `persona_id` → 默认人格
     *   · 老记忆 `owner` → 默认人格 · `scope` → private
     * ★ 四档 / 许可 / 已记住的授权（`Perms`）/ 岗位（`Prefs`）**不在这两张表里** ⇒ 一个字节都不动 ✓
     */
    fun migrate(): String {
        if (migrated) return "已迁移（跳过）"
        migrated = true
        val defWs = WorkspaceStore.ensureDefault()
        var def = list().firstOrNull { it.name == DEFAULT_NAME }
        if (def == null) {
            val id = create(DEFAULT_NAME, "", "", defWs)
            def = byId(id)
        }
        val pid = def?.id ?: 0L
        var conv = 0; var mem = 0
        if (pid > 0) {
            conv = d().writableDatabase.compileStatement(
                "UPDATE conversations SET persona_id=? WHERE persona_id IS NULL OR persona_id=0"
            ).use { it.bindLong(1, pid); it.executeUpdateDelete() }
            mem = d().writableDatabase.compileStatement(
                "UPDATE memories SET owner=? WHERE owner IS NULL OR owner=0"
            ).use { it.bindLong(1, pid); it.executeUpdateDelete() }
            d().writableDatabase.execSQL(
                "UPDATE memories SET scope='private' WHERE scope IS NULL OR scope=''"
            )
            if (activeId() <= 0 || byId(activeId()) == null) setActive(pid)
            runCatching { if (top.nephari.Prefs.activePersona <= 0) top.nephari.Prefs.activePersona = pid }
        }
        val msg = "迁移：默认人格 id=$pid ｜ 默认工作区 id=$defWs ｜ 老会话归户 $conv 条 ｜ 老记忆归户 $mem 条"
        Log.i(TAG, msg)
        return msg
    }

    /** 一行 dump（钩子 / 状态页共用） */
    fun dump(): String = buildString {
        append("人格 ${list().size} 个：")
        list().forEach { p ->
            append("\n  #").append(p.id).append(" ").append(p.name)
                .append(if (p.id == activeId()) " ★当前" else "")
                .append(" ｜ 工作区=").append(p.workspaceId)
                .append(" ｜ 模型=").append(p.modelRef.ifBlank { "（跟全局）" })
                .append(" ｜ 提示词=").append(if (p.systemPrompt.isBlank()) "（内置）" else "${p.systemPrompt.length} 字")
        }
        append("\n工作区：\n").append(WorkspaceStore.usageLine())
    }
}
