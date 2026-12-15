package top.nephari.priv

import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject
import top.nephari.data.ConversationRepo
import top.nephari.data.NephariDb
import java.io.File

/**
 * ★★ beta 0.5.0（用量页改版）：**造/清假记账**，只为在真机上把统计页看出效果。
 *
 * 为什么需要：这台测试机是全新装的，压根没聊过天 ⇒ 用量页一片「还没有记账」，
 * 看不出 7/30/90 天切换、峰值日、最费会话这些到底对不对。这里直接往 `usage_log` 塞几天假数据
 * （连同两条标题带「用量自检」的会话，**只动这两条**，清理时按标题前缀删）。
 *
 * 用法：
 *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_USAGE --es do seed
 *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_USAGE --es do cleanup
 */
object UsageSeed {

    private const val TAG = "NephosTest"
    private const val PREFIX = "用量自检"

    fun run(app: Context, intent: Intent): String {
        runCatching { top.nephari.Prefs.init(app) }
        runCatching { ConversationRepo.init(app) }
        return try {
            when (intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "seed" }) {
                "seed" -> seed(app)
                "cleanup" -> cleanup(app)
                else -> "未知 do"
            }
        } catch (e: Exception) {
            Log.e(TAG, "TEST_USAGE 异常", e)
            write(app, JSONObject().apply { put("error", e.toString()) })
            "用量自检异常：${e.message}"
        }
    }

    private fun seed(app: Context): String {
        cleanup(app)
        val a = ConversationRepo.newConversation("$PREFIX·A（长会话）")
        val b = ConversationRepo.newConversation("$PREFIX·B（短会话）")
        val db = NephariDb(app).writableDatabase
        val dayMs = 86_400_000L
        val now = System.currentTimeMillis()
        val models = arrayOf("deepseek-v4-flash", "qwen3.6-flash", "deepseek-v4-pro")
        var rows = 0
        db.beginTransaction()
        try {
            for (d in 0 until 12) {
                val at = now - d * dayMs - 3_600_000L
                // 越近的日子越费（好让「峰值日」有戏）
                val calls = 2 + (12 - d) / 2
                for (i in 0 until calls) {
                    val conv = if (i % 3 == 0) b else a
                    val model = models[(d + i) % models.size]
                    val prompt = 900L + (d * 700L) + i * 120L
                    val cached = (prompt * 0.55).toLong()
                    val miss = prompt - cached
                    val completion = 180L + i * 40L
                    db.execSQL(
                        "INSERT INTO usage_log(conv_id,call_no,prompt,cached,miss,completion,model,created_at)" +
                            " VALUES(?,?,?,?,?,?,?,?)",
                        arrayOf<Any?>(conv, 1, prompt, cached, miss, completion, model, at + i * 1000L),
                    )
                    rows++
                }
            }
            db.setTransactionSuccessful()
        } finally { db.endTransaction() }
        val j = JSONObject().apply {
            put("do", "seed"); put("rows", rows); put("convA", a); put("convB", b)
            put("result", "插入 $rows 条假记账（12 天 / 3 个模型 / 2 个会话）")
        }
        write(app, j)
        Log.i(TAG, "TEST_USAGE seed → $rows 行")
        return j.optString("result")
    }

    private fun cleanup(app: Context): String {
        val hits = ConversationRepo.listAll().filter { it.title.startsWith(PREFIX) }
        val db = NephariDb(app).writableDatabase
        var rows = 0
        hits.forEach { c ->
            rows += runCatching {
                db.compileStatement("DELETE FROM usage_log WHERE conv_id = ?").use { st ->
                    st.bindLong(1, c.id); st.executeUpdateDelete()
                }
            }.getOrDefault(0)
            ConversationRepo.delete(c.id)
        }
        val j = JSONObject().apply {
            put("do", "cleanup"); put("convs", hits.size); put("rows", rows)
            put("result", "清掉 ${hits.size} 条会话 / $rows 条记账")
        }
        write(app, j)
        return j.optString("result")
    }

    private fun write(app: Context, j: JSONObject) {
        runCatching { File(app.filesDir, "last-usage.json").writeText(j.toString(2)) }
    }
}
