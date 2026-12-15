package top.nephari.priv

import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONObject
import top.nephari.Prefs
import top.nephari.backup.Webdav
import java.io.File

/**
 * ★★ beta 0.3.x：**WebDAV 出口自检**（2026-11-27）
 *
 * 为什么要有它：WebDAV 是网络件，界面点一遍才知道通不通 —— 但 adb 敲中文/长 URL 不稳。
 * 这里给一个「配好 + 走一遍 CRUD」的入口，**与界面共用同一个 [Webdav] 实现**（✗ 不另写一套）。
 *
 * 用法：
 *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_WEBDAV \
 *     --es do run --es url "http://127.0.0.1:8080/dav" --es user "" --es pass ""
 *   （do = config / test / run / list / cleanup）
 *
 * 结果写 files/last-webdav.json ＋ logcat NephosTest。
 */
object WebdavTest {

    private const val TAG = "NephosTest"
    private const val PROBE = "nephari-probe-beta030.zip"

    fun run(app: Context, intent: Intent): String {
        runCatching { Prefs.init(app) }
        val doWhat = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "run" }
        // 传了 url 就顺手落配置（空串也认：显式清空）
        intent.getStringExtra("url")?.let { Prefs.webdavUrl = it }
        intent.getStringExtra("user")?.let { Prefs.webdavUser = it }
        intent.getStringExtra("pass")?.let { Prefs.webdavPass = it }
        val cfg = Webdav.Cfg(Prefs.webdavUrl, Prefs.webdavUser, Prefs.webdavPass)

        // ★ 广播的 onReceive 在**主线程** —— 网络调用会直接 NetworkOnMainThreadException
        //   （第一版就撞上了）⇒ 有网的三种动作一律甩到后台线程，结果写 last-webdav.json。
        if (doWhat == "test" || doWhat == "list" || doWhat == "run" || doWhat == "backup" || doWhat == "preview") {
            Thread {
                runCatching { perform(app, cfg, doWhat) }
                    .onFailure { Log.e(TAG, "TEST_WEBDAV 后台异常", it) }
            }.start()
            return "已在后台跑（$doWhat）→ files/last-webdav.json / logcat $TAG"
        }
        return try {
            perform(app, cfg, doWhat)
        } catch (e: Exception) {
            Log.e(TAG, "TEST_WEBDAV 异常", e)
            write(app, JSONObject().apply { put("do", doWhat); put("error", e.toString()) })
            "WebDAV 自检异常：${e.message}"
        }
    }

    /** 真正干活（带网络的那几条在后台线程里跑） */
    private fun perform(app: Context, cfg: Webdav.Cfg, doWhat: String): String {
        return try {
            when (doWhat) {
                "config" -> {
                    val j = JSONObject().apply { put("do", "config"); put("line", Prefs.webdavLine()) }
                    write(app, j)
                    j.optString("line")
                }
                "test" -> {
                    val o = Webdav.test(cfg)
                    write(app, JSONObject().apply { put("do", "test"); put("ok", o.ok); put("code", o.code); put("msg", o.msg) })
                    (if (o.ok) "✓ " else "✗ ") + o.msg
                }
                "list" -> {
                    val (o, l) = Webdav.list(cfg)
                    write(app, JSONObject().apply {
                        put("do", "list"); put("ok", o.ok); put("code", o.code); put("msg", o.msg)
                        put("count", l.size)
                        put("names", org.json.JSONArray(l.map { "${it.name}(${it.size}B)" }))
                    })
                    (if (o.ok) "✓ " else "✗ ") + o.msg + "｜" + l.joinToString(", ") { "${it.name}:${it.size}" }
                }
                "run" -> runAll(app, cfg)
                // ★ 产品路径：本地出包 + 传副本（= 界面上「立即备份 + 传副本」按钮调的那一个函数）
                "backup" -> {
                    val pass = Prefs.backupAutoPass
                    if (Prefs.backupOptions().keys && pass.isBlank()) return "✗ 没设自动备份口令（含 key 的包必须有口令）"
                    val r = top.nephari.backup.BackupAuto.exportAndUpload(app, Prefs.backupOptions(), pass, "hook", forceUpload = true)
                    write(app, JSONObject().apply {
                        put("do", "backup"); put("ran", r.ran); put("file", r.file); put("bytes", r.bytes)
                        put("localOk", r.localOk); put("remote", r.remote); put("result", r.describe())
                    })
                    r.describe()
                }
                // ★ 从远端拿最新一份做「预览」（走跟界面同一个 preview，不真恢复）
                "preview" -> {
                    val (o, list) = Webdav.list(cfg)
                    if (!o.ok) return "✗ " + o.msg
                    val newest = list.filter { it.name.startsWith("nephari-") && it.name.endsWith(".zip") }.maxByOrNull { it.name }
                        ?: return "✗ 远端没有备份包"
                    val (go, bytes) = Webdav.download(cfg, newest.name)
                    if (bytes == null) return "✗ " + go.msg
                    val plan = top.nephari.backup.BackupManager.preview(app, bytes)
                    write(app, JSONObject().apply {
                        put("do", "preview"); put("file", newest.name); put("bytes", bytes.size)
                        put("plan", plan.describe())
                    })
                    "✓ ${newest.name}（${bytes.size}B）→ ${plan.describe()}"
                }
                "cleanup" -> {
                    Prefs.webdavUrl = ""; Prefs.webdavPass = ""
                    val (o, l) = Webdav.list(cfg)
                    var del = 0
                    if (o.ok) l.filter { it.name.startsWith("nephari-") }.forEach { if (Webdav.delete(cfg, it.name).ok) del++ }
                    write(app, JSONObject().apply { put("do", "cleanup"); put("deleted", del) })
                    "已清配置；远端 nephari-* 删 $del 份"
                }
                else -> "未知 do=$doWhat"
            }
        } catch (e: Exception) {
            Log.e(TAG, "TEST_WEBDAV 异常", e)
            write(app, JSONObject().apply { put("do", doWhat); put("error", e.toString()) })
            "WebDAV 自检异常：${e.message}"
        }
    }

    /** 全链路：测试连接 → 建目录 → 上传 → 列表见到 → 取回比对 → 轮转 → 删探针 */
    private fun runAll(app: Context, cfg: Webdav.Cfg): String {
        val j = JSONObject().apply { put("do", "run"); put("url", Prefs.webdavUrl) }
        val steps = ArrayList<String>()
        fun step(name: String, ok: Boolean, detail: String) {
            steps += (if (ok) "✓ " else "✗ ") + name + "：" + detail
            j.put(name, ok); j.put(name + "_detail", detail)
        }

        val t = Webdav.test(cfg)
        step("test", t.ok, t.msg)
        if (!t.ok) { j.put("result", steps.joinToString(" ｜ ")); write(app, j); return steps.joinToString(" ｜ ") }

        val payload = "nephari-webdav-probe-${System.currentTimeMillis()}".toByteArray()
        val up = Webdav.upload(cfg, PROBE, payload)
        step("upload", up.ok, up.msg)

        val (lo, list) = Webdav.list(cfg)
        val seen = list.any { it.name == PROBE && it.size == payload.size.toLong() }
        step("listed", lo.ok && seen, if (lo.ok) "命中=$seen 共 ${list.size} 项" else lo.msg)

        val (go, back) = Webdav.download(cfg, PROBE)
        step("download", go.ok && back != null && back.contentEquals(payload), if (back == null) go.msg else "长度=${back.size} 一致=${back.contentEquals(payload)}")

        // 轮转：给 3 个假名字 + 探针，keep=2 ⇒ 应只留名字最大的两个
        listOf("nephari-20260101-000000.zip", "nephari-20260102-000000.zip", "nephari-20260103-000000.zip").forEach {
            Webdav.upload(cfg, it, "x".toByteArray())
        }
        val (po, removed) = Webdav.prune(cfg, 2)
        val (lo2, list2) = Webdav.list(cfg)
        val ours = list2.filter { it.name.startsWith("nephari-") }.sortedByDescending { it.name }
        step("prune", po.ok && ours.size == 2, po.msg + "｜剩=" + ours.joinToString(",") { it.name } + "｜删=" + removed.joinToString(","))
        j.put("remaining", org.json.JSONArray(ours.map { it.name }))

        // 收尾：把我们造的垃圾删掉
        list2.filter { it.name.startsWith("nephari-") }.forEach { Webdav.delete(cfg, it.name) }
        val (lo3, list3) = Webdav.list(cfg)
        step("cleanup", lo3.ok && list3.none { it.name.startsWith("nephari-") }, "剩 ${list3.size} 项")

        val okAll = steps.all { it.startsWith("✓") }
        j.put("result", steps.joinToString(" ｜ "))
        write(app, j)
        Log.i(TAG, "TEST_WEBDAV run：${j.optString("result")}")
        return (if (okAll) "全过： " else "有问题： ") + steps.joinToString(" ｜ ")
    }

    private fun write(app: Context, j: JSONObject) {
        runCatching { File(app.filesDir, "last-webdav.json").writeText(j.toString(2)) }
    }
}
