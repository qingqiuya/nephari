package top.nephari.priv

import android.app.Activity
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Bundle
import android.provider.MediaStore
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.CountDownLatch

/**
 * ★★ r190 · `local_camera` 的**透明壳 Activity**
 *
 * 为什么需要它：`ACTION_IMAGE_CAPTURE` 的结果只会回到**调用它的 Activity** 的 `onActivityResult`；
 * 而工具调用（TestReceiver / 引擎）没有 Activity ⇒ 用一个**看不见的壳**替它收结果，
 * 把结果写进静态字段，工具侧 `CountDownLatch.await()` 等它。
 *
 * 口径：★ **零权限** —— 不申请 CAMERA（声明了反而会让 ACTION_IMAGE_CAPTURE 也要求 CAMERA 权限）；
 *   ✗ **不做免界面拍照**（就是弹**系统相机**，拍照由用户完成）。
 * 产物：`files/captures/cap-<ts>.jpg`（App 私有目录；经 FileProvider 授权给相机 App 写入）。
 */
class CameraCaptureActivity : Activity() {

    companion object {
        private const val REQ = 0x1901

        /** 工具侧等待用（reset 时新建） */
        @Volatile var latch: CountDownLatch? = null

        /** 结果 JSON（{ok,path,bytes,w,h} 或 {ok:false,reason}） */
        @Volatile var resultJson: String? = null

        fun reset() {
            resultJson = null
            latch = CountDownLatch(1)
        }

        /** 交给等待方（幂等：latch 只数一次） */
        private fun postResult(json: String) {
            resultJson = json
            latch?.countDown()
        }
    }

    private var outFile: File? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val dir = File(filesDir, "captures").apply { mkdirs() }
        val f = File(dir, "cap-" + System.currentTimeMillis() + ".jpg")
        outFile = f
        val uri = runCatching {
            FileProvider.getUriForFile(this, "$packageName.fileprovider", f)
        }.getOrNull()
        if (uri == null) {
            bail(JSONObject().put("ok", false).put("reason", "FileProvider 没配好 / 拿不到 content URI").toString())
            return
        }

        val intent = Intent(MediaStore.ACTION_IMAGE_CAPTURE).apply {
            putExtra(MediaStore.EXTRA_OUTPUT, uri)
            addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION or Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        if (intent.resolveActivity(packageManager) == null) {
            bail(JSONObject().put("ok", false).put("reason", "本机没有能处理拍照的相机 App").toString())
            return
        }
        try {
            @Suppress("DEPRECATION")
            startActivityForResult(intent, REQ)
        } catch (t: Throwable) {
            bail(JSONObject().put("ok", false).put("reason", "拉起相机失败：" + t.message).toString())
        }
    }

    @Suppress("DEPRECATION")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        if (requestCode != REQ) {
            super.onActivityResult(requestCode, resultCode, data)
            return
        }
        val json = if (resultCode == RESULT_OK) {
            var file = outFile?.takeIf { it.exists() && it.length() > 0 }
            // 兜底：有些相机不认 EXTRA_OUTPUT，只回缩略图 bitmap 在 data 里
            if (file == null) {
                val bmp = runCatching { data?.extras?.get("data") as? Bitmap }.getOrNull()
                if (bmp != null && outFile != null) {
                    val g = File(outFile!!.parentFile, outFile!!.name)
                    runCatching { FileOutputStream(g).use { bmp.compress(Bitmap.CompressFormat.JPEG, 92, it) } }
                    file = g.takeIf { it.exists() && it.length() > 0 }
                }
            }
            if (file == null) {
                JSONObject().put("ok", false).put("reason", "相机返回 OK 但没拿到图（EXTRA_OUTPUT 未落盘）").toString()
            } else {
                val b = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                runCatching { BitmapFactory.decodeFile(file.absolutePath, b) }
                JSONObject()
                    .put("ok", true)
                    .put("path", file.absolutePath)
                    .put("bytes", file.length())
                    .put("w", b.outWidth)
                    .put("h", b.outHeight)
                    .toString()
            }
        } else {
            JSONObject().put("ok", false).put("reason", "用户在相机界面取消 / 没拍（resultCode=$resultCode）").toString()
        }
        postResult(json)
        super.onActivityResult(requestCode, resultCode, data)
        closeSelf()
    }

    override fun onDestroy() {
        // 走到这里说明壳要没了：给等待方一个**如实的失败**（别让它一直等）
        if (resultJson == null) {
            postResult(
                JSONObject().put("ok", false)
                    .put("reason", "相机壳被提前关掉（没拿到结果）").toString(),
            )
        }
        super.onDestroy()
    }

    /** 报个如实失败并把壳关掉 */
    private fun bail(json: String) {
        postResult(json)
        closeSelf()
    }

    private fun closeSelf() {
        runCatching { if (!isFinishing) finish() }
    }
}
