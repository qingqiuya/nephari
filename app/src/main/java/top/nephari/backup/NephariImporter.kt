package top.nephari.backup

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.util.zip.ZipFile

/**
 * ★★ r292：**原生备份导入器** —— 把现有 [BackupManager] 的恢复路径包成 [BackupImporter]。
 *
 * 判型：zip 里有 `data.json`。
 * ★ 行为不变：preview/import **复用** `BackupManager.preview` / `BackupManager.restore`，✗ 不改原逻辑
 *   （UI 的「全量/合并」弹窗仍走它；注册表只用它的 [canHandle] 判型）。
 */
object NephariImporter : BackupImporter {

    override val id = "nephari"
    override val displayName = "Nephari 备份"

    override fun canHandle(entries: Set<String>) = "data.json" in entries

    override fun preflight(zip: File): String {
        if (!zip.isFile) return "选不到这个文件（读不了）"
        val has = runCatching { ZipFile(zip).use { it.getEntry("data.json") != null } }.getOrDefault(false)
        return if (has) "" else "这不是 Nephari 备份包：包里没有 data.json"
    }

    override fun preview(ctx: Context, zip: File): ImportPreview {
        val bytes = runCatching { zip.readBytes() }.getOrNull()
            ?: return ImportPreview(ok = false, reason = "读不了这个文件")
        val plan = BackupManager.preview(ctx, bytes)
        return ImportPreview(
            ok = plan.ok, reason = plan.error, describe = plan.describe(),
            needsPass = plan.needsPass,
            options = JSONObject().apply { plan.options.forEach { (k, v) -> put(k, v) } },
            counts = JSONObject().apply { plan.counts.forEach { (k, v) -> put(k, v) } },
        )
    }

    override fun `import`(ctx: Context, zip: File, mode: ImportMode, pass: String): ImportResult {
        val bytes = runCatching { zip.readBytes() }.getOrNull()
            ?: return ImportResult(ok = false, error = "读不了这个文件")
        // ★ 统一模式 → BackupManager 模式（OVERWRITE ＝ 全量覆盖；MERGE ＝ 合并追加）
        val bm = if (mode == ImportMode.OVERWRITE) BackupManager.Mode.FULL else BackupManager.Mode.MERGE
        val r = BackupManager.restore(ctx, bytes, bm, pass)
        return ImportResult(
            ok = r.ok, error = r.error, describe = r.applied, snapshot = r.snapshot, mode = r.mode,
            detail = JSONObject().apply { put("mode", r.mode); put("applied", r.applied) },
        )
    }
}
