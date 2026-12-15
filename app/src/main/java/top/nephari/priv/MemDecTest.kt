package top.nephari.priv

import android.content.Context
import android.content.Intent
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.data.PersonaStore
import top.nephari.data.WorkspaceStore
import top.nephari.memory.MemoryStore
import top.nephari.memory.MemoryTools
import java.io.File

/**
 * ★★ r206（乙-15 · 记忆线）—— 真机自检钩子：**B1 三决策 ＋ top-k 降 ＋ 单条定长**。
 *
 * ★ 纪律：**不套 ok() 造假绿** —— 每条判据都**真算**出来（走 `MemoryTools.run(...)`，
 *   **与模型调工具同一条入口**）＋ 附原文证据。
 * ★ 纪律：**绝不许真响** —— 本棒不碰闹钟/计时器，全程无残留闹钟。
 *
 * 用法（adb；★ 广播自进 App 域）：
 *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_MEMDEC --es do status
 *   ... --es do run      # ★ 跑七条判据（写 files/last-memdec.json）
 *   ... --es do cleanup  # 清测试数据（★ 无残留）
 */
object MemDecTest {

    private const val TAG = "NephosTest"
    private const val TEST_TAG = "r206memdec"

    /** 造一条 ~1000 token 的长记忆（CJK≈1 字 1 token） */
    private const val LONG_SENTENCE =
        "拓竹打印机日常维护要点：打印前检查耗材与AMS湿度，热床每周用酒精擦拭，喷嘴每两百小时清理一次防止堵料，" +
            "导轨定期加润滑油保持顺滑，AMS干燥剂每月更换，PETG打印前务必烘干，回抽参数按耗材手册设置不要拍脑袋。"

    /**
     * ★ ②/④ 的种子语料：**12 段各不相同**的长记忆（每条重复铺到 ~1000 token）。
     *   ⚠️ 必须**互不相同**：写第 2 条时若跟第 1 条够近，`write` 的 B1 去重会把它判成 UPDATE
     *      ⇒ 12 条并成 1 条，before/after 就成不了气候（首轮实测就踩了这个）。
     */
    private val LONG_PARAGRAPHS = listOf(
        "拓竹P2S打印机日常维护：热床调平、喷嘴清理、AMS湿度管理、耗材烘干、导轨润滑、挤出机校准与固件升级。",
        "家用路由器双WAN分流：nftables策略路由、联通电信分流、DDNS回连、防火墙规则、端口转发与流量监控。",
        "卧室空调格力控制：温度设定、风档参数、摆风开关、LED指示灯、米家空调伴侣接入与定时任务。",
        "厨房冰箱温度记录：冷藏冷冻分区、节能模式、门未关告警、滤芯更换周期与压缩机运行日志。",
        "滚筒洗衣机使用：洗涤程序选择、水温档位、脱水转速、筒自洁、洗涤剂投放量与水位传感。",
        "扫地机器人建图：激光雷达构图、禁区设置、拖布清洗、集尘袋更换、耗材寿命与回充策略。",
        "家用烤箱烘焙：上下火温度、热风循环、发酵档、预热时间、烤盘位置与时间换算表。",
        "咖啡机萃取：研磨度、粉水比、九巴压力、萃取时间、奶泡打发温度与每日清洗保养流程。",
        "显示器色彩校准：色域覆盖、亮度对比、色温、HDR模式、伽马曲线与校色仪使用步骤。",
        "机械键盘改装：轴体润滑、卫星轴调校、定位板材质、消音棉、无线延迟与续航测试。",
        "蓝牙音箱音质：编解码协议、频响曲线、低频下潜、声场表现、固件升级与多设备配对。",
        "家用摄像头监控：分辨率码率、夜视模式、移动侦测、云存储与本地存储、隐私遮蔽区域。"
    )

    fun run(app: Context, intent: Intent): String {
        runCatching { top.nephari.Prefs.init(app) }
        runCatching { MemoryStore.init(app) }
        runCatching { top.nephari.data.ConversationRepo.init(app) }
        val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
        return try {
            when (what) {
                "run" -> { bg(app); "判据场景已启后台（结果写 last-memdec.json / logcat $TAG）" }
                "cleanup" -> { val s = cleanup(); write(app, JSONObject().apply { put("do", "cleanup"); put("result", s) }); s }
                "status", "dump" -> { val j = statusJson(); write(app, j); "已写 last-memdec.json" }
                else -> { val j = JSONObject().apply { put("do", what); put("result", "未知 do=$what") }; write(app, j); "未知 do=$what" }
            }
        } catch (e: Exception) {
            Log.e(TAG, "TEST_MEMDEC 异常", e)
            val j = JSONObject().apply { put("do", what); put("error", e.toString()) }
            write(app, j)
            "记忆三决策自检异常：${e.message}"
        }
    }

    // ───────────────────────── 判据场景 ─────────────────────────

    private fun bg(app: Context) {
        Thread {
            val j = runCatching { scenario() }.getOrElse { e ->
                JSONObject().apply { put("do", "run"); put("error", e.toString()) }
            }
            write(app, j)
            Log.i(TAG, "TEST_MEMDEC run 完成 → last-memdec.json")
        }.start()
    }

    private fun scenario(): JSONObject {
        val j = JSONObject().apply { put("do", "run"); put("at", System.currentTimeMillis()) }
        val criteria = JSONArray()
        val notes = mutableListOf<String>()

        runCatching { cleanup() }
        val beforeActive = PersonaStore.activeId()

        val aId = PersonaStore.create(PersonaStore.TEST_PREFIX + "MA", "你是测试人格MA（r206）。", "")
        val bId = PersonaStore.create(PersonaStore.TEST_PREFIX + "MB", "", "")
        val aName = PersonaStore.byId(aId)?.name ?: "#$aId"
        val bName = PersonaStore.byId(bId)?.name ?: "#$bId"

        // 记账
        var updateId = -1L
        var deleteId = -1L

        try {
            // ═══ ① 同一事实说两遍 ⇒ 只有一条（UPDATE）═══
            PersonaStore.setActive(aId)
            val w1 = write("R206TEST-事实A：作者的打印机是拓竹 P2S")
            val w2 = write("R206TEST-事实A：作者的打印机是拓竹 P2S")
            val rowsA = allWith("R206TEST-事实A：作者的打印机是拓竹 P2S")
            val id1 = findByContent("R206TEST-事实A：作者的打印机是拓竹 P2S")
            updateId = id1
            val ok1 = rowsA.size == 1 && w2.contains("更新")
            criteria.put(crit(1, "同一事实说两遍 ⇒ 只有一条（UPDATE）", ok1,
                "第1次：「${w1.take(40)}…」\n第2次：「${w2.take(60)}…」\n" +
                    "库里同内容条数=${rowsA.size}（应 1）｜ 同一行 id=#$id1"))

            // ═══ ② 事实变了 ⇒ 被更新（旧值没了）═══
            write("R206TEST-事实B：小狗的体重是 25 公斤")
            val idB = findByContent("R206TEST-事实B：小狗的体重是 25 公斤")
            val wB2 = write("R206TEST-事实B：小狗的体重是 27 公斤")
            val old = findByContent("R206TEST-事实B：小狗的体重是 25 公斤")
            val new = findByContent("R206TEST-事实B：小狗的体重是 27 公斤")
            // ★ 旧值要“没了”（findByContent 返 -1）⇒ old < 0；新值要落在**同一个 id** 上
            val ok2 = idB > 0 && old < 0 && new == idB && wB2.contains("更新")
            criteria.put(crit(2, "事实变了 ⇒ 被更新（旧值没了，同一行 id）", ok2,
                "旧事实 id=${pf(idB)} → 写新值后：旧值还在=${old > 0}（应 false）｜ 新值在=${new > 0} ｜ 新值 id=${pf(new)}（应=旧 id）\n" +
                    "回复：「${wB2.take(60)}…」"))

            // ═══ ③ 「忘掉 x」⇒ DELETE（检索不到）═══
            write("R206TEST-忘掉-临时事项：明天记得买猫粮")
            val idF = findByContent("R206TEST-忘掉-临时事项：明天记得买猫粮")
            deleteId = idF
            val dMsg = MemoryTools.run("memory_delete", JSONObject().apply {
                put("query", "R206TEST-忘掉-临时事项：明天记得买猫粮")
            }.toString())
            val gone = findAnyByContent("R206TEST-忘掉-临时事项")
            val searchHit = MemoryTools.run("memory_search", JSONObject().apply { put("query", "R206TEST-忘掉-临时事项") }.toString())
            val ok3 = idF > 0 && gone.isEmpty() && !searchHit.contains("忘掉-临时事项")
            criteria.put(crit(3, "「忘掉 x」⇒ DELETE（检索不到）", ok3,
                "删除前 id=#$idF ｜ 回复「${dMsg.take(40)}…」\n" +
                    "删除后库里还剩=${gone.size} 条（应 0）｜ 再 memory_search 命中=${searchHit.contains("忘掉-临时事项")}（应 false）"))

            // ═══ ⑥ 共享条目不被误改 ═══
            PersonaStore.setActive(aId)
            write("R206TEST-共享条目：这是 MA 的事实，共享给 MB 看")
            val idS = findByContent("R206TEST-共享条目：这是 MA 的事实，共享给 MB 看")
            MemoryTools.run("memory_share", JSONObject().apply { put("id", idS); put("targets", bName) }.toString())
            PersonaStore.setActive(bId)
            val bSees = MemoryTools.run("memory_search", JSONObject().apply { put("query", "R206TEST-共享条目") }.toString())
            val bWrite = write("R206TEST-共享条目：这是 MA 的事实，共享给 MB 看")   // MB 写同一条
            val srcAfter = MemoryStore.rawById(idS)?.content ?: ""
            val rowsS = allWith("R206TEST-共享条目：这是 MA 的事实，共享给 MB 看")
            val ok6 = bSees.contains("共享条目") && bWrite.contains("不改也不新增") &&
                srcAfter == "R206TEST-共享条目：这是 MA 的事实，共享给 MB 看" && rowsS.size == 1
            criteria.put(crit(6, "共享条目不被误改（B 写同一条 ⇒ 拒，源未变）", ok6,
                "B 检索能看到=${bSees.contains("共享条目")} ｜ B 写入回复：「${bWrite.take(60)}…」\n" +
                    "MA 源内容未变=${srcAfter == "R206TEST-共享条目：这是 MA 的事实，共享给 MB 看"} ｜ 库里同内容条数=${rowsS.size}（应 1，未新增）"))

            // ═══ ⑤ 超长输入 ⇒ 单条不超上限（报处理方式）═══
            PersonaStore.setActive(aId)
            val longText = "R206TEST-超长-K " + LONG_SENTENCE.repeat(14)   // ≈ 1000+ 字
            val rawTok = MemoryStore.estimateTokens(longText)
            val wLong = write(longText)
            val idL = findByContent(longText)
            val stored = MemoryStore.rawById(idL)?.content ?: ""
            val briefTok = MemoryStore.estimateTokens(MemoryStore.brief(longText))
            val ok5 = rawTok > MemoryStore.PER_MEMORY_TOKENS && briefTok <= MemoryStore.PER_MEMORY_TOKENS &&
                stored.length == longText.length && wLong.contains("按上限截断")
            criteria.put(crit(5, "超长输入 ⇒ 单条不超上限（报处理方式）", ok5,
                "写入 ${longText.length} 字 / 约 $rawTok token（> 上限 ${MemoryStore.PER_MEMORY_TOKENS}）\n" +
                    "注入定长后 = $briefTok token（应 ≤ ${MemoryStore.PER_MEMORY_TOKENS}）｜ 库里全文保留=${stored.length == longText.length}（${stored.length} 字）\n" +
                    "回复摘：「${wLong.substringAfter("★ 本条约", "（无）").take(50)}」"))

            // ═══ ④ 注入 token before/after 对比 ═══
            //   铺 12 条 ~1000 token 的长记忆（同一前缀 ⇒ 都命中），
            //   before = top-10 + 全文（旧口径）；after = top-5 + 单条定长（本棒口径）
            val seedIds = mutableListOf<Long>()
            for (i in 1..12) {
                // ★ 每条**不同段落**重复铺到 ~1000 token（否则会被 B1 去重判成 UPDATE，12 条并成 1 条）
                val t = "R206TEST-长记忆$i " + LONG_PARAGRAPHS[i - 1].repeat(24)
                write(t)
                findByContent(t).takeIf { it > 0 }?.let { seedIds += it }
            }
            val seedCount = seedIds.size
            val query = "R206TEST-长记忆"
            val beforeHits = MemoryStore.search(query, limit = 10, touchOnHit = false)
            val afterHits = MemoryStore.search(query, limit = MemoryStore.SEARCH_LIMIT, touchOnHit = false)
            val beforeTok = MemoryStore.injectTokens(beforeHits, capped = false)
            val afterTok = MemoryStore.injectTokens(afterHits, capped = true)
            val blockNow = MemoryStore.blockTokens(MemoryStore.mainBlock())
            val ratio = if (beforeTok > 0) (100.0 * afterTok / beforeTok) else 0.0
            val pct = String.format(java.util.Locale.US, "%.1f", ratio)
            val saved = String.format(java.util.Locale.US, "%.1f", 100.0 - ratio)
            val ok4 = beforeTok > afterTok && afterHits.size <= MemoryStore.SEARCH_LIMIT
            criteria.put(crit(4, "注入 token before/after 对比", ok4,
                "语料：12 条 ~${MemoryStore.estimateTokens(LONG_PARAGRAPHS[0].repeat(24))} token 的长记忆（实落 ${seedCount} 条）＋ 本棒其余条目\n" +
                    "before（k=10 · 全文）= ${beforeHits.size} 条 · **$beforeTok token**\n" +
                    "after（k=${MemoryStore.SEARCH_LIMIT} · 单条定长 ${MemoryStore.PER_MEMORY_TOKENS}）= ${afterHits.size} 条 · **$afterTok token**\n" +
                    "⇒ 降到 $pct%（省 $saved%）｜ 资格线肘点本次剔 ${MemoryStore.lastDroppedByElbow} 条｜ 实际常驻块=$blockNow token"))

            // ═══ ⑦ 改/删也进留痕 ═══
            val audits = MemoryStore.auditList(50)
            val aUpdate = audits.filter { it.action == "update" && (it.memId == updateId || it.memId == idB) }
            val aDelete = audits.filter { it.action == "delete" && it.memId == deleteId }
            val aReject = audits.filter { it.action == "reject" }
            val ok7 = aUpdate.isNotEmpty() && aDelete.isNotEmpty()
            criteria.put(crit(7, "改 / 删也进留痕", ok7,
                "留痕里 update 命中=${aUpdate.size} 条（例：${aUpdate.firstOrNull()?.let { "$aName ｜ ${it.action} ｜ mem=${it.memId}" } ?: "无"}）\n" +
                    "delete 命中=${aDelete.size} 条（mem=#$deleteId）｜ reject=${aReject.size} 条\n" +
                    "最近留痕原文：\n" + MemoryStore.auditLine(6)))

            notes.add("语料规模：本场景共写入 ${MemoryStore.stats().count} 条（其中 R206TEST 前缀为主要部分）")
        } finally {
            runCatching { PersonaStore.setActive(beforeActive) }
            val cleaned = cleanup()
            notes.add("清理：$cleaned")
        }

        j.put("criteria", criteria)
        j.put("notes", notes.joinToString("\n\n"))
        j.put("status", statusJson())
        return j
    }

    // ───────────────────────── 辅助 ─────────────────────────

    /** ★ 走**模型工具同一条入口**（与线上 `memory_write` 一致） */
    private fun write(content: String): String =
        MemoryTools.run("memory_write", JSONObject().apply {
            put("content", content); put("tags", TEST_TAG)
        }.toString())

    private fun allWith(content: String): List<Long> =
        MemoryStore.listAll(5000, includeArchived = true).filter { it.content == content }.map { it.id }

    private fun findByContent(content: String): Long = allWith(content).firstOrNull() ?: -1L

    private fun findAnyByContent(substr: String): List<Long> =
        MemoryStore.listAll(5000, includeArchived = true).filter { it.content.contains(substr) }.map { it.id }

    private fun pf(id: Long) = if (id > 0) "#$id" else "（无）"

    private fun statusJson(): JSONObject = JSONObject().apply {
        put("do", "status")
        put("active", PersonaStore.active()?.let { "${it.name}(#${it.id})" } ?: "（无）")
        put("searchLimit", top.nephari.Prefs.searchLimit)
        put("perMemoryTokens", MemoryStore.PER_MEMORY_TOKENS)
        put("elbowRatio", MemoryStore.ELBOW_RATIO)
        put("stats", MemoryStore.stats().toString())
    }

    private fun crit(n: Int, name: String, ok: Boolean, evidence: String): JSONObject = JSONObject().apply {
        put("n", n); put("name", name); put("ok", ok); put("evidence", evidence)
    }

    // ───────────────────────── 清理（★ 无残留） ─────────────────────────

    private fun cleanup(): String {
        val testPersonas = PersonaStore.list().filter { it.name.startsWith(PersonaStore.TEST_PREFIX) }
        val testWsIds = testPersonas.map { it.workspaceId }.distinct()
        testPersonas.forEach { p ->
            top.nephari.data.ConversationRepo.listFor(p.id).forEach { top.nephari.data.ConversationRepo.delete(it.id) }
            PersonaStore.delete(p.id)
        }
        // ★★ 清理要扫「孤儿工作区」（r202 §6 坑6）：只按“被测人格的 workspaceId”删会漏早期遗留 ⇒
        //   按【名字前缀「测试」或者指向 files/ws】＋ **无人使用** 一并清（默认工作区在 rootfs/work，不动）
        val orphanWs = WorkspaceStore.list().filter { w ->
            (w.id in testWsIds || w.name.startsWith(PersonaStore.TEST_PREFIX) ||
                (w.rootDir ?: "").contains("/files/ws/")) && WorkspaceStore.personasUsing(w.id).isEmpty()
        }
        orphanWs.forEach { w ->
            val root = w.rootDir
            WorkspaceStore.delete(w.id)
            if (!root.isNullOrBlank()) runCatching { File(root).deleteRecursively() }
        }
        val testMems = MemoryStore.listAll(5000, includeArchived = true)
            .filter { it.tags.contains(TEST_TAG) || it.content.startsWith("R206TEST") }
        testMems.forEach { MemoryStore.delete(it.id) }
        if (PersonaStore.byId(PersonaStore.activeId()) == null) {
            PersonaStore.byName(PersonaStore.DEFAULT_NAME)?.let { PersonaStore.setActive(it.id) }
        }
        return "删除测试人格 ${testPersonas.size} 个 · 孤儿工作区 ${orphanWs.size} 个 · 测试记忆 ${testMems.size} 条 · 当前人格=${PersonaStore.active()?.name}"
    }

    private fun write(app: Context, j: JSONObject) {
        runCatching { File(app.filesDir, "last-memdec.json").writeText(j.toString(2)) }
        Log.i(TAG, "TEST_MEMDEC → " + j.toString().take(600))
    }
}
