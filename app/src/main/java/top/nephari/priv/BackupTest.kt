package top.nephari.priv

import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.Prefs
import top.nephari.backup.BackupManager
import top.nephari.backup.TavernCard
import top.nephari.data.ConversationRepo
import top.nephari.data.PersonaStore
import top.nephari.memory.MemoryStore
import top.nephari.security.BackupCrypto
import top.nephari.security.SecretStore
import java.io.File
import java.security.MessageDigest

/**
 * ★★ r204（乙-13）：App 备份/还原 ＋ 酒馆卡兼容 —— 真机自检钩子
 *
 * 用法（adb；★ 广播自进 App 域）：
 *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_BACKUP --es do status
 *   ... --es do export  [--es pass P] [--es tag T] [--es opts settings,personas,memories,conversations,keys]
 *   ... --es do list                                   # 快照列表
 *   ... --es do preview --es file <zip名>
 *   ... --es do restore --es file <zip名> --es mode full|merge [--es pass P]
 *   ... --es do card --el persona N --es fmt png|json
 *   ... --es do importcard --es file <卡文件>
 *   ... --es do rotate --el keep N
 *   ... --es do run                                    # 跑完整判据场景（写 files/last-backup.json）
 *   ... --es do cleanup                                # 清测试数据（★ 无残留）
 *
 * ★ 纪律：**不套 ok() 造假绿** —— 每条都是真算出来的布尔值 + 原文证据。
 * ★ 纪律：**绝不许真响** —— 本棒不碰闹钟/计时器，全程无残留闹钟。
 * ★ 纪律：✗ 不打印 key（连长度都不给）；包里 `enc=true` 由外部 grep 佐证。
 */
object BackupTest {

    private const val TAG = "NephosTest"
    private const val TEST_TAG = "r204backup"

    fun run(app: Context, intent: Intent): String {
        runCatching { Prefs.init(app) }
        runCatching { MemoryStore.init(app) }
        runCatching { ConversationRepo.init(app) }
        val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
        return try {
            when (what) {
                "run" -> { bg(app); "判据场景已启后台（结果写 last-backup.json / logcat $TAG）" }
                "cleanup" -> { val s = cleanup(app); write(app, JSONObject().apply { put("do", "cleanup"); put("result", s) }); s }
                "status", "dump" -> { val j = status(app); write(app, j); "已写 last-backup.json" }
                // ★★ 乙-16（r207）：外部包导入（重活 ⇒ **必须后台线程**，否则主线程 20s+ ⇒ 广播 ANR 被杀）
                "rikka" -> { bgRikka(app, intent, false); "RikkaHub 导入已启后台（结果写 files/last-rikka.json）" }
                // ★★ 乙-17（r208）：导出外部备份包（反方向 · ★★ 明文护栏）
                "rikkaexport" -> { bgExport(app, intent); "导出同构包已启后台（结果写 files/last-rikkaexport.json）" }
                "rikkaexportrun" -> { bgExportRun(app, intent); "自回环场景已启后台（结果写 files/last-rikkaexport.json）" }
                "rikkaexportcleanup" -> {
                    val s = top.nephari.backup.RikkaExport.cleanup(app)
                    writeExp(app, JSONObject().apply { put("do", "rikkaexportcleanup"); put("result", s) }); s
                }
                // ★ 一次清干净：导入账本 ＋ 导出的包 ＋ 种子（测试收尾用）
                "rikkaexportreset" -> { bgReset(app); "已清（导入＋包＋种子）" }
                "rikkaanalyze" -> { bgRikka(app, intent, true); "RikkaHub 分析已启后台（结果写 files/last-rikka.json）" }
                // ★★ r285：预检（非外部包应如实拒绝）＋ 只生成中间格式（不落库）
                "rikkapreflight" -> { val j = doRikkaPreflight(app, intent); write(app, j); j.optString("result") }
                "rikkaintermediate" -> { bgIntermediate(app, intent); "中间格式已启后台（结果写 files/last-rikka.json）" }
                // ★★ r292：导入器注册表（可插拔）一览
                "importers" -> { val j = doImporters(app, intent); write(app, j); j.optString("result") }
                // ★★ r292：并发/连点（Mutex 生效 ⇒ 第二发如实拒绝，✗ 不崩）
                "concurrent" -> { bgConcurrent(app, intent); "并发场景已启后台（结果写 files/last-concurrent.json）" }
                // ★★ r292：PathSafety 恶意路径判据（resolveInside）
                "pathcheck" -> { val j = doPathCheck(app); write(app, j); j.optString("result") }
                // ★★ 乙-18（r209）：**合并/追加（MERGE）模式**真机场景（结果写 files/last-merge.json）
                "mergerun" -> { bgMerge(app); "合并场景已启后台（结果写 files/last-merge.json）" }
                "mergecleanup" -> { val s = cleanupMerge(app); writeMerge(app, JSONObject().apply { put("do", "mergecleanup"); put("result", s) }); s }
                // ★★ 乙-18（r209）：预置/清空自动备份口令（**本机自用口令**，供 SAF/密钥单列验收）
                "setpass" -> {
                    val p = intent.getStringExtra("pass").orEmpty()
                    Prefs.backupAutoPass = p
                    "自动备份口令=" + (if (Prefs.backupAutoPass.isBlank()) "未设" else "已设")
                }
                // ★★ 乙-18（r209）：保险柜密钥一览（★ 业务 key / 本机自用口令 **单列**；只给名，✗ 不给值）
                "secrets" -> { val j = secretsJson(app); write(app, j); j.optString("result") }
                // ★★ r294：**全局崩溃落盘自检** —— 故意在后台线程抛未捕获异常；
                //   预期：进程被杀 ＋ 落盘 files/crash-<ts>.txt（验 NephariApp 的 handler）
                "crashtest" -> { crashSelfTest(); "已抛未捕获异常（应写 files/crash-*.txt 后进程退出）" }
                else -> { val j = granular(app, intent, what); write(app, j); j.optString("result", "ok") }
            }
        } catch (e: Exception) {
            Log.e(TAG, "TEST_BACKUP 异常", e)
            write(app, JSONObject().apply { put("do", what); put("error", e.toString()) })
            "备份自检异常：${e.message}"
        }
    }

    /** ★★ r292：导入器注册表一览（id/displayName）＋ 对给定包的判型结果 */
    private fun doImporters(app: Context, i: Intent): JSONObject {
        val reg = top.nephari.backup.ImporterRegistry
        val arr = JSONArray()
        reg.all.forEach { imp ->
            arr.put(JSONObject().apply { put("id", imp.id); put("displayName", imp.displayName) })
        }
        val f = rikkaFile(app, i) ?: loadZipAny(app, i)
        val detected = f?.let { reg.find(it)?.id ?: "（认不出）" } ?: "（未给包）"
        return JSONObject().apply {
            put("do", "importers")
            put("count", reg.all.size); put("importers", arr)
            put("file", f?.absolutePath ?: "")
            put("detected", detected)
            put("result", "注册表 ${reg.all.size} 个：${reg.describe()} ｜ 本包判为：$detected")
        }
    }

    /** ★★ r292：并发/连点 —— 两个线程同时 import 同一个包（结果写 files/last-concurrent.json） */
    private fun bgConcurrent(app: Context, i: Intent) {
        Thread {
            val j = JSONObject()
            try {
                val f = rikkaFile(app, i)
                if (f == null) { writeConcurrent(app, JSONObject().apply { put("do", "concurrent"); put("ok", false); put("result", "找不到包（--es file <路径>）") }); return@Thread }
                val results = java.util.Collections.synchronizedList(ArrayList<JSONObject>())
                val t1 = Thread {
                    runCatching {
                        val r = top.nephari.backup.RikkaImporter.`import`(app, f, top.nephari.backup.ImportMode.MERGE, "")
                        results.add(JSONObject().apply { put("thread", 1); put("ok", r.ok); put("error", r.error); put("describe", r.describe) })
                    }.onFailure { results.add(JSONObject().apply { put("thread", 1); put("ok", false); put("crash", it.toString()) }) }
                }
                val t2 = Thread {
                    runCatching {
                        val r = top.nephari.backup.RikkaImporter.`import`(app, f, top.nephari.backup.ImportMode.MERGE, "")
                        results.add(JSONObject().apply { put("thread", 2); put("ok", r.ok); put("error", r.error); put("describe", r.describe) })
                    }.onFailure { results.add(JSONObject().apply { put("thread", 2); put("ok", false); put("crash", it.toString()) }) }
                }
                t1.start(); t2.start(); t1.join(); t2.join()
                val r2 = JSONArray(); results.forEach { r2.put(it) }
                val crashed = results.any { it.has("crash") }
                val busyCount = results.count { !it.optBoolean("ok") && it.optString("error").contains("已有一次") }
                val okCount = results.count { it.optBoolean("ok") }
                j.put("do", "concurrent"); j.put("results", r2)
                j.put("crash", crashed); j.put("okCount", okCount); j.put("busyCount", busyCount)
                j.put("mutexWorked", !crashed && (busyCount >= 1 || okCount == 2))
                j.put("result", "并发两发：ok=$okCount ｜ 如实拒绝(busy)=$busyCount ｜ 崩溃=$crashed")
            } catch (t: Throwable) {
                j.put("do", "concurrent"); j.put("ok", false); j.put("error", t.toString())
            }
            writeConcurrent(app, j)
        }.start()
    }

    /** ★★ r292：PathSafety 恶意路径判据（真算布尔：合法 vs 含 `..`） */
    private fun doPathCheck(app: Context): JSONObject {
        val base = File(app.filesDir, "pathcheck-base").apply { mkdirs() }
        val cases = listOf(
            "upload/ok.png" to true,
            "upload/sub/ok2.png" to true,
            "../../evil.txt" to false,
            "upload/../../evil.txt" to false,
            "a/../../b/evil" to false,
            "/abs/evil" to true,   // trimStart('/') ⇒ 相对化后落在 base 内 ⇒ 合法（⚠️ 也是安全的）
            ".." to false,
        )
        val arr = JSONArray()
        var allOk = true
        for ((rel, expectOk) in cases) {
            val got = top.nephari.backup.PathSafety.resolveInside(base, rel)
            val gotOk = got != null
            val pass = gotOk == expectOk
            if (!pass) allOk = false
            arr.put(JSONObject().apply {
                put("rel", rel); put("expectInside", expectOk); put("resolved", got?.absolutePath ?: "null")
                put("insideBase", gotOk); put("pass", pass)
            })
        }
        return JSONObject().apply {
            put("do", "pathcheck"); put("base", base.absolutePath); put("cases", arr); put("allPass", allOk)
            put("result", "PathSafety 判据 ${cases.size} 条 ⇒ allPass=$allOk")
        }
    }

    private fun writeConcurrent(app: Context, j: JSONObject) {
        runCatching { File(app.filesDir, "last-concurrent.json").writeText(j.toString(2)) }
    }

    private fun loadZipAny(app: Context, i: Intent): File? {
        val p = i.getStringExtra("file")?.trim().orEmpty()
        if (p.isBlank()) return null
        val f = File(if (p.startsWith("/")) p else File(app.filesDir, p).absolutePath)
        return f.takeIf { it.isFile }
    }

    // ---------------- 单步 ----------------

    private fun granular(app: Context, i: Intent, what: String): JSONObject = when (what) {
        "export" -> doExport(app, i)
        "list" -> JSONObject().apply {
            put("do", "list"); put("dir", BackupManager.localDir(app).absolutePath)
            put("snapshots", snapshotsJson(app))
            put("result", "快照 ${BackupManager.listSnapshots(app).size} 份")
        }
        "preview" -> doPreview(app, i)
        "restore" -> doRestore(app, i)
        "card" -> doCard(app, i)
        "importcard" -> doImportCard(app, i)
        // ★★ 乙-16（r207）：外部备份包读入
        "rikka" -> doRikka(app, i)
        "rikkaanalyze" -> doRikkaAnalyze(app, i)
        "rikkacleanup" -> {
            val s = top.nephari.backup.RikkaImporter.cleanup(app)
            JSONObject().apply { put("do", "rikkacleanup"); put("result", s) }
        }
        "rotate" -> {
            val n = BackupManager.rotate(app, i.getLongExtra("keep", Prefs.backupKeep.toLong()).toInt())
            JSONObject().apply { put("do", "rotate"); put("removed", n); put("result", "轮转滚掉 $n 份") }
        }
        else -> status(app)
    }

    private fun doExport(app: Context, i: Intent): JSONObject {
        val opts = optsOf(i)
        val pass = i.getStringExtra("pass") ?: Prefs.backupAutoPass
        val tag = i.getStringExtra("tag")?.trim().orEmpty().ifBlank { "backup" }
        val r = BackupManager.exportNative(app, opts, pass, tag)
        return JSONObject().apply {
            put("do", "export"); put("ok", r.ok); put("file", r.file); put("bytes", r.bytes)
            put("manifest", r.manifest); put("error", r.error)
            if (r.ok) {
                val f = File(BackupManager.localDir(app), r.file)
                put("path", f.absolutePath)
                put("md5", md5(f))
            }
            put("result", if (r.ok) "出包 ${r.file}（${r.bytes}B）" else "失败：${r.error}")
        }
    }

    private fun doPreview(app: Context, i: Intent): JSONObject {
        val bytes = load(app, i) ?: return JSONObject().apply { put("do", "preview"); put("ok", false); put("result", "找不到包") }
        val p = BackupManager.preview(app, bytes)
        return JSONObject().apply {
            put("do", "preview"); put("ok", p.ok); put("schema", p.schema); put("app", p.app)
            put("needsPass", p.needsPass)
            put("options", JSONObject().apply { p.options.forEach { (k, v) -> put(k, v) } })
            put("counts", JSONObject().apply { p.counts.forEach { (k, v) -> put(k, v) } })
            put("error", p.error)
            put("describe", p.describe())
            put("result", if (p.ok) "包可读（schema=${p.schema}，需口令=${p.needsPass}）" else "读不了：${p.error}")
        }
    }

    private fun doRestore(app: Context, i: Intent): JSONObject {
        val bytes = load(app, i) ?: return JSONObject().apply { put("do", "restore"); put("ok", false); put("result", "找不到包") }
        val mode = if ((i.getStringExtra("mode") ?: "full").lowercase() == "merge") BackupManager.Mode.MERGE else BackupManager.Mode.FULL
        val pass = i.getStringExtra("pass") ?: ""
        val r = BackupManager.restore(app, bytes, mode, pass)
        return JSONObject().apply {
            put("do", "restore"); put("ok", r.ok); put("mode", r.mode); put("applied", r.applied)
            put("snapshot", r.snapshot); put("error", r.error)
            put("after", status(app).also { it.remove("do") })
            put("result", if (r.ok) r.applied else "失败：${r.error}")
        }
    }

    private fun doCard(app: Context, i: Intent): JSONObject {
        val pid = i.getLongExtra("persona", PersonaStore.activeId())
        val asPng = (i.getStringExtra("fmt") ?: "png").lowercase() != "json"
        val r = BackupManager.exportCard(app, pid, asPng)
        return JSONObject().apply {
            put("do", "card"); put("ok", r.ok); put("file", r.file); put("bytes", r.bytes)
            put("selfCheck", r.selfCheck); put("error", r.error)
            if (r.ok) put("path", File(BackupManager.localDir(app), r.file).absolutePath)
            put("result", if (r.ok) "卡 ${r.file}（${r.selfCheck}）" else "失败：${r.error}")
        }
    }

    private fun doImportCard(app: Context, i: Intent): JSONObject {
        val bytes = load(app, i) ?: return JSONObject().apply { put("do", "importcard"); put("ok", false); put("result", "找不到卡") }
        val before = PersonaStore.list().size
        val r = BackupManager.importCard(app, bytes, i.getStringExtra("file") ?: "card")
        return JSONObject().apply {
            put("do", "importcard"); put("ok", r.ok); put("selfCheck", r.selfCheck); put("error", r.error)
            put("personasBefore", before); put("personasAfter", PersonaStore.list().size)
            put("result", if (r.ok) r.selfCheck else "失败：${r.error}")
        }
    }

    // ---------------- ★★ 乙-17（r208）：导出同构包 ＋ 自回环场景 ----------------

    private fun writeExp(app: Context, j: JSONObject) {
        runCatching { File(app.filesDir, "last-rikkaexport.json").writeText(j.toString(2)) }
    }

    private fun writeMerge(app: Context, j: JSONObject) {
        runCatching { File(app.filesDir, "last-merge.json").writeText(j.toString(2)) }
    }

    // ==================== ★★ 乙-18（r209）：合并/追加（MERGE）真机场景 ====================

    /**
     * 判据：① 只追加、不覆盖（原有条目仍在）② id 重映射对（人格/记忆/共享关系指向新 id）③ 重复 merge 不炸（如实报策略）
     *
     * 单机自含做法：
     *  1) 造源：P1「合并新A」＋ P2「合并新B」＋ 一条 P1 私有记忆 ＋ 一条 P1→P2 共享记忆；出包
     *  2) 删源（P1/P2 及其记忆）⇒ 目标机上「包里有、机上没有」
     *  3) 造目标**既有数据**（P0「合并既有」＋ 一条归属它的记忆）＋ 填充人格（推 id，让重映射**看得出新旧不同**）
     *  4) merge ⇒ 逐项核：既有还在 ✓ ＋ 新人/新记忆到 ✓ ＋ 共享关系指向**新 id** ✓
     *  5) 再 merge 一次 ⇒ **新增 0、不炸**（如实报策略）✓
     */
    private fun bgMerge(app: Context) {
        Thread {
            val j = JSONObject()
            val pass = "qy-merge-209"
            try {
                Prefs.init(app)
                MemoryStore.init(app)
                ConversationRepo.init(app)
                PersonaStore.init(app)
                top.nephari.security.SecretStore.init(app)
                cleanupMerge(app)   // 先清干净（幂等，避开上次失败留下的孤儿）

                // 1) 造源
                val p1 = PersonaStore.byName("合并新A")?.id ?: PersonaStore.create("合并新A", "你是合并新A。")
                val p2 = PersonaStore.byName("合并新B")?.id ?: PersonaStore.create("合并新B", "你是合并新B。")
                val mPriv = MemoryStore.write("r209 合并私有：属合并新A", source = "user", owner = p1, scope = "private").second
                val mSharePair = MemoryStore.write("r209 合并共享：合并新A→合并新B", source = "user", owner = p1, scope = "share:$p2")
                val mShareId = mSharePair.second
                j.put("src", "P1=#$p1 ｜ P2=#$p2 ｜ 私有记忆=#$mPriv ｜ 共享记忆=#$mShareId(share:$p2)")
                j.put("src_p1", p1); j.put("src_p2", p2)

                // 2) 出包（personas+memories+settings+keys；会话关，减体积）
                val opts = BackupManager.Options(settings = true, personas = true, memories = true, conversations = false, workspaceFiles = false, keys = true)
                val e = BackupManager.exportNative(app, opts, pass, "merge-src")
                j.put("export_ok", e.ok); j.put("export_file", e.file); j.put("export_bytes", e.bytes); j.put("export_error", e.error)
                if (!e.ok) { writeMerge(app, j); return@Thread }
                j.put("export_manifest", e.manifest)

                // 3) 删源（人格 + 其记忆）⇒ 包里有、机上没有
                MemoryStore.listAll(5000, true).filter { it.content.contains("r209 合并") }.forEach { MemoryStore.delete(it.id) }
                listOf(p1, p2).forEach { runCatching { PersonaStore.delete(it) } }
                j.put("src_deleted_personas", PersonaStore.list().count())

                // 4) 造目标**既有**数据 ＋ 填充人格（把 id 推高，使重映射可辨）
                val p0 = PersonaStore.byName("合并既有")?.id ?: PersonaStore.create("合并既有", "你是既有数据。")
                val m0 = MemoryStore.write("r209 既有记忆：merge 后必须还在", source = "user", owner = p0, scope = "private").second
                repeat(3) { i -> if (PersonaStore.byName("合并填充$i") == null) PersonaStore.create("合并填充$i", "填充") }
                j.put("baseline_p0", p0); j.put("baseline_m0", m0)

                val personasBefore = PersonaStore.list().map { it.name }
                val memsBefore = MemoryStore.listAll(5000, true).map { it.content }
                val memCountBefore = memsBefore.size
                j.put("before_personas", JSONArray(personasBefore))
                j.put("before_mem_count", memCountBefore)

                // 5) ★ merge
                val bytes = File(BackupManager.localDir(app), e.file).readBytes()
                val r1 = BackupManager.restore(app, bytes, BackupManager.Mode.MERGE, pass)
                j.put("merge1_ok", r1.ok); j.put("merge1_applied", r1.applied); j.put("merge1_error", r1.error)
                j.put("merge1_snapshot", r1.snapshot)   // merge 不应存快照（只有全量才存）

                val personasAfter = PersonaStore.list().map { it.name }
                val afterP1 = PersonaStore.byName("合并新A")?.id ?: -1L
                val afterP2 = PersonaStore.byName("合并新B")?.id ?: -1L
                j.put("after_personas", JSONArray(personasAfter))

                // ① 原有条目仍在 ＋ 新条目已到
                val c1Personas = personasBefore.all { personasAfter.contains(it) }
                val memsAfter = MemoryStore.listAll(5000, true).map { it.content }
                val c1Mems = memsBefore.all { memsAfter.contains(it) }
                j.put("c1_orig_personas_alive", c1Personas)
                j.put("c1_orig_memories_alive", c1Mems)
                j.put("c1_new_personas_arrived", personasAfter.contains("合并新A") && personasAfter.contains("合并新B"))
                j.put("c1_mem_added", memsAfter.size - memCountBefore)
                j.put("c1_baseline_p0_alive", PersonaStore.byId(p0) != null)
                j.put("c1_baseline_m0_alive", MemoryStore.listAll(5000, true).any { it.content.contains("r209 既有记忆") })

                // ② id 重映射：新 id ¹ 旧 id；记忆 owner/共享关系指向**新** id
                j.put("c2_new_p1", afterP1); j.put("c2_new_p2", afterP2)
                j.put("c2_ids_shifted", afterP1 != p1 && afterP2 != p2)
                val mPrivAfter = MemoryStore.listAll(5000, true).firstOrNull { it.content.contains("r209 合并私有") }
                val mShareAfter = MemoryStore.listAll(5000, true).firstOrNull { it.content.contains("r209 合并共享") }
                j.put("c2_mpriv_owner", mPrivAfter?.owner ?: -1L)
                j.put("c2_mpriv_owner_is_new_p1", mPrivAfter?.owner == afterP1)
                j.put("c2_mshare_owner", mShareAfter?.owner ?: -1L)
                j.put("c2_mshare_scope", mShareAfter?.scope ?: "")
                j.put("c2_mshare_points_new_p2", mShareAfter?.scope == "share:$afterP2")
                j.put("c2_mshare_not_old", mShareAfter?.scope != "share:$p2")
                j.put("c2_mshare_target_alive", afterP2 > 0 && PersonaStore.byId(afterP2) != null)
                j.put("c2_no_orphan_owner", (mPrivAfter?.owner ?: 0L) > 0 && (mShareAfter?.owner ?: 0L) > 0)

                // ③ 重复 merge ⇒ 不炸＋新增 0（如实报策略）
                val cntBeforeSecond = PersonaStore.list().size
                val r2 = BackupManager.restore(app, bytes, BackupManager.Mode.MERGE, pass)
                j.put("merge2_ok", r2.ok); j.put("merge2_applied", r2.applied); j.put("merge2_error", r2.error)
                j.put("merge2_personas_same", PersonaStore.list().size == cntBeforeSecond)
                j.put("merge2_mem_same", MemoryStore.listAll(5000, true).size == memsAfter.size)

                j.put("result", "合并场景完成")
            } catch (t: Throwable) {
                Log.e(TAG, "合并场景异常", t)
                j.put("error", t.toString())
            }
            writeMerge(app, j)
            Log.i(TAG, "合并场景结束：" + j.optString("result") + " err=" + j.optString("error"))
        }.start()
    }

    private fun cleanupMerge(app: Context): String {
        var n = 0
        MemoryStore.listAll(5000, true).filter { it.content.contains("r209 ") }.forEach { if (MemoryStore.delete(it.id)) n++ }
        PersonaStore.list().filter { it.name.startsWith("合并") }.forEach { if (PersonaStore.delete(it.id)) n++ }
        top.nephari.data.WorkspaceStore.list().filter { it.name.startsWith("合并") }.forEach { if (top.nephari.data.WorkspaceStore.delete(it.id)) n++ }
        BackupManager.localDir(app).listFiles { f -> f.isFile && f.name.startsWith("nephari-merge-src") }?.forEach { if (it.delete()) n++ }
        return "已清合并测试 $n 项"
    }

    /** ★ 保险柜一览：业务 key / 本机自用口令 **单列**（只给名，✗ 不给值） */
    private fun secretsJson(app: Context): JSONObject {
        top.nephari.security.SecretStore.init(app)
        val biz = top.nephari.security.SecretStore.businessNames()
        val res = top.nephari.security.SecretStore.reservedNames()
        return JSONObject().apply {
            put("do", "secrets")
            put("total", top.nephari.security.SecretStore.names().size)
            put("business_count", biz.size); put("business_names", JSONArray(biz))
            put("reserved_count", res.size); put("reserved_names", JSONArray(res))
            put("autoPassSet", Prefs.backupAutoPass.isNotBlank())
            put("vaultLine", Prefs.vaultLine())
            put("result", "白保柜：业务 key ${biz.size} 把 ｜ 本机自用口令 ${res.size} 条（${res.joinToString(",")}）")
        }
    }

    /** ★ 一次清干净（导入账本 ＋ 导出的包 ＋ 种子）；测试收尾用 */
    private fun bgReset(app: Context) {
        Thread {
            Prefs.init(app)
            runCatching { top.nephari.data.ConversationRepo.init(app) }
            runCatching { top.nephari.data.PersonaStore.init(app) }
            runCatching { top.nephari.memory.MemoryStore.init(app) }
            runCatching { top.nephari.data.ModelStore.ensureInit(app) }
            val j = JSONObject().apply { put("do", "rikkaexportreset") }
            runCatching { j.put("import", top.nephari.backup.RikkaImporter.cleanup(app)) }
            runCatching { j.put("export", top.nephari.backup.RikkaExport.cleanup(app)) }
            runCatching { j.put("seed", cleanupExportSeed(app)) }
            runCatching { j.put("after", snapshotCounts(app)) }
            writeExp(app, j)
        }.start()
    }

    /** 导出同构包（后台线程）。`--ez keys true` 带 key；`--ez confirm false` 专测护栏（应被拒） */
    private fun bgExport(app: Context, i: Intent) {
        Thread {
            val keys = i.getBooleanExtra("keys", false)
            val confirm = if (i.hasExtra("confirm")) i.getBooleanExtra("confirm", false) else true
            try {
                val rep = top.nephari.backup.RikkaExport.export(app, includeKeys = keys, confirmed = confirm)
                val j = top.nephari.backup.RikkaExport.reportJson(rep)
                j.put("do", "rikkaexport"); j.put("confirmed", confirm)
                writeExp(app, j)
            } catch (t: Throwable) {
                writeExp(app, JSONObject().apply { put("do", "rikkaexport"); put("ok", false); put("error", t.toString()) })
            }
        }.start()
    }

    /**
     * ★★ 乙-17：**自回环**场景 —— 导出 ⇒ 再用我们的「读入」跑 ⇒ 对账应一致；＋护栏行为实测。
     *   结果写 files/last-rikkaexport.json。全程不碰闹钟/计时器；收尾清干净（不污染设备）。
     */
    private fun bgExportRun(app: Context, i: Intent) {
        Thread {
            val j = JSONObject()
            try {
                Prefs.init(app)
                top.nephari.memory.MemoryStore.init(app)
                top.nephari.data.ConversationRepo.init(app)
                top.nephari.data.PersonaStore.init(app)
                top.nephari.data.ModelStore.ensureInit(app)
                top.nephari.security.SecretStore.init(app)

                val preSeed = snapshotCounts(app)
                j.put("preSeed", preSeed)
                val seed = seedExportData(app)
                j.put("seed", seed)
                val base = snapshotCounts(app)
                j.put("baseline", base)

                // ① 护栏：**未强确认** ⇒ 应被拒（不产出）
                val refuse = top.nephari.backup.RikkaExport.export(app, includeKeys = false, confirmed = false)
                j.put("c1_refuse_ok", !refuse.ok); j.put("c1_refuse_error", refuse.error)

                // ② 默认导出（★ 不带 key）
                val e1 = top.nephari.backup.RikkaExport.export(app, includeKeys = false, confirmed = true)
                j.put("c2_export_ok", e1.ok); j.put("c2_file", e1.file); j.put("c2_bytes", e1.bytes); j.put("c2_error", e1.error)
                j.put("c2_plain_suffix", e1.file.endsWith("-plain.zip"))
                j.put("c2_withKeys", e1.withKeys); j.put("c2_keyCount", e1.keyCount)
                j.put("c2_integrity", e1.integrity); j.put("c2_counts", e1.counts); j.put("c2_tables", e1.tables)
                if (!e1.ok) { writeExp(app, j); return@Thread }
                val zip = File(e1.path)
                j.put("c2_md5", e1.md5)
                val s1 = unzipEntry(zip, "settings.json") ?: ""
                j.put("c2_plain_apikey_nonblank", Regex("\\\"apiKey\\\"\\s*:\\s*\\\"[^\\\"]+\\\"").findAll(s1).count())

                // ★★ ③ 自回环：拿我们的「读入」跑刚导出的包 ⇒ 对账
                val a = top.nephari.backup.RikkaImporter.analyze(app, zip)
                j.put("c3_analyze_source", a.source)
                val r = top.nephari.backup.RikkaImporter.runImport(app, zip, a)
                j.put("c3_reconcile", r.table); j.put("c3_landed", r.landed)
                val landed = r.landed
                val pc = base.optInt("personas"); val cc = base.optInt("conversations")
                val mc = base.optInt("messages"); val emc = base.optInt("memories"); val ac = base.optInt("attachments")
                j.put("c3_personas_match", landed.optInt("人格") == pc)
                j.put("c3_convs_match", landed.optInt("会话") == cc)
                j.put("c3_msgs_match", landed.optInt("消息") == mc)
                j.put("c3_mems_match", landed.optInt("记忆") == emc)
                j.put("c3_atts_match", landed.optInt("附件(文件)") == ac)
                var allMatch = true
                for (i in 0 until r.table.length()) if (!r.table.getJSONObject(i).optBoolean("match")) allMatch = false
                j.put("c3_table_all_match", allMatch)
                j.put("c3_landed_msg_total", mc)

                // ④ 护栏：**带 key** 需强确认；带 key 后明文可验
                val e2 = top.nephari.backup.RikkaExport.export(app, includeKeys = true, confirmed = true)
                j.put("c4_keys_ok", e2.ok); j.put("c4_keyCount", e2.keyCount)
                j.put("c4_plain_suffix", e2.file.endsWith("-plain.zip"))
                if (e2.ok) {
                    val s2 = unzipEntry(File(e2.path), "settings.json") ?: ""
                    j.put("c4_plain_apikey_nonblank", Regex("\\\"apiKey\\\"\\s*:\\s*\\\"[^\\\"]+\\\"").findAll(s2).count())
                }

                // ⑤ 清干净（导入的 ⇒ 账本清；导出的包 ⇒ 删；种子 ⇒ 删）；`--ez noclean true` ⇒ 留着包（供主机侧复核）
                if (i.getBooleanExtra("noclean", false)) {
                    j.put("c5_skipped", true); j.put("c5_export_file", e1.file); j.put("c5_export_file_keys", e2.file)
                } else {
                    j.put("c5_cleanup_import", top.nephari.backup.RikkaImporter.cleanup(app))
                    j.put("c5_cleanup_export", top.nephari.backup.RikkaExport.cleanup(app))
                    j.put("c5_cleanup_seed", cleanupExportSeed(app))
                    val after = snapshotCounts(app)
                    j.put("after", after)
                    val same = listOf("personas", "conversations", "messages", "memories", "workspaces", "attachments", "keys")
                        .all { after.optInt(it) == preSeed.optInt(it) }
                    j.put("c5_restored", same)
                }
                j.put("result", "场景完成")
            } catch (e: Exception) {
                Log.e(TAG, "自回环场景异常", e)
                j.put("error", e.toString())
            }
            writeExp(app, j)
            Log.i(TAG, "自回环结束：" + j.optString("result") + " err=" + j.optString("error"))
        }.start()
    }

    private fun snapshotCounts(app: Context): JSONObject {
        val db = top.nephari.data.NephariDb(app).readableDatabase
        fun one(sql: String): Int = runCatching {
            db.rawQuery(sql, null).use { if (it.moveToFirst()) it.getInt(0) else 0 }
        }.getOrDefault(0)
        return JSONObject().apply {
            put("personas", top.nephari.data.PersonaStore.list().size)
            put("conversations", one("SELECT COUNT(*) FROM conversations"))
            put("messages", one("SELECT COUNT(*) FROM messages"))
            put("memories", one("SELECT COUNT(*) FROM memories"))
            put("workspaces", one("SELECT COUNT(*) FROM workspaces"))
            put("attachments", File(File(app.filesDir, "rikka"), "upload").listFiles()?.count { it.isFile } ?: 0)
            put("keys", top.nephari.security.SecretStore.names().size)
        }
    }

    /** 造自回环种子：2 人格 + 1 会话（含 tool 行 / 思考段 / 附件）+ 1 记忆 */
    private fun seedExportData(app: Context): String {
        val aId = top.nephari.data.PersonaStore.byName("导出测试A")?.id
            ?: top.nephari.data.PersonaStore.create("导出测试A", "你是导出测试A，用于 r208 自回环验收。")
        top.nephari.data.PersonaStore.byName("导出测试B") ?: top.nephari.data.PersonaStore.create("导出测试B", "你是导出测试B。")
        val attDir = File(app.filesDir, "rikka/upload").apply { mkdirs() }
        val att = File(attDir, "r208-seed-att.png")
        runCatching { att.writeBytes(byteArrayOf(0x89.toByte(), 0x50, 0x4E, 0x47, 0x0D, 0x0A, 0x1A, 0x0A)) }
        val now = System.currentTimeMillis()
        val convId = top.nephari.data.ConversationRepo.importConversation("r208 自回环会话", aId, now, now)
        top.nephari.data.ConversationRepo.importMessage(convId, 1, "user", "自回环：第一条用户消息")
        val tcJson = JSONArray().put(JSONObject().apply {
            put("id", "call_r208_1"); put("name", "exec"); put("args", "{\"cmd\":\"echo hi\"}")
        }).toString()
        top.nephari.data.ConversationRepo.importMessage(convId, 2, "assistant", "我来执行一下", toolCallsJson = tcJson)
        top.nephari.data.ConversationRepo.importMessage(convId, 3, "tool", "hi", toolCallId = "call_r208_1", toolName = "exec", cmd = "echo hi", status = "ok")
        top.nephari.data.ConversationRepo.importMessage(convId, 4, "assistant", "结论：ok", reasoning = "思考段：先跑 exec 再看结果。")
        top.nephari.data.ConversationRepo.importMessage(convId, 5, "user", "看这张图", attachmentsJson = JSONArray().put("r208-seed-att.png").toString())
        if (top.nephari.memory.MemoryStore.listAll(100000, true).none { it.content.contains("r208 自回环记忆") }) {
            top.nephari.memory.MemoryStore.write("r208 自回环记忆：导出 ⇒ 读入后这条要在", source = "user", owner = aId, scope = "private")
        }
        runCatching {
            File(app.filesDir, "r208-seed.json").writeText(JSONObject().apply {
                put("convId", convId); put("aId", aId); put("att", "r208-seed-att.png")
            }.toString())
        }
        return "导出测试A=#$aId ｜ 自回环会话=#$convId ｜ 附件=1 ｜ 记忆=1"
    }

    private fun cleanupExportSeed(app: Context): String {
        var n = 0
        val seed = runCatching { JSONObject(File(app.filesDir, "r208-seed.json").readText()) }.getOrNull()
        if (seed != null) {
            val convId = seed.optLong("convId")
            if (convId > 0) runCatching { top.nephari.data.ConversationRepo.delete(convId); n++ }
        }
        // ★ 清掉**所有**「r208 自回环会话」（前几次失败运行留下的孤儿会话也一并清）
        runCatching {
            val ids = ArrayList<Long>()
            top.nephari.data.NephariDb(app).readableDatabase
                .rawQuery("SELECT id FROM conversations WHERE title='r208 自回环会话'", null)
                .use { while (it.moveToNext()) ids += it.getLong(0) }
            ids.forEach { top.nephari.data.ConversationRepo.delete(it); n++ }
        }
        top.nephari.memory.MemoryStore.listAll(100000, true).filter { it.content.contains("r208 自回环记忆") }
            .forEach { runCatching { top.nephari.memory.MemoryStore.delete(it.id); n++ } }
        top.nephari.data.PersonaStore.list().filter { it.name.startsWith("导出测试") }
            .forEach { runCatching { if (top.nephari.data.PersonaStore.delete(it.id)) n++ } }
        top.nephari.data.WorkspaceStore.list().filter { it.name.startsWith("导出测试") }
            .forEach { runCatching { if (top.nephari.data.WorkspaceStore.delete(it.id)) n++ } }
        runCatching { File(File(app.filesDir, "rikka/upload"), "r208-seed-att.png").delete() }
        runCatching { File(app.filesDir, "r208-seed.json").delete() }
        return "已清种子 $n 项"
    }

    // ---------------- 状态 ----------------

    private fun doRikkaAnalyze(app: Context, i: Intent): JSONObject {
        val f = rikkaFile(app, i)
            ?: return JSONObject().apply { put("do", "rikkaanalyze"); put("ok", false); put("result", "找不到包（--es file <路径>）") }
        val a = top.nephari.backup.RikkaImporter.analyze(app, f)
        return JSONObject().apply {
            put("do", "rikkaanalyze"); put("ok", true); put("file", f.absolutePath)
            put("source", a.source); put("facts", a.facts); put("describe", a.describe)
            put("result", a.describe)
        }
    }

    /** ★★ r285：预检 —— 非外部包应**如实拒绝**（返回原因） */
    private fun doRikkaPreflight(app: Context, i: Intent): JSONObject {
        val f = rikkaFile(app, i)
            ?: return JSONObject().apply { put("do", "rikkapreflight"); put("ok", false); put("result", "找不到包（--es file <路径>）") }
        val why = top.nephari.backup.RikkaImporter.preflight(f)
        return JSONObject().apply {
            put("do", "rikkapreflight"); put("ok", why.isEmpty()); put("file", f.absolutePath)
            put("rejected", why.isNotEmpty()); put("reason", why)
            put("result", if (why.isEmpty()) "通过（像 RikkaHub 包）" else "如实拒绝：$why")
        }
    }

    /** ★★ r285：只生成中间格式（JSONL，✓ 不落库）—— 验「先转中间格式再入库」这一步 */
    private fun bgIntermediate(app: Context, i: Intent) {
        Thread {
            try {
                val f = rikkaFile(app, i)
                if (f == null) { write(app, JSONObject().apply { put("do", "rikkaintermediate"); put("ok", false); put("result", "找不到包（--es file <路径>）") }); return@Thread }
                val why = top.nephari.backup.RikkaImporter.preflight(f)
                if (why.isNotEmpty()) { write(app, JSONObject().apply { put("do", "rikkaintermediate"); put("ok", false); put("rejected", true); put("reason", why); put("result", "如实拒绝：$why") }); return@Thread }
                val n = top.nephari.backup.RikkaImporter.writeIntermediate(app, f)
                val out = File(app.filesDir, "rikka/rikka-intermediate.jsonl")
                write(app, JSONObject().apply {
                    put("do", "rikkaintermediate"); put("ok", true); put("lines", n)
                    put("path", out.absolutePath); put("bytes", if (out.isFile) out.length() else -1)
                    put("result", "中间格式 $n 行 · ${if (out.isFile) out.length() else -1} B")
                })
            } catch (t: Throwable) {
                Log.e(TAG, "rikkaintermediate 异常", t)
                write(app, JSONObject().apply { put("do", "rikkaintermediate"); put("ok", false); put("error", t.toString()) })
            }
        }.start()
    }

    /**
     * ★★ 乙-16：**后台线程**跑导入/分析（重活：解 167M 包 + 拷 145M 附件 + 1.3w 条消息落库）。
     *   ⚠️ 教训（r207 首次实测）：这段代码一度在主线程跑 ⇒ 60s 后 **广播 ANR，进程被杀**
     *   （logcat：`ANR in top.nephari / Reason: Broadcast of Intent … / Killing … bg anr`）。
     *   ⇒ 必须开线程，onReceive 立即返回。
     */
    private fun bgRikka(app: Context, i: Intent, analyzeOnly: Boolean) {
        Thread {
            val op = if (analyzeOnly) "rikkaanalyze" else "rikka"
            try {
                val f = rikkaFile(app, i)
                if (f == null) {
                    write(app, JSONObject().apply { put("do", op); put("ok", false); put("result", "找不到包（--es file <路径> / files/rikka-import.zip）") })
                    return@Thread
                }
                if (analyzeOnly) {
                    val a = top.nephari.backup.RikkaImporter.analyze(app, f)
                    write(app, JSONObject().apply {
                        put("do", op); put("ok", true); put("file", f.absolutePath)
                        put("source", a.source); put("facts", a.facts); put("describe", a.describe)
                    })
                } else {
                    val a = top.nephari.backup.RikkaImporter.analyze(app, f)
                    val mode = if ((i.getStringExtra("mode") ?: "merge").equals("overwrite", true))
                        top.nephari.backup.ImportMode.OVERWRITE else top.nephari.backup.ImportMode.MERGE
                    val r = top.nephari.backup.RikkaImporter.runImport(app, f, a, mode)
                    val j = top.nephari.backup.RikkaImporter.reportJson(r)
                    j.put("do", op); j.put("file", f.absolutePath)
                    write(app, j)
                }
            } catch (t: Throwable) {
                Log.e(TAG, "$op 异常", t)
                write(app, JSONObject().apply { put("do", op); put("ok", false); put("error", t.toString()) })
            }
        }.start()
    }

    /**
     * ★★ 乙-16 主入口：真包导入 ⇒ **对账表 + 如实说明**写 last-rikka.json
     *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_BACKUP \
     *       --es do rikka --es file /sdcard/rikka.zip
     *   ⚠️ 不再拷一份到 staging（直接读设备上的文件）⇒ 省盘；
     *      `--ez analyze true` 则只分析不落库。
     */
    private fun doRikka(app: Context, i: Intent): JSONObject {
        val f = rikkaFile(app, i)
            ?: return JSONObject().apply { put("do", "rikka"); put("ok", false); put("result", "找不到包（--es file <路径>）") }
        if (i.getBooleanExtra("analyze", false)) return doRikkaAnalyze(app, i)
        val a = top.nephari.backup.RikkaImporter.analyze(app, f)
        val mode = if ((i.getStringExtra("mode") ?: "merge").equals("overwrite", true))
            top.nephari.backup.ImportMode.OVERWRITE else top.nephari.backup.ImportMode.MERGE
        val r = top.nephari.backup.RikkaImporter.runImport(app, f, a, mode)
        return top.nephari.backup.RikkaImporter.reportJson(r).apply {
            put("do", "rikka"); put("file", f.absolutePath)
            put("result", r.describe)
        }
    }

    /** ★★ r294：崩溃落盘自检 —— 后台线程抛未捕获异常（故意），验 [top.nephari.NephariApp] 写 crash-<ts>.txt */
    private fun crashSelfTest() {
        Thread({
            throw RuntimeException("★ r294 崩溃落盘自检（这是故意抛的，用来验 crash-<ts>.txt 写得对不对）")
        }, "r294-crashtest").start()
    }

    /** 找包：`--es file <路径>`（绝对路径 / 相对 filesDir）；都没给就看 filesDir/rikka-import.zip */
    private fun rikkaFile(app: Context, i: Intent): File? {
        val p = i.getStringExtra("file")?.trim().orEmpty()
        val candidates = listOfNotNull(
            p.takeIf { it.isNotBlank() }?.let { File(if (it.startsWith("/")) it else File(app.filesDir, it).absolutePath) },
            File(app.filesDir, "rikka-import.zip"),
        )
        return candidates.firstOrNull { it.isFile }
    }

    private fun status(app: Context): JSONObject = JSONObject().apply {
        put("do", "status")
        put("prefs", Prefs.backupLine())
        put("dir", BackupManager.localDir(app).absolutePath)
        put("personas", PersonaStore.list().size)
        put("memories", MemoryStore.listAll(5000, includeArchived = true).size)
        put("convTotal", ConversationRepo.listAll().size)
        put("secrets", SecretStore.names().size)      // ★ 只报把数，不给名字/值
        put("snapshots", snapshotsJson(app))
        put("last", "")
    }

    private fun snapshotsJson(app: Context): JSONArray {
        val a = JSONArray()
        BackupManager.listSnapshots(app).forEach { s ->
            a.put(JSONObject().apply {
                put("name", s.name); put("bytes", s.bytes); put("at", s.at); put("local", s.local)
            })
        }
        return a
    }

    // ---------------- 完整场景（判据 ①②③④⑤⑥⑦⑧⑨） ----------------

    private fun bg(app: Context) {
        Thread {
            val j = JSONObject()
            try {
                val pass = "qy-test-204"
                // ★ 先造点真数据：两个人格 ＋ 一条「A 共享给 B」的记忆（还原后要能逐项核对：人格/记忆/共享关系）
                val seed = seedTestData(app)
                j.put("seed", seed)
                // 记下"还原前"基线
                val base = status(app).also { it.remove("do") }

                // ① 一键出包（原生，全量含 key）
                val e1 = BackupManager.exportNative(app, BackupManager.defaultOptions(), pass, "r204")
                j.put("c1_export_ok", e1.ok); j.put("c1_file", e1.file); j.put("c1_bytes", e1.bytes); j.put("c1_manifest", e1.manifest)
                if (!e1.ok) { write(app, j); return@Thread }
                val zip = File(BackupManager.localDir(app), e1.file)
                j.put("c1_md5", md5(zip))

                // ② 包里没有明文 key：解包 data.json ⇒ 交给外部 grep；这里先做内部自证
                val dataJson = unzipEntry(zip, "data.json") ?: ""
                j.put("c2_has_enc_true", dataJson.contains("\"enc\": true") || dataJson.contains("\"enc\":true"))
                // ★ 判据②“包里没有明文 key”：按 **key 形状** 判（“sk-” 裸串会被会话标题 “ask-验收” 误伤）——
                //   同时把裸串命中上下文一并留证，方便人工核“命中的不是 key”
                val keyShaped = Regex("\"sk-[A-Za-z0-9_-]{6,}\"").find(dataJson)?.value
                j.put("c2_plain_sk_present", keyShaped != null)
                j.put("c2_key_shaped_hit", keyShaped ?: "（空）")
                j.put("c2_raw_sk_contexts", JSONArray(Regex(".{10}sk-.{10}").findAll(dataJson).map { it.value }.toList()))
                j.put("c2_datajson_bytes", dataJson.length)

                // ③ 错误口令 ⇒ 明确报错（不硬解）
                val bad = BackupManager.restore(app, zip.readBytes(), BackupManager.Mode.FULL, "wrong-pass-xxx")
                j.put("c3_wrongpass_ok", bad.ok); j.put("c3_wrongpass_error", bad.error)

                // ⑤ 预览 = 列出"将要恢复什么"
                val pv = BackupManager.preview(app, zip.readBytes())
                j.put("c5_preview_ok", pv.ok); j.put("c5_describe", pv.describe()); j.put("c5_needsPass", pv.needsPass)

                // ④ 正确口令 ⇒ 完整还原（先造点差异再还原，能看出"确实还原了"）
                val beforeRestore = PersonaStore.list().size
                // 造差异：删一个测试人格 ⇒ 还原后应回来
                PersonaStore.list().firstOrNull { it.name == "测试A" }?.let { PersonaStore.delete(it.id) }
                j.put("c4_diff_personas", PersonaStore.list().size)
                val rr = BackupManager.restore(app, zip.readBytes(), BackupManager.Mode.FULL, pass)
                j.put("c4_restore_ok", rr.ok); j.put("c4_applied", rr.applied); j.put("c4_snapshot", rr.snapshot)
                j.put("c4_beforeRestorePersonas", beforeRestore); j.put("c4_afterPersonas", PersonaStore.list().size)
                j.put("c4_memories", MemoryStore.listAll(5000, includeArchived = true).size)
                // 逐项核对：人格名、共享关系
                j.put("c4_persona_names", JSONArray(PersonaStore.list().map { it.name }))
                val shared = MemoryStore.listAll(5000, true).filter { it.scope.startsWith("share:") }
                j.put("c4_shared_count", shared.size)
                j.put("c4_shared_scopes", JSONArray(shared.map { it.scope }))
                j.put("c4_share_targets_alive", shared.all { m ->
                    m.scope.removePrefix("share:").split(',').mapNotNull { it.trim().toLongOrNull() }
                        .all { id -> PersonaStore.byId(id) != null }
                })

                // ⑦ 导出酒馆卡（PNG ＋ JSON）—— 用测试A（有提示词）
                val pid = PersonaStore.byName("测试A")?.id ?: PersonaStore.activeId()
                val cJson = BackupManager.exportTestCard(app, pid, false)
                val cPng = BackupManager.exportTestCard(app, pid, true)
                j.put("c7_json_ok", cJson.ok); j.put("c7_json_check", cJson.selfCheck); j.put("c7_json_file", cJson.file)
                j.put("c7_png_ok", cPng.ok); j.put("c7_png_check", cPng.selfCheck); j.put("c7_png_file", cPng.file)

                // ⑧ 导入卡 ⇒ 生成人格
                val cardBytes = File(BackupManager.localDir(app), cPng.file).readBytes()
                val nBefore = PersonaStore.list().size
                val imp = BackupManager.importCard(app, cardBytes, cPng.file)
                j.put("c8_import_ok", imp.ok); j.put("c8_detail", imp.selfCheck)
                j.put("c8_personasBefore", nBefore); j.put("c8_personasAfter", PersonaStore.list().size)

                // ⑥ 轮转
                repeat(4) { BackupManager.exportNative(app, BackupManager.defaultOptions(), pass, "rot$it") }
                j.put("c6_before_rotate", BackupManager.listSnapshots(app).count { it.local })
                val rm = BackupManager.rotate(app, 3)
                j.put("c6_removed", rm); j.put("c6_after_rotate", BackupManager.listSnapshots(app).count { it.local })

                // ⑨ 自动备份开关能开/关并真出包
                Prefs.backupAuto = true; Prefs.backupAutoPass = pass; Prefs.backupIntervalDays = 1
                Prefs.backupKeep = 3; Prefs.backupLastAt = 0L
                j.put("c9_auto_on", Prefs.backupAuto); j.put("c9_due", Prefs.backupDue())
                val ae = autoBackupNow(app)
                j.put("c9_exported", ae); Prefs.backupAuto = false
                j.put("c9_auto_off", !Prefs.backupAuto)

                j.put("baseline_personas", base.optInt("personas"))
                j.put("result", "场景完成")
            } catch (e: Exception) {
                Log.e(TAG, "备份场景异常", e)
                j.put("error", e.toString())
            }
            write(app, j)
            Log.i(TAG, "备份场景结束：" + j.optString("result") + " err=" + j.optString("error"))
        }.start()
    }

    /** 到点就自动备份（幂等；供 App 启动/自检调用）。@return 真出包的文件名，空 = 没跑 */
    fun autoBackupNow(app: Context): String {
        if (!Prefs.backupDue()) return ""
        val pass = Prefs.backupAutoPass
        if (pass.isBlank()) { Log.w(TAG, "自动备份到点但没口令 ⇒ 跳过（如实，不假装成功）"); return "" }
        val r = BackupManager.exportNative(app, Prefs.backupOptions(), pass, "auto")
        if (r.ok) {
            Prefs.backupLastAt = System.currentTimeMillis()
            Log.i(TAG, "自动备份 ✓ ${r.file}")
            return r.file
        }
        Log.e(TAG, "自动备份失败：${r.error}")
        return ""
    }

    // ---------------- 清理 ----------------

    // ---------------- 造/清 测试数据 ----------------

    /** 造：人格 测试A（带提示词）· 测试B；一条 测试A → 共享给 测试B 的记忆。幂等。 */
    private fun seedTestData(app: Context): String {
        val a = PersonaStore.byName("测试A") ?: PersonaStore.byId(PersonaStore.create("测试A", "你是测试A，一个用于备份还原自检的人格。"))
        val b = PersonaStore.byName("测试B") ?: PersonaStore.byId(PersonaStore.create("测试B", "你是测试B。"))
        val aId = a?.id ?: 0L; val bId = b?.id ?: 0L
        val has = MemoryStore.listAll(5000, true).any { it.content.contains("r204 共享记忆") }
        if (!has && aId > 0 && bId > 0) {
            MemoryStore.write(
                content = "r204 共享记忆：测试A 把这条共享给测试B（还原后共享关系要跟着回来）",
                source = "user", owner = aId, scope = "share:$bId",
            )
        }
        return "测试A=#$aId ｜ 测试B=#$bId ｜ 共享记忆=" + (if (has) "已有" else "已加")
    }

    private fun cleanup(app: Context): String {
        var n = 0
        // 删测试记忆 ＋ 测试人格（名字以“测试”开头）
        MemoryStore.listAll(5000, true).filter { it.content.contains("r204 共享记忆") }.forEach { MemoryStore.delete(it.id) }
        PersonaStore.list().filter { it.name.startsWith("测试") }.forEach { if (PersonaStore.delete(it.id)) n++ }
        // 测试包文件
        val files = BackupManager.localDir(app).listFiles { f -> f.isFile && (f.name.startsWith("nephari-r204") || f.name.startsWith("nephari-rot") || f.name.startsWith("nephari-auto") || f.name.startsWith("nephari-pre-restore")) }
        files?.forEach { if (it.delete()) n++ }
        // 测试卡
        listOf("测试卡.png", "测试卡.json").forEach { File(BackupManager.localDir(app), it).takeIf { f -> f.isFile }?.let { if (it.delete()) n++ } }
        val msg = "清理 $n 项（测试人格/测试包/测试卡）"
        Log.i(TAG, msg)
        return msg
    }

    // ---------------- 工具 ----------------

    private fun optsOf(i: Intent): BackupManager.Options {
        val raw = i.getStringExtra("opts")?.trim().orEmpty()
        if (raw.isBlank()) return Prefs.backupOptions()
        val set = raw.split(',', ';', ' ').map { it.trim().lowercase() }.toSet()
        return BackupManager.Options(
            settings = set.contains("settings"), personas = set.contains("personas"),
            memories = set.contains("memories"), conversations = set.contains("conversations"),
            workspaceFiles = set.contains("wsfiles") || set.contains("workspacefiles"), keys = set.contains("keys"),
        )
    }

    /** 取包字节：优先按名字从本机目录读，其次当绝对路径；也接受文件名含 .png/.json 的卡 */
    private fun load(app: Context, i: Intent): ByteArray? {
        val name = i.getStringExtra("file")?.trim().orEmpty()
        if (name.isBlank()) return null
        val f = File(name).takeIf { it.isAbsolute && it.isFile } ?: File(BackupManager.localDir(app), name)
        return runCatching { f.takeIf { it.isFile }?.readBytes() }.getOrNull()
    }

    private fun unzipEntry(zip: File, entry: String): String? = runCatching {
        java.util.zip.ZipInputStream(zip.inputStream()).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                if (e.name == entry) return String(zin.readBytes(), Charsets.UTF_8)
                e = zin.nextEntry
            }
        }
        null
    }.getOrNull()

    private fun md5(f: File): String = runCatching {
        MessageDigest.getInstance("MD5").digest(f.readBytes()).joinToString("") { "%02x".format(it) }
    }.getOrDefault("")

    private fun write(app: Context, j: JSONObject) {
        runCatching { File(app.filesDir, "last-backup.json").writeText(j.toString(2)) }
    }

    /** 卡导出用：固定名字（供 cleanup 认）—— 覆盖 BackupManager.exportCard 的命名 */
    fun testCardName(personaName: String, png: Boolean) = "测试卡." + if (png) "png" else "json"
}
