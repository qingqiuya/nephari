package top.nephari.tavern.free

import java.io.File
import java.io.FileOutputStream

/**
 * ★★ 2026-12-05：桌面的落盘接口（**不依赖老引擎**）。
 *
 * 与旧酒馆存档同一套纪律：`appendLine` 必须补换行并 **fsync** 之后才算提交；
 * 读侧发现半行/坏行就整行丢弃（见 [FreeTableJson.decodeLog]）。
 */
interface LineJournal {
    fun readText(): String?
    fun appendLine(line: String)
    fun drop()
}

class FileLineJournal(private val file: File) : LineJournal {
    override fun readText(): String? =
        if (file.isFile) runCatching { file.readText() }.getOrNull() else null

    override fun appendLine(line: String) {
        file.parentFile?.mkdirs()
        FileOutputStream(file, true).use { out ->
            out.write((line + "\n").toByteArray(Charsets.UTF_8))
            out.flush()
            out.fd.sync()
        }
    }

    override fun drop() {
        runCatching { file.delete() }
    }
}
