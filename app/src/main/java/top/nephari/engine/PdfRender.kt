package top.nephari.engine

import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import java.io.File

/**
 * ★★ 2026-10-17（作者：「pdf 不能走实图？」→「软件内不能处理吗 抽字不行再识图」）：
 *   **PDF 渲染成图**（扫描版 PDF 的退路）。
 *
 * 用系统自带的 [PdfRenderer]（零依赖、离线、不联网），把指定页渲染成 PNG。
 * 上限（防 token 爆炸）：
 *   · 默认最多 [DEFAULT_MAX_PAGES] 页、宽 [DEFAULT_WIDTH] px（等比）
 *   · 一张图压缩后 >[MAX_BYTES] 就降质量/降宽重来一次，还不行就放弃这一页（如实返回）
 */
object PdfRender {

    const val DEFAULT_MAX_PAGES = 3
    const val DEFAULT_WIDTH = 1080
    private const val MAX_BYTES = 900 * 1024

    data class Rendered(val pages: List<ByteArray>, val note: String)

    /** PDF 一共几页（读不到 0） */
    fun pageCount(file: File): Int = runCatching {
        ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
            PdfRenderer(pfd).use { it.pageCount }
        }
    }.getOrDefault(0)

    /**
     * 渲染 PDF 的前 [maxPages] 页（或 [pages] 指定的页号，1 基）。
     * @return 每页 PNG 字节 + 一句如实说明（哪几页、被跳过的原因）
     */
    fun render(file: File, maxPages: Int = DEFAULT_MAX_PAGES, pages: List<Int>? = null, width: Int = DEFAULT_WIDTH): Rendered {
        val out = ArrayList<ByteArray>()
        val notes = ArrayList<String>()
        runCatching {
            ParcelFileDescriptor.open(file, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { r ->
                    val total = r.pageCount
                    val want = (pages ?: (1..minOf(maxPages, total)).toList())
                        .filter { it in 1..total }
                    if (want.isEmpty()) { notes.add("没有可渲染的页（共 $total 页）"); return@use }
                    want.forEach { no ->
                        runCatching {
                            r.openPage(no - 1).use { page ->
                                val w = width.coerceAtMost((page.width * 2).coerceAtLeast(320))
                                val h = (w.toFloat() * page.height / page.width).toInt().coerceAtLeast(1)
                                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                                bmp.eraseColor(Color.WHITE)
                                page.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                                var bytes = compress(bmp, 88)
                                if (bytes == null || bytes.size > MAX_BYTES) {
                                    bytes = compress(bmp, 60)
                                }
                                bmp.recycle()
                                if (bytes == null || bytes.size > MAX_BYTES) {
                                    notes.add("第 $no 页太大，跳过")
                                } else {
                                    out.add(bytes)
                                }
                            }
                        }.onFailure { notes.add("第 $no 页渲染失败：${it.javaClass.simpleName}") }
                    }
                    notes.add(0, "共 $total 页，渲染了 ${out.size} 页")
                }
            }
        }.onFailure { notes.add("PDF 打不开：${it.javaClass.simpleName} ${it.message}") }
        return Rendered(out, notes.joinToString("；"))
    }

    private fun compress(bmp: Bitmap, quality: Int): ByteArray? = runCatching {
        java.io.ByteArrayOutputStream().use { bos ->
            bmp.compress(Bitmap.CompressFormat.PNG, quality, bos)
            bos.toByteArray()
        }
    }.getOrNull()
}
