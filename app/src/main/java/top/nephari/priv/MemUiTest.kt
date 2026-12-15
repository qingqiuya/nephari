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
 * ★★ r203（乙-12 · 记忆管理 UI）—— 真机自检钩子。
 *
 * ★ 纪律：**不套 ok() 造假绿** —— 每条判据都**真算**出来（走 `MemoryUi` 那批函数，
 *   **与界面按钮同一条入口**；不是另写一套）＋ 附原文证据。
 * ★ 纪律：**绝不许真响** —— 本棒不碰闹钟/计时器，全程无残留闹钟。
 *
 * 用法（adb；★ 广播自进 App 域）：
 *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_MEMUI --es do status
 *   ... --es do run      # ★ 跑记忆 UI 判据（写 files/last-memui.json）
 *   ... --es do cleanup  # 清测试数据（★ 无残留）
 *   ... --es do nav      # 三级菜单数据面（① 的数据：一级/二级/三级各列什么）
 *   ... --es do prompt   # ⑧ 切人格后旧会话/新会话的提示词行为（如实报）
 */
object MemUiTest {

    private const val TAG = "NephosTest"
    private const val TEST_TAG = "r203memui"

    fun run(app: Context, intent: Intent): String {
        // ★ 广播会自起 App 进程 ⇒ 自己把库/迁移准备好（与 PersonaTest 同口径）
        runCatching { top.nephari.Prefs.init(app) }   // 触发 PersonaStore/WorkspaceStore init + 幂等迁移
        runCatching { MemoryStore.init(app) }
        runCatching { ConversationRepo.init(app) }
        val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
        return try {
            when (what) {
                "run" -> { bg(app); "判据场景已启后台（结果写 last-memui.json / logcat $TAG）" }
                "cleanup" -> { val s = cleanup(app); write(app, JSONObject().apply { put("do", "cleanup"); put("result", s) }); s }
                "status", "dump" -> { val j = statusJson(app); write(app, j); "已写 last-memui.json" }
                "nav" -> { val j = navJson(app); write(app, j); j.optString("result", "ok") }
                "seed" -> { val s = seed(app); write(app, JSONObject().apply { put("do", "seed"); put("result", s) }); s }
                "prompt" -> { val j = promptJson(); write(app, j); j.optString("result", "ok") }
                else -> { val j = JSONObject().apply { put("do", what); put("result", "未知 do=$what") }; write(app, j); "未知 do=$what" }
            }
        } catch (e: Exception) {
            Log.e(TAG, "TEST_MEMUI 异常", e)
            val j = JSONObject().apply { put("do", what); put("error", e.toString()) }
            write(app, j)
            "记忆 UI 自检异常：${e.message}"
        }
    }

    // ───────────────────────── 状态 / 导航数据面 ─────────────────────────

    private fun statusJson(app: Context): JSONObject = JSONObject().apply {
        put("do", "status")
        put("active", JSONObject().apply {
            val p = PersonaStore.active()
            put("id", p?.id ?: 0); put("name", p?.name ?: "（无）")
        })
        put("personas", JSONArray().apply {
            MemoryUi.personas().forEach { p ->
                put(JSONObject().apply {
                    put("id", p.id); put("name", p.name)
                    put("isActive", p.id == PersonaStore.activeId())
                    put("owned", MemoryUi.countOwnedBy(p.id))
                })
            }
        })
        put("sharedWithMe", sharedWithMeJson())
        put("sharedByMe", sharedByMeJson())
        put("audit", auditJson(20))
    }

    /** ① 三级菜单的**数据面**：一级概览 / 二级人格列表（＋两特殊入口）/ 三级某人格条目 */
    private fun navJson(app: Context): JSONObject {
        val j = JSONObject().apply { put("do", "nav") }
        val lvl2 = JSONArray()
        lvl2.put("共享给我的")
        lvl2.put("我共享出去的")
        MemoryUi.personas().forEach { lvl2.put("${it.name}（记忆 ${MemoryUi.countOwnedBy(it.id)} 条）") }
        j.put("level1", "记忆（概览 ＋ 留痕）")
        j.put("level2", lvl2)
        val active = PersonaStore.activeId()
        val lvl3 = JSONArray()
        MemoryUi.rowsOwnedBy(active).forEach { r ->
            lvl3.put(rowJson(r))
        }
        j.put("level3_persona", MemoryUi.personaName(active))
        j.put("level3_rows", lvl3)
        j.put("level2_incoming_count", MemoryUi.sharedWithMe().size)
        j.put("level2_outgoing_count", MemoryUi.sharedByMe().size)
        j.put("result", "一级=记忆 ｜ 二级=人格列表＋「共享给我的」「我共享出去的」（${lvl2.length()} 项）｜ 三级=「${MemoryUi.personaName(active)}」${lvl3.length()} 条")
        return j
    }

    // ───────────────────────── ★ 判据场景 ─────────────────────────

    private fun bg(app: Context) {
        Thread {
            val j = runCatching { scenario(app) }.getOrElse { e ->
                JSONObject().apply { put("do", "run"); put("error", e.toString()) }
            }
            write(app, j)
            Log.i(TAG, "TEST_MEMUI run 完成 → last-memui.json")
        }.start()
    }

    private fun scenario(app: Context): JSONObject {
        val j = JSONObject().apply { put("do", "run"); put("at", System.currentTimeMillis()) }
        val criteria = JSONArray()
        val notes = mutableListOf<String>()

        runCatching { cleanup(app) }
        val beforeActive = PersonaStore.activeId()

        // 造三个人格（默认各一套工作区）
        val aId = PersonaStore.create(PersonaStore.TEST_PREFIX + "MA", "你是测试人格MA（r203）。", "")
        val bId = PersonaStore.create(PersonaStore.TEST_PREFIX + "MB", "", "")
        val cId = PersonaStore.create(PersonaStore.TEST_PREFIX + "MC", "", "")
        val aName = PersonaStore.byId(aId)?.name ?: "#$aId"
        val bName = PersonaStore.byId(bId)?.name ?: "#$bId"
        val cName = PersonaStore.byId(cId)?.name ?: "#$cId"

        try {
            // ── ⑨ 默认私有（模型不声明就私有）──
            PersonaStore.setActive(aId)
            MemoryTools.run("memory_write", JSONObject().apply {
                put("content", "R203TEST-MA私有-默认私有"); put("tags", TEST_TAG)
            }.toString())
            val m1 = findByContent("R203TEST-MA私有-默认私有")
            val m1Scope = MemoryStore.rawById(m1)?.scope ?: "?"
            val m1Label = MemoryStore.rawById(m1)?.let { MemoryStore.scopeLabel(it) } ?: "?"
            val bSeesM1 = MemoryUi.sharedWithMe(bId).any { it.m.id == m1 }
            val bOwnedSeesIt = MemoryUi.rowsOwnedBy(bId).any { it.m.id == m1 }
            val ok9 = m1 > 0 && m1Scope == "private" && !bSeesM1 && !bOwnedSeesIt
            criteria.put(crit(9, "默认私有（模型不声明 ⇒ 私有）", ok9,
                "id=#$m1 ｜ scope='$m1Scope' ｜ 可见标注='$m1Label' ｜ B「共享给我的」含它=$bSeesM1（应false）｜ B 自己的列表含它=$bOwnedSeesIt（应false）"))

            // ── ① 三级菜单：三级各列什么（数据面）──
            val nav = navJson(app)
            val ok1 = nav.getJSONArray("level2").length() >= 5 &&  // 两特殊入口 + ≥3 人格
                nav.getJSONArray("level3_rows").length() >= 1
            criteria.put(crit(1, "三级菜单：① 记忆 → ② 人格列表＋两特殊入口 → ③ 该人格条目", ok1,
                "一级=${nav.getString("level1")}\n二级=${nav.getJSONArray("level2")}\n三级（${nav.getString("level3_persona")}）共 ${nav.getJSONArray("level3_rows").length()} 行\n首行=" + nav.getJSONArray("level3_rows").optJSONObject(0)))

            // ── ⑤ 别人格默认只读（入口只有「编辑源」）──
            PersonaStore.setActive(bId)
            val bOwnRowBefore = MemoryUi.rowsOwnedBy(bId).none { it.m.id == m1 }
            // B 直接改（模型接口 memory_update）⇒ 应被拒
            val bEditDirect = MemoryTools.run("memory_update", JSONObject().apply {
                put("id", m1); put("content", "R203TEST-MA私有-B越权改")
            }.toString())
            val stillA = MemoryStore.rawById(m1)?.content ?: ""
            // 共享后从 B 视角看这一行：incoming=true ⇒ canShare=false / showUnshare=false（只读，只有「编辑源」）
            PersonaStore.setActive(aId)
            MemoryUi.share(m1, listOf(bId), false, aId)
            val bRowAfterShare = MemoryUi.sharedWithMe(bId).firstOrNull { it.m.id == m1 }
            val ok5 = bOwnRowBefore &&
                stillA == "R203TEST-MA私有-默认私有" &&
                bRowAfterShare != null && bRowAfterShare.incoming &&
                !bRowAfterShare.canShare && !bRowAfterShare.showUnshare
            criteria.put(crit(5, "别人格默认只读（入口只有「编辑源」；共享/取消共享不出现）", ok5,
                "B 自己的列表里没有它=$bOwnRowBefore ｜ B 直接改被拒原文='${bEditDirect.take(34)}…' ｜ 越权改后源内容没变=${stillA == "R203TEST-MA私有-默认私有"} ｜ " +
                    "B 视角该行 incoming=${bRowAfterShare?.incoming} canShare=${bRowAfterShare?.canShare}（应false）showUnshare=${bRowAfterShare?.showUnshare}（应false）"))

            // ── ② 共享 ⇒ B 立刻看得见（且带「来自 A」）──
            val bRow = MemoryUi.sharedWithMe(bId).firstOrNull { it.m.id == m1 }
            val bVisible = bRow != null
            val fromLabel = bRow?.ownerName ?: ""
            val bScopeLabel = MemoryStore.rawById(m1)?.let { MemoryStore.scopeLabel(it) } ?: ""
            val ok2 = bVisible && fromLabel == aName && bScopeLabel.contains(bName) && bScopeLabel.contains("共享给")
            criteria.put(crit(2, "共享：把 A 的某条共享给 B ⇒ B 立刻看得见（带「来自 A」）", ok2,
                "B「共享给我的」含它=$bVisible ｜ 行显示出处「来自 ${fromLabel}」（应='$aName'）｜ scope 标注='$bScopeLabel'（应含「共享给[${bName}]」）\n行=  " + (bRow?.let { rowJson(it).toString() } ?: "（无）")))

            // ── ④ 编辑源（在 B 侧操作）⇒ A 也变（同一份）──
            val editMsg = MemoryUi.editSource(m1, "R203TEST-MA私有-B编辑源后A也变", bId)
            PersonaStore.setActive(aId)
            val aSeesNew = MemoryUi.rowsOwnedBy(aId).firstOrNull { it.m.id == m1 }?.m?.content == "R203TEST-MA私有-B编辑源后A也变"
            val sameRowId = MemoryStore.rawById(m1)?.content == "R203TEST-MA私有-B编辑源后A也变"
            val ok4 = aSeesNew && sameRowId
            criteria.put(crit(4, "编辑源（B 侧操作）⇒ 改的就是那一份（A 也变，同一行 id）", ok4,
                "B 编辑源回复='${editMsg.take(30)}…' ｜ A 侧同一行 id=#$m1 已是新内容=$aSeesNew ｜ 库里就一行（同一份）=$sameRowId\nA 侧该行=" + (MemoryUi.rowsOwnedBy(aId).firstOrNull { it.m.id == m1 }?.let { rowJson(it).toString() } ?: "（无）")))

            // ── ⑦ 留痕可见（最近动作列表）──
            val audits = MemoryUi.audit(30)
            val nShare = audits.count { it.action == "share" }
            val nEdit = audits.count { it.action == "edit_source" }
            val auditText = MemoryStore.auditLine(5).replace("\n", " ⏎ ")
            val ok7 = audits.isNotEmpty() && nShare > 0 && nEdit > 0 &&
                auditText.contains(aName) && auditText.contains(bName)
            criteria.put(crit(7, "留痕可见（最近动作：谁/哪条/给了谁/何时）", ok7,
                "留痕条数=${audits.size}（share=$nShare edit_source=$nEdit）\n原文样例：$auditText"))

            // ── ③ 取消共享 ⇒ B 立刻看不见 ──
            val unMsg = MemoryUi.unshare(m1, emptyList(), aId)
            val bAfterUn = MemoryUi.sharedWithMe(bId).any { it.m.id == m1 }
            val bSearchAfter = seesAs(bId, "R203TEST-MA私有-B编辑源后A也变")
            val ok3 = !bAfterUn && !bSearchAfter
            criteria.put(crit(3, "取消共享 ⇒ B 立刻看不见", ok3,
                "取消回复='${unMsg.take(28)}…' ｜ B「共享给我的」含它=$bAfterUn（应false）｜ B 检索仍能看到=$bSearchAfter（应false）"))

            // ── ⑥ 共享弹窗：多选 / 全选 / 全局 ──
            PersonaStore.setActive(aId)
            MemoryTools.run("memory_write", JSONObject().apply {
                put("content", "R203TEST-MA多选-共享给BC"); put("tags", TEST_TAG)
            }.toString())
            val m2 = findByContent("R203TEST-MA多选-共享给BC")
            // 多选（B+C）
            MemoryUi.share(m2, listOf(bId, cId), false, aId)
            val scope2 = MemoryStore.rawById(m2)?.let { MemoryStore.scopeLabel(it) } ?: ""
            val bSees2 = MemoryUi.sharedWithMe(bId).any { it.m.id == m2 }
            val cSees2 = MemoryUi.sharedWithMe(cId).any { it.m.id == m2 }
            // 取消其中一个（B），仍留 C
            MemoryUi.unshare(m2, listOf(bId), aId)
            val scope2b = MemoryStore.rawById(m2)?.let { MemoryStore.scopeLabel(it) } ?: ""
            val bSees2b = MemoryUi.sharedWithMe(bId).any { it.m.id == m2 }
            val cSees2b = MemoryUi.sharedWithMe(cId).any { it.m.id == m2 }
            // 全局
            MemoryUi.share(m2, emptyList(), true, aId)
            val scope2g = MemoryStore.rawById(m2)?.let { MemoryStore.scopeLabel(it) } ?: ""
            val bSees2g = MemoryUi.sharedWithMe(bId).any { it.m.id == m2 }
            val ok6 = scope2.contains(bName) && scope2.contains(cName) && bSees2 && cSees2 &&
                !scope2b.contains(bName) && scope2b.contains(cName) && !bSees2b && cSees2b &&
                scope2g == "全局" && bSees2g
            criteria.put(crit(6, "共享弹窗：多选（B+C）/ 取消其中一个 / 全局 都可用", ok6,
                "①多选 B+C ⇒ 标注='$scope2' ｜ B看得见=$bSees2 C看得见=$cSees2\n" +
                    "②取消共享中的 B ⇒ 标注='$scope2b' ｜ B看得见=$bSees2b（应false）C看得见=$cSees2b（应true）\n" +
                    "③改全局 ⇒ 标注='$scope2g' ｜ B看得见=$bSees2g"))

            // ── ⑧ 切人格后：旧会话 vs 新会话的提示词行为（如实报）──
            val pj = promptJson()
            criteria.put(crit(8, "切人格后旧会话的提示词行为（如实报，见 evidence）", pj.optBoolean("honestResult", false),
                pj.optString("evidence", "")))

            notes.add("① 三级菜单导航（数据面）原文：\n" + nav.toString(2))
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

    // ───────────────────────── ⑧ 提示词行为 ─────────────────────────

    /**
     * ⑧ 「切人格后旧会话是否重取提示词」——**如实报**（r202 未测的那条）。
     *   · 旧会话（切人格前建的 AgentSession）：`init` 里取过一次 ⇒ 之后**不再重取**
     *   · 新会话（切人格后建）：取**当前人格**的提示词
     */
    private fun promptJson(): JSONObject {
        val j = JSONObject().apply { put("do", "prompt") }
        val list = PersonaStore.list()
        if (list.size < 2) { j.put("honestResult", false); j.put("evidence", "人格不足 2 个，测不了"); return j }
        val keepActive = PersonaStore.activeId()
        val a = list.first { it.id != keepActive || it.id == keepActive }
        val pa = list[0]; val pb = list[1]

        // A 的家底：设提示词，建「旧会话」
        PersonaStore.setPrompt(pa.id, "PROMPT-A-${pa.id}")
        PersonaStore.setPrompt(pb.id, "PROMPT-B-${pb.id}")
        PersonaStore.setActive(pa.id)
        val oldSession = top.nephari.engine.AgentSession("r203-old")
        val oldSysAtCreate = oldSession.messages.firstOrNull()?.content.orEmpty()

        // 切到 B —— 看旧会话是否重取
        PersonaStore.setActive(pb.id)
        val oldSysAfterSwitch = oldSession.messages.firstOrNull()?.content.orEmpty()
        // 新会话（B 侧）
        val newSession = top.nephari.engine.AgentSession("r203-new")
        val newSys = newSession.messages.firstOrNull()?.content.orEmpty()

        val oldKept = oldSysAtCreate == oldSysAfterSwitch
        val oldIsA = oldSysAfterSwitch.contains("PROMPT-A-")
        val newIsB = newSys.contains("PROMPT-B-")

        // 还原提示词与当前人格
        PersonaStore.setPrompt(pa.id, "")
        PersonaStore.setPrompt(pb.id, "")
        PersonaStore.setActive(keepActive)

        j.put("oldSysAtCreate", oldSysAtCreate.take(40))
        j.put("oldSysAfterSwitch", oldSysAfterSwitch.take(40))
        j.put("newSys", newSys.take(40))
        j.put("honestResult", oldKept && oldIsA && newIsB)
        j.put("evidence",
            "旧会话切人格后 system 没变=${oldKept}（仍是 A 的='${oldSysAfterSwitch.take(20)}'）｜ " +
                "旧会话是A的提示词=${oldIsA} ｜ 新会话取到 B 的提示词=${newIsB}\n" +
                "⇒ **旧会话不重取**（会话对象 init 时取一次就定了）；**新会话取当前人格**的提示词")
        j.put("result", j.optString("evidence"))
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
        put("canShare", r.canShare)
        put("showUnshare", r.showUnshare)
    }

    private fun sharedWithMeJson(): JSONArray = JSONArray().apply {
        MemoryUi.sharedWithMe().forEach { put(rowJson(it)) }
    }

    private fun sharedByMeJson(): JSONArray = JSONArray().apply {
        MemoryUi.sharedByMe().forEach { put(rowJson(it)) }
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

    // ───────────────────────── 截图用铺垫（★ 用完 cleanup 清干净） ─────────────────────────

    private fun seed(app: Context): String {
        runCatching { cleanup(app) }
        val aId = PersonaStore.create(PersonaStore.TEST_PREFIX + "MA", "", "")
        val bId = PersonaStore.create(PersonaStore.TEST_PREFIX + "MB", "", "")
        PersonaStore.setActive(aId)
        MemoryTools.run("memory_write", JSONObject().apply {
            put("content", "R203TEST-UI-截图-自己的私有记忆（只我看得见）"); put("tags", TEST_TAG)
        }.toString())
        MemoryTools.run("memory_write", JSONObject().apply {
            put("content", "R203TEST-UI-截图-这条共享给 测试MB"); put("tags", TEST_TAG)
        }.toString())
        val m2 = findByContent("R203TEST-UI-截图-这条共享给 测试MB")
        MemoryUi.share(m2, listOf(bId), false, aId)
        PersonaStore.setActive(aId)
        return "已铺：测试MA=#$aId · 测试MB=#$bId · 记忆 2 条（1 条共享给 测试MB，id=#$m2）｜当前人格=测试MA"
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

    // ───────────────────────── 清理（★ 无残留） ─────────────────────────

    private fun cleanup(app: Context): String {
        val testPersonas = PersonaStore.list().filter { it.name.startsWith(PersonaStore.TEST_PREFIX) }
        val testWsIds = testPersonas.map { it.workspaceId }.distinct()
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
        val testMems = MemoryStore.listAll(5000, includeArchived = true)
            .filter { it.tags.contains(TEST_TAG) || it.content.startsWith("R203TEST") }
        testMems.forEach { MemoryStore.delete(it.id) }
        if (PersonaStore.byId(PersonaStore.activeId()) == null) {
            PersonaStore.byName(PersonaStore.DEFAULT_NAME)?.let { PersonaStore.setActive(it.id) }
        }
        return "删除测试人格 ${testPersonas.size} 个 · 测试记忆 ${testMems.size} 条 · 当前人格=${PersonaStore.active()?.name}"
    }

    private fun write(app: Context, j: JSONObject) {
        runCatching { File(app.filesDir, "last-memui.json").writeText(j.toString(2)) }
        Log.i(TAG, "TEST_MEMUI → " + j.toString().take(600))
    }
}
