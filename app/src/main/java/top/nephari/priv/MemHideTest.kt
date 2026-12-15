package top.nephari.priv

import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.data.ConversationRepo
import top.nephari.data.PersonaStore
import top.nephari.data.WorkspaceStore
import top.nephari.memory.MemoryStore
import top.nephari.memory.MemoryTools
import top.nephari.ui.MemoryUi
import java.io.File

/**
 * ★★ r211（乙-20 · `0.7.76-memhide`）—— 「从我这里移除」真机自检钩子。
 *
 * 依据：内部设计文档 §3.1 —— 被共享方「从我这里移除」＝ **只藏给自己**：
 *   ✗ 不动源、✗ 不改 owner、✗ 不影响其他被共享的人。
 *
 * ★ 纪律：**不套 ok() 造假绿** —— 每条判据都**真算**（走 `MemoryUi`/`MemoryStore` 那批函数，
 *   **与界面按钮同一条入口**）＋ 附**原文证据**。
 * ★ 纪律：**绝不许真响** —— 本棒不碰闹钟/计时器，全程无残留闹钟。
 *
 * 用法（adb；★ 广播自进 App 域）：
 *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_MEMHIDE --es do status
 *   ... --es do run      # ★ 跑 6 条判据（写 files/last-memhide.json）
 *   ... --es do cleanup  # 清测试数据（★ 无残留）
 *   ... --es do seed     # 铺截图数据（用完 cleanup 清干净）
 */
object MemHideTest {

    private const val TAG = "NephosTest"
    private const val TEST_TAG = "r211memhide"

    fun run(app: Context, intent: Intent): String {
        runCatching { top.nephari.Prefs.init(app) }
        runCatching { MemoryStore.init(app) }
        runCatching { ConversationRepo.init(app) }
        val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
        return try {
            when (what) {
                "run" -> { bg(app); "判据场景已启后台（结果写 last-memhide.json / logcat $TAG）" }
                "cleanup" -> { val s = cleanup(app); write(app, JSONObject().apply { put("do", "cleanup"); put("result", s) }); s }
                "status", "dump" -> { val j = statusJson(app); write(app, j); "已写 last-memhide.json" }
                "seed" -> { val s = seed(app); write(app, JSONObject().apply { put("do", "seed"); put("result", s) }); s }
                else -> { val j = JSONObject().apply { put("do", what); put("result", "未知 do=$what") }; write(app, j); "未知 do=$what" }
            }
        } catch (e: Exception) {
            Log.e(TAG, "TEST_MEMHIDE 异常", e)
            write(app, JSONObject().apply { put("do", what); put("error", e.toString()) })
            "记忆移除自检异常：${e.message}"
        }
    }

    private fun statusJson(app: Context): JSONObject = JSONObject().apply {
        put("do", "status")
        put("active", JSONObject().apply {
            val p = PersonaStore.active(); put("id", p?.id ?: 0); put("name", p?.name ?: "（无）")
        })
        put("sharedWithMe", JSONArray().apply { MemoryUi.sharedWithMe().forEach { put(rowJson(it)) } })
        put("hiddenForMe", JSONArray().apply { MemoryUi.hiddenForMe().forEach { put(rowJson(it)) } })
        put("audit", auditJson(20))
    }

    // ───────────────────────── ★ 判据场景 ─────────────────────────

    private fun bg(app: Context) {
        Thread {
            val j = runCatching { scenario(app) }.getOrElse { e ->
                JSONObject().apply { put("do", "run"); put("error", e.toString()) }
            }
            write(app, j)
            Log.i(TAG, "TEST_MEMHIDE run 完成 → last-memhide.json")
        }.start()
    }

    private fun scenario(app: Context): JSONObject {
        val j = JSONObject().apply { put("do", "run"); put("at", System.currentTimeMillis()) }
        val criteria = JSONArray()
        val notes = mutableListOf<String>()

        runCatching { cleanup(app) }
        val beforeActive = PersonaStore.activeId()

        // 造三个人格（默认各一套工作区）；A 写一条，共享给 B 和 C
        val aId = PersonaStore.create(PersonaStore.TEST_PREFIX + "MA", "你是测试人格MA（r211）。", "")
        val bId = PersonaStore.create(PersonaStore.TEST_PREFIX + "MB", "", "")
        val cId = PersonaStore.create(PersonaStore.TEST_PREFIX + "MC", "", "")
        val aName = PersonaStore.byId(aId)?.name ?: "#$aId"
        val bName = PersonaStore.byId(bId)?.name ?: "#$bId"
        val cName = PersonaStore.byId(cId)?.name ?: "#$cId"

        // 内容里放一个独特 token ⇒ 检索必中
        val content = "R211TEST-A的源记忆-共享给BC-唯一token-ZzYy112233"

        try {
            PersonaStore.setActive(aId)
            MemoryTools.run("memory_write", JSONObject().apply {
                put("content", content); put("tags", TEST_TAG)
            }.toString())
            val m1 = findByContent(content)
            // 共享给 B + C（单份存储，只改 scope）
            MemoryUi.share(m1, listOf(bId, cId), false, aId)

            val scopeBefore = MemoryStore.rawById(m1)?.scope ?: "?"
            val ownerBefore = MemoryStore.rawById(m1)?.owner ?: -1L
            val contentBefore = MemoryStore.rawById(m1)?.content ?: ""

            // 共享后，B/C 都看得见（前置条件）
            val bSeesPre = MemoryUi.sharedWithMe(bId).any { it.m.id == m1 }
            val cSeesPre = MemoryUi.sharedWithMe(cId).any { it.m.id == m1 }

            // ── 动作：B 「从我这里移除」 ──
            val hideMsg = MemoryUi.hide(m1, bId)

            // ── ① 移除后：我不再看到（列表 ＋ 检索）──
            val bListAfter = MemoryUi.sharedWithMe(bId).any { it.m.id == m1 }
            val bInHiddenBox = MemoryUi.hiddenForMe(bId).any { it.m.id == m1 }
            val bSearchAfter = seesAs(bId, content)
            val ok1 = !bListAfter && !bSearchAfter && bInHiddenBox
            criteria.put(crit(1, "移除后：我不再看到（列表 ＋ 检索）", ok1,
                "移除回复='${hideMsg.take(26)}…' ｜ B「共享给我的」含它=$bListAfter（应false）｜ B 检索仍能看到=$bSearchAfter（应false）｜ 它进了 B 的「已移除」区=$bInHiddenBox（应true）"))

            // ── ② owner 侧不变（源还在、A 仍能看）──
            val aSees = MemoryUi.rowsOwnedBy(aId).any { it.m.id == m1 }
            val scopeAfter = MemoryStore.rawById(m1)?.scope ?: "?"
            val ownerAfter = MemoryStore.rawById(m1)?.owner ?: -1L
            val contentAfter = MemoryStore.rawById(m1)?.content ?: ""
            val ok2 = aSees && scopeAfter == scopeBefore && ownerAfter == ownerBefore && contentAfter == contentBefore
            criteria.put(crit(2, "★ owner 侧不变（源还在、A 仍能看）", ok2,
                "A 自己的列表仍含它=$aSees（应true）｜ scope 不变=${scopeAfter == scopeBefore}（'$scopeBefore'→'$scopeAfter'）｜ owner 不变=${ownerAfter == ownerBefore}（#$ownerBefore→#$ownerAfter）｜ 源正文一字未改=${contentAfter == contentBefore}"))

            // ── ③ 其他被共享者不受影响（C 仍看得见）──
            val cListAfter = MemoryUi.sharedWithMe(cId).any { it.m.id == m1 }
            val cSearchAfter = seesAs(cId, content)
            val cHidden = MemoryUi.hiddenForMe(cId).any { it.m.id == m1 }
            val ok3 = cListAfter && cSearchAfter && !cHidden
            criteria.put(crit(3, "★ 其他被共享者不受影响（C 列表＋检索都有）", ok3,
                "C「共享给我的」含它=$cListAfter（应true）｜ C 检索能看到=$cSearchAfter（应true）｜ C 的「已移除」区含它=$cHidden（应false）"))

            // ── ⑥ ✗ 不删源（库里条目仍在）──
            val inLib = MemoryStore.listAll(5000, includeArchived = true).any { it.id == m1 }
            val raw = MemoryStore.rawById(m1)
            val ok6 = inLib && raw != null && raw.content == content
            criteria.put(crit(6, "✗ 不删源（库里条目仍在）", ok6,
                "库里仍能按 id 取到 id=#$m1=${raw != null}（应true）｜ 正文仍是原文=${raw?.content == content} ｜ 全库列表含它=$inLib（应true）"))

            // ── ⑤ 留痕有记录（hide/unhide）──
            val auditsAfterHide = MemoryUi.audit(50)
            val hideAudit = auditsAfterHide.firstOrNull { it.action == "hide" && it.memId == m1 }
            val ok5a = hideAudit != null && hideAudit.actor == bId
            val hideLine = hideAudit?.let {
                "${MemoryUi.timeText(it.at)} ｜ ${MemoryUi.personaName(it.actor)}(#${it.actor}) ｜ ${it.action} ｜ mem=${it.memId} ｜ → ${it.targets} ｜ ${it.note}"
            } ?: "（无）"

            // ── ④ 能恢复（恢复后又看得见）──
            val unMsg = MemoryUi.unhide(m1, bId)
            val bListBack = MemoryUi.sharedWithMe(bId).any { it.m.id == m1 }
            val bSearchBack = seesAs(bId, content)
            val bStillHidden = MemoryUi.hiddenForMe(bId).any { it.m.id == m1 }
            val ok4 = bListBack && bSearchBack && !bStillHidden
            criteria.put(crit(4, "能恢复（恢复后又看得见）", ok4,
                "恢复回复='${unMsg.take(26)}…' ｜ B「共享给我的」又含它=$bListBack（应true）｜ B 检索又看得到=$bSearchBack（应true）｜ B 的「已移除」区仍含它=$bStillHidden（应false）"))

            val unhideAudit = MemoryUi.audit(50).firstOrNull { it.action == "unhide" && it.memId == m1 }
            val ok5b = unhideAudit != null && unhideAudit.actor == bId
            val unhideLine = unhideAudit?.let {
                "${MemoryUi.timeText(it.at)} ｜ ${MemoryUi.personaName(it.actor)}(#${it.actor}) ｜ ${it.action} ｜ mem=${it.memId} ｜ → ${it.targets} ｜ ${it.note}"
            } ?: "（无）"
            criteria.put(crit(5, "留痕有记录（hide ＋ unhide）", ok5a && ok5b,
                "hide 留痕存在=${ok5a}（actor=测试MB=${hideAudit?.actor == bId}）\n原文：$hideLine\nunhide 留痕存在=${ok5b}\n原文：$unhideLine"))

            notes.add("前置：A=#$aId($aName) B=#$bId($bName) C=#$cId($cName) ｜ 共享给 B+C 后 B 看得见=$bSeesPre C 看得见=$cSeesPre（应都 true）")
            notes.add("移除回复原文：$hideMsg")
            notes.add("恢复回复原文：$unMsg")
        } finally {
            runCatching { PersonaStore.setActive(beforeActive) }
            val cleaned = cleanup(app)
            notes.add("清理：$cleaned")
        }

        j.put("criteria", criteria)
        j.put("notes", notes.joinToString("\n\n"))
        j.put("status", statusJson(app))
        return j
    }

    // ───────────────────────── 输出辅助 ─────────────────────────

    private fun rowJson(r: MemoryUi.Row): JSONObject = JSONObject().apply {
        put("id", r.m.id)
        put("content", r.m.content.take(40))
        put("ownerName", r.ownerName)
        put("incoming", r.incoming)
        put("scope", r.m.scope)
        put("visibility", MemoryUi.scopeText(r.m))
        put("time", MemoryUi.timeText(r.m.createdAt))
    }

    private fun auditJson(limit: Int): JSONArray = JSONArray().apply {
        MemoryUi.audit(limit).forEach { a ->
            put(JSONObject().apply {
                put("at", MemoryUi.timeText(a.at))
                put("actor", MemoryUi.personaName(a.actor))
                put("action", a.action); put("memId", a.memId); put("targets", a.targets); put("note", a.note)
            })
        }
    }

    private fun crit(n: Int, name: String, ok: Boolean, evidence: String): JSONObject = JSONObject().apply {
        put("n", n); put("name", name); put("ok", ok); put("evidence", evidence)
    }

    private fun findByContent(content: String): Long =
        MemoryStore.listAll(5000, includeArchived = true).firstOrNull { it.content == content }?.id ?: -1L

    private fun seesAs(pid: Long, content: String): Boolean {
        PersonaStore.setActive(pid)
        val r = MemoryTools.run("memory_search", JSONObject().apply { put("query", content) }.toString())
        return r.contains(content)
    }

    // ───────────────────────── 截图用铺垫 ─────────────────────────

    private fun seed(app: Context): String {
        runCatching { cleanup(app) }
        val aId = PersonaStore.create(PersonaStore.TEST_PREFIX + "MA", "", "")
        val bId = PersonaStore.create(PersonaStore.TEST_PREFIX + "MB", "", "")
        PersonaStore.setActive(aId)
        MemoryTools.run("memory_write", JSONObject().apply {
            put("content", "R211TEST-UI-A的一条记忆（共享给 测试MB）"); put("tags", TEST_TAG)
        }.toString())
        MemoryTools.run("memory_write", JSONObject().apply {
            put("content", "R211TEST-UI-A的另一条记忆（也共享给 测试MB）"); put("tags", TEST_TAG)
        }.toString())
        val m1 = findByContent("R211TEST-UI-A的一条记忆（共享给 测试MB）")
        val m2 = findByContent("R211TEST-UI-A的另一条记忆（也共享给 测试MB）")
        MemoryUi.share(m1, listOf(bId), false, aId)
        MemoryUi.share(m2, listOf(bId), false, aId)
        // 把 m2 移除（好让「已移除」区有内容可截）
        MemoryUi.hide(m2, bId)
        PersonaStore.setActive(bId)
        return "已铺：测试MA=#$aId · 测试MB=#$bId · A 两条记忆都共享给 MB，其中 id=#$m2 已被 MB「从我这里移除」｜当前人格=测试MB"
    }

    // ───────────────────────── 清理（★ 无残留） ─────────────────────────

    private fun cleanup(app: Context): String {
        val testPersonas = PersonaStore.list().filter { it.name.startsWith(PersonaStore.TEST_PREFIX) }
        val testPersonaIds = testPersonas.map { it.id }
        val testWsIds = testPersonas.map { it.workspaceId }.distinct()
        val testMems = MemoryStore.listAll(5000, includeArchived = true)
            .filter { it.tags.contains(TEST_TAG) || it.content.startsWith("R211TEST") }
        val testMemIds = testMems.map { it.id }
        // ★ 先扫孤儿 hide 行（按测试记忆 id / 测试人格 id）
        val hiddenRows = MemoryStore.purgeHidden(testMemIds, testPersonaIds)
        testPersonas.forEach { p ->
            ConversationRepo.listFor(p.id).forEach { ConversationRepo.delete(it.id) }
            PersonaStore.delete(p.id)
        }
        val orphanWs = WorkspaceStore.list().filter {
            (it.id in testWsIds || it.name.startsWith(PersonaStore.TEST_PREFIX)) && WorkspaceStore.personasUsing(it.id).isEmpty()
        }
        orphanWs.forEach { w ->
            val root = w.rootDir
            WorkspaceStore.delete(w.id)
            if (!root.isNullOrBlank()) runCatching { File(root).deleteRecursively() }
        }
        testMems.forEach { MemoryStore.delete(it.id) }
        if (PersonaStore.byId(PersonaStore.activeId()) == null) {
            PersonaStore.byName(PersonaStore.DEFAULT_NAME)?.let { PersonaStore.setActive(it.id) }
        }
        return "清 hide 行 $hiddenRows 个 · 删测试人格 ${testPersonas.size} 个 · 测试记忆 ${testMems.size} 条 · 当前人格=${PersonaStore.active()?.name}"
    }

    private fun write(app: Context, j: JSONObject) {
        runCatching { File(app.filesDir, "last-memhide.json").writeText(j.toString(2)) }
        Log.i(TAG, "TEST_MEMHIDE → " + j.toString().take(600))
    }
}
