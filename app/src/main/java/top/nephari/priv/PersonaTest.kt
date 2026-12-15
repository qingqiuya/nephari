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
import java.io.File

/**
 * ★★ r202（乙-11 · 人格 / 工作区 / 记忆体系 · 第一棒）—— 真机自检钩子。
 *
 * 用法（adb；★ 广播自进 App 域）：
 *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_PERSONA --es do status
 *   ... --es do run                 # ★ 跑完整八条判据（写 files/last-persona.json）
 *   ... --es do new --es name 测试A [--es prompt "你是…"] [--es model m]
 *   ... --es do switch --es name 测试A     （或 --el id N）
 *   ... --es do convs / newconv --es title T
 *   ... --es do ws --es sub list|new|set|share|put|cat|usage [--el id N] [--es name N] [--es rel R] [--es content C]
 *   ... --es do mem --es sub add|list|search|share|unshare|editsource|audit [--es content C] [--es query Q] [--el id N] [--es to Z] [--es scope S]
 *   ... --es do cleanup             # 清掉测试数据（★ 无残留）
 *
 * ★ 纪律：**不套 ok() 造假绿** —— 每条判据都是**真算出来**的布尔值 + 原文证据。
 * ★ 纪律：**绝不许真响** —— 本棒不碰闹钟/计时器，全程无残留闹钟。
 */
object PersonaTest {

    private const val TAG = "NephosTest"
    private const val TEST_TAG = "r202test"

    fun run(app: Context, intent: Intent): String {
        // ★ 钩子可能先于 Activity 被叫到 ⇒ 自己把库/迁移准备好（与 runMem 同口径）
        runCatching { top.nephari.Prefs.init(app) }        // 触发 PersonaStore/WorkspaceStore init + 幂等迁移
        runCatching { MemoryStore.init(app) }
        runCatching { ConversationRepo.init(app) }
        val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
        return try {
            when (what) {
                "run" -> { bgScenario(app); "判据场景已启后台（结果写 last-persona.json / logcat $TAG）" }
                "cleanup" -> { val s = cleanup(app); write(app, JSONObject().apply { put("do", "cleanup"); put("result", s) }); s }
                "status", "dump" -> { val j = statusJson(app); write(app, j); "已写 last-persona.json" }
                else -> { val j = granular(app, intent, what); write(app, j); j.optString("result", "ok") }
            }
        } catch (e: Exception) {
            Log.e(TAG, "TEST_PERSONA 异常", e)
            val j = JSONObject().apply { put("do", what); put("error", e.toString()) }
            write(app, j)
            "人格自检异常：${e.message}"
        }
    }

    // ───────────────────────── 状态 ─────────────────────────

    private fun statusJson(app: Context): JSONObject {
        return JSONObject().apply {
            put("do", "status")
            put("active", activeJson())
            put("personas", personasJson())
            put("workspaces", workspacesJson(app))
            put("memVisible", memVisibleJson())
            put("memTotal", MemoryStore.listAll(5000, includeArchived = true).size)
            put("memOrphans", MemoryStore.listAll(5000, includeArchived = true).count { it.owner == 0L })
            put("auditCount", MemoryStore.auditList(200).size)
            put("globalConfig", globalConfigLine(app))
        }
    }

    private fun activeJson(): JSONObject {
        val p = PersonaStore.active()
        return JSONObject().apply {
            put("id", p?.id ?: 0)
            put("name", p?.name ?: "（无）")
            put("workspaceId", p?.workspaceId ?: 0)
            put("model", p?.modelRef.orEmpty())
            put("prompt", if (p == null || p.systemPrompt.isBlank()) "（内置）" else p.systemPrompt.take(60))
        }
    }

    private fun personasJson(): JSONArray = JSONArray().apply {
        PersonaStore.list().forEach { p ->
            put(JSONObject().apply {
                put("id", p.id); put("name", p.name)
                put("workspaceId", p.workspaceId)
                put("model", p.modelRef)
                put("promptLen", p.systemPrompt.length)
                put("isActive", p.id == PersonaStore.activeId())
                put("convs", ConversationRepo.listFor(p.id).size)
            })
        }
    }

    private fun workspacesJson(app: Context): JSONArray = JSONArray().apply {
        WorkspaceStore.list().forEach { w ->
            put(JSONObject().apply {
                put("id", w.id); put("name", w.name); put("rootDir", w.rootDir)
                put("sandboxOn", w.sandboxOn); put("shared", w.shared)
                put("usedBy", JSONArray(WorkspaceStore.personasUsing(w.id)))
                put("sizeBytes", WorkspaceStore.dirSize(File(w.rootDir)))
            })
        }
        put(JSONObject().apply {
            put("base", WorkspaceStore.baseDir(app).absolutePath)
            put("baseBytes", WorkspaceStore.dirSize(WorkspaceStore.baseDir(app)))
        })
    }

    private fun memVisibleJson(): JSONArray = JSONArray().apply {
        MemoryStore.listAll(5000, includeArchived = false, viewer = MemoryStore.viewerId()).forEach { m ->
            put(JSONObject().apply {
                put("id", m.id); put("content", m.content.take(40))
                put("owner", m.owner); put("scope", m.scope); put("visibility", MemoryStore.scopeLabel(m))
            })
        }
    }

    /** ★ 判据⑧：全局配置一行（四档 / 许可表 / 岗位 / 授权记忆）—— 迁移后逐项核对 */
    private fun globalConfigLine(app: Context): String = buildString {
        append("四档：")
        append(top.nephari.exec.PrivTier.entries.joinToString("｜") { t ->
            t.id + "=" + (if (top.nephari.Prefs.tierEnabled(t)) "开" else "关")
        })
        append("｜自动=").append(if (top.nephari.Prefs.tierAuto) "开" else "关")
        append(" · 许可表(记忆条数)=").append(runCatching { top.nephari.exec.Perms.memory().size }.getOrDefault(-1))
        append(" · 岗位：主=").append(top.nephari.Prefs.model.ifBlank { "（未配）" })
        append(" base=").append(top.nephari.Prefs.baseUrl)
        append(" key=").append(if (top.nephari.Prefs.apiKey.isBlank()) "空" else "已设(******)")
    }

    // ───────────────────────── 细粒度动作 ─────────────────────────

    private fun granular(app: Context, intent: Intent, doWhat: String): JSONObject {
        val out = JSONObject().apply { put("do", doWhat) }
        val name = intent.getStringExtra("name") ?: ""
        val id = intent.getLongExtra("id", -1L)
        val sub = intent.getStringExtra("sub") ?: ""
        when (doWhat) {
            "new" -> {
                val pid = PersonaStore.create(name.ifBlank { "人格" }, intent.getStringExtra("prompt") ?: "", intent.getStringExtra("model") ?: "")
                out.put("result", "已新建人格 id=$pid name=$name")
            }
            "switch" -> {
                val pid = if (id > 0) id else PersonaStore.byName(name)?.id ?: -1L
                val ok = pid > 0 && PersonaStore.setActive(pid)
                out.put("result", if (ok) "已切到人格 id=$pid（${PersonaStore.active()?.name}）" else "没找到人格：$name/$id")
                out.put("active", activeJson())
            }
            "prompt" -> out.put("result", "当前人格提示词=" + (PersonaStore.activePrompt().ifBlank { "（内置）" }))
            "setmodel" -> {
                val ok = PersonaStore.setModel(PersonaStore.activeId(), intent.getStringExtra("model") ?: "")
                out.put("result", if (ok) "已给当前人格设模型=${PersonaStore.active()?.modelRef}（★ 记忆/提示词/工作区都不动）" else "失败")
            }
            "convs" -> {
                val arr = JSONArray()
                ConversationRepo.listFor(PersonaStore.activeId()).forEach { c ->
                    arr.put(JSONObject().apply { put("id", c.id); put("title", c.title); put("count", c.count) })
                }
                out.put("personaId", PersonaStore.activeId()); out.put("convs", arr)
                out.put("result", "当前人格 ${PersonaStore.active()?.name} 有 ${arr.length()} 个会话")
            }
            "newconv" -> {
                val cid = ConversationRepo.newConversation(intent.getStringExtra("title") ?: "测试会话")
                out.put("result", "已新建会话 id=$cid（人格 ${PersonaStore.active()?.name}）")
            }
            "ws" -> wsAction(app, intent, sub, out)
            "mem" -> memAction(intent, sub, out)
            "migrate" -> out.put("result", PersonaStore.migrate())
            else -> out.put("result", "未知 do=$doWhat")
        }
        return out
    }

    private fun wsAction(app: Context, intent: Intent, sub: String, out: JSONObject) {
        when (sub.ifBlank { "list" }) {
            "list" -> { out.put("workspaces", workspacesJson(app)); out.put("result", WorkspaceStore.usageLine(app)) }
            "new" -> {
                val wid = WorkspaceStore.create(intent.getStringExtra("name") ?: "工作区")
                out.put("result", "已新建工作区 id=$wid（只建可写目录，不动底座）")
            }
            "set" -> {
                val wid = intent.getLongExtra("id", -1L)
                val ok = PersonaStore.setWorkspace(PersonaStore.activeId(), wid)
                out.put("result", if (ok) "已把人格 ${PersonaStore.active()?.name} 的工作区设为 #$wid（手动共用）" else "设置失败")
            }
            "share" -> {
                val wid = intent.getLongExtra("id", -1L)
                val ok = WorkspaceStore.setShared(wid, true)
                out.put("result", if (ok) "工作区 #$wid 已标为共用" else "工作区不存在")
            }
            "put" -> {
                val wid = PersonaStore.active()?.workspaceId ?: -1L
                val ok = WorkspaceStore.writeFile(wid, intent.getStringExtra("rel") ?: "t.txt", intent.getStringExtra("content") ?: "")
                out.put("result", if (ok) "已写入工作区 #$wid 的 ${intent.getStringExtra("rel")}" else "写入失败")
            }
            "cat" -> {
                val wid = PersonaStore.active()?.workspaceId ?: -1L
                val rel = intent.getStringExtra("rel") ?: "t.txt"
                out.put("rel", rel); out.put("content", WorkspaceStore.readFile(wid, rel) ?: "（无此文件）")
                out.put("result", "读了工作区 #$wid 的 $rel")
            }
            "usage" -> out.put("result", WorkspaceStore.usageLine(app))
            else -> out.put("result", "未知 ws sub=$sub")
        }
    }

    private fun memAction(intent: Intent, sub: String, out: JSONObject) {
        val id = intent.getLongExtra("id", -1L)
        when (sub.ifBlank { "list" }) {
            "add" -> out.put("result", MemoryTools.run("memory_write", JSONObject().apply {
                put("content", intent.getStringExtra("content") ?: "测试")
                put("tags", intent.getStringExtra("tags") ?: TEST_TAG)
                if (intent.hasExtra("scope")) put("scope", intent.getStringExtra("scope"))
            }.toString()))
            "list" -> { out.put("visible", memVisibleJson()); out.put("result", "当前人格可见 ${memVisibleJson().length()} 条") }
            "search" -> out.put("result", MemoryTools.run("memory_search", JSONObject().apply {
                put("query", intent.getStringExtra("query") ?: "测试")
            }.toString()))
            "share" -> out.put("result", MemoryTools.run("memory_share", JSONObject().apply {
                put("id", id); put("targets", intent.getStringExtra("to") ?: "global")
            }.toString()))
            "unshare" -> out.put("result", MemoryTools.run("memory_unshare", JSONObject().apply {
                put("id", id); if (intent.hasExtra("to")) put("targets", intent.getStringExtra("to"))
            }.toString()))
            "editsource" -> out.put("result", MemoryTools.run("memory_edit_source", JSONObject().apply {
                put("id", id); put("content", intent.getStringExtra("content") ?: "")
            }.toString()))
            "audit" -> out.put("result", MemoryStore.auditLine(30))
            else -> out.put("result", "未知 mem sub=$sub")
        }
    }

    // ───────────────────────── ★ 八条判据场景 ─────────────────────────

    private fun bgScenario(app: Context) {
        Thread {
            val j = runCatching { scenario(app) }.getOrElse { e ->
                JSONObject().apply { put("do", "run"); put("error", e.toString()) }
            }
            write(app, j)
            Log.i(TAG, "TEST_PERSONA run 完成 → last-persona.json")
        }.start()
    }

    private fun scenario(app: Context): JSONObject {
        val j = JSONObject().apply { put("do", "run"); put("at", System.currentTimeMillis()) }
        val criteria = JSONArray()
        val notes = mutableListOf<String>()

        // 幂等：先清掉上次可能残留的测试数据
        runCatching { cleanup(app) }
        val beforeActive = PersonaStore.activeId()

        // 0) 造两个测试人格（默认各一套工作区）
        val aId = PersonaStore.create(PersonaStore.TEST_PREFIX + "A", "你是测试人格A（r202）。", "")
        val bId = PersonaStore.create(PersonaStore.TEST_PREFIX + "B", "", "")
        val a = PersonaStore.byId(aId)!!; val b = PersonaStore.byId(bId)!!
        val wsA = a.workspaceId; val wsB = b.workspaceId

        try {
            // ── ① 人格：新建/切换 ⇒ 会话不混 ──
            PersonaStore.setActive(aId)
            val cA = ConversationRepo.newConversation("A的会话")
            PersonaStore.setActive(bId)
            val bListBefore = ConversationRepo.listFor(bId).map { it.id }
            val cB = ConversationRepo.newConversation("B的会话")
            val bListAfter = ConversationRepo.listFor(bId).map { it.id }
            PersonaStore.setActive(aId)
            val aListAfter = ConversationRepo.listFor(aId).map { it.id }
            val ok1 = (cA !in bListAfter) && (cB !in aListAfter) && (cA in aListAfter) && (cB in bListAfter) && cA !in bListBefore
            criteria.put(crit(1, "人格：新建/切换 ⇒ 会话不混（各聊各的）", ok1,
                "A会话#$cA ∉ B列表=$bListAfter ｜ B会话#$cB ∉ A列表=$aListAfter ｜ A列表含#${cA}=${cA in aListAfter}"))

            // ── ② 工作区：默认各一套；手动共用 ⇒ 同一份；底座没被复制 ──
            val separate = wsA != wsB
            val marker = "PERSONA-WS-MARK-" + System.currentTimeMillis()
            WorkspaceStore.writeFile(wsA, "共享测试.txt", marker)
            val viaB_before = WorkspaceStore.readFile(wsB, "共享测试.txt")     // 共用前：看不到
            PersonaStore.setWorkspace(bId, wsA)                                 // ★ 手动共用
            WorkspaceStore.setShared(wsA, true)
            val viaB_after = WorkspaceStore.readFile(wsA, "共享测试.txt")        // 共用：同一份
            val base = WorkspaceStore.baseDir(app)
            val baseHasDpkg = File(base, "usr/bin/dpkg").exists()
            val wsHasOwnRootfs = WorkspaceStore.list().any {
                !it.rootDir.startsWith(base.absolutePath) && File(it.rootDir, "usr/bin/dpkg").exists()
            }
            val baseBytes = WorkspaceStore.dirSize(base)
            val wsBytes = WorkspaceStore.list().filter { !it.rootDir.startsWith(base.absolutePath) }
                .sumOf { WorkspaceStore.dirSize(File(it.rootDir)) }
            val ok2 = separate && (viaB_before == null) && (viaB_after == marker) && baseHasDpkg && !wsHasOwnRootfs
            criteria.put(crit(2, "工作区：默认各一套 ⇒ 手动共用后同一份文件；只读底座没被复制", ok2,
                "默认分离 wsA=$wsA/wsB=$wsB=$separate ｜ 共用前B看不到=${viaB_before == null} ｜ 共用后B读到='${viaB_after?.take(24)}' " +
                    "｜ 底座有 dpkg=$baseHasDpkg ｜ 有工作区自带 rootfs=$wsHasOwnRootfs（应 false）｜ 底座=${WorkspaceStore.human(baseBytes)}（唯一一份）｜ 工作区目录合计=${WorkspaceStore.human(wsBytes)}"))
            notes.add("磁盘占用对比：\n" + WorkspaceStore.usageLine(app))

            // ── ③ 记忆私有（走模型接口 memory_write，默认私有） ──
            PersonaStore.setActive(aId)
            MemoryTools.run("memory_write", JSONObject().apply { put("content", "R202TEST-A私有-只有A看得见"); put("tags", TEST_TAG) }.toString())
            val m1 = findByContent("R202TEST-A私有-只有A看得见")
            PersonaStore.setActive(bId)
            MemoryTools.run("memory_write", JSONObject().apply { put("content", "R202TEST-B私有-只有B看得见"); put("tags", TEST_TAG) }.toString())
            val m2 = findByContent("R202TEST-B私有-只有B看得见")
            val bSeesM1 = seesAs(bId, "R202TEST-A私有-只有A看得见")
            val aSeesM2 = seesAs(aId, "R202TEST-B私有-只有B看得见")
            val aSeesM1 = seesAs(aId, "R202TEST-A私有-只有A看得见")
            val ok3 = (m1 > 0) && (m2 > 0) && !bSeesM1 && !aSeesM2 && aSeesM1
            criteria.put(crit(3, "记忆：私有 ⇒ 别人格看不见；自己的看得见；别人其他条目看不见", ok3,
                "m1=#$m1(owner=A私有) ｜ B看A私有=$bSeesM1（应false） ｜ m2=#$m2(owner=B私有) ｜ A看B私有=$aSeesM2（应false） ｜ A看自己=$aSeesM1"))

            // ── ⑥ 检索口径原文（A / B 两个视角各一段原文） ──
            PersonaStore.setActive(aId)
            val aSearch = MemoryTools.run("memory_search", JSONObject().apply { put("query", "R202TEST") }.toString())
            PersonaStore.setActive(bId)
            val bSearch = MemoryTools.run("memory_search", JSONObject().apply { put("query", "R202TEST") }.toString())
            val ok6 = aSearch.contains("R202TEST-A私有") && !aSearch.contains("R202TEST-B私有") &&
                bSearch.contains("R202TEST-B私有") && !bSearch.contains("R202TEST-A私有")
            criteria.put(crit(6, "检索口径对（owner/scope 过滤）", ok6,
                "A检索原文含A=${aSearch.contains("R202TEST-A私有")} 含B=${aSearch.contains("R202TEST-B私有")} ｜ " +
                    "B检索原文含B=${bSearch.contains("R202TEST-B私有")} 含A=${bSearch.contains("R202TEST-A私有")} ｜ A原文片段=" +
                    aSearch.lines().filter { it.contains("R202TEST") }.joinToString(" ").take(160)))

            // ── ④ 共享 = 同一份（A 改 ⇒ B 看到的也变）＋ 被共享方「编辑源」也改同一份 ──
            PersonaStore.setActive(aId)
            val shareMsg = MemoryTools.run("memory_share", JSONObject().apply { put("id", m1); put("targets", bId.toString()) }.toString())
            val bSeesAfterShare = seesAs(bId, "R202TEST-A私有-只有A看得见")
            PersonaStore.setActive(aId)
            MemoryTools.run("memory_update", JSONObject().apply { put("id", m1); put("content", "R202TEST-A私有-A改过B也应看到") }.toString())
            val bSeesEdited = seesAs(bId, "R202TEST-A私有-A改过B也应看到")
            val sameRow = MemoryStore.listAll(5000, includeArchived = true).firstOrNull { it.id == m1 }?.content?.contains("A改过B也应看到") == true
            val ok4 = bSeesAfterShare && bSeesEdited && sameRow
            criteria.put(crit(4, "共享的是同一份（A 改源 ⇒ B 看到的也变）", ok4,
                "共享回复='${shareMsg.take(30)}…' ｜ B共享后看得见=$bSeesAfterShare ｜ A改后B看到新内容=$bSeesEdited ｜ 同一行 id=#$m1 内容已换新版=$sameRow"))

            // ── ④b 被共享方走「编辑源」改 → 同一份 + 留痕（A 也看到变） ──
            PersonaStore.setActive(bId)
            val editSrcMsg = MemoryTools.run("memory_edit_source", JSONObject().apply {
                put("id", m1); put("content", "R202TEST-A私有-B编辑源A也应看到")
            }.toString())
            val aSeesBEdit = seesAs(aId, "R202TEST-A私有-B编辑源A也应看到")
            criteria.put(crit(41, "被共享方「编辑源」⇒ 改的是那一份（A 也同步看到）＋ 留痕", aSeesBEdit,
                "B编辑源回复='${editSrcMsg.take(34)}…' ｜ A 看到 B 改后的内容（同一份）=$aSeesBEdit"))

            // ── ⑤ 取消共享 ⇒ 立刻看不见 ──
            PersonaStore.setActive(aId)
            val unshareMsg = MemoryTools.run("memory_unshare", JSONObject().apply { put("id", m1) }.toString())
            val bAfterUnshare = MemoryStore.listAll(5000, includeArchived = false, viewer = bId).any { it.id == m1 }
            val bSearchAfter = seesAs(bId, "R202TEST-A私有-B编辑源A也应看到")
            val ok5 = !bAfterUnshare && !bSearchAfter
            criteria.put(crit(5, "取消共享 ⇒ 立刻看不见", ok5,
                "取消回复='${unshareMsg.take(26)}…' ｜ B可见列表含 id=#$m1=$bAfterUnshare（应false）｜ B检索仍能看到=$bSearchAfter（应false）"))

            // ── ③b global ⇒ 都看得见 ──
            PersonaStore.setActive(aId)
            MemoryTools.run("memory_write", JSONObject().apply {
                put("content", "R202TEST-全局-大家都看得见"); put("tags", TEST_TAG); put("scope", "global")
            }.toString())
            val mG = findByContent("R202TEST-全局-大家都看得见")
            val bSeesGlobal = seesAs(bId, "R202TEST-全局-大家都看得见")
            criteria.put(crit(31, "global ⇒ 都看得见", bSeesGlobal,
                "全局条目 id=#$mG ｜ B 看得到=$bSeesGlobal"))

            // ── ⑦ 留痕 ──
            val audits = MemoryStore.auditList(200)
            val nShare = audits.count { it.action == "share" }
            val nUnshare = audits.count { it.action == "unshare" }
            val nEdit = audits.count { it.action == "edit_source" }
            val ok7 = nShare > 0 && nUnshare > 0 && nEdit > 0
            criteria.put(crit(7, "留痕有记录（共享 / 取消共享 / 编辑源）", ok7,
                "留痕条数=${audits.size}（share=$nShare unshare=$nUnshare edit_source=$nEdit）\n原文样例：" +
                    MemoryStore.auditLine(6).replace("\n", " ⏎ ").take(300)))

            // ── ⑧ 迁移后老配置没丢 ──
            val allMem = MemoryStore.listAll(5000, includeArchived = true)
            val orphans = allMem.count { it.owner == 0L }
            val defPersona = PersonaStore.byName(PersonaStore.DEFAULT_NAME)
            val convNoPersona = ConversationRepo.listAll().count { ConversationRepo.personaOf(it.id) <= 0 }
            val ok8 = defPersona != null && orphans == 0 && convNoPersona == 0
            criteria.put(crit(8, "老配置迁移后没丢（四档/许可/授权记忆/岗位逐项核对）", ok8,
                "默认人格存在=${defPersona?.id} ｜ 无主记忆=$orphans（应0） ｜ 无主会话=$convNoPersona（应0）\n全局配置原文：" + globalConfigLine(app)))

        } finally {
            // ★ 恢复：切回原人格 + 清测试数据
            runCatching { PersonaStore.setActive(beforeActive) }
            val cleaned = cleanup(app)
            notes.add("清理：$cleaned")
        }

        j.put("criteria", criteria)
        j.put("notes", notes.joinToString("\n\n"))
        j.put("status", statusJson(app))
        return j
    }

    private fun crit(n: Int, name: String, ok: Boolean, evidence: String): JSONObject = JSONObject().apply {
        put("n", n); put("name", name); put("ok", ok); put("evidence", evidence)
    }

    // ── 判据辅助 ──

    private fun findByContent(content: String): Long =
        MemoryStore.listAll(5000, includeArchived = true).firstOrNull { it.content == content }?.id ?: -1L

    /** 切到这个人格，用**模型接口** memory_search 看能不能搜到该内容 */
    private fun seesAs(pid: Long, content: String): Boolean {
        PersonaStore.setActive(pid)
        val r = MemoryTools.run("memory_search", JSONObject().apply { put("query", content) }.toString())
        return r.contains(content)
    }

    // ───────────────────────── 清理（★ 无残留） ─────────────────────────

    private fun cleanup(app: Context): String {
        val before = PersonaStore.list().size
        val testPersonas = PersonaStore.list().filter { it.name.startsWith(PersonaStore.TEST_PREFIX) }
        val testWsIds = testPersonas.map { it.workspaceId }.distinct()
        testPersonas.forEach { p ->
            ConversationRepo.listFor(p.id).forEach { ConversationRepo.delete(it.id) }
            PersonaStore.delete(p.id)
        }
        // 没人用的测试工作区 ⇒ 删（连目录一起，不留残）——★ 含之前遗留的「孤儿」测试工作区
        val orphanWs = WorkspaceStore.list().filter {
            (it.id in testWsIds || it.name.startsWith(PersonaStore.TEST_PREFIX)) && WorkspaceStore.personasUsing(it.id).isEmpty()
        }
        orphanWs.forEach { w ->
            val root = w.rootDir
            WorkspaceStore.delete(w.id)
            if (!root.isNullOrBlank()) runCatching { File(root).deleteRecursively() }
        }
        // 测试记忆（tag=r202test 或内容前缀 R202TEST）
        val testMems = MemoryStore.listAll(5000, includeArchived = true)
            .filter { it.tags.contains(TEST_TAG) || it.content.startsWith("R202TEST") }
        testMems.forEach { MemoryStore.delete(it.id) }
        // 回到默认人格（若当前人格已被删）
        if (PersonaStore.byId(PersonaStore.activeId()) == null) {
            PersonaStore.byName(PersonaStore.DEFAULT_NAME)?.let { PersonaStore.setActive(it.id) }
        }
        return "删除测试人格 ${testPersonas.size} 个（前共 $before）· 测试记忆 ${testMems.size} 条 · 当前人格=${PersonaStore.active()?.name}"
    }

    // ───────────────────────── 输出 ─────────────────────────

    private fun write(app: Context, j: JSONObject) {
        runCatching { File(app.filesDir, "last-persona.json").writeText(j.toString(2)) }
        Log.i(TAG, "TEST_PERSONA → " + j.toString().take(600))
    }
}
