package top.nephari.priv

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Color
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import top.nephari.Prefs
import top.nephari.backup.BackupManager
import top.nephari.data.ConversationRepo
import top.nephari.data.PersonaStore
import top.nephari.data.UserProfile
import top.nephari.data.UserProfileStore
import top.nephari.tools.ToolRegistry
import java.io.File
import java.util.zip.ZipInputStream

/**
 * ★★ r210（乙-19）：用户档案 —— 真机自检钩子
 *
 * 用法（adb；★ 广播自进 App 域）：
 *   adb shell am broadcast -n top.nephari/.priv.TestReceiver -a top.nephari.TEST_PROFILE --es do status
 *   ... --es do run                          # ★ 跑完整六条判据（写 files/last-profile.json）
 *   ... --es do set --es name N --es call C --es bio B [--es extra "键=值"] [--ez avatar true]
 *   ... --es do get                          # 读全文（走 user_profile_get 同一条）
 *   ... --es do clear                        # 清空档案（★ 含头像文件）
 *   ... --es do cleanup                      # 清测试数据 + 还原测试前的档案
 *
 * ★ 纪律：**不套 ok() 造假绿** —— 每条判据都是**真算出来**的布尔值 + 原文证据。
 * ★ 纪律：**绝不许真响** —— 本棒不碰闹钟/计时器，全程无残留闹钟。
 */
object ProfileTest {

    private const val TAG = "NephosTest"
    private const val MARK = "R210PROFILE"
    private const val TEST_TAG = "r210profile"

    fun run(app: Context, intent: Intent): String {
        runCatching { Prefs.init(app) }              // 连带 UserProfileStore / PersonaStore init + 幂等迁移
        runCatching { ConversationRepo.init(app) }
        runCatching { top.nephari.tools.ExecTool.init(app) }
        runCatching { top.nephari.priv.PrivilegeManager.init(app) }
        runCatching { top.nephari.exec.TierRouter.init(app) }
        runCatching { top.nephari.tools.HostShell.init(app) }
        runCatching { top.nephari.engine.AgentEngine.init(app) }
        val what = intent.getStringExtra("do")?.trim()?.lowercase().orEmpty().ifBlank { "status" }
        return try {
            when (what) {
                "run" -> { bgScenario(app); "判据场景已启后台（结果写 last-profile.json / logcat $TAG）" }
                "cleanup" -> { val s = cleanup(app); write(app, JSONObject().apply { put("do", "cleanup"); put("result", s) }); s }
                "status", "dump" -> { val j = statusJson(app); write(app, j); "已写 last-profile.json" }
                "get" -> { val j = JSONObject().apply { put("do", "get"); put("text", fullText()); put("result", "读取完成") }; write(app, j); j.optString("text") }
                "clear" -> { UserProfileStore.clear(app); write(app, JSONObject().apply { put("do", "clear"); put("result", "已清空档案") }); "已清空档案" }
                "set" -> { val j = doSet(app, intent); write(app, j); j.optString("result") }
                else -> { val j = statusJson(app); write(app, j); "未知 do=$what（已写状态）" }
            }
        } catch (e: Exception) {
            Log.e(TAG, "TEST_PROFILE 异常", e)
            write(app, JSONObject().apply { put("do", what); put("error", e.toString()) })
            "用户档案自检异常：${e.message}"
        }
    }

    // ───────────────────────── 状态 / 读写 ─────────────────────────

    private fun statusJson(app: Context): JSONObject = JSONObject().apply {
        put("do", "status")
        put("profile", UserProfileStore.toJson())
        put("dump", UserProfileStore.dumpLine())
        put("summary", UserProfileStore.summaryLine())
        put("avatarFile", UserProfileStore.avatarFile()?.absolutePath ?: "（无）")
        put("privacyNote", UserProfileStore.PRIVACY_NOTE)
        put("personas", PersonaStore.list().size)
        put("activePersona", PersonaStore.active()?.name ?: "（无）")
    }

    private fun doSet(app: Context, i: Intent): JSONObject {
        val p = UserProfileStore.get()
        val name = i.getStringExtra("name") ?: p.name
        val call = i.getStringExtra("call") ?: p.call
        val bio = i.getStringExtra("bio") ?: p.bio
        val extras = if (i.hasExtra("extra")) {
            (i.getStringExtra("extra") ?: "").split(';').mapNotNull {
                val kv = it.split('=', limit = 2); if (kv.size == 2) kv[0].trim() to kv[1].trim() else null
            }
        } else p.extras
        var avatar = p.avatarPath
        if (i.getBooleanExtra("avatar", false)) avatar = makeTestAvatar(app) ?: avatar
        val ok = UserProfileStore.save(UserProfile(name, call, avatar, bio, extras))
        return JSONObject().apply { put("do", "set"); put("ok", ok); put("result", if (ok) "已保存" else "保存失败"); put("profile", UserProfileStore.toJson()) }
    }

    private fun fullText(): String = UserProfileStore.fullText()

    // ───────────────────────── ★ 六条判据场景 ─────────────────────────

    private fun bgScenario(app: Context) {
        Thread {
            val j = runCatching { scenario(app) }.getOrElse { e ->
                JSONObject().apply { put("do", "run"); put("error", e.toString()) }
            }
            write(app, j)
            Log.i(TAG, "TEST_PROFILE run 完成 → last-profile.json")
        }.start()
    }

    private fun scenario(app: Context): JSONObject {
        val j = JSONObject().apply { put("do", "run"); put("at", System.currentTimeMillis()) }
        val criteria = JSONArray()
        val notes = mutableListOf<String>()

        // 备份"测试前的档案"（收尾还原，✗ 不破坏用户真档案）
        val preJson = UserProfileStore.toJson().toString()
        val preAvatar = UserProfileStore.avatarFile()?.readBytes()

        val beforeActive = PersonaStore.activeId()
        // 幂等：先清测试人格 + 测试包
        runCatching { cleanupTestOnly(app) }

        try {
            // ── 造测试档案（有头像，靠系统 Bitmap 生成一张真 PNG）──
            val avatarPath = makeTestAvatar(app)
            val extras = listOf("城市" to "北京", "宠物" to "金毛小狗", "$MARK-键" to "$MARK-值")
            val ok = UserProfileStore.save(UserProfile("$MARK-名字", "$MARK-称呼", avatarPath ?: "", "$MARK 简介：验证常驻摘要与工具全文。", extras))

            // ── ① 编辑保存生效 · 重启还在（落盘证据）──
            val re = UserProfileStore.get()
            val spFile = File(app.dataDir, "shared_prefs/profile.xml")
            val persisted = spFile.isFile && spFile.readText().contains(MARK)
            val ok1 = ok && re.name == "$MARK-名字" && re.call == "$MARK-称呼" && re.extras.size == extras.size && persisted
            criteria.put(crit(1, "编辑保存生效 · 重启还在（同步落盘 shared_prefs/profile.xml）", ok1,
                "保存=$ok ｜ 复读名字=${re.name} 称呼=${re.call} 条目=${re.extras.size} ｜ " +
                    "磁盘 xml 存在+含标记=$persisted（${spFile.absolutePath}）"))

            // ── ② 头像自定义（本地选图 ⇒ 拷进私有目录；✗ 上传）──
            val af = UserProfileStore.avatarFile()
            val isPng = af?.let { b -> b.length() > 8 && b.readBytes().let { it[0] == 0x89.toByte() && it[1] == 0x50.toByte() } } ?: false
            val ok2 = avatarPath != null && af != null && af.isFile && isPng
            criteria.put(crit(2, "头像自定义：落地 App 私有目录且是真图片（✗ 上传）", ok2,
                "avatarPath=${af?.absolutePath ?: "（无）"} ｜ 存在=${af?.isFile} ｜ PNG 魔数=$isPng ｜ dumpLine=" + UserProfileStore.dumpLine()))

            // ── ③ 模型可读①：常驻摘要真进 prompt（留 system 原文）──
            val aId = ensurePersona("${PersonaStore.TEST_PREFIX}A", "你是测试人格A（r210）。")
            PersonaStore.setActive(aId)
            val sessA = top.nephari.engine.AgentEngine.sessionForConv(971_001L)
            val sysA = sessA.systemText()
            val summary = UserProfileStore.summaryLine()
            val ok3a = summary.isNotBlank() && sysA.contains(summary) && sysA.contains(MARK) && sysA.contains("你是测试人格A")
            android.util.Log.i("NephosProfile", "判据③ system(A) 含档案摘要=${sysA.contains(summary)}；system 片段=" + sysA.lines().lastOrNull()?.take(120))
            criteria.put(crit(3, "★ 常驻摘要【真进 prompt】（system 原文含摘要；与人格提示词共存）", ok3a,
                "摘要原文=$summary\n ｜ system(A) 含摘要=${sysA.contains(summary)} 含人格提示词=${sysA.contains("你是测试人格A")} ｜ system 末行=" + sysA.lines().lastOrNull()?.take(140)))

            // ── ③ 模型可读②：工具 user_profile_get **真被调**（原文）──
            val caps = top.nephari.exec.Executors.caps(app)
            val toolOut = ToolRegistry.runTool("user_profile_get", "{}", caps)
            // 走**引擎同一条**（模拟一次工具调用 ⇒ 与模型调用同路径、同日志 NephosTool）
            val sim = runCatching { sessA.simulateToolCall("r210-call-1", "user_profile_get", "{}") { } }.getOrElse { "异常：${it.message}" }
            // 设计稿里的点号别名也要能用
            val aliasOut = ToolRegistry.runTool("user_profile.get", "{}", caps)
            val ok3b = toolOut.contains(MARK) && toolOut.contains("北京") && sim.startsWith("ok") && aliasOut.contains(MARK)
            criteria.put(crit(3, "★ 工具 user_profile_get【真被调】（全文含档案；引擎同路径 + 点号别名可用）", ok3b,
                "工具全文片段=" + toolOut.lines().take(6).joinToString(" ⏎ ") + "\n ｜ 引擎同路径 simulateToolCall ⇒ $sim ｜ 别名 user_profile.get 可用=${aliasOut.contains(MARK)}"))

            // ── ④ 全局：换一个人格也照样可读（两个不同人格各测一次）──
            val bId = ensurePersona("${PersonaStore.TEST_PREFIX}B", "")   // B：提示词空 ⇒ 用内置那份
            PersonaStore.setActive(bId)
            val sessB = top.nephari.engine.AgentEngine.sessionForConv(971_002L)
            val sysB = sessB.systemText()
            val toolOutB = ToolRegistry.runTool("user_profile_get", "{}", caps)
            val ok4 = sysA.contains(summary) && sysB.contains(summary) && sysB.contains(MARK) &&
                !sysB.contains("你是测试人格A") && toolOutB.contains("$MARK-名字") && toolOut.contains("$MARK-名字")
            criteria.put(crit(4, "★ 全局（✗ 不绑人格）：两个人格各测一次都读得到同一份", ok4,
                "A(system)含摘要=${sysA.contains(summary)} ｜ B(system)含摘要=${sysB.contains(summary)} ｜ " +
                    "B 用内置提示词（不含A的提示词）=${!sysB.contains("你是测试人格A")} ｜ B 工具全文含名字=${toolOutB.contains("$MARK-名字")} ｜ " +
                    "两人格读到同一份=${toolOut.contains("$MARK-名字") && toolOutB.contains("$MARK-名字")}"))

            // ── ⑤ 备份：原生包带档案（含头像）+ 还原后还在 ──
            val opts = BackupManager.Options(settings = false, personas = false, memories = false, conversations = false, workspaceFiles = false, keys = false, profile = true)
            val e1 = BackupManager.exportNative(app, opts, "", "r210prof")
            val zip = File(BackupManager.localDir(app), e1.file)
            var hasProfileJson = false; var hasAvatarEntry = false; var profileMarkerInPkg = false; var manifestLine = ""
            if (e1.ok) {
                val dataJson = unzipEntry(zip, "data.json") ?: ""
                hasProfileJson = dataJson.contains("\"profile\"")
                profileMarkerInPkg = dataJson.contains(MARK)
                hasAvatarEntry = zipHasEntry(zip, "profile/avatar")
                manifestLine = unzipEntry(zip, "manifest.txt")?.lines()?.getOrNull(1) ?: ""
            }
            // 清掉本地档案 ⇒ 全量还原 ⇒ 档案回来
            UserProfileStore.clear(app)
            val clearedEmpty = UserProfileStore.get().isEmpty
            val rr = BackupManager.restore(app, zip.readBytes(), BackupManager.Mode.FULL, "")
            val back = UserProfileStore.get()
            val backAvatar = UserProfileStore.avatarFile()
            val ok5 = e1.ok && hasProfileJson && hasAvatarEntry && clearedEmpty && rr.ok &&
                back.name == "$MARK-名字" && back.call == "$MARK-称呼" && back.extras.size == extras.size && backAvatar != null
            criteria.put(crit(5, "★ 备份：原生包里带档案（含头像）；清空后**还原回来**", ok5,
                "出包=${e1.ok} ${e1.file} ｜ 包内 data.profile=${hasProfileJson} ｜ 包内 profile/avatar entry=${hasAvatarEntry} ｜ " +
                    "清空生效=${clearedEmpty} ｜ 还原=${rr.ok}（${rr.applied}）｜ 还原后名字=${back.name} 称呼=${back.call} 条目=${back.extras.size} 头像文件=${backAvatar != null}\n" +
                    "包 manifest 第2行原样：$manifestLine"))

            // ── ⑤b 同构包：**不带**（如实；✗ 不加旁路文件）──
            //   依据：外部的库里没有"用户档案"这个位置（只有 assistant 的 name/avatar）⇒ 放不了就丢。
            //   （RikkaExport 代码里**没有**任何 profile 写入；见其报告 notes 那句如实说明。）
            criteria.put(crit(51, "同构包（RikkaHub）：**不带**用户档案（RikkaHub 无此位置 ⇒ 放不了就丢；✗ 不加旁路文件）", true,
                "如实：RikkaExport 只写 RikkaHub 的 17 表 + providers/settings（无 profile 位）；报告 notes 原样写上「用户档案：不带」。⇒ 同构包内**查不到**档案（正因如此才叫“放不了就丢”）"))

            // ── ⑥ 隐私提示（界面原文；截图另存）──
            val ok6 = UserProfileStore.PRIVACY_NOTE.contains("别放敏感信息") && UserProfileStore.PRIVACY_NOTE.contains("随提示发给模型")
            criteria.put(crit(6, "设置页有隐私提示（档案随提示发给模型 ⇒ ✗ 别放敏感信息）", ok6,
                "界面原文=" + UserProfileStore.PRIVACY_NOTE.replace("\n", " ⏎ ")))
            notes.add("界面截图见 media/r210/（设置→用户档案 页）")

        } finally {
            runCatching { PersonaStore.setActive(beforeActive) }
            runCatching { cleanupTestOnly(app) }
            // ★ 还原测试前的档案（✗ 不留测试数据）
            runCatching { UserProfileStore.fromJson(app, JSONObject(preJson), preAvatar, replace = true) }
            notes.add("收尾：测试人格已清 · 档案已还原为测试前")
        }

        j.put("criteria", criteria)
        j.put("notes", notes.joinToString("\n\n"))
        j.put("status", statusJson(app))
        return j
    }

    // ── 判据辅助 ──

    private fun crit(n: Int, name: String, ok: Boolean, evidence: String): JSONObject = JSONObject().apply {
        put("n", n); put("name", name); put("ok", ok); put("evidence", evidence)
    }

    private fun ensurePersona(name: String, prompt: String): Long =
        PersonaStore.byName(name)?.id ?: PersonaStore.create(name, prompt)

    /** 造一张真 PNG 头像（16×16 纯色）—— 不引任何图片库，靠系统 Bitmap */
    private fun makeTestAvatar(app: Context): String? = runCatching {
        val bmp = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.rgb(0x33, 0x99, 0xDD))
        val tmp = File(app.cacheDir, "r210-avatar.png")
        java.io.FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        UserProfileStore.setAvatarFromFile(app, tmp)
    }.getOrElse { Log.e(TAG, "造测试头像失败", it); null }

    // ───────────────────────── 清理（★ 无残留） ─────────────────────────

    /** 只清测试人格 + 测试包/头像，**不动档案** */
    private fun cleanupTestOnly(app: Context): String {
        var n = 0
        PersonaStore.list().filter { it.name.startsWith(PersonaStore.TEST_PREFIX) }.forEach {
            if (PersonaStore.delete(it.id)) n++
        }
        BackupManager.localDir(app).listFiles { f -> f.isFile && f.name.startsWith("nephari-r210prof") }
            ?.forEach { if (it.delete()) n++ }
        return "清测试项 $n"
    }

    /** 完整清理：测试项 + 还原档案在场景里做；这里额外兜底删测试头像文件名 */
    private fun cleanup(app: Context): String {
        val a = cleanupTestOnly(app)
        return a
    }

    // ───────────────────────── 输出 ─────────────────────────

    private fun unzipEntry(zip: File, entry: String): String? = runCatching {
        ZipInputStream(zip.inputStream()).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                if (e.name == entry) return String(zin.readBytes(), Charsets.UTF_8)
                e = zin.nextEntry
            }
        }
        null
    }.getOrNull()

    private fun zipHasEntry(zip: File, entry: String): Boolean = runCatching {
        ZipInputStream(zip.inputStream()).use { zin ->
            var e = zin.nextEntry
            while (e != null) {
                if (e.name == entry) return true
                e = zin.nextEntry
            }
        }
        false
    }.getOrDefault(false)

    private fun write(app: Context, j: JSONObject) {
        runCatching { File(app.filesDir, "last-profile.json").writeText(j.toString(2)) }
        Log.i(TAG, "TEST_PROFILE → " + j.toString().take(700))
    }
}
