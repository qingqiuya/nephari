package top.nephari.memory

import android.content.Context
import android.util.Log
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest

/**
 * 向量模型仓库 —— **按需下载 + md5 校验**（评审 `41` §四 的三个前提）
 *
 *   ① 「离线可用」说清是「**首次下载，之后离线可用**」
 *   ② 从**我们自己的下载站**拉（HF/国内不稳 ⇒ 拉不动等于功能不可用）
 *   ③ **校验大小 + md5**，坏了/被换过要能发现 —— 别拿坏模型去算向量（静默错）
 *
 * ★ 不塞进 APK（模型 23.8MB，APK 已经 70MB+）⇒ 走"导入器"同一套思路：随用随取的资源。
 */
object ModelStore {

    private const val TAG = "NephariModel"

    const val FILE_NAME = "bge-small-zh-v1.5-int8.onnx"
    const val MD5 = "2b35be9a5f35e158d9a29f8ad571c227"
    const val SIZE = 23810624L
    const val DIM = 512

    /** ★ 模型身份（写进每条记忆的向量旁，评审 43 §三）——换模型靠它识别旧向量 */
    const val MODEL_ID = "bge-small-zh-v1.5-int8"

    /**
     * ★★ 内置优先（评审 44/45 号）：**APK 里带一份模型** ⇒
     *   “装完就能用、不靠内外网下载” 。
     *   —— 44 号那个坑（下载站是内网地址、出门够不到，而首次使用恰在“刚装完”）就靠这条消掉。
     *   流程：内置 assets 拷到 files/models（ONNX Runtime 只吃文件路径，不能直接读 assets）。
     */
    fun ensureLocal(ctx: Context): Boolean {
        if (isReady(ctx)) return true
        return try {
            val dst = path(ctx)
            if (dst.isFile() && dst.length() == SIZE && !isReady(ctx)) dst.delete()   // 坏文件先清
            ctx.assets.open(FILE_NAME).use { ins ->
                FileOutputStream(dst).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) { val n = ins.read(buf); if (n <= 0) break; out.write(buf, 0, n) }
                    out.flush()
                }
            }
            md5Checked = false; md5Ok = false
            val ok = isReady(ctx)
            Log.i(TAG, if (ok) "已从内置展开模型 ✓ ${dst.length()} 字节" else "内置模型校验失败（md5 不符）")
            ok
        } catch (t: Throwable) {
            Log.e(TAG, "内置模型展开失败（可走下载）", t); false
        }
    }

    /** 下载源：家里的下载站（局域网）。★ 只在“换模型/升级”时用 —— 常规场景走近内置 */
    @Volatile var baseUrl: String = "http://192.0.2.10:8123/"

    private var md5Checked = false
    private var md5Ok = false

    fun dir(ctx: Context): File = File(ctx.filesDir, "models").apply { if (!exists()) mkdirs() }
    fun path(ctx: Context): File = File(dir(ctx), FILE_NAME)

    /** 模型在不在、对不对（md5 只算一次，之后走缓存） */
    fun isReady(ctx: Context): Boolean {
        val f = path(ctx)
        if (!f.isFile() || f.length() != SIZE) return false
        if (!md5Checked) { md5Ok = md5(f) == MD5; md5Checked = true }
        return md5Ok
    }

    /** 模型状态描述（给 UI / 诊断） */
    fun describe(ctx: Context): String {
        val f = path(ctx)
        return when {
            !f.isFile() -> "未下载（首次用需联网，之后离线可用）"
            f.length() != SIZE -> "文件不完整（${f.length()}/$SIZE）⇒ 需重下"
            !isReady(ctx) -> "md5 不符 ⇒ 文件被换过或下载坏了，需重下"
            else -> "就绪：${FILE_NAME}（%.1f MB，md5 ${MD5.take(8)}…）".format(f.length() / 1048576.0)
        }
    }

    /**
     * 下载并落盘（**先下到 .part，校验通过才改名** —— 半截文件不会冒充好模型）
     * @param onProgress (百分比, 已下, 总量)
     */
    fun download(ctx: Context, onProgress: (Int, Long, Long) -> Unit): String {
        val url = baseUrl.trimEnd('/') + "/" + FILE_NAME
        val tmp = File(dir(ctx), FILE_NAME + ".part")
        return try {
            Log.i(TAG, "开始下载模型: $url")
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 15000
                readTimeout = 60000
                instanceFollowRedirects = true
            }
            conn.connect()
            if (conn.responseCode != 200) return "下载失败：HTTP ${conn.responseCode}"
            val total = conn.contentLengthLong.takeIf { it > 0 } ?: SIZE
            conn.inputStream.use { ins ->
                FileOutputStream(tmp).use { out ->
                    val buf = ByteArray(64 * 1024)
                    var got = 0L
                    while (true) {
                        val n = ins.read(buf)
                        if (n <= 0) break
                        out.write(buf, 0, n)
                        got += n
                        onProgress(((got * 100) / total).toInt(), got, total)
                    }
                    out.flush()
                }
            }
            conn.disconnect()
            // ★ 校验：大小 + md5，两边都对才认
            val got = tmp.length()
            if (got != SIZE) { tmp.delete(); return "下载不完整（$got/$SIZE）⇒ 已丢弃" }
            val m = md5(tmp)
            if (m != MD5) { tmp.delete(); return "md5 不符（$m）⇒ 已丢弃，别用坏模型算向量" }
            val dst = path(ctx)
            dst.delete()
            if (!tmp.renameTo(dst)) { tmp.delete(); return "落盘失败（改名）" }
            md5Checked = true; md5Ok = true
            Log.i(TAG, "模型就绪 ✓ ${dst.length()} 字节 md5=$m")
            "ok"
        } catch (e: Exception) {
            runCatching { tmp.delete() }
            Log.e(TAG, "下载模型失败", e)
            "下载失败：${e.message}"
        }
    }

    private fun md5(f: File): String = try {
        val d = MessageDigest.getInstance("MD5")
        f.inputStream().use { ins ->
            val buf = ByteArray(64 * 1024)
            while (true) { val n = ins.read(buf); if (n <= 0) break; d.update(buf, 0, n) }
        }
        d.digest().joinToString("") { "%02x".format(it) }
    } catch (_: Exception) { "" }
}
