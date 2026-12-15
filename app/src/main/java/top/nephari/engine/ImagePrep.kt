package top.nephari.engine

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * ★ G3 默认值②：**图片进上下文前统一处理**（评审 `56` §四②）
 *
 * 为什么是"默认值级"的事：手机原图 `4000×3000` ⇒ base64 进上下文**几 MB / 几千 token**
 *   ⇒ ★ **一张大图就能把上下文吃掉一大块**（`162` 里我们自己定过这条）。
 * ⇒ **定死：最长边 ≤ [MAX_EDGE] · JPEG 质量 [JPEG_Q]**（对齐主流视觉模型的甜点区）。
 *
 * ★ G3 默认值①：**图存哪 = 附件目录**（`filesDir/att/conv<id>/<ts>.jpg`）
 *   —— **不落 DB**：图片是二进制大件，塞进 SQLite 又要动 schema（纪律九：迁移被吞过一次）。
 *   ⚠️ 因此**重开 App 后历史里只有文字**（图还在附件目录，用户可自己看）。
 */
object ImagePrep {

    /** 最长边上限（超出按比例缩） */
    const val MAX_EDGE = 1568

    /** JPEG 质量 */
    const val JPEG_Q = 85

    /** 附件目录（每个会话一个子目录） */
    fun attachDir(ctx: Context, convId: Long): File =
        File(ctx.filesDir, "att/conv$convId").apply { if (!exists()) mkdirs() }

    /** 处理：读文件 → 按比例缩到 [MAX_EDGE] 内 → JPEG [JPEG_Q] → base64（**不带** `data:` 前缀） */
    fun prep(path: String): String? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        // 两步缩：先 inSampleSize 粗缩（省内存），再精确缩到 MAX_EDGE 内
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= MAX_EDGE || bounds.outHeight / (sample * 2) >= MAX_EDGE) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val raw = BitmapFactory.decodeFile(path, opts) ?: return null

        val longest = maxOf(raw.width, raw.height)
        val scaled = if (longest > MAX_EDGE) {
            val k = MAX_EDGE.toFloat() / longest
            Bitmap.createScaledBitmap(raw, (raw.width * k).toInt(), (raw.height * k).toInt(), true)
        } else raw

        val bos = ByteArrayOutputStream()
        scaled.compress(Bitmap.CompressFormat.JPEG, JPEG_Q, bos)
        if (scaled !== raw) scaled.recycle()
        raw.recycle()
        return Base64.encodeToString(bos.toByteArray(), Base64.NO_WRAP)
    }

    /** 自检用：`原图 WxH/字节 → 处理后 WxH/字节/base64 长度`（判据：最长边 ≤ 1568） */
    fun report(path: String): String {
        val before = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, before)
        val beforeBytes = File(path).length()
        val b64 = prep(path) ?: return "读不了：$path（不是图片？）"
        val after = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val tmp = File.createTempFile("imgprep", ".jpg")
        tmp.writeBytes(Base64.decode(b64, Base64.NO_WRAP))
        BitmapFactory.decodeFile(tmp.absolutePath, after)
        val afterBytes = tmp.length()
        tmp.delete()
        return "原图 ${before.outWidth}x${before.outHeight} · ${beforeBytes / 1024}KB" +
            " ⇒ 处理后 ${after.outWidth}x${after.outHeight} · ${afterBytes / 1024}KB" +
            " · base64 ${b64.length} 字符（最长边上限 $MAX_EDGE）"
    }
}
