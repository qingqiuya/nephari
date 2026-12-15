package top.nephari.data

import android.content.Context
import android.content.SharedPreferences
import org.json.JSONArray
import org.json.JSONObject

/**
 * ★★ r278（P1 · 压缩历史页）：**只读压缩台账**（加法式，✗ 不改既有 schema 语义）。
 *
 * 起因：会话/消息库里**没有**「历史上压缩过什么」的痕迹 —— `HistoryCompressor` 只有内存缓存
 *   （`cache/failUntil/lastModelFor`），进程一没就没了 ⇒ 「看到历史」无从查证。
 * ⇒ 加一张**自己的**只读台账（存 SharedPreferences，随 App 备份走；✗ 不碰会话/消息/worldbook 表）。
 *
 * 写入点：`HistoryCompressor` 真**压出摘要成功**那一刻（手动 / 自动都记）。
 * ✗ 只记**元数据**（时间 / 会话 / 轮数 / 摘要素略 / 模型 / 手动与否）；✗ 不存摘要全文（避免重复存一份大文本）。
 */
object CompressLedger {
    private const val FILE = "nephari_compress_ledger"
    private const val KEY = "entries"
    private const val MAX = 200

    private var sp: SharedPreferences? = null

    /** 冷启动调用一次即可（幂等）。✗ 没 init 时 [record]/[list] 安全退化（不崩）。 */
    fun init(ctx: Context) {
        if (sp == null) sp = ctx.applicationContext.getSharedPreferences(FILE, Context.MODE_PRIVATE)
    }

    data class Entry(
        val at: Long,
        val convId: Long,
        val turns: Int,
        val chars: Int,
        val model: String,
        val manual: Boolean,
    )

    fun record(convId: Long, turns: Int, chars: Int, model: String, manual: Boolean) {
        val p = sp ?: return
        runCatching {
            val arr = JSONArray(p.getString(KEY, "[]"))
            arr.put(
                JSONObject().apply {
                    put("at", System.currentTimeMillis())
                    put("conv", convId)
                    put("turns", turns)
                    put("chars", chars)
                    put("model", model)
                    put("manual", manual)
                },
            )
            // 只留最近 MAX 条
            val out = JSONArray()
            val start = (arr.length() - MAX).coerceAtLeast(0)
            for (i in start until arr.length()) out.put(arr.get(i))
            p.edit().putString(KEY, out.toString()).apply()
        }
    }

    /** 新的在前 */
    fun list(): List<Entry> {
        val p = sp ?: return emptyList()
        return runCatching {
            val arr = JSONArray(p.getString(KEY, "[]"))
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                Entry(
                    at = o.optLong("at"), convId = o.optLong("conv"),
                    turns = o.optInt("turns"), chars = o.optInt("chars"),
                    model = o.optString("model"), manual = o.optBoolean("manual"),
                )
            }.reversed()
        }.getOrDefault(emptyList())
    }
}
