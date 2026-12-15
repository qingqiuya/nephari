package top.nephari.backup

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/**
 * ★★ r292（收尾重构棒）：**导入器抽象层**
 *
 * 做法（`data/sync/importer/` ⇒ 每接一个来源只加一个类）：
 *   · [BackupImporter] 接口 —— `id` / `displayName` / `canHandle(entries)` / `preflight(zip)` / `preview(zip)` / `import(zip, mode)`
 *   · [ImporterRegistry] —— 注册表：选包时只按「zip 条目名」问每个导入器，**✗ 不用动 UI**
 *   · [ImportMode] —— 统一模式（默认**合并**；覆盖要二次确认）
 *
 * ★ 行为不变纪律：本棒是**纯重构** —— 现有 [RikkaImporter] 逻辑原样搬入，✗ 不改行为。
 *   ★ AGPL 纪律：外部实现为 AGPL-3.0 ⇒ **只看字段/结构，✗ 未引用任何外部实现**（本目录全部自研）。
 */

/** ★★ r292：导入模式（统一口径） —— ★ 默认【合并】（✗ 不覆盖现有数据）；覆盖需二次确认且默认关。 */
enum class ImportMode { MERGE, OVERWRITE }

/** ★★ r292：只读预览（「将要导入什么」） —— 各导入器统一形状。 */
data class ImportPreview(
    val ok: Boolean,
    /** 非空 = **如实拒绝**的原因（✗ 不瞎试） */
    val reason: String = "",
    /** 人话一句 */
    val describe: String = "",
    /** 源侧数字 */
    val source: JSONObject = JSONObject(),
    /** 附带事实（如「附件引用但包内没有」） */
    val facts: JSONObject = JSONObject(),
    /** ★ 原生包专用：「需口令」＋ 结构化选项/计数（供「全量/合并」弹窗） */
    val needsPass: Boolean = false,
    val options: JSONObject = JSONObject(),
    val counts: JSONObject = JSONObject(),
)

/** ★★ r292：导入结果 —— 各导入器统一形状。`detail` 里放**对账表/落地/说明**等各自细节。 */
data class ImportResult(
    val ok: Boolean,
    val error: String = "",
    val describe: String = "",
    /** ★ 导入前快照名（复用现有快照机制） */
    val snapshot: String = "",
    val mode: String = "MERGE",
    val detail: JSONObject = JSONObject(),
)

/**
 * ★★ r292：可插拔导入器接口。
 *
 * 实现约定：
 *   · [canHandle] 只看 **zip 条目名**判型（✗ 不把整包读进内存）⇒ 注册表选路零成本
 *   · [preflight] 返回 `""` = 像这种包；非空 = **如实拒绝的原因**（✗ 不猜、✗ 不硬塞）
 *   · [preview] 只读（不落库），给人看「将要导入什么」＋ 源侧数字
 *   · [import] 真落库；★ 实现需自带 [IMPORT_MUTEX] 防并发/连点
 */
interface BackupImporter {
    /** 稳定 id（注册表/日志/UI 判路用） */
    val id: String

    /** 展示名 */
    val displayName: String

    /** 能不能吃这个包（只看 zip 条目名） */
    fun canHandle(entries: Set<String>): Boolean

    /** 预检：`""` = 通过；非空 = 如实拒绝的原因 */
    fun preflight(zip: File): String

    /** 只读预览（不落库） */
    fun preview(ctx: Context, zip: File): ImportPreview

    /**
     * 真导入。★ `import` 是 Kotlin 关键字 ⇒ 用反引号（接口口径仍与规划一致）。
     * @param mode 合并 / 覆盖（默认合并）
     * @param pass 口令（原生包含 key 时用）
     */
    fun `import`(ctx: Context, zip: File, mode: ImportMode = ImportMode.MERGE, pass: String = ""): ImportResult

    companion object {
        /** ★★ 全局导入锁：**同一时刻只允许一次导入/恢复**（防连点 / 并发）。 */
        val IMPORT_MUTEX = java.util.concurrent.locks.ReentrantLock()
    }
}

/**
 * ★★ r292：**导入器注册表** —— 选包时只按「zip 条目名」问每个导入器。
 *
 * 以后接 **Cherry Studio / Chatbox / 酒馆卡** ⇒ **只加一个 [BackupImporter] 实现 ＋ 在这里登记一行**，
 * ✗ 不用动 `BackupScreen` / ✗ 不改 UI 的识别逻辑。
 */
object ImporterRegistry {

    /** 注册的导入器（顺序 = 判型顺序；两种包互斥，顺序无实质影响） */
    val all: List<BackupImporter> = listOf(RikkaImporter, NephariImporter)

    fun byId(id: String): BackupImporter? = all.firstOrNull { it.id == id }

    /** 只列 zip 条目名（✗ 不把整包读进内存） */
    fun entriesOf(zip: File): Set<String> = runCatching {
        ZipFile(zip).use { zf -> zf.entries().asSequence().filter { !it.isDirectory }.map { it.name }.toSet() }
    }.getOrDefault(emptySet())

    /** 按条目名选导入器；都没有 ⇒ null（＝如实拒绝） */
    fun find(entries: Set<String>): BackupImporter? = all.firstOrNull { it.canHandle(entries) }

    /** 直接按 zip 选导入器 */
    fun find(zip: File): BackupImporter? = find(entriesOf(zip))

    fun describe(): String = all.joinToString(" · ") { "${it.id}(${it.displayName})" }
}

/**
 * ★★ r292：**归档路径穿越防护**。
 *
 * 口径：包内 `files/<目录>/<相对路径>` / `upload/<相对路径>` / `skills/<相对路径>` 一律
 * **递归**解到目标目录下；★ **✗ 不许 `..` 逃逸**（`../` 条目 = 非法 ⇒ 返回 null，调用方**如实拒绝/跳过**）。
 * 导出侧也走同一套（`relativeTo` 出来的相对路径天然合法），**两边互认**。
 */
object PathSafety {

    /**
     * 把 [relative] 解析到 [dir] 之下。
     * @return 合法 ⇒ canonical File；非法（空 / 逃逸 / 绝对路径越界）⇒ **null**
     */
    fun resolveInside(dir: File, relative: String): File? = runCatching {
        val rel = relative.replace('\\', '/').trim().trimStart('/')
        if (rel.isBlank()) return null
        val base = dir.canonicalFile
        val f = File(base, rel).canonicalFile
        val basePath = base.path.trimEnd(File.separatorChar) + File.separator
        if (f.path == base.path) return null          // 解析到目录本身 ⇒ 拒
        if (!f.path.startsWith(basePath)) return null // ★ 逃逸出 [dir] ⇒ 拒
        f
    }.getOrNull()

    /** 一行判据（给自检/日志）：合法 ⇒ "ok"；非法 ⇒ 原因 */
    fun check(dir: File, relative: String): String =
        if (resolveInside(dir, relative) != null) "ok" else "拒绝（路径穿越/非法）：$relative"
}
