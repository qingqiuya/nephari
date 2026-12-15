package top.nephari.tavern.free

import android.content.Context
import java.io.File

/**
 * 纯桌面的落盘：`filesDir/table/config.json` + `table/log.jsonl`。
 *
 * 口径：
 *   · **配置**（桌名/设定/座位）单独存 —— 换一局不重填；
 *   · **日志**一行一句、append + fsync 后才算数（与酒馆存档同一套纪律：半行/坏行读侧整行丢弃）；
 *   · ✗ 不存"状态"（谁活着/谁赢）—— 那些在发言里。
 */
object FreeTableStore {
    private const val DIR = "table"
    private const val CONFIG = "config.json"
    private const val LOG = "log.jsonl"

    private fun configFile(ctx: Context) = File(ctx.filesDir, "$DIR/$CONFIG")
    private fun logFile(ctx: Context) = File(ctx.filesDir, "$DIR/$LOG")

    fun config(ctx: Context): TableConfig? {
        val f = configFile(ctx)
        if (!f.isFile) return null
        return FreeTableJson.decodeConfig(runCatching { f.readText() }.getOrNull())
    }

    fun saveConfig(ctx: Context, config: TableConfig) {
        val f = configFile(ctx)
        f.parentFile?.mkdirs()
        runCatching { f.writeText(FreeTableJson.encodeConfig(config)) }
    }

    fun logIo(ctx: Context): LineJournal = FileLineJournal(logFile(ctx))

    fun lines(ctx: Context): List<TableLine> =
        FreeTableJson.decodeLog(runCatching { logFile(ctx).readText() }.getOrNull())

    fun clearLog(ctx: Context) {
        runCatching { logFile(ctx).delete() }
    }
}
